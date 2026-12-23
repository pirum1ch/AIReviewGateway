package com.review.gateway.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.review.gateway.config.GatewayProperties;
import com.review.gateway.exception.DiffFetchUnavailableException;
import com.review.gateway.exception.DiffIntegrityException;
import com.review.gateway.exception.GitLabPublishException;
import com.review.gateway.exception.PromptSourceInvalidException;
import com.review.gateway.exception.PromptSourceUnavailableException;
import com.review.gateway.service.dto.DiffPosition;
import com.review.gateway.service.dto.DiffRefs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharsetDecoder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Real {@link GitLabClient} (architecture §11, §7): {@code POST /projects/{projectId}/merge_requests/
 * {mrIid}/discussions} via the dedicated {@code gitLabRestClient} (fixed base URL + {@code
 * PRIVATE-TOKEN} header, both from config only — {@code RestClientConfig}); the three Prompt Manager
 * read calls via the separate, read-only {@code gitLabPromptRestClient} bean (PMR-15).
 *
 * <p>SR-10/PMR-13: every id/ref/path is only ever substituted as a templated <em>path segment</em> via
 * {@link RestClient.RequestHeadersUriSpec#uri}'s URI-builder overload — never string-concatenated into
 * the request's host or path. The host is exclusively {@code gateway.gitlab.base-url}, a fixed,
 * operator-configured value (SR-15-validated as {@code https} at startup by {@code GatewayProperties}).
 * A project reference containing a {@code /} (e.g. {@code group/project}) is encoded by the same
 * templated-substitution mechanism into {@code %2F} — Spring's default {@code UriBuilderFactory}
 * encoding mode strictly encodes each URI variable's value (including {@code /}) before expansion,
 * which is exactly GitLab's required "URL-encoded project path" shape for the {@code :id} position.
 */
@Component
public class GitLabClientImpl implements GitLabClient {

    private static final Logger log = LoggerFactory.getLogger(GitLabClientImpl.class);
    private static final String DISCUSSIONS_PATH = "/projects/{projectId}/merge_requests/{mergeRequestIid}/discussions";
    private static final String MERGE_REQUEST_PATH = "/projects/{projectId}/merge_requests/{mergeRequestIid}";
    private static final String BRANCH_PATH = "/projects/{projectRef}/repository/branches/{branch}";
    private static final String COMMITS_PATH = "/projects/{projectRef}/repository/commits/{ref}";
    private static final String RAW_FILE_PATH = "/projects/{projectRef}/repository/files/{filePath}/raw?ref={commitSha}";
    private static final String PROJECT_PATH = "/projects/{projectRef}";
    /** PMR-13: {@code commitSha} must be pinned to this shape before it ever reaches a URI. Reused,
     * unchanged, for DPR-07's SHA validation on {@link #fetchDiffRefs} — one implementation of the
     * "40 lowercase hex chars" lesson, not a second one (§0 of the diff-position-anchoring threat model). */
    private static final java.util.regex.Pattern COMMIT_SHA_PATTERN = java.util.regex.Pattern.compile("^[0-9a-f]{40}$");
    /** F-PM-06: {@code reviews.source_ref}/{@code review_prompt_sections.source_ref} column width. */
    private static final int MAX_DEFAULT_BRANCH_LENGTH = 200;
    private static final String POSITION_TYPE_TEXT = "text";

    // ---- GitLab Webhook Diff Trigger (WHR-06/WHR-18/WHR-19/WHR-24) ----
    private static final String COMPARE_PATH = "/projects/{projectId}/repository/compare";
    private static final String CHANGES_PATH = "/projects/{projectId}/merge_requests/{mergeRequestIid}/changes";
    private static final String NOTES_PATH = "/projects/{projectId}/merge_requests/{mergeRequestIid}/notes";
    private static final String MERGE_REQUESTS_LIST_PATH = "/merge_requests";
    private static final String FILE_HEAD_PATH = "/projects/{projectId}/repository/files/{filePath}";
    /** WHR-06/WHR-11: SHAs from a webhook-triggered flow, pinned before ever reaching a URI. */
    private static final Pattern SHA_PATTERN = Pattern.compile("^[0-9a-f]{7,64}$");
    /** WHR-24: bounded retry budget for GitLab {@code 429} responses on the diff-fetch path. */
    private static final int MAX_429_ATTEMPTS = 3;
    private static final long MAX_RETRY_AFTER_SECONDS = 5;

    private final RestClient gitLabRestClient;
    private final RestClient gitLabPromptRestClient;
    private final RestClient gitLabDiffRestClient;
    private final TextSanitizer textSanitizer;
    private final GatewayProperties properties;
    private final MetricsCounters metricsCounters;
    private final ObjectMapper diffObjectMapper = new ObjectMapper();

    public GitLabClientImpl(RestClient gitLabRestClient, RestClient gitLabPromptRestClient,
                             RestClient gitLabDiffRestClient, TextSanitizer textSanitizer,
                             GatewayProperties properties, MetricsCounters metricsCounters) {
        this.gitLabRestClient = gitLabRestClient;
        this.gitLabPromptRestClient = gitLabPromptRestClient;
        this.gitLabDiffRestClient = gitLabDiffRestClient;
        this.textSanitizer = textSanitizer;
        this.properties = properties;
        this.metricsCounters = metricsCounters;
    }

    /**
     * DPR-08: the position-less retry is a bounded loop (a flag, not a re-entrant call) — at most one
     * retry, triggered only by HTTP 400, only when a position was actually attached on the attempt that
     * received it. 401/403/404/429/5xx and network failures fall straight to the existing
     * {@link GitLabPublishException} transient path, exactly as before this feature.
     */
    @Override
    public String postDiscussion(Long projectId, Long mergeRequestId, String body, DiffPosition position) {
        DiffPosition attemptPosition = position;
        boolean alreadyRetried = false;
        while (true) {
            try {
                return doPostDiscussion(projectId, mergeRequestId, body, attemptPosition);
            } catch (HttpClientErrorException.BadRequest badRequest) {
                if (attemptPosition != null && !alreadyRetried) {
                    log.warn("GitLab discussion publish returned 400 with a position attached for project={} mr={}; "
                            + "retrying once without position", projectId, mergeRequestId);
                    metricsCounters.incrementPositionRejectedByGitLab();
                    attemptPosition = null;
                    alreadyRetried = true;
                    continue;
                }
                log.warn("GitLab discussion publish failed for project={} mr={}: {}",
                        projectId, mergeRequestId, badRequest.getClass().getSimpleName());
                throw new GitLabPublishException("Failed to publish discussion to GitLab", badRequest);
            } catch (RestClientException failure) {
                // SR-14: never log the comment body (LLM-derived, but still treated as payload, not just
                // infra chatter) or raw exception detail beyond class/status -- the caller (GitLabPublisher)
                // already logs failure.getMessage() at WARN via the thrown exception's own message here,
                // which is deliberately generic (no comment content echoed).
                log.warn("GitLab discussion publish failed for project={} mr={}: {}",
                        projectId, mergeRequestId, failure.getClass().getSimpleName());
                throw new GitLabPublishException("Failed to publish discussion to GitLab", failure);
            }
        }
    }

    private String doPostDiscussion(Long projectId, Long mergeRequestId, String body, DiffPosition position) {
        DiscussionResponse response = gitLabRestClient.post()
                .uri(DISCUSSIONS_PATH, projectId, mergeRequestId)
                .body(new DiscussionRequest(body, toPositionRequest(position)))
                .retrieve()
                .body(DiscussionResponse.class);

        if (response == null || response.id() == null || response.id().isBlank()) {
            throw new GitLabPublishException("GitLab discussion creation returned no discussion id");
        }
        return response.id();
    }

    /**
     * DPR-03: the choke point every positioned POST goes through. Returns {@code null} (no
     * {@code position} key at all in the serialized body, {@code @JsonInclude(NON_NULL)}) unless every
     * invariant holds — never {@code /dev/null} in either path, never a half-filled line-number
     * combination (new-file interpretation only: {@code newLine} is always required), never a blank SHA.
     * Defense in depth: {@link DiffPositionResolver} and {@code GitLabPublisher} are already specified to
     * never produce an invalid {@link DiffPosition}, but this is the single place a wire body is built,
     * so it is also the single place that must refuse to emit one.
     */
    private PositionRequest toPositionRequest(DiffPosition position) {
        if (position == null) {
            return null;
        }
        if (isBlankOrDevNull(position.oldPath()) || isBlankOrDevNull(position.newPath())) {
            return null;
        }
        if (position.newLine() == null) {
            return null;
        }
        if (isBlank(position.baseSha()) || isBlank(position.startSha()) || isBlank(position.headSha())) {
            return null;
        }
        return new PositionRequest(POSITION_TYPE_TEXT, position.baseSha(), position.startSha(), position.headSha(),
                position.oldPath(), position.newPath(), position.oldLine(), position.newLine());
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private boolean isBlankOrDevNull(String value) {
        return isBlank(value) || "/dev/null".equals(value);
    }

    /**
     * Diff Position Anchoring: resolves {@code diff_refs} for {@code mrIid} via the write-scoped
     * {@code gitLabRestClient} (reused, not a new credential — endorsed by the threat model §4.5: this
     * is the first *read* call on that client, but minting a third GitLab credential for one field is a
     * worse trade-off than the widened scope, which DEPLOYMENT.md documents). DPR-07: binds only
     * {@code diff_refs.{base_sha,start_sha,head_sha}} via {@code @JsonIgnoreProperties(ignoreUnknown =
     * true)} — every other MR field (title/description/labels/...) is skipped by Jackson without ever
     * being materialized into a String (§4.1 of the threat model). Never throws.
     */
    @Override
    public Optional<DiffRefs> fetchDiffRefs(Long projectId, Long mergeRequestId) {
        try {
            MergeRequestResponse response = gitLabRestClient.get()
                    .uri(MERGE_REQUEST_PATH, projectId, mergeRequestId)
                    .retrieve()
                    .body(MergeRequestResponse.class);
            return extractDiffRefs(response);
        } catch (RestClientException failure) {
            log.warn("GitLab merge request lookup failed for project={} mr={}: {}",
                    projectId, mergeRequestId, failure.getClass().getSimpleName());
            return Optional.empty();
        } catch (RuntimeException unexpected) {
            // DPR-07: no throws path -- any other runtime failure (e.g. an unexpected URI-building or
            // deserialization error) degrades to "diff refs unavailable", exactly like a network failure.
            log.warn("GitLab merge request lookup failed unexpectedly for project={} mr={}: {}",
                    projectId, mergeRequestId, unexpected.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private Optional<DiffRefs> extractDiffRefs(MergeRequestResponse response) {
        if (response == null || response.diffRefs() == null) {
            return Optional.empty();
        }
        DiffRefsResponse raw = response.diffRefs();
        String baseSha = normalizeCommitSha(raw.baseSha());
        String startSha = normalizeCommitSha(raw.startSha());
        String headSha = normalizeCommitSha(raw.headSha());
        if (baseSha == null || startSha == null || headSha == null) {
            // DPR-07: all three or none -- never a partially-populated DiffRefs.
            return Optional.empty();
        }
        return Optional.of(new DiffRefs(baseSha, startSha, headSha));
    }

    private String normalizeCommitSha(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return COMMIT_SHA_PATTERN.matcher(raw).matches() ? raw : null;
    }

    @Override
    public String resolveCommitSha(String projectRef, String ref) {
        try {
            CommitResponse response = gitLabPromptRestClient.get()
                    .uri(COMMITS_PATH, projectRef, ref)
                    .retrieve()
                    .body(CommitResponse.class);
            if (response == null || response.id() == null || response.id().isBlank()) {
                throw new PromptSourceUnavailableException("GitLab commit resolution returned no commit id");
            }
            return response.id();
        } catch (RestClientException failure) {
            // PMR-26: the log line (server-side only) may carry the failure class; the exception message
            // that reaches the HTTP response body never does (GlobalExceptionHandler returns a fixed
            // generic body for this exception type).
            log.warn("GitLab commit resolution failed: {}", failure.getClass().getSimpleName());
            throw new PromptSourceUnavailableException("Failed to resolve commit for prompt source", failure);
        }
    }

    /** Reject names that cannot be stored safely without changing the branch being read. */
    @Override
    public String resolveDefaultBranch(String projectRef) {
        try {
            ProjectResponse response = gitLabPromptRestClient.get()
                    .uri(PROJECT_PATH, projectRef)
                    .retrieve()
                    .body(ProjectResponse.class);
            if (response == null || response.defaultBranch() == null || response.defaultBranch().isBlank()) {
                throw new PromptSourceUnavailableException("GitLab project lookup returned no default_branch");
            }
            String branch = response.defaultBranch();
            if (!branch.equals(textSanitizer.sanitizePath(branch, MAX_DEFAULT_BRANCH_LENGTH))) {
                throw new PromptSourceUnavailableException("GitLab returned an invalid default branch name");
            }
            return branch;
        } catch (RestClientException failure) {
            log.warn("GitLab default-branch resolution failed: {}", failure.getClass().getSimpleName());
            throw new PromptSourceUnavailableException("Failed to resolve default branch for prompt source", failure);
        }
    }

    @Override
    public String resolveDefaultBranchCommitSha(String projectRef, String branch) {
        try {
            BranchResponse response = gitLabPromptRestClient.get()
                    .uri(BRANCH_PATH, projectRef, branch)
                    .retrieve()
                    .body(BranchResponse.class);
            if (response == null || !Boolean.TRUE.equals(response.defaultBranch()) || response.commit() == null) {
                throw new PromptSourceUnavailableException("GitLab could not confirm the default branch");
            }
            String sha = normalizeCommitSha(response.commit().id());
            if (sha == null) {
                throw new PromptSourceUnavailableException("GitLab returned an invalid default branch commit");
            }
            return sha;
        } catch (RestClientException failure) {
            log.warn("GitLab default branch commit lookup failed: {}", failure.getClass().getSimpleName());
            throw new PromptSourceUnavailableException("Failed to resolve default branch commit for prompt source",
                    failure);
        }
    }

    /**
     * PMR-13: {@code filePath} is substituted as a plain URI template variable (same mechanism as
     * {@code projectRef}/{@code ref} everywhere else in this class) — GitLab's raw-file endpoint needs
     * the whole path (including any internal {@code /}) collapsed into one opaque, percent-encoded
     * segment, and Spring's default {@code UriBuilderFactory} encoding mode already does exactly that:
     * every URI template variable's value is strictly encoded (including {@code /} -&gt; {@code %2F})
     * before expansion into its placeholder. An explicit {@link UriUtils#encodePathSegment} pre-encode
     * step here would double-encode (verified: it turns {@code /} into {@code %252F}, which GitLab does
     * not accept) — this class therefore never pre-encodes, consistently, everywhere.
     *
     * <p>PMR-17: the response body is read through {@link BoundedInputStream}, bounded at
     * {@code maxBytes + 1} — never buffered into a {@code String}/{@code byte[]} first and checked after
     * (F-DC-01's mistake, one feature later). {@code Content-Length}, when present, is checked first as a
     * cheap early reject.
     *
     * <p>PMR-13: {@code commitSha} is pinned to {@code ^[0-9a-f]{40}$} before it ever reaches the URI —
     * defense in depth: every caller of this method only ever passes through a value this class's own
     * {@link #resolveCommitSha} just returned (never client input), but a URI-construction safety net
     * must not implicitly trust that invariant forever.
     */
    @Override
    public Optional<String> fetchRawFile(String projectRef, String filePath, String commitSha, int maxBytes) {
        if (commitSha == null || !COMMIT_SHA_PATTERN.matcher(commitSha).matches()) {
            throw new PromptSourceUnavailableException("commitSha does not match the expected ^[0-9a-f]{40}$ shape");
        }
        try {
            return gitLabPromptRestClient.get()
                    .uri(RAW_FILE_PATH, projectRef, filePath, commitSha)
                    .exchange((request, response) -> {
                        HttpStatusCode status = response.getStatusCode();
                        if (status.value() == 404) {
                            return Optional.<String>empty();
                        }
                        if (!status.is2xxSuccessful()) {
                            throw new PromptSourceUnavailableException(
                                    "GitLab file fetch returned status " + status.value());
                        }
                        long contentLength = response.getHeaders().getContentLength();
                        if (contentLength >= 0 && contentLength > maxBytes) {
                            throw new PromptSourceInvalidException(
                                    "Prompt source file exceeds gateway.prompt.limits.max-file-bytes (Content-Length)");
                        }
                        return Optional.of(readBoundedUtf8(response.getBody(), maxBytes));
                    });
        } catch (PromptSourceInvalidException | PromptSourceUnavailableException domain) {
            throw domain;
        } catch (RestClientException failure) {
            log.warn("GitLab file fetch failed: {}", failure.getClass().getSimpleName());
            throw new PromptSourceUnavailableException("Failed to fetch prompt source file", failure);
        }
    }

    /**
     * PMR-03/PMT-18: strict UTF-8 decode (malformed input throws, never replaced with U+FFFD garbage
     * that would silently occupy token budget) plus the NUL/empty checks from the error taxonomy
     * (§10 {@code PROMPT_SOURCE_INVALID}).
     */
    private String readBoundedUtf8(InputStream rawBody, int maxBytes) {
        byte[] bytes;
        try (InputStream bounded = new BoundedInputStream(rawBody, maxBytes)) {
            bytes = bounded.readAllBytes();
        } catch (BoundedInputStream.ResponseTooLargeException tooLarge) {
            throw new PromptSourceInvalidException(
                    "Prompt source file exceeds gateway.prompt.limits.max-file-bytes", tooLarge);
        } catch (IOException e) {
            throw new PromptSourceUnavailableException("Could not read GitLab file response", e);
        }
        String decoded = strictDecodeUtf8(bytes);
        if (decoded.indexOf('\u0000') >= 0) {
            throw new PromptSourceInvalidException("Prompt source file contains a NUL byte");
        }
        if (decoded.isEmpty()) {
            throw new PromptSourceInvalidException("Prompt source file is empty");
        }
        return decoded;
    }

    private String strictDecodeUtf8(byte[] bytes) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new PromptSourceInvalidException("Prompt source file is not valid UTF-8", e);
        }
    }

    // ================= GitLab Webhook Diff Trigger (read-only, gitLabDiffRestClient) =================

    /**
     * QA finding (WHT-15/WHR-19): previously read via {@code .retrieve().body(MergeRequestApiResponse.class)},
     * which lets Jackson buffer the ENTIRE response before any size check ever runs -- the exact
     * buffer-then-check mistake WHR-19 exists to forbid (F-DC-01 -&gt; PMT-13 -&gt; here), and this is the
     * highest-frequency GitLab call in the whole feature (once per webhook delivery, once per sweep
     * candidate). Now routed through the same {@code exchange(...)} + {@link #readBoundedBody} discipline
     * as {@link #compareDiff}/{@link #fetchOverflowFlag}/{@link #listRecentNotes}.
     */
    @Override
    public MergeRequestSnapshot fetchMergeRequest(Long projectId, Long mergeRequestIid) {
        return withRetry429(() -> gitLabDiffRestClient.get()
                .uri(MERGE_REQUEST_PATH, projectId, mergeRequestIid)
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    if (status.value() == 429) {
                        throw new RateLimitedSignal(parseRetryAfter(response.getHeaders()));
                    }
                    if (!status.is2xxSuccessful()) {
                        throw new DiffFetchUnavailableException("GitLab merge request lookup returned status " + status.value());
                    }
                    byte[] body = readBoundedBody(response);
                    MergeRequestApiResponse parsed = parseJson(body, MergeRequestApiResponse.class);
                    if (parsed.diffRefs() == null || parsed.diffRefs().baseSha() == null
                            || parsed.diffRefs().headSha() == null) {
                        throw new DiffFetchUnavailableException("GitLab merge request lookup returned no usable diff_refs");
                    }
                    List<Long> reviewerIds = parsed.reviewers() == null ? List.of() : parsed.reviewers().stream()
                            .filter(Objects::nonNull)
                            .map(ReviewerRefApi::id)
                            .filter(Objects::nonNull)
                            .toList();
                    return new MergeRequestSnapshot(parsed.state(), parsed.diffRefs().baseSha(),
                            parsed.diffRefs().headSha(), reviewerIds);
                }));
    }

    @Override
    public CompareResult compareDiff(Long projectId, String baseSha, String headSha) {
        requireValidSha(baseSha);
        requireValidSha(headSha);
        return withRetry429(() -> gitLabDiffRestClient.get()
                .uri(uriBuilder -> uriBuilder.path(COMPARE_PATH)
                        .queryParam("from", baseSha)
                        .queryParam("to", headSha)
                        .queryParam("unidiff", "true")
                        .build(projectId))
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    if (status.value() == 429) {
                        throw new RateLimitedSignal(parseRetryAfter(response.getHeaders()));
                    }
                    if (status.value() == 404) {
                        // WHR-20: base_sha/head_sha unreachable, typically a force-push race -- deterministic
                        // (never retried), distinct from an ordinary transient fetch failure.
                        throw new DiffIntegrityException(DiffIntegrityException.Reason.DIFF_UNAVAILABLE,
                                "GitLab /repository/compare returned 404 for the given sha pair (unreachable, "
                                        + "likely a force-push race)");
                    }
                    if (!status.is2xxSuccessful()) {
                        throw new DiffFetchUnavailableException("GitLab /repository/compare returned status " + status.value());
                    }
                    byte[] body = readBoundedBody(response);
                    CompareApiResponse parsed = parseJson(body, CompareApiResponse.class);
                    List<DiffEntry> entries = parsed.diffs() == null ? List.of()
                            : parsed.diffs().stream().map(GitLabClientImpl::toDiffEntry).toList();
                    return new CompareResult(Boolean.TRUE.equals(parsed.compareTimeout()), entries);
                }));
    }

    @Override
    public boolean fetchOverflowFlag(Long projectId, Long mergeRequestIid) {
        return withRetry429(() -> gitLabDiffRestClient.get()
                .uri(CHANGES_PATH, projectId, mergeRequestIid)
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    if (status.value() == 429) {
                        throw new RateLimitedSignal(parseRetryAfter(response.getHeaders()));
                    }
                    if (status.value() == 404) {
                        // WHR-16: its own distinct, greppable log message -- not a generic network blip.
                        // This is not (yet) an observed failure on the probed instance; it is the runtime
                        // handling for a future GitLab version that might remove the deprecated endpoint.
                        log.error("GitLab deprecated /merge_requests/:iid/changes returned 404 (endpoint "
                                + "may have been removed) -- treating diff integrity as unverifiable, project={} mr={}",
                                projectId, mergeRequestIid);
                        throw new DiffIntegrityException(DiffIntegrityException.Reason.DIFF_UNAVAILABLE,
                                "GitLab deprecated /changes endpoint returned 404 (integrity unverifiable)");
                    }
                    if (!status.is2xxSuccessful()) {
                        throw new DiffFetchUnavailableException("GitLab /changes returned status " + status.value());
                    }
                    byte[] body = readBoundedBody(response);
                    ChangesApiResponse parsed = parseJson(body, ChangesApiResponse.class);
                    return Boolean.TRUE.equals(parsed.overflow());
                }));
    }

    /**
     * WHR-15b: no request is issued at all unless {@code ref} already matches
     * {@link #SHA_PATTERN} — the same defense-in-depth discipline as {@link #fetchRawFile}'s
     * {@code commitSha} check.
     */
    @Override
    public long headFileSize(Long projectId, String filePath, String ref) {
        if (ref == null || !SHA_PATTERN.matcher(ref).matches()) {
            throw new DiffIntegrityException(DiffIntegrityException.Reason.DIFF_TOO_LARGE_OR_TRUNCATED,
                    "ref for the WHR-15b HEAD size-check does not match the expected shape");
        }
        return withRetry429(() -> gitLabDiffRestClient.method(HttpMethod.HEAD)
                .uri(uriBuilder -> uriBuilder.path(FILE_HEAD_PATH).queryParam("ref", ref).build(projectId, filePath))
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    if (status.value() == 429) {
                        throw new RateLimitedSignal(parseRetryAfter(response.getHeaders()));
                    }
                    if (!status.is2xxSuccessful()) {
                        // Fail-closed (WHR-15b): a claimed new/deleted file whose size cannot be verified is
                        // treated exactly like a confirmed truncation, never like "assume it's fine".
                        throw new DiffIntegrityException(DiffIntegrityException.Reason.DIFF_TOO_LARGE_OR_TRUNCATED,
                                "Could not verify claimed new/deleted file size via HEAD (status=" + status.value() + ")");
                    }
                    String sizeHeader = response.getHeaders().getFirst("X-Gitlab-Size");
                    if (sizeHeader == null || sizeHeader.isBlank()) {
                        throw new DiffIntegrityException(DiffIntegrityException.Reason.DIFF_TOO_LARGE_OR_TRUNCATED,
                                "GitLab HEAD file response carried no X-Gitlab-Size header");
                    }
                    try {
                        return Long.parseLong(sizeHeader.trim());
                    } catch (NumberFormatException notNumeric) {
                        throw new DiffIntegrityException(DiffIntegrityException.Reason.DIFF_TOO_LARGE_OR_TRUNCATED,
                                "GitLab X-Gitlab-Size header was not a valid number");
                    }
                }));
    }

    /**
     * WHT-20/§4.4/F-WH-03: NEVER throws — any failure here (network, oversized response, malformed JSON,
     * page-cap exceeded) returns {@link Optional#empty()}, which the caller's diagnostic-comment logic
     * must read as "ambiguous, do not post" -- distinct from {@code Optional.of(List.of())}, a genuinely
     * successful read that simply found zero notes.
     */
    @Override
    public Optional<List<Note>> listRecentNotes(Long projectId, Long mergeRequestIid) {
        try {
            List<Note> notes = new ArrayList<>();
            int maxPages = Math.max(1, properties.getGitlab().getDiff().getMaxPages());
            for (int page = 1; page <= maxPages; page++) {
                int currentPage = page;
                PageResult<NoteApiResponse> result = withRetry429(() -> gitLabDiffRestClient.get()
                        .uri(uriBuilder -> uriBuilder.path(NOTES_PATH)
                                .queryParam("per_page", "100")
                                .queryParam("page", currentPage)
                                .build(projectId, mergeRequestIid))
                        .exchange((request, response) -> fetchPage(response, NoteApiResponse.class)));
                for (NoteApiResponse item : result.items()) {
                    notes.add(new Note(item.author() == null ? null : item.author().id(), item.body()));
                }
                if (!result.hasNext()) {
                    return Optional.of(List.copyOf(notes));
                }
                if (page == maxPages) {
                    // F-WH-07: hitting the page cap without X-Next-Page running out is itself a
                    // possibly-truncated read for this best-effort call -- never report it as a complete,
                    // successful note set.
                    log.warn("GitLab notes read hit the page cap (gateway.gitlab.diff.max-pages={}) for "
                                    + "project={} mr={}; treating as ambiguous for the anti-duplicate check",
                            maxPages, projectId, mergeRequestIid);
                    return Optional.empty();
                }
            }
            return Optional.of(List.copyOf(notes));
        } catch (RuntimeException failure) {
            log.warn("GitLab notes read failed for project={} mr={}; treating as ambiguous for the anti-duplicate "
                            + "diagnostic-comment check: {}", projectId, mergeRequestIid, failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public List<MergeRequestRef> listOpenMergeRequestsForReviewer(String reviewerUsername, Instant updatedAfter,
                                                                    int maxPages, int maxResults) {
        List<MergeRequestRef> results = new ArrayList<>();
        int effectiveMaxPages = Math.max(1, maxPages);
        for (int page = 1; page <= effectiveMaxPages && results.size() < maxResults; page++) {
            int currentPage = page;
            PageResult<MergeRequestListItemApiResponse> result = withRetry429(() -> gitLabDiffRestClient.get()
                    .uri(uriBuilder -> {
                        uriBuilder.path(MERGE_REQUESTS_LIST_PATH)
                                .queryParam("reviewer_username", reviewerUsername)
                                .queryParam("state", "opened")
                                .queryParam("scope", "all")
                                .queryParam("per_page", "100")
                                .queryParam("page", currentPage);
                        if (updatedAfter != null) {
                            uriBuilder.queryParam("updated_after", updatedAfter.toString());
                        }
                        return uriBuilder.build();
                    })
                    .exchange((request, response) -> fetchPage(response, MergeRequestListItemApiResponse.class)));
            for (MergeRequestListItemApiResponse item : result.items()) {
                if (results.size() >= maxResults) {
                    break;
                }
                if (item.projectId() != null && item.iid() != null) {
                    results.add(new MergeRequestRef(item.projectId(), item.iid(), item.sha()));
                }
            }
            if (!result.hasNext()) {
                break;
            }
            if (page == effectiveMaxPages) {
                // F-WH-07: WHR-18's letter ("hitting the cap rejects") does not apply to this best-effort,
                // non-diff-bearing read, but a silently-truncated candidate list should still be visible.
                log.warn("GitLab reviewer merge-request listing hit the page cap (gateway.webhook.sweep.max-pages={}); "
                        + "the sweep candidate set for this tick may be incomplete", effectiveMaxPages);
            }
        }
        return List.copyOf(results);
    }

    // ---- B2: Project ID resolution, MR notes (Prompt Model Layers v2) ----

    @Override
    public Long resolveProjectId(String projectRef) {
        if (PromptConfigValidator.validateProjectRef(projectRef) != null) {
            throw new com.review.gateway.exception.PromptConfigInvalidException("Invalid project reference");
        }
        try {
            return gitLabPromptRestClient.get().uri(PROJECT_PATH, projectRef)
                    .exchange((request, response) -> {
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            throw new PromptSourceUnavailableException("GitLab project lookup failed");
                        }
                        var json = diffObjectMapper.readTree(readBoundedBody(response));
                        if (!json.path("id").isIntegralNumber() || !json.path("id").canConvertToLong()
                                || json.path("id").asLong() <= 0) {
                            throw new PromptSourceUnavailableException("GitLab project lookup returned invalid id");
                        }
                        return json.path("id").asLong();
                    });
        } catch (RestClientException failure) {
            throw new PromptSourceUnavailableException("GitLab project lookup failed", failure);
        }
    }

    @Override
    public Optional<Long> currentWriteUserId() {
        try {
            return gitLabRestClient.get().uri("/user").exchange((request, response) -> {
                if (response.getStatusCode().value() == 429) throw new NotificationRateLimitedException(parseRetryAfter(response.getHeaders()));
                        if (!response.getStatusCode().is2xxSuccessful()) return Optional.empty();
                var json = diffObjectMapper.readTree(readBoundedBody(response));
                return json.path("id").canConvertToLong() && json.path("id").asLong() > 0
                        ? Optional.of(json.path("id").asLong()) : Optional.empty();
            });
        } catch (NotificationRateLimitedException rateLimited) { throw rateLimited;
        } catch (RateLimitedSignal rateLimited) { throw new NotificationRateLimitedException(rateLimited.retryAfterSeconds);
        } catch (RuntimeException failure) { return Optional.empty(); }
    }

    @Override
    public Optional<String> fetchNotificationHead(Long projectId, Long mergeRequestId) {
        try {
            return gitLabRestClient.get().uri(MERGE_REQUEST_PATH, projectId, mergeRequestId)
                    .exchange((request, response) -> {
                        if (response.getStatusCode().value() == 429) throw new NotificationRateLimitedException(parseRetryAfter(response.getHeaders()));
                        if (!response.getStatusCode().is2xxSuccessful()) return Optional.empty();
                        var json = diffObjectMapper.readTree(readBoundedBody(response));
                        if (json.path("iid").asLong(-1) != mergeRequestId
                                || json.path("project_id").asLong(-1) != projectId) return Optional.empty();
                        String sha = json.path("sha").asText("");
                        String state = json.path("state").asText();
                        if (java.util.Set.of("closed", "merged", "locked").contains(state)) return Optional.of("closed");
                        if (!"opened".equals(state)) return Optional.empty();
                        return SHA_PATTERN.matcher(sha).matches() ? Optional.of(sha) : Optional.empty();
                    });
        } catch (NotificationRateLimitedException rateLimited) { throw rateLimited;
        } catch (RateLimitedSignal rateLimited) { throw new NotificationRateLimitedException(rateLimited.retryAfterSeconds);
        } catch (RuntimeException failure) { return Optional.empty(); }
    }

    @Override
    public Optional<Long> createMergedNote(Long projectId, Long mergeRequestId, String body) {
        try {
            return gitLabRestClient.post().uri(NOTES_PATH, projectId, mergeRequestId)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(java.util.Map.of("body", body))
                    .exchange((request, response) -> {
                        if (response.getStatusCode().value() == 429) {
                            throw new NotificationRateLimitedException(parseRetryAfter(response.getHeaders()));
                        }
                        if (!response.getStatusCode().is2xxSuccessful()) return Optional.empty();
                        var json = diffObjectMapper.readTree(readBoundedBody(response));
                        return json.path("id").canConvertToLong() && json.path("id").asLong() > 0
                                ? Optional.of(json.path("id").asLong()) : Optional.empty();
                    });
        } catch (NotificationRateLimitedException rateLimited) { throw rateLimited;
        } catch (RateLimitedSignal rateLimited) { throw new NotificationRateLimitedException(rateLimited.retryAfterSeconds);
        } catch (RuntimeException failure) { return Optional.empty(); }
    }

    @Override
    public Optional<List<MergedNote>> listMergedNotes(Long projectId, Long mergeRequestId) {
        try {
            List<MergedNote> notes = new ArrayList<>();
            long characters = 0;
            java.time.Instant deadline = java.time.Instant.now().plus(properties.getNotification().getLeaseDuration().dividedBy(2));
            for (int page = 1; page <= properties.getGitlab().getDiff().getMaxPages(); page++) {
                if (java.time.Instant.now().isAfter(deadline)) return Optional.empty();
                int currentPage = page;
                PageResult<NoteApiResponseV2> result = gitLabRestClient.get()
                        .uri(builder -> builder.path(NOTES_PATH).queryParam("per_page", 100)
                                .queryParam("page", currentPage).build(projectId, mergeRequestId))
                        .exchange((request, response) -> {
                            var parsed = fetchPage(response, NoteApiResponseV2.class);
                            String link = response.getHeaders().getFirst("Link");
                            boolean linkNext = link != null && link.matches("(?s).*rel=\"?next\"?.*");
                            boolean unspecifiedFullPage = response.getHeaders().getFirst("X-Next-Page") == null
                                    && parsed.items().size() >= 100;
                            return new PageResult<>(parsed.items(), parsed.hasNext() || linkNext || unspecifiedFullPage);
                        });
                for (var item : result.items()) {
                    if (item.id() == null || item.id() <= 0) return Optional.empty();
                    characters += item.body() == null ? 0 : item.body().length();
                    if (characters > properties.getGitlab().getDiff().getMaxResponseBytes()) return Optional.empty();
                    notes.add(new MergedNote(item.id(), item.body(), toMergedNoteAuthor(item.author())));
                }
                if (!result.hasNext()) return Optional.of(List.copyOf(notes));
            }
            // A truncated scan cannot prove the notification is absent.
            return Optional.empty();
        } catch (NotificationRateLimitedException rateLimited) { throw rateLimited;
        } catch (RateLimitedSignal rateLimited) { throw new NotificationRateLimitedException(rateLimited.retryAfterSeconds);
        } catch (RuntimeException failure) { return Optional.empty(); }
    }

    private Author toMergedNoteAuthor(NoteAuthorApi author) {
        if (author == null) {
            return null;
        }
        return new Author(author.id(), author.username(), author.bot());
    }

    private <T> PageResult<T> fetchPage(org.springframework.http.client.ClientHttpResponse response, Class<T> elementType)
            throws IOException {
        HttpStatusCode status = response.getStatusCode();
        if (status.value() == 429) {
            throw new RateLimitedSignal(parseRetryAfter(response.getHeaders()));
        }
        if (!status.is2xxSuccessful()) {
            throw new DiffFetchUnavailableException("GitLab paginated read returned status " + status.value());
        }
        byte[] body = readBoundedBody(response);
        List<T> items = parseJsonList(body, elementType);
        String nextPage = response.getHeaders().getFirst("X-Next-Page");
        return new PageResult<>(items, nextPage != null && !nextPage.isBlank());
    }

    private void requireValidSha(String sha) {
        if (sha == null || !SHA_PATTERN.matcher(sha).matches()) {
            throw new DiffFetchUnavailableException("sha does not match the expected ^[0-9a-f]{7,64}$ shape");
        }
    }

    /** WHR-19: bound at {@code gateway.gitlab.diff.max-response-bytes + 1}, never buffered-then-checked. */
    private byte[] readBoundedBody(org.springframework.http.client.ClientHttpResponse response) {
        long maxBytes = properties.getGitlab().getDiff().getMaxResponseBytes();
        try {
            long contentLength = response.getHeaders().getContentLength();
            if (contentLength >= 0 && contentLength > maxBytes) {
                throw new DiffFetchUnavailableException(
                        "GitLab response exceeded gateway.gitlab.diff.max-response-bytes (Content-Length)");
            }
            try (InputStream bounded = new BoundedInputStream(response.getBody(), maxBytes)) {
                return bounded.readAllBytes();
            }
        } catch (BoundedInputStream.ResponseTooLargeException tooLarge) {
            throw new DiffFetchUnavailableException(
                    "GitLab response exceeded gateway.gitlab.diff.max-response-bytes", tooLarge);
        } catch (IOException io) {
            throw new DiffFetchUnavailableException("Could not read GitLab response body", io);
        }
    }

    private <T> T parseJson(byte[] body, Class<T> type) {
        try {
            return diffObjectMapper.readValue(body, type);
        } catch (IOException e) {
            throw new DiffFetchUnavailableException("GitLab returned malformed JSON", e);
        }
    }

    private <T> List<T> parseJsonList(byte[] body, Class<T> elementType) {
        try {
            JavaType listType = diffObjectMapper.getTypeFactory().constructCollectionType(List.class, elementType);
            return diffObjectMapper.readValue(body, listType);
        } catch (IOException e) {
            throw new DiffFetchUnavailableException("GitLab returned malformed JSON", e);
        }
    }

    private static DiffEntry toDiffEntry(DiffEntryApi api) {
        return new DiffEntry(api.oldPath(), api.newPath(), api.aMode(), api.bMode(),
                Boolean.TRUE.equals(api.newFile()), Boolean.TRUE.equals(api.deletedFile()),
                Boolean.TRUE.equals(api.renamedFile()), api.diff() == null ? "" : api.diff());
    }

    private long parseRetryAfter(HttpHeaders headers) {
        String value = headers == null ? null : headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (value == null) {
            return 1;
        }
        try {
            return Math.max(0, Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    /**
     * WHR-24: honours GitLab's {@code 429}/{@code Retry-After} with a bounded retry budget
     * ({@value #MAX_429_ATTEMPTS} attempts total, each wait capped at {@value #MAX_RETRY_AFTER_SECONDS}s)
     * — never an unbounded retry loop, never ignored.
     *
     * <p>QA finding: every caller of this method (WHTB-DIFF: {@code compareDiff}, {@code
     * fetchOverflowFlag}, {@code headFileSize}, {@code fetchMergeRequest}, {@code
     * listOpenMergeRequestsForReviewer}) relies on the documented "never throws (WHR-07)" contract of
     * {@code WebhookReviewTriggerService}/{@code ReviewerSweepService}, which catch only {@link
     * DiffFetchUnavailableException}/{@link DiffIntegrityException} — but a genuine transport-level
     * failure (GitLab unreachable: DNS/connect/TLS failure, not merely an HTTP error status) throws a raw
     * {@link RestClientException} (e.g. {@code ResourceAccessException}) out of {@code attempt.get()}
     * that neither of those catch blocks matches. Translated here, once, for every caller at once, rather
     * than duplicating a try/catch in each of the five methods above.
     */
    private <T> T withRetry429(Supplier<T> attempt) {
        for (int i = 0; i < MAX_429_ATTEMPTS; i++) {
            try {
                return attempt.get();
            } catch (RateLimitedSignal signal) {
                if (i == MAX_429_ATTEMPTS - 1) {
                    throw new DiffFetchUnavailableException("GitLab rate limit (429) exceeded the retry budget");
                }
                sleepBounded(signal.retryAfterSeconds);
            } catch (RestClientException transportFailure) {
                // DiffFetchUnavailableException/DiffIntegrityException are plain RuntimeExceptions (not
                // RestClientException subtypes), so they pass through this catch untouched -- only a raw
                // transport-level failure (no HTTP response at all) is translated here.
                log.warn("GitLab request failed at the transport level: {}", transportFailure.getClass().getSimpleName());
                throw new DiffFetchUnavailableException("Failed to reach GitLab", transportFailure);
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private void sleepBounded(long retryAfterSeconds) {
        long millis = Math.max(0, Math.min(retryAfterSeconds, MAX_RETRY_AFTER_SECONDS)) * 1000L;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DiffFetchUnavailableException("Interrupted while waiting for GitLab rate limit", e);
        }
    }

    /** Internal signal caught only by {@link #withRetry429}; never escapes a public method. */
    private static final class RateLimitedSignal extends RuntimeException {
        private final long retryAfterSeconds;

        RateLimitedSignal(long retryAfterSeconds) {
            super(null, null, false, false);
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }

    private record PageResult<T>(List<T> items, boolean hasNext) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record MergeRequestApiResponse(String state, List<ReviewerRefApi> reviewers,
                                            @JsonProperty("diff_refs") DiffRefsApi diffRefs) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ReviewerRefApi(Long id) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record DiffRefsApi(@JsonProperty("base_sha") String baseSha, @JsonProperty("head_sha") String headSha) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CompareApiResponse(@JsonProperty("compare_timeout") Boolean compareTimeout,
                                       List<DiffEntryApi> diffs) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record DiffEntryApi(@JsonProperty("old_path") String oldPath, @JsonProperty("new_path") String newPath,
                                 @JsonProperty("a_mode") String aMode, @JsonProperty("b_mode") String bMode,
                                 @JsonProperty("new_file") Boolean newFile,
                                 @JsonProperty("deleted_file") Boolean deletedFile,
                                 @JsonProperty("renamed_file") Boolean renamedFile, String diff) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ChangesApiResponse(Boolean overflow) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record NoteApiResponse(NoteAuthorBriefApi author, String body) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record NoteAuthorBriefApi(Long id) {
    }

    // ---- B2: Project ID resolution, MR notes (Prompt Model Layers v2) ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ProjectIdResponse(Long id) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record NoteApiResponseV2(Long id, String body, NoteAuthorApi author) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record NoteAuthorApi(Long id, String username, boolean bot) {}

    // ---- Prompt Manager (V3, gitLabPromptRestClient, architecture §7) ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record MergeRequestListItemApiResponse(@JsonProperty("project_id") Long projectId, Long iid, String sha) {
    }

    /**
     * DPR-03: {@code @JsonInclude(NON_NULL)} is load-bearing here -- when {@code position} is
     * {@code null} (the fallback/legacy path), the serialized body must be exactly
     * {@code {"body":"..."}}, with no {@code "position"} key at all (asserted on serialized bytes in
     * {@code GitLabClientImplTest}, not just on object state).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record DiscussionRequest(String body, PositionRequest position) {
    }

    /**
     * DPR-03: {@code @JsonInclude(NON_NULL)} so {@code old_line}/{@code new_line} are <em>omitted</em>,
     * never serialized as {@code null}, per GitLab's own line-type convention (added line: {@code
     * new_line} only; context line: both).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record PositionRequest(
            @JsonProperty("position_type") String positionType,
            @JsonProperty("base_sha") String baseSha,
            @JsonProperty("start_sha") String startSha,
            @JsonProperty("head_sha") String headSha,
            @JsonProperty("old_path") String oldPath,
            @JsonProperty("new_path") String newPath,
            @JsonProperty("old_line") Integer oldLine,
            @JsonProperty("new_line") Integer newLine) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record DiscussionResponse(String id) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CommitResponse(String id) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record BranchResponse(@JsonProperty("default") Boolean defaultBranch, CommitResponse commit) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ProjectResponse(@JsonProperty("default_branch") String defaultBranch) {
    }

    /** DPR-07: the ONLY field bound from {@code GET /projects/{id}/merge_requests/{iid}} -- every other
     * MR field (title/description/labels/...) is ignored, and never materialized (§4.1). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record MergeRequestResponse(@JsonProperty("diff_refs") DiffRefsResponse diffRefs) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record DiffRefsResponse(
            @JsonProperty("base_sha") String baseSha,
            @JsonProperty("start_sha") String startSha,
            @JsonProperty("head_sha") String headSha) {
    }
}
