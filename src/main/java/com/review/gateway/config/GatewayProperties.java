package com.review.gateway.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Typed {@code gateway.*} configuration surface. Extended in feature/03-api-security with the
 * GitLab/backend/security sub-trees and scheduler intervals (§9); the feature/02 fields (diff,
 * heartbeat, retry, job, publish) are unchanged and considered stable.
 *
 * <p>Registered directly via {@code @Component} (rather than {@code @EnableConfigurationProperties}
 * on a separate {@code @Configuration} class) so it is available for constructor injection into
 * services immediately.
 *
 * <p>{@link #validateOnStartup()} enforces SR-01: the three self-issued bearer tokens (CI/Worker/
 * Admin) must be present and at least 32 characters — a leaked/misconfigured short token fails the
 * Gateway's startup rather than silently authenticating with a guessable value. {@code
 * gateway.gitlab.token} is checked for presence only (no length floor): unlike the three tokens
 * above, it is issued by GitLab itself in a fixed format the operator does not control — a GitLab
 * project/group access token is exactly 26 characters ({@code glpat-} + 20), so applying the same
 * 32-character floor would reject every real GitLab token unconditionally. Also enforces SR-15 (the
 * GitLab base URL must be {@code https}). It runs via {@code @PostConstruct}, so it only
 * fires when this class is instantiated as a real Spring bean (production, {@code @SpringBootTest});
 * plain unit tests that do {@code new GatewayProperties()} never trigger it.
 */
@Component
@ConfigurationProperties(prefix = "gateway")
public class GatewayProperties {

    private static final Logger log = LoggerFactory.getLogger(GatewayProperties.class);

    private static final int MIN_SECRET_LENGTH = 32;
    /** WOR-14: an upper cap on {@code gateway.retry.requeue-delay} so a typo cannot strand a Review. */
    private static final Duration MAX_REQUEUE_DELAY = Duration.ofMinutes(10);
    /**
     * WOR-16: the Worker's own request timeout ({@code network.gateway-timeout-sec}, default 10s) is the
     * quantity a non-zero {@code requeue-delay} must be bounded against, not its (much shorter) poll
     * interval — a stale duplicate {@code /fail} report cannot arrive more than one Worker request
     * timeout late.
     */
    private static final Duration MIN_NONZERO_REQUEUE_DELAY = Duration.ofSeconds(15);

    private final Diff diff = new Diff();
    private final Heartbeat heartbeat = new Heartbeat();
    private final Retry retry = new Retry();
    private final Job job = new Job();
    private final Publish publish = new Publish();
    private final GitLab gitlab = new GitLab();
    private final Security security = new Security();
    private final Backend backend = new Backend();
    private final Scheduler scheduler = new Scheduler();
    private final Prompt prompt = new Prompt();
    private final Structured structured = new Structured();
    private final Review review = new Review();
    private final Webhook webhook = new Webhook();
    private final Notification notification = new Notification();

    public Diff getDiff() {
        return diff;
    }

    public Heartbeat getHeartbeat() {
        return heartbeat;
    }

    public Retry getRetry() {
        return retry;
    }

    public Job getJob() {
        return job;
    }

    public Publish getPublish() {
        return publish;
    }

    public GitLab getGitlab() {
        return gitlab;
    }

    public Security getSecurity() {
        return security;
    }

    public Backend getBackend() {
        return backend;
    }

    public Scheduler getScheduler() {
        return scheduler;
    }

    public Prompt getPrompt() {
        return prompt;
    }

    public Structured getStructured() {
        return structured;
    }

    public Review getReview() {
        return review;
    }

    public Webhook getWebhook() {
        return webhook;
    }

    public Notification getNotification() {
        return notification;
    }

    /** PMR-14: project reference = numeric id, or up to 10 {@code /}-separated path segments — never a scheme/host. */
    private static final Pattern PROJECT_REF_PATTERN =
            Pattern.compile("^[0-9]+$|^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+){1,10}$");
    /** PMR-14: a Git ref name, no {@code ..} traversal shape. */
    private static final Pattern REF_PATTERN = Pattern.compile("^[A-Za-z0-9._/-]{1,255}$");
    /** PMR-13/PMR-14: a repo-relative file path, no leading {@code /}, no {@code ..} segment. */
    private static final Pattern SOURCE_PATH_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$");
    /** WHR-11: same shape as {@code CreateReviewRequest.promptVersion}'s {@code @Pattern}. */
    private static final Pattern PROMPT_VERSION_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,32}$");
    /**
     * F-WH-06: {@code gateway.webhook.bot-username} reaches {@code GitLabClientImpl}'s reviewer-listing
     * call as a query parameter (a value like {@code "bot&scope=all"} would inject extra query params
     * under Spring's {@code TEMPLATE_AND_VALUES} encoding, which encodes illegal-in-query characters but
     * leaves {@code &}/{@code =} alone). GitLab's own username alphabet, pinned at startup like every
     * other config value that reaches a URI (PROJECT_REF_PATTERN/REF_PATTERN/SOURCE_PATH_PATTERN/
     * PROMPT_VERSION_PATTERN).
     */
    private static final Pattern BOT_USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,255}$");
    private static final int MAX_SOURCE_PATH_LENGTH = 200;
    private static final int MAX_OVERRIDES = 500;
    /**
     * Structured Review Output (SRO-64d): fixed-text overhead of the coverage block (the
     * {@code STRUCTURED_COVERAGE_INTRO} sentence, delimiter tokens, and the part-of-N intro) added to
     * the per-path budget when computing {@code coverageReserveTokens} at startup. A generous constant
     * rather than a literal shared with {@code ChunkContextRenderer} — deliberately conservative so a
     * future wording change to that fixed text cannot silently invalidate this budget check.
     */
    private static final int COVERAGE_BLOCK_FIXED_CHARS = 400;

    /**
     * F-SRO-03 (appsec SAST fix round): the coverage-block header-reserve formula, extracted to this one
     * shared static method so {@link #validateStructuredOnStartup()} (the startup budget assertion) and
     * {@code DiffChunker.split}'s runtime chunk sizing can never compute two different numbers for the
     * same inputs. Before this fix, the formula existed only inline inside the startup check — the
     * startup validation asserted a budget the runtime chunker never actually used.
     *
     * @return the coverage-block header reserve, in tokens, for a structured-output chunk whose coverage
     *         list can carry up to {@code maxFilesPerChunk} paths of up to {@code maxPathChars} each
     */
    public static long coverageReserveTokens(int maxFilesPerChunk, int maxPathChars, int charsPerToken) {
        int effectiveCharsPerToken = Math.max(1, charsPerToken);
        return (long) Math.ceil(
                ((double) Math.max(0, maxFilesPerChunk) * (Math.max(0, maxPathChars) + 1) + COVERAGE_BLOCK_FIXED_CHARS)
                        / effectiveCharsPerToken);
    }

    @PostConstruct
    void validateOnStartup() {
        requireSecret("gateway.security.ci-token", security.getCiToken());
        requireSecret("gateway.security.worker-token", security.getWorkerToken());
        requireSecret("gateway.security.admin-token", security.getAdminToken());
        requireGitLabToken("gateway.gitlab.token", gitlab.getToken());

        if (gitlab.getBaseUrl() == null || !gitlab.getBaseUrl().startsWith("https://")) {
            throw new IllegalStateException(
                    "gateway.gitlab.base-url must use https:// (SR-15); got: " + describeUrlScheme(gitlab.getBaseUrl()));
        }

        if (diff.getMaxChunks() < 1) {
            throw new IllegalStateException("gateway.diff.max-chunks must be >= 1; got: " + diff.getMaxChunks());
        }
        if (diff.getChunkHeaderReserveTokens() < 0) {
            throw new IllegalStateException("gateway.diff.chunk-header-reserve-tokens must be >= 0; got: "
                    + diff.getChunkHeaderReserveTokens());
        }
        if (diff.getMaxChunkContextChars() < 1) {
            throw new IllegalStateException("gateway.diff.max-chunk-context-chars must be >= 1; got: "
                    + diff.getMaxChunkContextChars());
        }
        if (job.getMaxFailBodyBytes() < 1) {
            throw new IllegalStateException("gateway.job.max-fail-body-bytes must be >= 1; got: "
                    + job.getMaxFailBodyBytes());
        }

        validateRetryAndBackendHealthOnStartup();
        validatePromptOnStartup();
        if (notification.getMaxBatchSize() < 1 || notification.getInitialBackoff() == null
                || notification.getInitialBackoff().isZero() || notification.getInitialBackoff().isNegative()
                || notification.getLeaseDuration() == null
                || notification.getLeaseDuration().compareTo(gitlab.getReadTimeout().plusSeconds(5)) <= 0) {
            throw new IllegalStateException("Invalid notification batch, backoff or lease configuration");
        }
        validateStructuredOnStartup();
        validateWebhookOnStartup();
    }

    /**
     * Structured Review Output (architecture §8, five-point startup validation). Runs unconditionally
     * (not gated on {@code gateway.structured.enabled}) — SRO-39's kill switch still renders the SRO-64
     * coverage list, so the budget it needs must always be consistent, not only when a decoder
     * constraint happens to be turned on.
     *
     * <p>Point 5 (threat model SOR-13, CRITICAL) is the one the pre-implementation draft omitted: without
     * subtracting {@code gateway.prompt.limits.max-system-prompt-tokens} when Prompt Manager is enabled,
     * every v3 Review in a {@code REPO}-mode deployment would fail at <em>runtime</em> with {@code 422
     * PROMPT_TOO_LARGE} instead of the Gateway refusing to start with a precise, named-property message.
     */
    private void validateStructuredOnStartup() {
        if (structured.getMaxFilesPerChunk() < 1) {
            throw new IllegalStateException(
                    "gateway.structured.max-files-per-chunk must be >= 1; got: " + structured.getMaxFilesPerChunk());
        }
        // Point 1: max-path-chars must stay below ChunkContextRenderer's own (more generous) cap, so a
        // structured Review never silently relies on THAT truncation instead of this feature's own bound.
        if (structured.getMaxPathChars() < 1 || structured.getMaxPathChars() > 300) {
            throw new IllegalStateException(
                    "gateway.structured.max-path-chars must be between 1 and 300 (ChunkContextRenderer's own "
                            + "path-length cap); got: " + structured.getMaxPathChars());
        }
        // Point 2: a per-section bound tighter than the per-chunk bound would make SRO-66b unreachable
        // for legitimate input (a single well-formed section could never satisfy both).
        if (diff.getMaxPathsPerSection() < structured.getMaxFilesPerChunk()) {
            throw new IllegalStateException(
                    "gateway.diff.max-paths-per-section must be >= gateway.structured.max-files-per-chunk "
                            + "(otherwise a single legitimate file section could never satisfy both bounds) — got "
                            + "max-paths-per-section=" + diff.getMaxPathsPerSection() + ", max-files-per-chunk="
                            + structured.getMaxFilesPerChunk());
        }
        // SGB-02 (Structured Output Grammar Budget, threat model SOGB-09): llama.cpp's grammar-parser
        // complexity guard (src/llama-grammar.cpp, MAX_REPETITION_THRESHOLD = 2000) throws when a single
        // repetition site's expanded rule count reaches that threshold. The "findings" array's maxItems
        // is exactly such a site, once per file per chunk -- this bounds only that PER-SITE cost (a
        // deliberate ~10x margin below 2000, not a tuned number), never the files x findings product,
        // which is bounded empirically instead (gateway.structured.max-files-per-chunk, left at its
        // current default pending the probe in docs/structured-output-grammar-budget-architecture.md §6).
        if (structured.getMaxFindingsPerFile() > 200) {
            throw new IllegalStateException(
                    "gateway.structured.max-findings-per-file must be <= 200; got: "
                            + structured.getMaxFindingsPerFile() + " -- above this, the 'findings' array's "
                            + "maxItems repetition site risks tripping llama.cpp's grammar-parser complexity "
                            + "guard (MAX_REPETITION_THRESHOLD = 2000; this check bounds only the per-file, "
                            + "per-site cost, not gateway.structured.max-files-per-chunk x max-findings-per-file) "
                            + "-- refusing to start");
        }

        // SRO-38: fail fast on a typo'd on-invalid-response value rather than degrading it silently at
        // claim/result time -- ResultProcessor itself still defends via OnInvalidResponse.fromNullable
        // (never Enum.valueOf), but a bad *configured* value should never reach production unnoticed.
        if (com.review.gateway.model.enums.OnInvalidResponse.fromNullable(structured.getOnInvalidResponse()).isEmpty()) {
            throw new IllegalStateException(
                    "gateway.structured.on-invalid-response must be RETRY_THEN_FAIL or RETRY_THEN_FALLBACK; got: "
                            + structured.getOnInvalidResponse());
        }

        // Point 3 (chore/answer-reserve-consolidation): PREVIOUSLY a >= check between two separately
        // configurable knobs (gateway.structured.answer-reserve vs gateway.diff.answer-reserve). That
        // split existed so a v3-specific reserve could be more generous than v1/v2's without affecting
        // v1/v2's own chunk-packing budget -- but in practice this repeatedly caused exactly the
        // misconfiguration this check existed to catch: an operator raises one and forgets the other,
        // learning about it only from a refused startup. There is now a SINGLE
        // gateway.diff.answer-reserve, used for both v1/v2 and structured (v3) budget math (see
        // DiffChunker.split/ReviewService, which no longer branch on prompt version for this value) --
        // nothing left to compare here, so this point is removed rather than made permanently trivial.

        // Point 4 (SRO-64d): the coverage block must fit the budget. Sized for the worst case -- every
        // path at max-path-chars -- because a budget that only works for typical inputs is not a budget.
        // F-SRO-03: this must be the exact same formula DiffChunker.split uses at runtime (see
        // coverageReserveTokens's javadoc) -- computed once, shared, so the two can never drift apart.
        int charsPerToken = Math.max(1, diff.getCharsPerToken());
        long coverageReserveTokens =
                coverageReserveTokens(structured.getMaxFilesPerChunk(), structured.getMaxPathChars(), charsPerToken);

        // Point 5 (threat model SOR-13, CRITICAL): include the Prompt Manager term when it is enabled.
        long promptManagerTerm = prompt.isEnabled() ? prompt.getLimits().getMaxSystemPromptTokens() : 0;

        long remainingDiffBudget = diff.getContextWindow() - diff.getPromptReserve() - diff.getAnswerReserve()
                - coverageReserveTokens - promptManagerTerm;
        int minDiffBudgetTokens = prompt.getLimits().getMinDiffBudgetTokens();
        if (remainingDiffBudget < minDiffBudgetTokens) {
            throw new IllegalStateException(
                    "gateway.structured budget is inconsistent: gateway.diff.context-window - "
                            + "gateway.diff.prompt-reserve - gateway.diff.answer-reserve - "
                            + "coverageReserveTokens(" + coverageReserveTokens + ", derived from "
                            + "gateway.structured.max-files-per-chunk and gateway.structured.max-path-chars)"
                            + (prompt.isEnabled() ? " - gateway.prompt.limits.max-system-prompt-tokens" : "")
                            + " = " + remainingDiffBudget + ", which must be >= "
                            + "gateway.prompt.limits.min-diff-budget-tokens (" + minDiffBudgetTokens
                            + ") — refusing to start");
        }
        log.info("Structured Review Output budget check passed: context-window={} - prompt-reserve={} - "
                        + "answer-reserve={} - coverageReserveTokens={} (max-files-per-chunk={}, "
                        + "max-path-chars={}){} = {} remaining diff-token budget per chunk (min required: {})",
                diff.getContextWindow(), diff.getPromptReserve(), diff.getAnswerReserve(),
                coverageReserveTokens, structured.getMaxFilesPerChunk(), structured.getMaxPathChars(),
                prompt.isEnabled() ? " - max-system-prompt-tokens=" + prompt.getLimits().getMaxSystemPromptTokens() : "",
                remainingDiffBudget, minDiffBudgetTokens);
    }

    /**
     * Worker Observability & Claim Latency (WOR-01/WOR-14/WOR-16, blocking): the attempt budget must not
     * be exhaustible inside one backend-demotion grace window, {@code not_before} must never strand a
     * Review indefinitely, and the stale-duplicate-report window (SR-06 residual) must stay bounded by
     * the Worker's own request timeout, not its poll interval (the architecture doc's original — now
     * corrected — reasoning). Same {@code @PostConstruct} fail-fast pattern as the rest of this class.
     */
    private void validateRetryAndBackendHealthOnStartup() {
        Duration requeueDelay = retry.getRequeueDelay();
        Duration failureGrace = backend.getFailureGrace();
        if (requeueDelay == null || requeueDelay.isNegative()) {
            throw new IllegalStateException("gateway.retry.requeue-delay must be >= 0 — refusing to start");
        }
        if (failureGrace == null || failureGrace.isNegative()) {
            throw new IllegalStateException("gateway.backend.failure-grace must be >= 0 — refusing to start");
        }
        // WOR-14: an upper cap so a typo (e.g. a missing unit suffix) cannot strand a Review in QUEUED
        // forever behind an enormous not_before.
        if (requeueDelay.compareTo(MAX_REQUEUE_DELAY) > 0) {
            throw new IllegalStateException(
                    "gateway.retry.requeue-delay must be <= " + MAX_REQUEUE_DELAY + " — refusing to start");
        }

        boolean requeueDelayZero = requeueDelay.isZero();
        boolean failureGraceZero = failureGrace.isZero();
        if (requeueDelayZero && failureGraceZero) {
            // WOR-01/WOR-16: the paired, explicit "revert to pre-branch behavior" escape hatch -- neither
            // may be zeroed alone (checked below). This re-accepts both the WOT-01 fast-fail-storm risk
            // and the WOT-11 stale-duplicate-report residual; both are logged loudly at boot.
            log.warn("gateway.retry.requeue-delay=0 and gateway.backend.failure-grace=0: reverting to "
                    + "pre-branch behavior (immediate requeue, single-probe demotion) -- explicitly "
                    + "re-accepting the SR-06 stale-duplicate-report residual (WOR-16) and the fast-fail "
                    + "attempt-budget-exhaustion risk this branch otherwise closes (WOR-01)");
            return;
        }
        if (requeueDelayZero != failureGraceZero) {
            throw new IllegalStateException(
                    "gateway.retry.requeue-delay and gateway.backend.failure-grace must either both be 0 "
                            + "(explicit revert to pre-branch behavior) or both be non-zero — refusing to start");
        }

        // WOR-16: bounded by the Worker's request timeout (network.gateway-timeout-sec, default 10s), not
        // its poll interval -- a stale duplicate /fail report cannot be more than one Worker request
        // timeout late, so the delay must outlast that, not the much shorter poll cadence.
        if (requeueDelay.compareTo(MIN_NONZERO_REQUEUE_DELAY) < 0) {
            throw new IllegalStateException(
                    "gateway.retry.requeue-delay must be >= " + MIN_NONZERO_REQUEUE_DELAY
                            + " (bounded by the Worker's network.gateway-timeout-sec, WOR-16) or exactly 0 "
                            + "(paired with gateway.backend.failure-grace=0) — refusing to start");
        }

        // WOR-01: the attempt budget must not be exhaustible inside one backend-demotion grace window --
        // requeue-delay * (max-attempts - 1) is the minimum wall-clock time to burn every attempt via
        // worker-reported failures, and that must be at least the grace window a dead backend is allowed
        // to keep receiving claims for. Kept as a defense-in-depth check even though F-WOC-01 makes
        // BackendDispatcher's dispatch decline no longer wait for failure-grace to elapse (see below):
        // this still bounds how long a dead-but-not-yet-demoted backend can flap ACTIVE/SUSPECT status,
        // which is independently useful for alerting even though it no longer gates claim eligibility.
        int maxAttempts = retry.getMaxAttempts();
        if (maxAttempts < 1) {
            throw new IllegalStateException("gateway.retry.max-attempts must be >= 1; got: " + maxAttempts);
        }
        Duration attemptBudgetWindow = requeueDelay.multipliedBy(Math.max(0, maxAttempts - 1));
        if (attemptBudgetWindow.compareTo(failureGrace) < 0) {
            throw new IllegalStateException(
                    "gateway.retry.requeue-delay * (gateway.retry.max-attempts - 1) must be >= "
                            + "gateway.backend.failure-grace (WOR-01) — got requeue-delay=" + requeueDelay
                            + ", max-attempts=" + maxAttempts + " (budget window=" + attemptBudgetWindow
                            + "), failure-grace=" + failureGrace + " — refusing to start");
        }

        // F-WOC-01: with BackendDispatcher's fail-fast dispatch decline (any non-null probe_failed_since,
        // except the WOC-13 at-capacity exemption -- see BackendDispatcher's javadoc), the property WOR-01
        // actually needs to guarantee -- "the attempt budget must not be exhaustible before a dead backend
        // stops receiving new claims" -- is bounded by outage-*detection* latency, not by failure-grace:
        // a claim is declined starting at the very first failed probe, which lands at most one
        // backend-health-interval plus one probe's own read-timeout after the backend actually died. The
        // old failure-grace-only formula omitted this detection latency entirely (that omission is
        // F-WOC-01 itself), so it is insufficient on its own even though it is kept above for the status
        // flip. This is the corrected, load-bearing bound; the shipped defaults (90s/3 attempts vs.
        // 60s+10s) satisfy it with margin, so no default changes are required by this check.
        Duration dispatchDetectionLatency = scheduler.getBackendHealthInterval().plus(backend.getReadTimeout());
        if (attemptBudgetWindow.compareTo(dispatchDetectionLatency) < 0) {
            throw new IllegalStateException(
                    "gateway.retry.requeue-delay * (gateway.retry.max-attempts - 1) must be >= "
                            + "gateway.scheduler.backend-health-interval + gateway.backend.read-timeout "
                            + "(WOR-01, F-WOC-01 dispatch fail-fast) — got requeue-delay=" + requeueDelay
                            + ", max-attempts=" + maxAttempts + " (budget window=" + attemptBudgetWindow
                            + "), backend-health-interval=" + scheduler.getBackendHealthInterval()
                            + ", backend.read-timeout=" + backend.getReadTimeout() + " — refusing to start");
        }

        // A grace window shorter than one probe interval is meaningless (scheduler jitter could demote
        // on the very next tick regardless of the grace value).
        if (failureGrace.compareTo(scheduler.getBackendHealthInterval()) < 0) {
            throw new IllegalStateException(
                    "gateway.backend.failure-grace must be >= gateway.scheduler.backend-health-interval "
                            + "— refusing to start");
        }
    }

    /**
     * PMR-14/PMR-30: {@code gateway.prompt.*} is validated only when the kill-switch
     * ({@code gateway.prompt.enabled}) is on — an operator who has not opted into this feature (the
     * shipped default requires explicit corporate-project configuration) must not have the Gateway
     * refuse to start over an unrelated, unset new config tree; that would break "kill-switch off is
     * identical to today" (PMR-10's own premise). When enabled, every rule below is fail-fast, same
     * {@code @PostConstruct} pattern as SR-15.
     *
     * <p>ponytail: PMR-12 (SHOULD) — a startup dry-run that resolves every {@code overrides} entry once
     * and logs a consolidated WARN for unresolvable ones (so a typo surfaces at deploy, not "the
     * override silently never applied") is not implemented here; a misconfigured override still
     * degrades safely today (PMR-11: WARN + event + ABSENT row on every affected Review, not silence).
     * Add the dry-run once the {@code overrides} map is large enough that per-Review discovery of a
     * typo is too slow an operator feedback loop (rule of thumb: more than a handful of entries, or the
     * first time an override typo goes unnoticed for more than a few Reviews in practice).
     */
    private void validatePromptOnStartup() {
        if (!prompt.isEnabled()) {
            // PMR-10: the kill-switch is a legitimate operational control, but every Review created
            // while it's off must be traceable back to a deliberate, visible decision -- not just a
            // silent config default nobody noticed. The per-Review audit trail is PROMPT_DISABLED
            // events (ReviewService.persistNewReview) and GET /metrics (AdminController); this startup
            // WARN is the third, operator-facing signal, fired once per Gateway boot.
            log.warn("gateway.prompt.enabled=false: Reviews will be created without repo-sourced "
                    + "corporate/project prompt sections (legacy behavior) until this is re-enabled");
            return;
        }
        requireGitLabToken("gateway.gitlab.prompt-token", gitlab.getPromptToken());

        requireProjectRef("gateway.prompt.corporate.project", prompt.getCorporate().getProject());
        requireRef("gateway.prompt.corporate.ref", prompt.getCorporate().getRef());
        requireSourcePath("gateway.prompt.corporate.base-prompt-path", prompt.getCorporate().getBasePromptPath());
        requireSourcePath("gateway.prompt.corporate.review-rules-path", prompt.getCorporate().getReviewRulesPath());

        if (!prompt.getProject().getOverrides().isEmpty()) {
            log.warn("gateway.prompt.project.overrides is deprecated and ignored; use .env-rev");
        }

        String onError = prompt.getErrorHandling().getOnError();
        if (!"FAIL".equals(onError) && !"SKIP_OPTIONAL".equals(onError)) {
            throw new IllegalStateException(
                    "gateway.prompt.error-handling.on-error must be FAIL or SKIP_OPTIONAL; got: " + onError);
        }
        String messageFormat = prompt.getMessageFormat();
        if (!"MULTI".equals(messageFormat) && !"SINGLE".equals(messageFormat)) {
            throw new IllegalStateException(
                    "gateway.prompt.message-format must be MULTI or SINGLE; got: " + messageFormat);
        }

        Prompt.Limits limits = prompt.getLimits();
        if (limits.getMaxFileBytes() < 1) {
            throw new IllegalStateException("gateway.prompt.limits.max-file-bytes must be >= 1");
        }
        if (limits.getMaxSystemPromptTokens() < 1) {
            throw new IllegalStateException("gateway.prompt.limits.max-system-prompt-tokens must be >= 1");
        }
        if (limits.getMaxSections() < 1) {
            throw new IllegalStateException("gateway.prompt.limits.max-sections must be >= 1");
        }
        if (limits.getMaxConcurrentResolutions() < 1) {
            throw new IllegalStateException("gateway.prompt.limits.max-concurrent-resolutions must be >= 1");
        }
        // PMR-21: the budget-consistency check -- there must be room left for a diff at all once the
        // system prompt has taken its maximum allowed size.
        int derivedFloor = diff.getContextWindow() - diff.getPromptReserve() - limits.getMaxSystemPromptTokens()
                - diff.getAnswerReserve();
        if (derivedFloor < limits.getMinDiffBudgetTokens()) {
            throw new IllegalStateException(
                    "gateway.prompt.limits budget is inconsistent: context-window - prompt-reserve - "
                            + "max-system-prompt-tokens - answer-reserve (" + derivedFloor
                            + ") must be >= min-diff-budget-tokens (" + limits.getMinDiffBudgetTokens() + ")");
        }

        if (prompt.getTotalTimeout().compareTo(prompt.getReadTimeout().multipliedBy(2)) < 0) {
            throw new IllegalStateException(
                    "gateway.prompt.total-timeout must be >= 2x gateway.prompt.read-timeout");
        }
    }

    /**
     * GitLab Webhook Diff Trigger (threat model WHR-01..30): kill-switch pattern identical to
     * {@link #validatePromptOnStartup()} -- {@code gateway.webhook.enabled=false} (the default) means
     * none of this subtree is validated and none of it is required, so an upgraded Gateway keeps
     * booting exactly as before this feature existed (WHT-24).
     *
     * <p>WHR-04: {@code secret-tokens} is operator-chosen (unlike the GitLab-issued {@code diffToken}),
     * so SR-01's 32-char floor applies to every entry, same as the three bearer tokens.
     */
    private void validateWebhookOnStartup() {
        if (!webhook.isEnabled()) {
            log.warn("gateway.webhook.enabled=false: no inbound GitLab webhook endpoint is registered and "
                    + "the reviewer sweep never runs (legacy CI-runner-pushed-diff behavior only)");
            return;
        }
        if (webhook.getSecretTokens().isEmpty()) {
            throw new IllegalStateException(
                    "gateway.webhook.secret-tokens must have at least one entry when gateway.webhook.enabled=true (WHR-04) — refusing to start");
        }
        for (String token : webhook.getSecretTokens()) {
            requireSecret("gateway.webhook.secret-tokens", token);
        }
        if (webhook.getBotUserId() == null || webhook.getBotUserId() <= 0) {
            throw new IllegalStateException(
                    "gateway.webhook.bot-user-id must be a positive GitLab numeric user id (WHR-03) — refusing to start");
        }
        if (webhook.getPath() == null || !webhook.getPath().startsWith("/")) {
            throw new IllegalStateException("gateway.webhook.path must start with '/' — refusing to start");
        }
        if (webhook.getBotUsername() == null || !BOT_USERNAME_PATTERN.matcher(webhook.getBotUsername()).matches()) {
            throw new IllegalStateException(
                    "gateway.webhook.bot-username must match " + BOT_USERNAME_PATTERN.pattern()
                            + " (F-WH-06 — it reaches a GitLab query parameter) — refusing to start");
        }
        requireGitLabToken("gateway.gitlab.diff-token", gitlab.getDiffToken());

        if (webhook.getPromptVersion() == null || !PROMPT_VERSION_PATTERN.matcher(webhook.getPromptVersion()).matches()) {
            throw new IllegalStateException(
                    "gateway.webhook.prompt-version must match " + PROMPT_VERSION_PATTERN.pattern() + " — refusing to start");
        }
        if (!review.getAllowedPromptVersions().contains(webhook.getPromptVersion())) {
            throw new IllegalStateException(
                    "gateway.webhook.prompt-version (" + webhook.getPromptVersion()
                            + ") must be present in gateway.review.allowed-prompt-versions (WHR-11) — refusing to start");
        }

        // WHT-06/WHR-09: the bot-is-reviewer check is a trigger, not an authorization boundary for the
        // org-wide read_api diffToken -- an empty allowlist is a legitimate but loud operational choice.
        if (webhook.getAllowedProjectIds().isEmpty()) {
            log.warn("gateway.webhook.allowed-project-ids is empty: ANY project the webhook bot user can see "
                    + "as a reviewer may have its diff fetched and stored (WHT-06) -- set this allowlist to "
                    + "restrict which projects this Gateway instance will pull source code from");
        }

        if (webhook.getMaxRequestBodyBytes() < 1) {
            throw new IllegalStateException("gateway.webhook.max-request-body-bytes must be >= 1; got: "
                    + webhook.getMaxRequestBodyBytes());
        }
        if (webhook.getMaxConcurrentFetches() < 1) {
            throw new IllegalStateException("gateway.webhook.max-concurrent-fetches must be >= 1; got: "
                    + webhook.getMaxConcurrentFetches());
        }
        if (webhook.getMaxReviewsPerProjectPerHour() < 1 || webhook.getMaxReviewsPerHour() < 1) {
            throw new IllegalStateException(
                    "gateway.webhook.max-reviews-per-project-per-hour and gateway.webhook.max-reviews-per-hour "
                            + "must both be >= 1 (WHR-22) — refusing to start");
        }
        Webhook.Sweep sweep = webhook.getSweep();
        if (sweep.getMaxMrsPerTick() < 1 || sweep.getMaxDiagnosticCommentsPerTick() < 1
                || sweep.getUpdatedWithinDays() < 1 || sweep.getMaxPages() < 1) {
            throw new IllegalStateException(
                    "gateway.webhook.sweep.* bounds must all be >= 1 (WHR-23) — refusing to start");
        }
        if (gitlab.getDiff().getMaxResponseBytes() < 1) {
            throw new IllegalStateException("gateway.gitlab.diff.max-response-bytes must be >= 1; got: "
                    + gitlab.getDiff().getMaxResponseBytes());
        }
        if (gitlab.getDiff().getMaxPages() < 1) {
            throw new IllegalStateException("gateway.gitlab.diff.max-pages must be >= 1; got: "
                    + gitlab.getDiff().getMaxPages());
        }
    }

    private void requireProjectRef(String propertyName, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(propertyName + " must be set — refusing to start");
        }
        // F-PM-04: the '..' check is explicit rather than folded into PROJECT_REF_PATTERN, because a bare
        // ".." *does* match that pattern's [A-Za-z0-9._-]+ segment class -- PMR-14 requires '..' to be
        // rejected here, exactly as requireRef/requireSourcePath already do.
        if (!PROJECT_REF_PATTERN.matcher(value).matches() || value.contains("..")) {
            throw new IllegalStateException(
                    propertyName + " must be a numeric project id or a 'group/project'-style path with no '..' "
                            + "segment, never a URL (PMR-14) — refusing to start");
        }
    }

    private void requireRef(String propertyName, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(propertyName + " must be set — refusing to start");
        }
        if (!REF_PATTERN.matcher(value).matches() || value.contains("..")) {
            throw new IllegalStateException(propertyName + " must be a valid ref name with no '..' — refusing to start");
        }
    }

    private void requireSourcePath(String propertyName, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(propertyName + " must be set — refusing to start");
        }
        if (value.length() > MAX_SOURCE_PATH_LENGTH) {
            throw new IllegalStateException(
                    propertyName + " must be at most " + MAX_SOURCE_PATH_LENGTH + " characters — refusing to start");
        }
        if (value.startsWith("/") || value.contains("..") || !SOURCE_PATH_PATTERN.matcher(value).matches()) {
            throw new IllegalStateException(
                    propertyName + " must be a repo-relative path with no leading '/' and no '..' segment "
                            + "— refusing to start");
        }
    }

    private void requireSecret(String propertyName, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(propertyName + " must be set (SR-01) — refusing to start");
        }
        if (value.length() < MIN_SECRET_LENGTH) {
            throw new IllegalStateException(
                    propertyName + " must be at least " + MIN_SECRET_LENGTH + " characters (SR-01) — refusing to start");
        }
    }

    /**
     * gateway.gitlab.token is GitLab's own, not something an operator picks the entropy of the way
     * they do the three bearer tokens above — a real project/group access token is a fixed 26
     * characters ({@code glpat-} + 20), so only presence is checked here (SR-01's "missing/blank"
     * half), not length.
     */
    private void requireGitLabToken(String propertyName, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(propertyName + " must be set (SR-01) — refusing to start");
        }
    }

    /** Never echoes the actual configured value, only whether a scheme is present, for the exception message. */
    private String describeUrlScheme(String url) {
        if (url == null) {
            return "(not set)";
        }
        int schemeEnd = url.indexOf("://");
        return schemeEnd > 0 ? url.substring(0, schemeEnd) + "://..." : "(no scheme)";
    }

    /** Diff-size token-budget heuristic (§9 {@code gateway.diff.*}). */
    public static class Diff {
        /** Total LLM context window, in tokens. */
        private int contextWindow = 16384;
        /** Tokens reserved for the fixed prompt scaffolding. */
        private int promptReserve = 2000;
        /** Tokens reserved for the model's answer. */
        private int answerReserve = 4000;
        /** Explicit derived cap; the enforced budget is {@code min(this, contextWindow - reserves)}. */
        private int maxDiffTokens = 10000;
        /** Heuristic characters-per-token ratio used to estimate diff size without a real tokenizer. */
        private int charsPerToken = 4;
        /**
         * CSR-05: maximum number of chunks {@code DiffChunker} may split one diff into; more than this
         * is rejected with {@code DIFF_TOO_LARGE} rather than dispatched. Default deliberately lowered
         * to <b>5</b> (not the architect's original draft of 10) — the threat model flagged 10 as too
         * high a pool-starvation risk for launch, given the compute-cost math below.
         *
         * <p>Compute-cost bound this caps: in the worst case (every chunk retried to exhaustion) one
         * Review can occupy {@code max-chunks * gateway.job.max-duration * gateway.retry.max-attempts}
         * of aggregate Worker time before finally failing — with the stock defaults (45m max-duration,
         * 3 max-attempts) that is {@code 5 * 45m * 3 = 675} Worker-minutes for a single MR at the
         * default cap, versus {@code 10 * 45m * 3 = 1350} at the architect's original draft value. At
         * this project's scale (1-10 backends total), the lower default meaningfully bounds how much of
         * the shared pool one pathological MR can monopolize.
         */
        private int maxChunks = 5;
        /**
         * Tokens reserved, per chunk, for the {@code ChunkContextRenderer} cross-chunk header text that
         * gets injected into the prompt whenever a Review has more than one chunk (§3). Subtracted from
         * the per-chunk budget during bin-packing so the header always has room without pushing a chunk
         * over its real token budget; irrelevant (not subtracted) for the single-chunk case, since no
         * header is rendered then.
         */
        private int chunkHeaderReserveTokens = 256;
        /**
         * CSR-09/CSR-10: hard cap (characters) on the rendered cross-chunk context header text (file
         * paths from this chunk + the sanitized list of other files changed elsewhere in the MR).
         * Excess paths collapse to "... and N more" rather than growing the header unboundedly.
         */
        private int maxChunkContextChars = 1000;
        /**
         * Structured Review Output (SRO-66a, threat model SOT-03/SOR-03, BLOCKING): unconditional
         * memory-safety bound on how many file paths {@code DiffChunker.Section} accumulates while
         * scanning a single section's header region — applies to <b>every</b> prompt version, not just
         * structured ones, because it closes an F-DC-01-shaped amplification (a crafted section of many
         * short {@code +++ } header lines) rather than gating a feature. Never fires on real {@code git
         * diff} output (one file per section); a section that hits this bound stops accumulating paths
         * into the (advisory, v1/v2) chunk-context file list but the true count is still tracked, so a
         * structured (v3) Review can fail fast at the edge instead of silently narrowing its coverage set
         * (SRO-66b).
         */
        private int maxPathsPerSection = 64;
        /**
         * SR-11 hard edge cap (bytes) for the whole {@code POST /reviews} request body, enforced by
         * {@code RequestBodySizeLimitFilter} before Spring MVC/Jackson reads it.
         *
         * <p>CSR-02: derived from {@code max-chunks * max-diff-tokens * chars-per-token * safety-factor
         * + fixed-overhead}, with the stock defaults ({@code max-chunks=5}, {@code max-diff-tokens=
         * 10000}, {@code chars-per-token=4}) giving {@code 5 * 10000 * 4 * 1.5 + 20000 = 320000}. The
         * {@code 1.5x} safety factor covers JSON-escaping overhead (quotes/backslashes/newlines in a
         * diff can each expand to a 2-6 char escape sequence); the {@code 20000}-byte fixed overhead
         * covers the request's other fields plus general slack. <b>If any of {@code max-chunks}/{@code
         * max-diff-tokens}/{@code chars-per-token} is changed in a deployment's config, this value must
         * be recomputed from the same formula and changed to match</b> — it is not automatically
         * derived at startup (unlike {@code budgetTokens()}) because the edge-level byte filter must
         * run before any config-driven request parsing, as cheaply as possible.
         */
        private long maxRequestBodyBytes = 320_000;

        public int getContextWindow() {
            return contextWindow;
        }

        public void setContextWindow(int contextWindow) {
            this.contextWindow = contextWindow;
        }

        public int getPromptReserve() {
            return promptReserve;
        }

        public void setPromptReserve(int promptReserve) {
            this.promptReserve = promptReserve;
        }

        public int getAnswerReserve() {
            return answerReserve;
        }

        public void setAnswerReserve(int answerReserve) {
            this.answerReserve = answerReserve;
        }

        public int getMaxDiffTokens() {
            return maxDiffTokens;
        }

        public void setMaxDiffTokens(int maxDiffTokens) {
            this.maxDiffTokens = maxDiffTokens;
        }

        public int getCharsPerToken() {
            return charsPerToken;
        }

        public void setCharsPerToken(int charsPerToken) {
            this.charsPerToken = charsPerToken;
        }

        public long getMaxRequestBodyBytes() {
            return maxRequestBodyBytes;
        }

        public void setMaxRequestBodyBytes(long maxRequestBodyBytes) {
            this.maxRequestBodyBytes = maxRequestBodyBytes;
        }

        public int getMaxChunks() {
            return maxChunks;
        }

        public void setMaxChunks(int maxChunks) {
            this.maxChunks = maxChunks;
        }

        public int getChunkHeaderReserveTokens() {
            return chunkHeaderReserveTokens;
        }

        public void setChunkHeaderReserveTokens(int chunkHeaderReserveTokens) {
            this.chunkHeaderReserveTokens = chunkHeaderReserveTokens;
        }

        public int getMaxChunkContextChars() {
            return maxChunkContextChars;
        }

        public void setMaxChunkContextChars(int maxChunkContextChars) {
            this.maxChunkContextChars = maxChunkContextChars;
        }

        public int getMaxPathsPerSection() {
            return maxPathsPerSection;
        }

        public void setMaxPathsPerSection(int maxPathsPerSection) {
            this.maxPathsPerSection = maxPathsPerSection;
        }
    }

    /** Worker heartbeat liveness window (§9 {@code gateway.heartbeat.*}). */
    public static class Heartbeat {
        /** A RUNNING job is stale if {@code now - heartbeat_at} exceeds this. */
        private Duration timeout = Duration.ofSeconds(180);

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }
    }

    /** Retry limits (§9 {@code gateway.retry.*}). */
    public static class Retry {
        private int maxAttempts = 3;
        /**
         * Worker Observability & Claim Latency (WOC-40/WOR-01): delay before a requeued job becomes
         * claimable again, written to {@code review_jobs.not_before}. <b>Default 90s, not the
         * architecture doc's original 30s</b> — the threat model (WOR-01) requires
         * {@code requeue-delay * (max-attempts - 1) >= gateway.backend.failure-grace} (default 180s) so
         * the attempt budget can never be exhausted inside one backend-demotion grace window; with
         * {@code max-attempts=3} that arithmetic requires at least 90s. {@code 0} disables the mechanism
         * entirely (the documented escape hatch, paired with {@code failure-grace: 0} — see
         * {@link GatewayProperties#validateRetryAndBackendHealthOnStartup()}).
         */
        private Duration requeueDelay = Duration.ofSeconds(90);

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public Duration getRequeueDelay() {
            return requeueDelay;
        }

        public void setRequeueDelay(Duration requeueDelay) {
            this.requeueDelay = requeueDelay;
        }
    }

    /** Hard job-duration backstop (§9 {@code gateway.job.*}). */
    public static class Job {
        private Duration maxDuration = Duration.ofMinutes(45);
        /**
         * WOC-33/WOR-08: SR-11 hard edge cap (bytes) for the whole {@code POST /jobs/{id}/fail} request
         * body, enforced by {@code RequestBodySizeLimitFilter}. Sized generously above the worst-case
         * body (~2 KB of UTF-8 + JSON escaping for a 32-char {@code reason} and a 500-char {@code detail}).
         */
        private long maxFailBodyBytes = 4096;

        public Duration getMaxDuration() {
            return maxDuration;
        }

        public void setMaxDuration(Duration maxDuration) {
            this.maxDuration = maxDuration;
        }

        public long getMaxFailBodyBytes() {
            return maxFailBodyBytes;
        }

        public void setMaxFailBodyBytes(long maxFailBodyBytes) {
            this.maxFailBodyBytes = maxFailBodyBytes;
        }
    }

    /** Parse/publish caps (SR-08/SR-09/SR-21). */
    public static class Publish {
        /** Max number of parsed comments kept per Review; excess is dropped. */
        private int maxCommentCount = 50;
        /** Max characters kept per parsed comment; excess is truncated. */
        private int maxCommentLength = 4000;
        /** Max characters accepted for a raw LLM response at {@code /jobs/{id}/result} (SR-21). */
        private int maxRawResponseLength = 200_000;
        /**
         * SR-11 hard edge cap (bytes) for the whole {@code POST /jobs/{id}/result} request body,
         * enforced by {@code RequestBodySizeLimitFilter}. Sized above {@code maxRawResponseLength} to
         * allow for JSON-escaping overhead plus the request's other (small) fields.
         */
        private long maxRequestBodyBytes = 500_000;
        /**
         * Diff Position Anchoring (DPR-10): kill-switch, default {@code true} — every failure mode of
         * this feature degrades to today's plain-note behavior (DPT-13's endorsed default), so shipping
         * it on is safe once DPT-01's containment is in place. Must match {@code application.yml}'s
         * {@code ${POSITION_ANCHORING_ENABLED:true}} exactly (F-PM-02/F-DC-04 drift class — this is the
         * third feature to carry this exact warning, so it is not optional to check by hand at merge).
         */
        private boolean positionAnchoringEnabled = true;

        public int getMaxCommentCount() {
            return maxCommentCount;
        }

        public void setMaxCommentCount(int maxCommentCount) {
            this.maxCommentCount = maxCommentCount;
        }

        public int getMaxCommentLength() {
            return maxCommentLength;
        }

        public void setMaxCommentLength(int maxCommentLength) {
            this.maxCommentLength = maxCommentLength;
        }

        public int getMaxRawResponseLength() {
            return maxRawResponseLength;
        }

        public void setMaxRawResponseLength(int maxRawResponseLength) {
            this.maxRawResponseLength = maxRawResponseLength;
        }

        public long getMaxRequestBodyBytes() {
            return maxRequestBodyBytes;
        }

        public void setMaxRequestBodyBytes(long maxRequestBodyBytes) {
            this.maxRequestBodyBytes = maxRequestBodyBytes;
        }

        public boolean isPositionAnchoringEnabled() {
            return positionAnchoringEnabled;
        }

        public void setPositionAnchoringEnabled(boolean positionAnchoringEnabled) {
            this.positionAnchoringEnabled = positionAnchoringEnabled;
        }
    }

    /** GitLab discussions API client config (§9 {@code gateway.gitlab.*}). */
    public static class GitLab {
        private String baseUrl = "https://gitlab.example.com/api/v4";
        /** Masked by {@link #toString()} — never logged/echoed in plain text (SR-12). Write-scoped (discussions only). */
        private String token;
        /**
         * PMR-15/PMT-09: a separate, read-only credential ({@code read_api}/{@code read_repository})
         * used exclusively by {@code gitLabPromptRestClient} for all Prompt Manager fetches — never the
         * write-scoped {@link #token} above, and vice versa, so a leak of either credential is bounded
         * to its own blast radius (posting comments vs. reading repositories org-wide). Masked by
         * {@link #toString()}, same as {@link #token}.
         */
        private String promptToken;
        /**
         * GitLab Webhook Diff Trigger (WHR-10, threat model WHT-06): a THIRD, distinct credential --
         * {@code read_api}, scoped to the group(s) under webhook-triggered review -- used exclusively by
         * {@code gitLabDiffRestClient}. Never the write-scoped {@link #token} above, never the same value
         * as {@link #promptToken} (which is pinned to the small corporate-prompt-source project set,
         * PMT-24) -- a leak of any one of the three stays bounded to its own blast radius. Masked by
         * {@link #toString()}, same as the other two.
         */
        private String diffToken;
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration readTimeout = Duration.ofSeconds(30);
        private final DiffFetch diff = new DiffFetch();

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getToken() {
            return token;
        }

        public void setToken(String token) {
            this.token = token;
        }

        public String getPromptToken() {
            return promptToken;
        }

        public void setPromptToken(String promptToken) {
            this.promptToken = promptToken;
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getReadTimeout() {
            return readTimeout;
        }

        public void setReadTimeout(Duration readTimeout) {
            this.readTimeout = readTimeout;
        }

        public String getDiffToken() {
            return diffToken;
        }

        public void setDiffToken(String diffToken) {
            this.diffToken = diffToken;
        }

        public DiffFetch getDiff() {
            return diff;
        }

        @Override
        public String toString() {
            return "GitLab{baseUrl='" + baseUrl + "', token=" + (token == null ? "null" : "***MASKED***")
                    + ", promptToken=" + (promptToken == null ? "null" : "***MASKED***")
                    + ", diffToken=" + (diffToken == null ? "null" : "***MASKED***") + "}";
        }

        /**
         * GitLab Webhook Diff Trigger ({@code gateway.gitlab.diff.*}): bounds/timeouts for the
         * {@code gitLabDiffRestClient}-served reads (WHR-06/WHR-18/WHR-19).
         */
        public static class DiffFetch {
            /** WHR-19: bound for {@code BoundedInputStream} around {@code /compare}/{@code /changes}/notes/MR-list reads. */
            private long maxResponseBytes = 5_000_000;
            private Duration connectTimeout = Duration.ofSeconds(5);
            private Duration readTimeout = Duration.ofSeconds(20);
            /** WHR-18: bound on how many {@code X-Next-Page} pages any paginated read will follow. */
            private int maxPages = 20;

            public long getMaxResponseBytes() {
                return maxResponseBytes;
            }

            public void setMaxResponseBytes(long maxResponseBytes) {
                this.maxResponseBytes = maxResponseBytes;
            }

            public Duration getConnectTimeout() {
                return connectTimeout;
            }

            public void setConnectTimeout(Duration connectTimeout) {
                this.connectTimeout = connectTimeout;
            }

            public Duration getReadTimeout() {
                return readTimeout;
            }

            public void setReadTimeout(Duration readTimeout) {
                this.readTimeout = readTimeout;
            }

            public int getMaxPages() {
                return maxPages;
            }

            public void setMaxPages(int maxPages) {
                this.maxPages = maxPages;
            }
        }
    }

    /** Bearer-token role config (§9 {@code gateway.security.*}, §7). */
    public static class Security {
        /** Masked by {@link #toString()} — never logged/echoed in plain text (SR-12). */
        private String ciToken;
        private String workerToken;
        private String adminToken;

        public String getCiToken() {
            return ciToken;
        }

        public void setCiToken(String ciToken) {
            this.ciToken = ciToken;
        }

        public String getWorkerToken() {
            return workerToken;
        }

        public void setWorkerToken(String workerToken) {
            this.workerToken = workerToken;
        }

        public String getAdminToken() {
            return adminToken;
        }

        public void setAdminToken(String adminToken) {
            this.adminToken = adminToken;
        }

        @Override
        public String toString() {
            return "Security{ciToken=***MASKED***, workerToken=***MASKED***, adminToken=***MASKED***}";
        }
    }

    /** llama-server health-probe client config (§9/§11, SR-10). */
    public static class Backend {
        private Duration connectTimeout = Duration.ofSeconds(3);
        /**
         * WOC-16: raised {@code 5s -> 10s}. Safe only because {@code BackendHealthChecker} (WOC-14) now
         * performs probe HTTP I/O outside any transaction, so a slow probe no longer pins a Hikari
         * connection.
         */
        private Duration readTimeout = Duration.ofSeconds(10);
        /**
         * Regex the probed backend's host must match, checked in addition to the always-enforced
         * loopback/link-local/metadata-range block (SR-10). Permissive by default ({@code ".*"} = any
         * host) since deployments vary (private LAN hostnames/IPs for Mac minis); operators should
         * tighten this in production config to their actual backend network.
         */
        private String allowedHostPattern = ".*";
        /**
         * WOC-11: continuous failed-probe streak required before {@code ACTIVE -> SUSPECT} (fail-slow).
         * {@code SUSPECT -> ACTIVE} stays single-success (recover-fast, unchanged). Must be
         * {@code >= gateway.scheduler.backend-health-interval} (validated at startup) and, per WOR-01,
         * {@code <= gateway.retry.requeue-delay * (gateway.retry.max-attempts - 1)}.
         */
        private Duration failureGrace = Duration.ofSeconds(180);
        /**
         * WOC-13: a failed probe does not demote a backend that is at capacity with at least one RUNNING
         * job whose heartbeat is still fresh — dispatch-neutral by construction (an at-capacity backend is
         * already unclaimable), further tightened over time by {@code BackendDispatcher} consulting
         * {@code probe_failed_since} directly (WOR-10).
         */
        private boolean deferDemotionWhileBusy = true;
        /**
         * WOR-13 (SHOULD): upper bound on how long the at-capacity deferral above may postpone a
         * demotion; past this, demotion proceeds regardless of capacity/heartbeat freshness. Defaults to
         * {@code gateway.job.max-duration} so a wedged-but-busy backend cannot defer forever.
         */
        private Duration deferDemotionMax = Duration.ofMinutes(45);

        private final SelfRegistration selfRegistration = new SelfRegistration();

        /**
         * BSQ-06: the {@link #allowedHostPattern} above, compiled exactly once by {@link
         * GatewayProperties#validateAllowedHostPatternOnStartup()} and reused by every caller — never
         * recompiled per call. {@code null} until that validation has run; a real Spring context always
         * populates it before any bean depending on {@code GatewayProperties} can observe a null value
         * ({@code @PostConstruct} runs before this bean is handed to any of its consumers). Deliberately
         * has no public setter — only the enclosing {@code GatewayProperties} (a same-outer-class access,
         * not a config-binding target) ever assigns it, so the Spring Boot relaxed binder has no writable
         * property here to (mis)bind.
         */
        private Pattern compiledAllowedHostPattern;

        public SelfRegistration getSelfRegistration() {
            return selfRegistration;
        }

        public Pattern getCompiledAllowedHostPattern() {
            return compiledAllowedHostPattern;
        }

        /**
         * Returns the startup-compiled {@link Pattern} when available, else compiles {@link
         * #allowedHostPattern} fresh (uncached) — the fallback exists only for plain unit tests that
         * construct {@code new GatewayProperties()} directly and never invoke {@code validateOnStartup()}
         * (e.g. {@code BackendProberImplTest}); every real Spring context always takes the cached path.
         */
        public Pattern resolveAllowedHostPattern() {
            if (compiledAllowedHostPattern != null) {
                return compiledAllowedHostPattern;
            }
            String raw = (allowedHostPattern == null || allowedHostPattern.isBlank()) ? ".*" : allowedHostPattern;
            return Pattern.compile(raw);
        }

        /** Backend Self-Registration (architecture §3.1/BSR-11, {@code gateway.backend.self-registration.*}). */
        public static class SelfRegistration {
            /**
             * Kill switch (BSR-11): default {@code false} — a Gateway upgrade must never silently open a
             * new WORKER-writable endpoint. {@code POST /backends/announce} does not even exist in the
             * Spring context while this is off ({@code @ConditionalOnProperty} on
             * {@code BackendAnnounceController}).
             */
            private boolean enabled = false;
            /**
             * BSQ-03: hard cap on registry size, enforced on the announce INSERT branch only (ADMIN
             * {@code POST /backends} is exempt — a trusted operator must always be able to fix things).
             * {@code BackendHealthChecker} probes serially with a 10s read timeout, so an unbounded row
             * count is a DoS on outage detection for every other backend (BST-08).
             */
            private int maxBackends = 16;

            public boolean isEnabled() {
                return enabled;
            }

            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            public int getMaxBackends() {
                return maxBackends;
            }

            public void setMaxBackends(int maxBackends) {
                this.maxBackends = maxBackends;
            }
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getReadTimeout() {
            return readTimeout;
        }

        public void setReadTimeout(Duration readTimeout) {
            this.readTimeout = readTimeout;
        }

        public String getAllowedHostPattern() {
            return allowedHostPattern;
        }

        public void setAllowedHostPattern(String allowedHostPattern) {
            this.allowedHostPattern = allowedHostPattern;
        }

        public Duration getFailureGrace() {
            return failureGrace;
        }

        public void setFailureGrace(Duration failureGrace) {
            this.failureGrace = failureGrace;
        }

        public boolean isDeferDemotionWhileBusy() {
            return deferDemotionWhileBusy;
        }

        public void setDeferDemotionWhileBusy(boolean deferDemotionWhileBusy) {
            this.deferDemotionWhileBusy = deferDemotionWhileBusy;
        }

        public Duration getDeferDemotionMax() {
            return deferDemotionMax;
        }

        public void setDeferDemotionMax(Duration deferDemotionMax) {
            this.deferDemotionMax = deferDemotionMax;
        }
    }

    /** {@code @Scheduled} job intervals (§9 {@code gateway.scheduler.*}, §8). */
    public static class Scheduler {
        private Duration heartbeatCheckInterval = Duration.ofSeconds(30);
        private Duration backendHealthInterval = Duration.ofSeconds(60);
        private Duration publishRetryInterval = Duration.ofSeconds(60);
        /**
         * GitLab Webhook Diff Trigger: how often {@code ReviewerSweepService} runs as a backstop against
         * GitLab silently disabling the webhook (architectural decision #1 in the plan). A no-op tick
         * when {@code gateway.webhook.enabled=false} (WHT-24).
         */
        private Duration reviewerSweepInterval = Duration.ofHours(1);

        public Duration getHeartbeatCheckInterval() {
            return heartbeatCheckInterval;
        }

        public void setHeartbeatCheckInterval(Duration heartbeatCheckInterval) {
            this.heartbeatCheckInterval = heartbeatCheckInterval;
        }

        public Duration getBackendHealthInterval() {
            return backendHealthInterval;
        }

        public void setBackendHealthInterval(Duration backendHealthInterval) {
            this.backendHealthInterval = backendHealthInterval;
        }

        public Duration getPublishRetryInterval() {
            return publishRetryInterval;
        }

        public void setPublishRetryInterval(Duration publishRetryInterval) {
            this.publishRetryInterval = publishRetryInterval;
        }

        public Duration getReviewerSweepInterval() {
            return reviewerSweepInterval;
        }

        public void setReviewerSweepInterval(Duration reviewerSweepInterval) {
            this.reviewerSweepInterval = reviewerSweepInterval;
        }
    }

    /**
     * Prompt Manager config (architecture §5, {@code gateway.prompt.*}).
     *
     * <p><b>Trust decision (PMT-24/PMR-30):</b> this whole subtree, including {@link Project#overrides},
     * is bound exclusively via {@code @ConfigurationProperties} from deploy-time YAML/env — it is
     * deploy-gated, trusted configuration, never runtime-mutable (no admin endpoint, no DB table, no
     * hot-reloaded file, no {@code Yaml.load()} of an operator-supplied file). If this ever becomes
     * runtime-mutable, {@code project}/{@code ref}/{@code paths} become attacker-influenced inputs to an
     * authenticated outbound fetch — a full SSRF + cross-project-read review is required first
     * (see {@code docs/prompt-manager-threat-model.md} PMT-24).
     */
    public static class Prompt {
        /**
         * Kill-switch: {@code false} = today's Worker-JAR-only behavior, zero GitLab calls (PMR-10).
         *
         * <p><b>F-PM-02:</b> defaults to {@code false} here, matching {@code application.yml}'s
         * {@code ${PROMPT_MANAGER_ENABLED:false}} — deliberately, so the two can never disagree the way
         * they did when this finding was raised (the YAML tree didn't exist at all, so this Java-level
         * default of {@code true} was silently the one in effect on every stock deployment, requiring a
         * corporate project and a GitLab token nothing had provisioned yet). An operator opts in
         * explicitly once {@code gateway.gitlab.prompt-token}/{@code gateway.prompt.corporate.project}
         * are actually configured; until then, a stock or upgraded Gateway boots exactly as it did before
         * this feature existed.
         */
        private boolean enabled = false;
        private final Corporate corporate = new Corporate();
        private final Project project = new Project();
        private final ErrorHandling errorHandling = new ErrorHandling();
        /** {@code MULTI} | {@code SINGLE} — default MULTI (PMR-22); {@code backends.prompt_message_format} overrides per-backend. */
        private String messageFormat = "MULTI";
        /** SINGLE mode only. */
        private String sectionSeparator = "\n\n---\n\n";
        private final Limits limits = new Limits();
        private Duration connectTimeout = Duration.ofSeconds(3);
        private Duration readTimeout = Duration.ofSeconds(8);
        /**
         * Wall-clock deadline for the whole resolve block (PMR-19), checked via {@code
         * PromptManager.checkDeadline} before each of the up to 6 outbound GitLab calls one resolve can
         * make. <b>F-PM-09:</b> this is a between-calls check, not an in-flight interrupt — a call that
         * begins just under the deadline can still run to its own {@link #readTimeout}, so the real
         * worst-case wall-clock bound for one resolve is {@code totalTimeout + readTimeout}, not {@code
         * totalTimeout} alone. The startup rule {@code totalTimeout >= 2 * readTimeout} already assumes
         * an operator reasons about the two together; this javadoc makes that assumption explicit rather
         * than only implicit in the validation arithmetic.
         */
        private Duration totalTimeout = Duration.ofSeconds(20);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Corporate getCorporate() {
            return corporate;
        }

        public Project getProject() {
            return project;
        }

        public ErrorHandling getErrorHandling() {
            return errorHandling;
        }

        public String getMessageFormat() {
            return messageFormat;
        }

        public void setMessageFormat(String messageFormat) {
            this.messageFormat = messageFormat;
        }

        public String getSectionSeparator() {
            return sectionSeparator;
        }

        public void setSectionSeparator(String sectionSeparator) {
            this.sectionSeparator = sectionSeparator;
        }

        public Limits getLimits() {
            return limits;
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getReadTimeout() {
            return readTimeout;
        }

        public void setReadTimeout(Duration readTimeout) {
            this.readTimeout = readTimeout;
        }

        public Duration getTotalTimeout() {
            return totalTimeout;
        }

        public void setTotalTimeout(Duration totalTimeout) {
            this.totalTimeout = totalTimeout;
        }

        /** The mandatory, org-wide corporate section source (architecture §5). */
        public static class Corporate {
            private String project;
            private String ref = "main";
            private String basePromptPath = "prompts/base-system-prompt.md";
            private String reviewRulesPath = "prompts/review-rules.md";

            public String getProject() {
                return project;
            }

            public void setProject(String project) {
                this.project = project;
            }

            public String getRef() {
                return ref;
            }

            public void setRef(String ref) {
                this.ref = ref;
            }

            public String getBasePromptPath() {
                return basePromptPath;
            }

            public void setBasePromptPath(String basePromptPath) {
                this.basePromptPath = basePromptPath;
            }

            public String getReviewRulesPath() {
                return reviewRulesPath;
            }

            public void setReviewRulesPath(String reviewRulesPath) {
                this.reviewRulesPath = reviewRulesPath;
            }
        }

        /** The optional, per-reviewed-project section source (architecture §5/§0.1: always the project's own default branch). */
        public static class Project {
            private boolean enabled = true;
            private String architecturePath = ".ai-review/architecture.md";
            private String codeRulesPath = ".ai-review/code-rules.md";
            private Map<String, Override> overrides = new LinkedHashMap<>();

            public boolean isEnabled() {
                return enabled;
            }

            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            public String getArchitecturePath() {
                return architecturePath;
            }

            public void setArchitecturePath(String architecturePath) {
                this.architecturePath = architecturePath;
            }

            public String getCodeRulesPath() {
                return codeRulesPath;
            }

            public void setCodeRulesPath(String codeRulesPath) {
                this.codeRulesPath = codeRulesPath;
            }

            public Map<String, Override> getOverrides() {
                return overrides;
            }

            public void setOverrides(Map<String, Override> overrides) {
                this.overrides = overrides != null ? overrides : new LinkedHashMap<>();
            }

            /**
             * Per-project override, keyed by {@code projectId} (as a string map key, per
             * {@code @ConfigurationProperties} binding conventions). {@code ref}/{@code architecturePath}/
             * {@code codeRulesPath} are optional — {@code null} means "use the {@link Project}-level
             * default" (the project's own default branch / the default paths).
             */
            public static class Override {
                private String project;
                private String ref;
                private String architecturePath;
                private String codeRulesPath;

                public String getProject() {
                    return project;
                }

                public void setProject(String project) {
                    this.project = project;
                }

                public String getRef() {
                    return ref;
                }

                public void setRef(String ref) {
                    this.ref = ref;
                }

                public String getArchitecturePath() {
                    return architecturePath;
                }

                public void setArchitecturePath(String architecturePath) {
                    this.architecturePath = architecturePath;
                }

                public String getCodeRulesPath() {
                    return codeRulesPath;
                }

                public void setCodeRulesPath(String codeRulesPath) {
                    this.codeRulesPath = codeRulesPath;
                }
            }
        }

        /** Project-section failure handling; corporate-section failures are always FAIL, not configurable. */
        public static class ErrorHandling {
            private String onError = "FAIL";

            public String getOnError() {
                return onError;
            }

            public void setOnError(String onError) {
                this.onError = onError;
            }
        }

        /** Resolution limits (architecture §5). */
        public static class Limits {
            private int maxFileBytes = 262_144;
            private int maxSystemPromptTokens = 6000;
            private int minDiffBudgetTokens = 1000;
            private int maxSections = 4;
            /** PMR-19: bounded concurrency permit for the whole resolve-block. */
            private int maxConcurrentResolutions = 4;

            public int getMaxFileBytes() {
                return maxFileBytes;
            }

            public void setMaxFileBytes(int maxFileBytes) {
                this.maxFileBytes = maxFileBytes;
            }

            public int getMaxSystemPromptTokens() {
                return maxSystemPromptTokens;
            }

            public void setMaxSystemPromptTokens(int maxSystemPromptTokens) {
                this.maxSystemPromptTokens = maxSystemPromptTokens;
            }

            public int getMinDiffBudgetTokens() {
                return minDiffBudgetTokens;
            }

            public void setMinDiffBudgetTokens(int minDiffBudgetTokens) {
                this.minDiffBudgetTokens = minDiffBudgetTokens;
            }

            public int getMaxSections() {
                return maxSections;
            }

            public void setMaxSections(int maxSections) {
                this.maxSections = maxSections;
            }

            public int getMaxConcurrentResolutions() {
                return maxConcurrentResolutions;
            }

            public void setMaxConcurrentResolutions(int maxConcurrentResolutions) {
                this.maxConcurrentResolutions = maxConcurrentResolutions;
            }
        }
    }

    /** Structured Review Output (architecture §8, {@code gateway.structured.*}). */
    public static class Structured {
        /** SRO-39: global kill switch — {@code false} emits no constraint and legacy-parses v3. The SRO-64 coverage list is still rendered either way. */
        private boolean enabled = true;
        /** SRO-07: used when {@code backends.structured_output_mode IS NULL}. Parsed via {@code StructuredOutputMode.fromNullable}. */
        private String defaultMode = "OFF";
        /** SRO-14/SRO-66: bounds schema size, coverage-block size and per-response length; structured prompt versions only. */
        private int maxFilesPerChunk = 40;
        /** SRO-65: max length of a schema-eligible path (checked after sanitizePath); deliberately below {@code ChunkContextRenderer.MAX_PATH_LENGTH} (300). */
        private int maxPathChars = 256;
        /** SRO-15: backstop only — if this ever fires, the SRO-65/SRO-66 edge bounds have a bug. */
        private int maxSchemaBytes = 65536;
        /** SRO-27 -&gt; {@code maxItems} on the {@code findings} array. */
        private int maxFindingsPerFile = 20;
        /** SGB-01/SOGB-12: receipt-side truncation bound only — the schema no longer emits {@code maxLength} for finding {@code comment} (Structured Output Grammar Budget); over-length values are truncated on receipt and published, never {@code SCHEMA_MISMATCH}. */
        private int maxCommentChars = 1200;
        /** SGB-01/SOGB-12: same as {@link #maxCommentChars}, for finding {@code suggestion}. */
        private int maxSuggestionChars = 2000;
        /** SRO-25: token-budget lever — {@code false} omits the per-file {@code summary} property entirely. */
        private boolean perFileSummary = true;
        /** SRO-38/SRO-68: {@code RETRY_THEN_FAIL} (default) or {@code RETRY_THEN_FALLBACK}. */
        private String onInvalidResponse = "RETRY_THEN_FAIL";
        /** SRO-51: whether to extract and render a {@code ```diff} context block per finding. */
        private boolean includeDiffContext = true;
        /** SRO-51: lines of context on each side of the finding's line. */
        private int diffContextLines = 3;
        // chore/answer-reserve-consolidation: this class USED TO have its own `answerReserve` field
        // (§10 of the original design), separate from gateway.diff.answer-reserve, specifically so a
        // structured (v3) response's answer budget could be more generous than v1/v2's without affecting
        // v1/v2's own chunk-packing math. In practice this repeatedly caused exactly the misconfiguration
        // its startup check (validateStructuredOnStartup Point 3) existed to catch: an operator raises
        // one and forgets the other. Removed -- gateway.diff.answer-reserve is now the single value used
        // for both (see DiffChunker.split/ReviewService, no longer branching on prompt version for this).

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getDefaultMode() {
            return defaultMode;
        }

        public void setDefaultMode(String defaultMode) {
            this.defaultMode = defaultMode;
        }

        public int getMaxFilesPerChunk() {
            return maxFilesPerChunk;
        }

        public void setMaxFilesPerChunk(int maxFilesPerChunk) {
            this.maxFilesPerChunk = maxFilesPerChunk;
        }

        public int getMaxPathChars() {
            return maxPathChars;
        }

        public void setMaxPathChars(int maxPathChars) {
            this.maxPathChars = maxPathChars;
        }

        public int getMaxSchemaBytes() {
            return maxSchemaBytes;
        }

        public void setMaxSchemaBytes(int maxSchemaBytes) {
            this.maxSchemaBytes = maxSchemaBytes;
        }

        public int getMaxFindingsPerFile() {
            return maxFindingsPerFile;
        }

        public void setMaxFindingsPerFile(int maxFindingsPerFile) {
            this.maxFindingsPerFile = maxFindingsPerFile;
        }

        public int getMaxCommentChars() {
            return maxCommentChars;
        }

        public void setMaxCommentChars(int maxCommentChars) {
            this.maxCommentChars = maxCommentChars;
        }

        public int getMaxSuggestionChars() {
            return maxSuggestionChars;
        }

        public void setMaxSuggestionChars(int maxSuggestionChars) {
            this.maxSuggestionChars = maxSuggestionChars;
        }

        public boolean isPerFileSummary() {
            return perFileSummary;
        }

        public void setPerFileSummary(boolean perFileSummary) {
            this.perFileSummary = perFileSummary;
        }

        public String getOnInvalidResponse() {
            return onInvalidResponse;
        }

        public void setOnInvalidResponse(String onInvalidResponse) {
            this.onInvalidResponse = onInvalidResponse;
        }

        public boolean isIncludeDiffContext() {
            return includeDiffContext;
        }

        public void setIncludeDiffContext(boolean includeDiffContext) {
            this.includeDiffContext = includeDiffContext;
        }

        public int getDiffContextLines() {
            return diffContextLines;
        }

        public void setDiffContextLines(int diffContextLines) {
            this.diffContextLines = diffContextLines;
        }
    }

    /**
     * Review-creation edge config (architecture threat model SOR-08, CRITICAL — {@code
     * gateway.review.*}).
     */
    public static class Review {
        /**
         * SOR-08: {@code promptVersion} allowlist enforced at {@code POST /reviews}. {@code v3} is
         * deliberately <b>not</b> in the shipped default — an operator adds it only after every Worker in
         * the fleet has {@code v3.yml} deployed (§11 rollout order, Workers-first).
         */
        private Set<String> allowedPromptVersions = new LinkedHashSet<>(List.of("v1", "v2"));

        public Set<String> getAllowedPromptVersions() {
            return allowedPromptVersions;
        }

        public void setAllowedPromptVersions(Set<String> allowedPromptVersions) {
            this.allowedPromptVersions = allowedPromptVersions != null
                    ? allowedPromptVersions : new LinkedHashSet<>();
        }
    }

    /**
     * Prompt notification delivery ({@code gateway.notification.*}, B3: Prompt Model Layers).
     *
     * <p><b>Trust decision:</b> all config here is deploy-gated via {@code @ConfigurationProperties},
     * never runtime-mutable (no admin endpoint, no DB table).
     */
    public static class Notification {
        /** Max notifications to fetch per delivery tick. */
        private int maxBatchSize = 20;
        /** Duration of a lease held by a delivery worker (B3); expired leases are reclaimable. */
        private Duration leaseDuration = Duration.ofMinutes(2);
        /** Initial backoff for uncertain deliveries (exponential: attempt N gets initialBackoff * 2^(N-1)). */
        private Duration initialBackoff = Duration.ofMinutes(1);
        public int getMaxBatchSize() {
            return maxBatchSize;
        }

        public void setMaxBatchSize(int maxBatchSize) {
            this.maxBatchSize = maxBatchSize;
        }

        public Duration getLeaseDuration() {
            return leaseDuration;
        }

        public void setLeaseDuration(Duration leaseDuration) {
            this.leaseDuration = leaseDuration;
        }

        public Duration getInitialBackoff() {
            return initialBackoff;
        }

        public void setInitialBackoff(Duration initialBackoff) {
            this.initialBackoff = initialBackoff;
        }


    }

    /**
     * GitLab Webhook Diff Trigger ({@code gateway.webhook.*}, threat model WHR-01..30). Kill-switch
     * pattern identical to {@link Prompt#enabled} (F-PM-02): {@link #enabled} defaults to {@code false}
     * here AND in {@code application.yml} so the two can never disagree (WHT-24) -- an upgraded or
     * freshly-deployed Gateway keeps accepting only CI-runner-pushed diffs until an operator explicitly
     * provisions the webhook secret/bot user id/diff token and turns this on.
     */
    public static class Webhook {
        private boolean enabled = false;
        /**
         * WHR-01/WHR-04: a SET (not a single value) so rotation is add -&gt; re-point GitLab -&gt; remove,
         * with no delivery gap (SR-03's shape). Bound from a comma-separated
         * {@code gateway.webhook.secret-tokens} property. Operator-chosen (unlike the GitLab-issued
         * {@code diffToken}), so the SR-01 32-character floor applies to every entry.
         */
        private Set<String> secretTokens = new LinkedHashSet<>();
        private String path = "/webhooks/gitlab";
        /**
         * WHR-03: the bot is matched by numeric GitLab user id, never username (a renameable,
         * re-claimable value) -- this is the ONLY value the reviewer check trusts.
         */
        private Long botUserId;
        /** Logging/sweep-query only (WHR-03) -- never part of the authorization decision itself. */
        private String botUsername = "ai-review-bot";
        /**
         * WHR-09: deploy-time-only allowlist (never runtime-mutable -- PMR-30 discipline). Empty means
         * "any project the bot user can see as a reviewer may be enrolled" -- a loud startup WARN fires
         * for that case; this is a legitimate but explicitly-accepted operational choice, never a silent
         * default.
         */
        private Set<Long> allowedProjectIds = new LinkedHashSet<>();
        /** WHR-08: a webhook payload is small -- tens of KB is generous. */
        private long maxRequestBodyBytes = 65_536;
        /** WHR-11: the only {@code promptVersion} webhook/sweep-triggered Reviews are created with. */
        private String promptVersion = "v2";
        /** WHR-22: in-memory (single instance) per-project rate limit. */
        private int maxReviewsPerProjectPerHour = 20;
        /** WHR-22: in-memory (single instance) global rate limit, across every project. */
        private int maxReviewsPerHour = 100;
        /** WHR-25 (SHOULD): bounded concurrency permit around fetch+verify+assemble+create, PMR-19's pattern. */
        private int maxConcurrentFetches = 4;
        private final Sweep sweep = new Sweep();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Set<String> getSecretTokens() {
            return secretTokens;
        }

        public void setSecretTokens(Set<String> secretTokens) {
            this.secretTokens = secretTokens != null ? secretTokens : new LinkedHashSet<>();
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public Long getBotUserId() {
            return botUserId;
        }

        public void setBotUserId(Long botUserId) {
            this.botUserId = botUserId;
        }

        public String getBotUsername() {
            return botUsername;
        }

        public void setBotUsername(String botUsername) {
            this.botUsername = botUsername;
        }

        public Set<Long> getAllowedProjectIds() {
            return allowedProjectIds;
        }

        public void setAllowedProjectIds(Set<Long> allowedProjectIds) {
            this.allowedProjectIds = allowedProjectIds != null ? allowedProjectIds : new LinkedHashSet<>();
        }

        public long getMaxRequestBodyBytes() {
            return maxRequestBodyBytes;
        }

        public void setMaxRequestBodyBytes(long maxRequestBodyBytes) {
            this.maxRequestBodyBytes = maxRequestBodyBytes;
        }

        public String getPromptVersion() {
            return promptVersion;
        }

        public void setPromptVersion(String promptVersion) {
            this.promptVersion = promptVersion;
        }

        public int getMaxReviewsPerProjectPerHour() {
            return maxReviewsPerProjectPerHour;
        }

        public void setMaxReviewsPerProjectPerHour(int maxReviewsPerProjectPerHour) {
            this.maxReviewsPerProjectPerHour = maxReviewsPerProjectPerHour;
        }

        public int getMaxReviewsPerHour() {
            return maxReviewsPerHour;
        }

        public void setMaxReviewsPerHour(int maxReviewsPerHour) {
            this.maxReviewsPerHour = maxReviewsPerHour;
        }

        public int getMaxConcurrentFetches() {
            return maxConcurrentFetches;
        }

        public void setMaxConcurrentFetches(int maxConcurrentFetches) {
            this.maxConcurrentFetches = maxConcurrentFetches;
        }

        public Sweep getSweep() {
            return sweep;
        }

        @Override
        public String toString() {
            return "Webhook{enabled=" + enabled + ", secretTokens=<" + secretTokens.size() + " masked>, path='"
                    + path + "', botUserId=" + botUserId + ", allowedProjectIds=" + allowedProjectIds.size()
                    + " entries}";
        }

        /** WHR-23: bounds on {@code ReviewerSweepService}'s per-tick GitLab org-wide read cost. */
        public static class Sweep {
            private int maxMrsPerTick = 200;
            private int maxDiagnosticCommentsPerTick = 10;
            private int updatedWithinDays = 30;
            private int maxPages = 20;

            public int getMaxMrsPerTick() {
                return maxMrsPerTick;
            }

            public void setMaxMrsPerTick(int maxMrsPerTick) {
                this.maxMrsPerTick = maxMrsPerTick;
            }

            public int getMaxDiagnosticCommentsPerTick() {
                return maxDiagnosticCommentsPerTick;
            }

            public void setMaxDiagnosticCommentsPerTick(int maxDiagnosticCommentsPerTick) {
                this.maxDiagnosticCommentsPerTick = maxDiagnosticCommentsPerTick;
            }

            public int getUpdatedWithinDays() {
                return updatedWithinDays;
            }

            public void setUpdatedWithinDays(int updatedWithinDays) {
                this.updatedWithinDays = updatedWithinDays;
            }

            public int getMaxPages() {
                return maxPages;
            }

            public void setMaxPages(int maxPages) {
                this.maxPages = maxPages;
            }
        }
    }
}
