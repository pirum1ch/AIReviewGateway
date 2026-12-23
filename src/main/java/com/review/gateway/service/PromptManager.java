package com.review.gateway.service;

import com.review.gateway.config.GatewayProperties;
import com.review.gateway.dto.PromptConfig;
import com.review.gateway.exception.PromptConfigInvalidException;
import com.review.gateway.exception.PromptResolutionSaturatedException;
import com.review.gateway.exception.PromptSourceInvalidException;
import com.review.gateway.exception.PromptSourceMissingException;
import com.review.gateway.exception.PromptSourceUnavailableException;
import com.review.gateway.exception.PromptTooLargeException;
import com.review.gateway.model.ReviewPromptSection;
import com.review.gateway.model.enums.PromptBundleMode;
import com.review.gateway.model.enums.PromptSectionKind;
import com.review.gateway.model.enums.PromptSectionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;

/**
 * Orchestrates one Review's prompt-source resolution end to end (architecture §2/§3): sources → fetch
 * → sanitize → assemble → cap. Not {@code @Transactional}, no DB access itself — a GitLab HTTP call
 * must never hold a Hikari connection or a row lock (architecture §3). Called once, synchronously, from
 * {@code ReviewService.createReview} — after the dedup lookup (no point calling GitLab for a request
 * that will be deduplicated), before {@code persistNewReview}.
 *
 * <p>PMR-19: the whole resolve runs under a bounded {@link Semaphore} permit
 * ({@code gateway.prompt.limits.max-concurrent-resolutions}) acquired non-blockingly — saturation is an
 * immediate {@link PromptResolutionSaturatedException} (503), never a queued thread — plus a wall-clock
 * deadline ({@code gateway.prompt.total-timeout}) checked between every outbound call, so a slow/hung
 * GitLab cannot silently consume far more than the configured budget across the resolution calls.
 *
 * <p>ponytail: PMR-20 (SHOULD) — a small in-memory, content-addressed cache keyed on
 * {@code (project, path, commitSha)} (immutable by construction, so no staleness risk) is not
 * implemented; every resolve re-fetches the corporate sections from GitLab even though they are
 * identical across every Review until the corporate repo's next commit. Not needed at 20-30 MR/day (§11
 * of the architecture doc: add it when GitLab starts rate-limiting, or when {@code POST /reviews} p95
 * latency exceeds ~2-3s — a bounded {@code ConcurrentHashMap}, not Caffeine, per the project's stdlib-
 * only convention for this feature).
 *
 * <p>ponytail: PMR-27 (SHOULD) — no {@code gateway.prompt.allowed-project-ids} allowlist gate is
 * implemented; any project the shared CI token can name may have its default branch/prompt sections
 * read (PMT-08, an amplification of the pre-existing T-21/SR-16 residual, not a new one — see
 * {@code docs/prompt-manager-threat-model.md} §4's PMR-27 note). Add the allowlist once per-project CI
 * tokens are not yet available but cross-project reach needs to be bounded sooner.
 */
@Service
public class PromptManager {

    private static final Logger log = LoggerFactory.getLogger(PromptManager.class);
    private static final String ON_ERROR_SKIP_OPTIONAL = "SKIP_OPTIONAL";

    private final GatewayProperties properties;
    private final GitLabClient gitLabClient;
    private final PromptSourceResolver sourceResolver;
    private final PromptAssembler assembler;
    private final TextSanitizer textSanitizer;
    private final Semaphore permits;

    public PromptManager(GatewayProperties properties, GitLabClient gitLabClient,
                          PromptSourceResolver sourceResolver, PromptAssembler assembler,
                          TextSanitizer textSanitizer) {
        this.properties = properties;
        this.gitLabClient = gitLabClient;
        this.sourceResolver = sourceResolver;
        this.assembler = assembler;
        this.textSanitizer = textSanitizer;
        this.permits = new Semaphore(Math.max(1, properties.getPrompt().getLimits().getMaxConcurrentResolutions()));
    }

    /**
     * Result of {@link #resolve}: the sections to persist (empty for {@link PromptBundleMode#NONE}),
     * the aggregate token estimate, whether project-section resolution was degraded (skipped due to
     * {@code on-error=SKIP_OPTIONAL}), the explicitly-configured-override paths that were looked up and
     * not found (PMR-11 — {@code ReviewService} emits one {@code PROMPT_SECTION_MISSING} event per
     * entry, once the Review row exists to attribute it to), and the repository bundle sections included in the resolved prompt (PMR-34 — {@code ReviewService} emits one
     * {@code PROMPT_SOURCE_OVERRIDE} event when this list is non-empty).
     */
    public record PromptResolution(PromptBundleMode mode, List<PromptAssembler.AssembledSection> sections,
                                    int estimatedTokens, boolean degraded, List<PromptSectionKind> explicitPathsMissing,
                                    List<PromptSectionKind> inRepoOverriddenKinds, String sourceMode) {
        public PromptResolution(PromptBundleMode mode, List<PromptAssembler.AssembledSection> sections,
                int estimatedTokens, boolean degraded, List<PromptSectionKind> explicitPathsMissing,
                List<PromptSectionKind> inRepoOverriddenKinds) {
            this(mode, sections, estimatedTokens, degraded, explicitPathsMissing, inRepoOverriddenKinds,
                    mode == PromptBundleMode.NONE ? "NONE" : inRepoOverriddenKinds.isEmpty() ? "DEFAULT" : "LOCAL");
        }


        public static PromptResolution none() {
            return new PromptResolution(PromptBundleMode.NONE, List.of(), 0, false, List.of(), List.of());
        }
    }

    public PromptResolution resolve(Long reviewedProjectId) {
        if (!properties.getPrompt().isEnabled()) {
            return PromptResolution.none();
        }
        if (!permits.tryAcquire()) {
            throw new PromptResolutionSaturatedException(
                    "gateway.prompt.limits.max-concurrent-resolutions saturated; try again shortly");
        }
        try {
            Instant deadline = Instant.now().plus(properties.getPrompt().getTotalTimeout());
            return doResolve(reviewedProjectId, deadline);
        } finally {
            permits.release();
        }
    }

    private static final PromptSectionKind[] KINDS = {PromptSectionKind.CORPORATE_BASE,
            PromptSectionKind.CORPORATE_REVIEW_RULES, PromptSectionKind.PROJECT_ARCHITECTURE,
            PromptSectionKind.PROJECT_CODE_RULES};
    private static final String[] PATHS = {".airg-prompts/system.md", ".airg-prompts/review-rules.md",
            ".airg-prompts/architecture.md", ".airg-prompts/code-rules.md"};

    public static final class FailureFingerprint extends RuntimeException {
        private final String fingerprint;
        private FailureFingerprint(String fingerprint) {
            super("Prompt resolution context", null, false, false);
            this.fingerprint = fingerprint;
        }
        public String fingerprint() { return fingerprint; }
    }

    private PromptResolution doResolve(Long reviewedProjectId, Instant deadline) {
        String[] context = {"unresolved"};
        try {
            return resolveSources(reviewedProjectId, deadline, context);
        } catch (RuntimeException failure) {
            failure.addSuppressed(new FailureFingerprint(context[0]));
            throw failure;
        }
    }

    private PromptResolution resolveSources(Long reviewedProjectId, Instant deadline, String[] context) {
        String project = reviewedProjectId.toString();
        checkDeadline(deadline);
        String ref = gitLabClient.resolveDefaultBranch(project);
        checkDeadline(deadline);
        String sha = gitLabClient.resolveDefaultBranchCommitSha(project, ref);
        context[0] = sha;
        Optional<String> manifest;
        try {
            checkDeadline(deadline);
            manifest = gitLabClient.fetchRawFile(project, ".env-rev", sha, PromptConfigParser.MAX_BYTES);
        } catch (PromptSourceInvalidException invalid) {
            throw new PromptConfigInvalidException("Invalid project prompt configuration");
        }
        PromptConfig config = manifest.map(raw -> new PromptConfigParser().parse(raw.getBytes(StandardCharsets.UTF_8)))
                .orElse(null);
        String[] externalPaths = config == null ? new String[]{"", "", "", ""}
                : new String[]{config.systemPath(), config.reviewRulesPath(), config.architecturePath(), config.codeRulesPath()};
        String externalProject = null;
        String externalRef = null;
        String externalSha = null;
        boolean contextEnabled = properties.getPrompt().getProject().isEnabled();
        if (config != null) {
            if (!contextEnabled && (!externalPaths[2].isEmpty() || !externalPaths[3].isEmpty())) {
                throw new PromptConfigInvalidException("Explicit context conflicts with disabled project sections");
            }
            checkDeadline(deadline);
            Long externalId = gitLabClient.resolveProjectId(config.promptProject());
            if (externalId == null || externalId <= 0) throw new PromptSourceUnavailableException("Invalid source project");
            if (externalId.equals(reviewedProjectId)) throw new PromptConfigInvalidException("External source must be a different project");
            externalProject = externalId.toString();
            externalRef = config.promptRef();
            if (externalRef.isEmpty()) {
                checkDeadline(deadline);
                externalRef = gitLabClient.resolveDefaultBranch(externalProject);
                checkDeadline(deadline);
                externalSha = gitLabClient.resolveDefaultBranchCommitSha(externalProject, externalRef);
            } else {
                checkDeadline(deadline);
                externalSha = gitLabClient.resolveCommitSha(externalProject, externalRef);
            }
        }
        if (externalSha != null) context[0] += "/external/" + externalSha;
        var candidates = new PromptAssembler.SectionCandidate[4];
        boolean projectMode = config != null;
        boolean degraded = false;
        boolean skipOptional = ON_ERROR_SKIP_OPTIONAL.equals(properties.getPrompt().getErrorHandling().getOnError());
        for (int i = 0; i < KINDS.length; i++) {
            boolean explicit = !externalPaths[i].isEmpty();
            String selectedProject = explicit ? externalProject : project;
            String selectedRef = explicit ? externalRef : ref;
            String selectedSha = explicit ? externalSha : sha;
            String path = explicit ? externalPaths[i] : PATHS[i];
            Optional<String> raw;
            checkDeadline(deadline);
            try {
                raw = gitLabClient.fetchRawFile(selectedProject, path, selectedSha, maxFileBytes());
                projectMode |= raw.isPresent();
                if (explicit && raw.isEmpty()) throw new PromptSourceMissingException("Explicit prompt source missing: " + KINDS[i]);
                String content = raw.isPresent() ? textSanitizer.sanitizeSectionText(raw.orElseThrow()) : null;
                if (content != null && content.isBlank()) throw new PromptSourceInvalidException("Prompt section is empty after sanitization");
                boolean present = raw.isPresent() && (i < 2 || contextEnabled);
                candidates[i] = new PromptAssembler.SectionCandidate(KINDS[i], present, present ? content : null,
                        selectedProject, path, selectedRef, selectedSha, i < 2);
            } catch (PromptSourceInvalidException invalid) {
                projectMode = true;
                if (explicit || i < 2 || !skipOptional) throw invalid;
                degraded = true;
                candidates[i] = new PromptAssembler.SectionCandidate(KINDS[i], false, null,
                        selectedProject, path, selectedRef, selectedSha);
            }
        }
        if (!projectMode) {
            var corporate = sourceResolver.corporate();
            checkDeadline(deadline);
            String corporateSha = gitLabClient.resolveCommitSha(corporate.project(), corporate.ref());
            context[0] += "/corporate/" + corporateSha;
            candidates[0] = fetchMandatorySection(KINDS[0], corporate, corporate.basePromptPath(), corporateSha, deadline);
            candidates[1] = fetchMandatorySection(KINDS[1], corporate, corporate.reviewRulesPath(), corporateSha, deadline);
        }
        List<String> missing = new ArrayList<>();
        for (int i = 0; i < 2; i++) if (!candidates[i].present()) missing.add(KINDS[i].name());
        if (!missing.isEmpty()) throw new com.review.gateway.exception.PromptRequiredSectionMissingException(
                "Required prompt sections are missing", missing);
        PromptAssembler.ResolvedSystemPrompt resolved;
        try {
            resolved = assembler.assemble(candidates[0], candidates[1], candidates[2], candidates[3], degraded);
        } catch (PromptTooLargeException tooLarge) {
            boolean dropped = false;
            for (int i = 2; i < 4; i++) {
                if (skipOptional && externalPaths[i].isEmpty() && candidates[i].present()) {
                    var previous = candidates[i];
                    candidates[i] = new PromptAssembler.SectionCandidate(previous.kind(), false, null,
                            previous.sourceProject(), previous.sourcePath(), previous.sourceRef(), previous.sourceCommit());
                    dropped = true;
                }
            }
            if (!dropped) throw tooLarge;
            resolved = assembler.assemble(candidates[0], candidates[1], candidates[2], candidates[3], true);
        }
        List<PromptSectionKind> projectKinds = projectMode ? resolved.sections().stream()
                .filter(section -> section.status() == PromptSectionStatus.PRESENT)
                .map(PromptAssembler.AssembledSection::kind).toList() : List.of();
        boolean localPresent = false;
        for (int i = 0; i < 4; i++) localPresent |= candidates[i].present() && externalPaths[i].isEmpty();
        String sourceMode = !projectMode ? "DEFAULT" : config == null ? "LOCAL" : localPresent ? "MIXED" : "EXTERNAL";
        return new PromptResolution(PromptBundleMode.REPO, resolved.sections(), resolved.estimatedTokens(),
                resolved.degraded(), List.of(), projectKinds, sourceMode);
    }

    private PromptAssembler.SectionCandidate fetchMandatorySection(PromptSectionKind kind,
            PromptSourceResolver.CorporateSource corporate, String path, String sha, Instant deadline) {
        checkDeadline(deadline);
        String raw = gitLabClient.fetchRawFile(corporate.project(), path, sha, maxFileBytes())
                .orElseThrow(() -> new PromptSourceMissingException("Mandatory prompt source is missing: " + kind));
        String content = textSanitizer.sanitizeSectionText(raw);
        if (content.isBlank()) throw new PromptSourceInvalidException("Mandatory prompt section is empty");
        return new PromptAssembler.SectionCandidate(kind, true, content, corporate.project(), path, corporate.ref(), sha);
    }

    private int maxFileBytes() { return properties.getPrompt().getLimits().getMaxFileBytes(); }

    private void checkDeadline(Instant deadline) {
        if (Instant.now().isAfter(deadline)) throw new PromptSourceUnavailableException("Prompt resolution deadline exceeded");
    }
}
