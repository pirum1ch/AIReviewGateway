package com.review.gateway.service;

import com.review.gateway.config.GatewayProperties;
import com.review.gateway.exception.PromptResolutionSaturatedException;
import com.review.gateway.exception.PromptSourceInvalidException;
import com.review.gateway.exception.PromptSourceMissingException;
import com.review.gateway.exception.PromptSourceUnavailableException;
import com.review.gateway.exception.PromptTooLargeException;
import com.review.gateway.model.enums.PromptBundleMode;
import com.review.gateway.model.enums.PromptSectionKind;
import com.review.gateway.model.enums.PromptSectionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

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
                                    List<PromptSectionKind> inRepoOverriddenKinds) {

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

    private PromptResolution doResolve(Long reviewedProjectId, Instant deadline) {
        String reviewedProject = String.valueOf(reviewedProjectId);
        checkDeadline(deadline);
        String reviewedRef = gitLabClient.resolveDefaultBranch(reviewedProject);
        checkDeadline(deadline);
        String reviewedSha = gitLabClient.resolveDefaultBranchCommitSha(reviewedProject, reviewedRef);

        checkDeadline(deadline);
        Optional<String> system = gitLabClient.fetchRawFile(reviewedProject, PromptSourceResolver.BUNDLE_SYSTEM_PATH,
                reviewedSha, maxFileBytes());
        boolean repositoryBundle = system.isPresent();
        PromptAssembler.SectionCandidate base;
        PromptAssembler.SectionCandidate rules;
        PromptAssembler.SectionCandidate absentBundleRules = null;
        Optional<PromptSourceResolver.ProjectSource> projectSource;

        if (repositoryBundle) {
            String content = textSanitizer.sanitizeSectionText(system.orElseThrow());
            if (content.isBlank()) {
                throw new PromptSourceInvalidException("Repository system prompt is empty after sanitization");
            }
            base = new PromptAssembler.SectionCandidate(PromptSectionKind.CORPORATE_BASE, true, content,
                    reviewedProject, PromptSourceResolver.BUNDLE_SYSTEM_PATH, reviewedRef, reviewedSha, true);
            absentBundleRules = new PromptAssembler.SectionCandidate(PromptSectionKind.CORPORATE_REVIEW_RULES,
                    false, null, reviewedProject, PromptSourceResolver.BUNDLE_RULES_PATH, reviewedRef, reviewedSha);
            rules = absentBundleRules;
            projectSource = properties.getPrompt().getProject().isEnabled()
                    ? Optional.of(new PromptSourceResolver.ProjectSource(reviewedProject, null,
                            ".airg-prompts/architecture.md", false, ".airg-prompts/code-rules.md", false))
                    : Optional.empty();
        } else {
            PromptSourceResolver.CorporateSource corporate = sourceResolver.corporate();
            checkDeadline(deadline);
            String corporateSha = gitLabClient.resolveCommitSha(corporate.project(), corporate.ref());
            base = fetchMandatorySection(PromptSectionKind.CORPORATE_BASE, corporate, corporate.basePromptPath(),
                    corporateSha, deadline);
            rules = fetchMandatorySection(PromptSectionKind.CORPORATE_REVIEW_RULES, corporate,
                    corporate.reviewRulesPath(), corporateSha, deadline);
            projectSource = sourceResolver.project(reviewedProjectId);
        }

        PromptAssembler.SectionCandidate architecture = null;
        PromptAssembler.SectionCandidate codeRules = null;
        boolean degraded = false;
        boolean skipOptional = ON_ERROR_SKIP_OPTIONAL.equals(properties.getPrompt().getErrorHandling().getOnError());
        List<PromptSectionKind> explicitPathsMissing = new ArrayList<>();
        try {
            if (repositoryBundle) {
                checkDeadline(deadline);
                Optional<String> rawRules = gitLabClient.fetchRawFile(reviewedProject,
                        PromptSourceResolver.BUNDLE_RULES_PATH, reviewedSha, maxFileBytes());
                if (rawRules.isPresent()) {
                    String content = textSanitizer.sanitizeSectionText(rawRules.orElseThrow());
                    if (content.isBlank()) {
                        throw new PromptSourceInvalidException("Repository review rules are empty after sanitization");
                    }
                    rules = new PromptAssembler.SectionCandidate(PromptSectionKind.CORPORATE_REVIEW_RULES,
                            true, content, reviewedProject, PromptSourceResolver.BUNDLE_RULES_PATH,
                            reviewedRef, reviewedSha, true);
                }
            }

            if (projectSource.isPresent()) {
                PromptSourceResolver.ProjectSource source = projectSource.orElseThrow();
                String ref = source.explicitRef();
                String sha;
                if (ref != null) {
                    checkDeadline(deadline);
                    sha = gitLabClient.resolveCommitSha(source.project(), ref);
                } else if (reviewedProject.equals(source.project())) {
                    ref = reviewedRef;
                    sha = reviewedSha;
                } else {
                    checkDeadline(deadline);
                    ref = gitLabClient.resolveDefaultBranch(source.project());
                    checkDeadline(deadline);
                    sha = gitLabClient.resolveDefaultBranchCommitSha(source.project(), ref);
                }

                checkDeadline(deadline);
                architecture = fetchOptionalSection(PromptSectionKind.PROJECT_ARCHITECTURE, source.project(),
                        source.architecturePath(), ref, sha, source.architecturePathExplicit(), explicitPathsMissing);
                checkDeadline(deadline);
                codeRules = fetchOptionalSection(PromptSectionKind.PROJECT_CODE_RULES, source.project(),
                        source.codeRulesPath(), ref, sha, source.codeRulesPathExplicit(), explicitPathsMissing);
            }
        } catch (PromptSourceUnavailableException | PromptSourceInvalidException failure) {
            if (!skipOptional) {
                throw failure;
            }
            log.warn("Optional prompt source unusable; skipping optional sections (prompt_degraded=true): {}",
                    failure.getClass().getSimpleName());
            degraded = true;
            if (repositoryBundle) {
                rules = absentBundleRules;
            }
            architecture = null;
            codeRules = null;
            explicitPathsMissing.clear();
        }

        PromptAssembler.ResolvedSystemPrompt resolved;
        try {
            resolved = assembler.assemble(base, rules, architecture, codeRules, degraded);
        } catch (PromptTooLargeException tooLarge) {
            boolean hasOptionalContent = (repositoryBundle && rules.present())
                    || (architecture != null && architecture.present())
                    || (codeRules != null && codeRules.present());
            if (!skipOptional || !hasOptionalContent) {
                throw tooLarge;
            }
            // Reassembly still rejects an oversized mandatory prompt.
            resolved = assembler.assemble(base, repositoryBundle ? absentBundleRules : rules, null, null, true);
            log.warn("Assembled system prompt exceeds token limit; dropped optional sections (prompt_degraded=true)");
        }

        List<PromptSectionKind> inRepoOverriddenKinds = repositoryBundle
                ? resolved.sections().stream().filter(section -> section.status() == PromptSectionStatus.PRESENT)
                        .map(PromptAssembler.AssembledSection::kind).toList()
                : List.of();
        return new PromptResolution(PromptBundleMode.REPO, resolved.sections(), resolved.estimatedTokens(),
                resolved.degraded(), List.copyOf(explicitPathsMissing), inRepoOverriddenKinds);
    }

    private PromptAssembler.SectionCandidate fetchMandatorySection(PromptSectionKind kind,
            PromptSourceResolver.CorporateSource corporate, String path, String sha, Instant deadline) {
        checkDeadline(deadline);
        String raw = gitLabClient.fetchRawFile(corporate.project(), path, sha, maxFileBytes())
                .orElseThrow(() -> new PromptSourceMissingException(
                        "Mandatory corporate prompt source is missing: " + kind));
        return new PromptAssembler.SectionCandidate(kind, true, textSanitizer.sanitizeSectionText(raw),
                corporate.project(), path, corporate.ref(), sha);
    }

    /**
     * PMR-11: a 404 on an explicitly-configured override path is recorded (via {@code explicitPathsMissing})
     * for the caller to WARN + emit a {@code PROMPT_SECTION_MISSING} event on; a 404 on the default path is
     * normal and silent. Either way an {@code ABSENT} candidate is returned (never {@code null}) — the
     * absence itself is always positively recorded in {@code review_prompt_sections}.
     */
    private PromptAssembler.SectionCandidate fetchOptionalSection(PromptSectionKind kind, String project, String path,
                                                                    String ref, String commitSha, boolean explicit,
                                                                    List<PromptSectionKind> explicitPathsMissing) {
        Optional<String> raw = gitLabClient.fetchRawFile(project, path, commitSha, maxFileBytes());
        if (raw.isPresent()) {
            return new PromptAssembler.SectionCandidate(kind, true, textSanitizer.sanitizeSectionText(raw.get()),
                    project, path, ref, commitSha);
        }
        if (explicit) {
            log.warn("Explicitly-configured prompt source path not found (kind={}, project={}, pathLength={})",
                    kind, project, path.length());
            explicitPathsMissing.add(kind);
        }
        return new PromptAssembler.SectionCandidate(kind, false, null, project, path, ref, commitSha);
    }

    private int maxFileBytes() {
        return properties.getPrompt().getLimits().getMaxFileBytes();
    }

    /**
     * ponytail: F-PM-09 (Info) -- a deadline breach here throws the same {@link
     * PromptSourceUnavailableException} as an ordinary GitLab failure, so it is caught by the same
     * {@code on-error=SKIP_OPTIONAL} branch in {@link #doResolve} and reported as an ordinary
     * degradation rather than as the deadline breach it actually is (both in the WARN log and in
     * {@code prompt_degraded}). Giving the deadline its own exception type/flag so {@code
     * SKIP_OPTIONAL} does not absorb it — i.e. a slow/hung GitLab always surfaces distinctly even when
     * an operator has opted into graceful degradation for source-availability failures — is a
     * deliberate policy call, not a mechanical fix: it would make SKIP_OPTIONAL's resilience guarantee
     * narrower (a deadline breach would hard-fail POST /reviews even under SKIP_OPTIONAL), which is a
     * real behavior change for production traffic during a slow GitLab period, not just a defect fix.
     * Not implemented in this round for that reason. Re-evaluate if the two causes (deadline vs.
     * ordinary unavailability) ever need to be told apart operationally — e.g. an alert wants to fire
     * only on the former, or an operator reports "SKIP_OPTIONAL degraded silently, but it should have
     * been an alarm" — at which point a distinct subclass is the mechanical part of the fix and this
     * comment is the design note for the actual policy decision.
     */
    private void checkDeadline(Instant deadline) {
        if (Instant.now().isAfter(deadline)) {
            throw new PromptSourceUnavailableException(
                    "gateway.prompt.total-timeout exceeded while resolving prompt sources");
        }
    }
}
