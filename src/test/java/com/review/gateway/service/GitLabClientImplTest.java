package com.review.gateway.service;

import com.review.gateway.config.GatewayProperties;
import com.review.gateway.exception.DiffFetchUnavailableException;
import com.review.gateway.exception.DiffIntegrityException;
import com.review.gateway.exception.GitLabPublishException;
import com.review.gateway.exception.PromptSourceInvalidException;
import com.review.gateway.exception.PromptSourceUnavailableException;
import com.review.gateway.service.dto.DiffPosition;
import com.review.gateway.service.dto.DiffRefs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withTooManyRequests;

class GitLabClientImplTest {

    private static final String BASE_URL = "https://gitlab.example.test/api/v4";
    private static final String SHA_A = "a".repeat(40);
    private static final String SHA_B = "b".repeat(40);
    private static final String SHA_C = "c".repeat(40);

    private MockRestServiceServer mockServer;
    private MockRestServiceServer promptMockServer;
    private MockRestServiceServer diffMockServer;
    private GitLabClientImpl client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder()
                .baseUrl(BASE_URL)
                .defaultHeader("PRIVATE-TOKEN", "test-gitlab-token-0123456789012345");
        mockServer = MockRestServiceServer.bindTo(builder).build();

        RestClient.Builder promptBuilder = RestClient.builder()
                .baseUrl(BASE_URL)
                .defaultHeader("PRIVATE-TOKEN", "test-gitlab-prompt-token-01234567890");
        promptMockServer = MockRestServiceServer.bindTo(promptBuilder).build();

        RestClient.Builder diffBuilder = RestClient.builder()
                .baseUrl(BASE_URL)
                .defaultHeader("PRIVATE-TOKEN", "test-gitlab-diff-token-012345678901234");
        diffMockServer = MockRestServiceServer.bindTo(diffBuilder).build();

        client = new GitLabClientImpl(builder.build(), promptBuilder.build(), diffBuilder.build(),
                new TextSanitizer(), new com.review.gateway.config.GatewayProperties(), new MetricsCounters());
    }

    // ---- postDiscussion (existing behavior, unchanged) ----

    @Test
    void postsDiscussionAndReturnsItsId() {
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/discussions"))
                .andExpect(method(POST))
                .andExpect(header("PRIVATE-TOKEN", "test-gitlab-token-0123456789012345"))
                .andRespond(withSuccess("""
                        {"id": "discussion-abc-123", "individual_note": true}
                        """, MediaType.APPLICATION_JSON));

        String discussionId = client.postDiscussion(10L, 5L, "a sanitized comment body", null);

        assertThat(discussionId).isEqualTo("discussion-abc-123");
        mockServer.verify();
    }

    @Test
    void projectAndMergeRequestIdsAreSubstitutedAsPathSegmentsNotHostConcatenation() {
        // SR-10: even DB-sourced numeric ids must never influence the request's host -- only the path.
        mockServer.expect(requestTo(BASE_URL + "/projects/999999/merge_requests/123456/discussions"))
                .andRespond(withSuccess("""
                        {"id": "d-1"}
                        """, MediaType.APPLICATION_JSON));

        client.postDiscussion(999999L, 123456L, "body", null);

        mockServer.verify();
    }

    @Test
    void serverErrorIsTranslatedToGitLabPublishException() {
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andRespond(withServerError());

        assertThatThrownBy(() -> client.postDiscussion(1L, 1L, "body", null))
                .isInstanceOf(GitLabPublishException.class);
        mockServer.verify();
    }

    @Test
    void responseWithoutAnIdIsTreatedAsAFailure() {
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.postDiscussion(1L, 1L, "body", null))
                .isInstanceOf(GitLabPublishException.class);
    }

    // ---- postDiscussion wire shape (Diff Position Anchoring, DPR-03/DPR-08) ----

    @Test
    void fallbackBodyWithNoPositionSerializesToExactlyBodyNoPositionKey() {
        // DPR-03(a): asserted on serialized bytes, not object state -- byte-identical to today's output.
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andExpect(content().json("{\"body\":\"plain note\"}", true))
                .andRespond(withSuccess("{\"id\": \"d-1\"}", MediaType.APPLICATION_JSON));

        client.postDiscussion(1L, 1L, "plain note", null);

        mockServer.verify();
    }

    @Test
    void positionedBodyContainsExactlyTheLegalFieldsForAnAddedLine() {
        // DPR-03(b)/(c): added line -> new_line only, old_line omitted entirely (not null).
        DiffPosition position = new DiffPosition(SHA_A, SHA_B, SHA_C, "src/A.java", "src/A.java", null, 42);
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andExpect(content().json("""
                        {"body":"finding","position":{"position_type":"text","base_sha":"%s","start_sha":"%s",
                        "head_sha":"%s","old_path":"src/A.java","new_path":"src/A.java","new_line":42}}
                        """.formatted(SHA_A, SHA_B, SHA_C), true))
                .andRespond(withSuccess("{\"id\": \"d-1\"}", MediaType.APPLICATION_JSON));

        client.postDiscussion(1L, 1L, "finding", position);

        mockServer.verify();
    }

    @Test
    void positionedBodyContainsBothLineNumbersForAContextLine() {
        DiffPosition position = new DiffPosition(SHA_A, SHA_B, SHA_C, "src/A.java", "src/A.java", 10, 11);
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andExpect(content().json("""
                        {"body":"finding","position":{"position_type":"text","base_sha":"%s","start_sha":"%s",
                        "head_sha":"%s","old_path":"src/A.java","new_path":"src/A.java","old_line":10,"new_line":11}}
                        """.formatted(SHA_A, SHA_B, SHA_C), true))
                .andRespond(withSuccess("{\"id\": \"d-1\"}", MediaType.APPLICATION_JSON));

        client.postDiscussion(1L, 1L, "finding", position);

        mockServer.verify();
    }

    /**
     * DPR-03: the "no position key at all" contract must hold independent of any global Jackson
     * defaults a deployment might configure — {@code @JsonInclude(NON_NULL)} on the record itself
     * (asserted directly above, on serialized bytes through the real production code path) is what
     * guarantees this, not any property-inclusion default of the {@code RestClient}'s converter. This
     * project has no {@code spring.jackson.default-property-inclusion} override anywhere in
     * {@code application.yml} (verified), so the two round-trip assertions above are the meaningful,
     * non-fragile form of this check; a bespoke {@code ObjectMapper} reconstructed outside the real
     * request pipeline would only prove the annotation exists, which the round-trip tests already do.
     */

    @Test
    void badRequestWithPositionRetriesOnceWithoutPositionAndSucceeds() {
        // DPR-08: 400 -> retry ONCE with position omitted -> 200 succeeds; the retry body must carry no position.
        DiffPosition position = new DiffPosition(SHA_A, SHA_B, SHA_C, "A.java", "A.java", null, 1);
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andExpect(content().json("{\"body\":\"finding\",\"position\":{\"position_type\":\"text\","
                        + "\"base_sha\":\"" + SHA_A + "\",\"start_sha\":\"" + SHA_B + "\",\"head_sha\":\"" + SHA_C
                        + "\",\"old_path\":\"A.java\",\"new_path\":\"A.java\",\"new_line\":1}}", true))
                .andRespond(withBadRequest());
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andExpect(content().json("{\"body\":\"finding\"}", true))
                .andRespond(withSuccess("{\"id\": \"d-1\"}", MediaType.APPLICATION_JSON));

        String discussionId = client.postDiscussion(1L, 1L, "finding", position);

        assertThat(discussionId).isEqualTo("d-1");
        mockServer.verify();
    }

    @Test
    void badRequestThenBadRequestAgainSurfacesAsTransientExactlyOnceNoLoop() {
        DiffPosition position = new DiffPosition(SHA_A, SHA_B, SHA_C, "A.java", "A.java", null, 1);
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andRespond(withBadRequest());
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andRespond(withBadRequest());

        assertThatThrownBy(() -> client.postDiscussion(1L, 1L, "finding", position))
                .isInstanceOf(GitLabPublishException.class);
        mockServer.verify(); // exactly two requests were expected/consumed -- no further retry loop
    }

    @Test
    void badRequestWithNoPositionAttachedNeverRetries() {
        // DPR-08: the retry is gated on "a position was attached to the first attempt" -- a fallback
        // POST that already has no position must not retry (there is nothing left to omit).
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andRespond(withBadRequest());

        assertThatThrownBy(() -> client.postDiscussion(1L, 1L, "finding", null))
                .isInstanceOf(GitLabPublishException.class);
        mockServer.verify(); // exactly one request
    }

    @Test
    void tooManyRequestsDoesNotTriggerThePositionRetry() {
        // DPR-08: 429 must NOT be treated like 400 -- it keeps today's transient-failure path verbatim.
        DiffPosition position = new DiffPosition(SHA_A, SHA_B, SHA_C, "A.java", "A.java", null, 1);
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/1/discussions"))
                .andRespond(withTooManyRequests());

        assertThatThrownBy(() -> client.postDiscussion(1L, 1L, "finding", position))
                .isInstanceOf(GitLabPublishException.class);
        mockServer.verify(); // exactly one request -- no retry attempted for 429
    }

    // ---- fetchDiffRefs (Diff Position Anchoring, DPR-07) ----

    @Test
    void fetchDiffRefsHappyPathReturnsAllThreeShas() {
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/5"))
                .andExpect(method(GET))
                .andExpect(header("PRIVATE-TOKEN", "test-gitlab-token-0123456789012345"))
                .andRespond(withSuccess("""
                        {"id": 999, "title": "ignored free text", "diff_refs": {"base_sha": "%s",
                        "start_sha": "%s", "head_sha": "%s"}}
                        """.formatted(SHA_A, SHA_B, SHA_C), MediaType.APPLICATION_JSON));

        Optional<DiffRefs> refs = client.fetchDiffRefs(1L, 5L);

        assertThat(refs).contains(new DiffRefs(SHA_A, SHA_B, SHA_C));
        mockServer.verify();
    }

    @Test
    void fetchDiffRefsEmptyBodyIsEmpty() {
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/5"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThat(client.fetchDiffRefs(1L, 5L)).isEmpty();
    }

    @Test
    void fetchDiffRefsNullDiffRefsIsEmpty() {
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/5"))
                .andRespond(withSuccess("{\"diff_refs\": null}", MediaType.APPLICATION_JSON));

        assertThat(client.fetchDiffRefs(1L, 5L)).isEmpty();
    }

    @Test
    void fetchDiffRefsOneNullMemberIsEmptyNeverPartial() {
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/5"))
                .andRespond(withSuccess("""
                        {"diff_refs": {"base_sha": null, "start_sha": "%s", "head_sha": "%s"}}
                        """.formatted(SHA_B, SHA_C), MediaType.APPLICATION_JSON));

        assertThat(client.fetchDiffRefs(1L, 5L)).isEmpty();
    }

    @Test
    void fetchDiffRefsA39CharacterShaIsEmpty() {
        String shortSha = SHA_A.substring(0, 39);
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/5"))
                .andRespond(withSuccess("""
                        {"diff_refs": {"base_sha": "%s", "start_sha": "%s", "head_sha": "%s"}}
                        """.formatted(shortSha, SHA_B, SHA_C), MediaType.APPLICATION_JSON));

        assertThat(client.fetchDiffRefs(1L, 5L)).isEmpty();
    }

    @Test
    void fetchDiffRefsNonJsonBodyIsEmpty() {
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/5"))
                .andRespond(withSuccess("not json at all", MediaType.APPLICATION_JSON));

        assertThat(client.fetchDiffRefs(1L, 5L)).isEmpty();
    }

    @Test
    void fetchDiffRefsServerErrorIsEmpty() {
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/5"))
                .andRespond(withServerError());

        assertThat(client.fetchDiffRefs(1L, 5L)).isEmpty();
    }

    @Test
    void fetchDiffRefsConnectionResetIsEmpty() {
        mockServer.expect(requestTo(BASE_URL + "/projects/1/merge_requests/5"))
                .andRespond(request -> {
                    throw new java.io.IOException("Connection reset");
                });

        assertThat(client.fetchDiffRefs(1L, 5L)).isEmpty();
    }

    // ---- resolveCommitSha (PMR-13/PMR-15/PMR-26) ----

    @Test
    void resolveCommitShaReturnsTheCommitId() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42/repository/commits/main"))
                .andExpect(method(GET))
                .andExpect(header("PRIVATE-TOKEN", "test-gitlab-prompt-token-01234567890"))
                .andRespond(withSuccess("""
                        {"id": "abc123def456"}
                        """, MediaType.APPLICATION_JSON));

        String sha = client.resolveCommitSha("42", "main");

        assertThat(sha).isEqualTo("abc123def456");
        promptMockServer.verify();
    }

    @Test
    void resolveCommitShaUrlEncodesAGroupPathProjectReference() {
        // PMR-13: a project ref containing '/' (group/project path form) must be encoded into %2F as a
        // single opaque path segment, exactly as GitLab's API requires for the :id position.
        promptMockServer.expect(requestTo(
                        BASE_URL + "/projects/org%2Fteam-a%2Fai-review-prompts/repository/commits/main"))
                .andRespond(withSuccess("""
                        {"id": "sha1"}
                        """, MediaType.APPLICATION_JSON));

        client.resolveCommitSha("org/team-a/ai-review-prompts", "main");

        promptMockServer.verify();
    }

    @Test
    void resolveCommitSha404IsUndifferentiatedFromOtherFailures() {
        // PMR-26: coarse and undifferentiated -- always PromptSourceUnavailableException, never a
        // distinguishable "not found" vs "no access" signal for this call.
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42/repository/commits/main"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.resolveCommitSha("42", "main"))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    @Test
    void resolveCommitShaServerErrorIsUnavailable() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42/repository/commits/main"))
                .andRespond(withServerError());

        assertThatThrownBy(() -> client.resolveCommitSha("42", "main"))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    @Test
    void resolveCommitShaUsesThePromptClientNeverTheWriteClient() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42/repository/commits/main"))
                .andExpect(header("PRIVATE-TOKEN", "test-gitlab-prompt-token-01234567890"))
                .andRespond(withSuccess("""
                        {"id": "sha1"}
                        """, MediaType.APPLICATION_JSON));

        client.resolveCommitSha("42", "main");

        promptMockServer.verify();
        mockServer.verify(); // zero interactions on the write-scoped client
    }

    // ---- resolveDefaultBranch ----

    @Test
    void resolveDefaultBranchReturnsTheBranchName() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42"))
                .andExpect(method(GET))
                .andRespond(withSuccess("""
                        {"id": 42, "default_branch": "main", "other_field": "ignored"}
                        """, MediaType.APPLICATION_JSON));

        String branch = client.resolveDefaultBranch("42");

        assertThat(branch).isEqualTo("main");
    }

    @Test
    void resolveDefaultBranch404IsUnavailable() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.resolveDefaultBranch("42"))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    @Test
    void resolveDefaultBranchRejectsNamesChangedBySanitizer() {
        String rawBranch = "featu\u202Ere/unsafe";
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42"))
                .andExpect(method(GET))
                .andRespond(withSuccess("{\"default_branch\": \"" + rawBranch + "\"}",
                        MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.resolveDefaultBranch("42"))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    @Test
    void resolveDefaultBranchRejectsExcessiveLength() {
        String rawBranch = "f".repeat(400);
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42"))
                .andRespond(withSuccess("{\"default_branch\": \"" + rawBranch + "\"}",
                        MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.resolveDefaultBranch("42"))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    @Test
    void resolvesExactDefaultBranchThroughPromptClient() {
        String sha = "a".repeat(40);
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42/repository/branches/release%2Fstable"))
                .andExpect(method(GET))
                .andRespond(withSuccess("{\"default\":true,\"commit\":{\"id\":\"" + sha + "\"}}",
                        MediaType.APPLICATION_JSON));

        assertThat(client.resolveDefaultBranchCommitSha("42", "release/stable")).isEqualTo(sha);
    }

    @Test
    void rejectsDefaultBranchMetadataRace() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42/repository/branches/main"))
                .andRespond(withSuccess("{\"default\":false,\"commit\":{\"id\":\"" + "a".repeat(40) + "\"}}",
                        MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.resolveDefaultBranchCommitSha("42", "main"))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    @Test
    void rejectsMalformedDefaultBranchCommit() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42/repository/branches/main"))
                .andRespond(withSuccess("{\"default\":true,\"commit\":{\"id\":\"bad-id\"}}",
                        MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.resolveDefaultBranchCommitSha("42", "main"))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    // ---- fetchRawFile (PMR-13/PMR-17) ----

    @Test
    void fetchRawFileReturnsDecodedContentOnSuccess() {
        promptMockServer.expect(requestTo(
                        BASE_URL + "/projects/42/repository/files/prompts%2Fbase.md/raw?ref=a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"))
                .andExpect(method(GET))
                .andRespond(withSuccess("hello prompt content", MediaType.TEXT_PLAIN));

        Optional<String> content = client.fetchRawFile("42", "prompts/base.md", "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2", 1000);

        assertThat(content).contains("hello prompt content");
    }

    @Test
    void fetchRawFile404ReturnsEmpty() {
        promptMockServer.expect(requestTo(
                        BASE_URL + "/projects/42/repository/files/missing.md/raw?ref=a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NOT_FOUND));

        Optional<String> content = client.fetchRawFile("42", "missing.md", "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2", 1000);

        assertThat(content).isEmpty();
    }

    @Test
    void fetchRawFileServerErrorIsUnavailable() {
        promptMockServer.expect(requestTo(
                        BASE_URL + "/projects/42/repository/files/x.md/raw?ref=a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"))
                .andRespond(withServerError());

        assertThatThrownBy(() -> client.fetchRawFile("42", "x.md", "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2", 1000))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    @Test
    void fetchRawFileOversizedByContentLengthIsRejectedWithoutReadingBody() {
        promptMockServer.expect(requestTo(
                        BASE_URL + "/projects/42/repository/files/big.md/raw?ref=a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"))
                .andRespond(withSuccess("x".repeat(50), MediaType.TEXT_PLAIN)
                        .header("Content-Length", "50"));

        assertThatThrownBy(() -> client.fetchRawFile("42", "big.md", "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2", 10))
                .isInstanceOf(PromptSourceInvalidException.class);
    }

    @Test
    void fetchRawFileOversizedByStreamingIsRejectedEvenWithoutContentLengthHeader() {
        // PMR-17: the bound must be enforced while reading, not just via Content-Length.
        promptMockServer.expect(requestTo(
                        BASE_URL + "/projects/42/repository/files/big.md/raw?ref=a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"))
                .andRespond(withSuccess("x".repeat(50), MediaType.TEXT_PLAIN));

        assertThatThrownBy(() -> client.fetchRawFile("42", "big.md", "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2", 10))
                .isInstanceOf(PromptSourceInvalidException.class);
    }

    @Test
    void fetchRawFileEmptyBodyIsInvalid() {
        promptMockServer.expect(requestTo(
                        BASE_URL + "/projects/42/repository/files/empty.md/raw?ref=a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"))
                .andRespond(withSuccess("", MediaType.TEXT_PLAIN));

        assertThatThrownBy(() -> client.fetchRawFile("42", "empty.md", "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2", 1000))
                .isInstanceOf(PromptSourceInvalidException.class);
    }

    @Test
    void fetchRawFileContainingNulByteIsInvalid() {
        promptMockServer.expect(requestTo(
                        BASE_URL + "/projects/42/repository/files/nul.md/raw?ref=a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"))
                .andRespond(withSuccess("hello\u0000world", MediaType.TEXT_PLAIN));

        assertThatThrownBy(() -> client.fetchRawFile("42", "nul.md", "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2", 1000))
                .isInstanceOf(PromptSourceInvalidException.class);
    }

    @Test
    void fetchRawFileNestedPathIsUrlEncodedAsOneOpaqueSegment() {
        promptMockServer.expect(requestTo(
                        BASE_URL + "/projects/42/repository/files/.ai-review%2Fcode-rules.md/raw?ref=a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"))
                .andRespond(withSuccess("rules content", MediaType.TEXT_PLAIN));

        Optional<String> content = client.fetchRawFile("42", ".ai-review/code-rules.md", "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2", 1000);

        assertThat(content).contains("rules content");
    }

    @Test
    void fetchRawFileRejectsACommitShaNotMatchingTheExpectedShapeBeforeIssuingAnyRequest() {
        // PMR-13: defense in depth -- pinned to ^[0-9a-f]{40}$ before it ever reaches the URI, even
        // though every real caller only ever passes through resolveCommitSha's own output.
        assertThatThrownBy(() -> client.fetchRawFile("42", "base.md", "not-a-real-sha", 1000))
                .isInstanceOf(PromptSourceUnavailableException.class);
        assertThatThrownBy(() -> client.fetchRawFile("42", "base.md", "abc123", 1000))
                .isInstanceOf(PromptSourceUnavailableException.class);
        assertThatThrownBy(() -> client.fetchRawFile("42", "base.md", null, 1000))
                .isInstanceOf(PromptSourceUnavailableException.class);
        promptMockServer.verify(); // no request was ever issued for any of the three
    }

    // ==================== GitLab Webhook Diff Trigger (WHR-03/06/15b/16/18/19/20) ====================

    // ---- fetchMergeRequest (WHR-03) ----

    @Test
    void fetchMergeRequestReturnsStateShasAndReviewerIds() {
        diffMockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5"))
                .andExpect(method(GET))
                .andExpect(header("PRIVATE-TOKEN", "test-gitlab-diff-token-012345678901234"))
                .andRespond(withSuccess("""
                        {"state": "opened", "reviewers": [{"id": 35}, {"id": 7}],
                         "diff_refs": {"base_sha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                                        "head_sha": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}}
                        """, MediaType.APPLICATION_JSON));

        GitLabClient.MergeRequestSnapshot snapshot = client.fetchMergeRequest(10L, 5L);

        assertThat(snapshot.state()).isEqualTo("opened");
        assertThat(snapshot.baseSha()).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        assertThat(snapshot.headSha()).isEqualTo("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        assertThat(snapshot.reviewerIds()).containsExactly(35L, 7L);
    }

    @Test
    void fetchMergeRequestFailureIsTransient() {
        diffMockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.fetchMergeRequest(10L, 5L))
                .isInstanceOf(DiffFetchUnavailableException.class);
    }

    @Test
    void fetchMergeRequestTransportFailureIsTranslatedNotRawlyPropagated() {
        diffMockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5"))
                .andRespond(request -> {
                    throw new java.io.IOException("connection refused");
                });

        assertThatThrownBy(() -> client.fetchMergeRequest(10L, 5L))
                .isInstanceOf(DiffFetchUnavailableException.class);
    }

    @Test
    void fetchMergeRequestOversizedResponseIsRejectedThroughTheSameBoundedReadAsCompareDiff() {
        // WHT-15/WHR-19 (QA finding): fetchMergeRequest previously bound Jackson directly against the
        // raw response (.retrieve().body(...)), buffering the ENTIRE body before any size check ran --
        // now routed through the same readBoundedBody discipline as compareDiff/fetchOverflowFlag.
        GatewayProperties smallLimit = new GatewayProperties();
        smallLimit.getGitlab().getDiff().setMaxResponseBytes(10);
        org.springframework.web.client.RestClient.Builder tightDiffBuilder = org.springframework.web.client.RestClient.builder()
                .baseUrl(BASE_URL).defaultHeader("PRIVATE-TOKEN", "t");
        MockRestServiceServer tightServer = MockRestServiceServer.bindTo(tightDiffBuilder).build();
        GitLabClientImpl underTest = new GitLabClientImpl(
                org.springframework.web.client.RestClient.builder().baseUrl(BASE_URL).build(),
                org.springframework.web.client.RestClient.builder().baseUrl(BASE_URL).build(),
                tightDiffBuilder.build(), new TextSanitizer(), smallLimit, new MetricsCounters());

        tightServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5"))
                .andRespond(withSuccess("x".repeat(50), MediaType.APPLICATION_JSON).header("Content-Length", "50"));

        assertThatThrownBy(() -> underTest.fetchMergeRequest(10L, 5L))
                .isInstanceOf(DiffFetchUnavailableException.class);
    }

    @Test
    void fetchMergeRequestMissingDiffRefsIsTransient() {
        diffMockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5"))
                .andRespond(withSuccess("""
                        {"state": "opened", "reviewers": []}
                        """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.fetchMergeRequest(10L, 5L))
                .isInstanceOf(DiffFetchUnavailableException.class);
    }

    // ---- compareDiff (WHR-06/WHR-16/WHR-19/WHR-20) ----

    @Test
    void compareDiffBuildsQueryParamsAndParsesEntries() {
        diffMockServer.expect(requestTo(BASE_URL
                        + "/projects/10/repository/compare?from=aaaaaaa&to=bbbbbbb&unidiff=true"))
                .andExpect(method(GET))
                .andRespond(withSuccess("""
                        {"compare_timeout": false, "diffs": [
                            {"old_path": "a.txt", "new_path": "a.txt", "a_mode": "100644", "b_mode": "100644",
                             "new_file": false, "deleted_file": false, "renamed_file": false,
                             "diff": "@@ -1 +1 @@\\n-old\\n+new\\n"}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        GitLabClient.CompareResult result = client.compareDiff(10L, "aaaaaaa", "bbbbbbb");

        assertThat(result.compareTimeout()).isFalse();
        assertThat(result.files()).hasSize(1);
        assertThat(result.files().get(0).oldPath()).isEqualTo("a.txt");
        assertThat(result.files().get(0).diff()).contains("+new");
    }

    @Test
    void compareDiffRejectsAMalformedShaWithoutIssuingAnyRequest() {
        assertThatThrownBy(() -> client.compareDiff(10L, "not-hex!!", "bbbbbbb"))
                .isInstanceOf(DiffFetchUnavailableException.class);
        diffMockServer.verify(); // zero interactions
    }

    @Test
    void compareDiff404IsAnIntegrityFailureNotATransientOne() {
        // WHR-20: a force-push race (sha pair unreachable) is deterministic, never retried.
        diffMockServer.expect(requestTo(BASE_URL
                        + "/projects/10/repository/compare?from=aaaaaaa&to=bbbbbbb&unidiff=true"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.compareDiff(10L, "aaaaaaa", "bbbbbbb"))
                .isInstanceOf(DiffIntegrityException.class)
                .extracting(ex -> ((DiffIntegrityException) ex).reason())
                .isEqualTo(DiffIntegrityException.Reason.DIFF_UNAVAILABLE);
    }

    @Test
    void compareDiffOversizedByContentLengthIsRejectedWithoutReadingBody() {
        GatewayProperties smallLimit = new GatewayProperties();
        smallLimit.getGitlab().getDiff().setMaxResponseBytes(10);
        GitLabClientImpl tightClient = new GitLabClientImpl(
                RestClient.builder().baseUrl(BASE_URL).build(),
                RestClient.builder().baseUrl(BASE_URL).build(),
                RestClient.builder().baseUrl(BASE_URL).defaultHeader("PRIVATE-TOKEN", "t").build(),
                new TextSanitizer(), smallLimit, new MetricsCounters());
        RestClient.Builder tightDiffBuilder = RestClient.builder().baseUrl(BASE_URL)
                .defaultHeader("PRIVATE-TOKEN", "t");
        MockRestServiceServer tightServer = MockRestServiceServer.bindTo(tightDiffBuilder).build();
        GitLabClientImpl underTest = new GitLabClientImpl(
                RestClient.builder().baseUrl(BASE_URL).build(),
                RestClient.builder().baseUrl(BASE_URL).build(),
                tightDiffBuilder.build(), new TextSanitizer(), smallLimit, new MetricsCounters());

        tightServer.expect(requestTo(BASE_URL
                        + "/projects/10/repository/compare?from=aaaaaaa&to=bbbbbbb&unidiff=true"))
                .andRespond(withSuccess("x".repeat(50), MediaType.APPLICATION_JSON)
                        .header("Content-Length", "50"));

        assertThatThrownBy(() -> underTest.compareDiff(10L, "aaaaaaa", "bbbbbbb"))
                .isInstanceOf(DiffFetchUnavailableException.class);
    }

    // ---- WHR-24: bounded (never unbounded) retry on GitLab 429, honouring Retry-After ----

    @Test
    void compareDiffTransportFailureIsTranslatedNotRawlyPropagated() {
        // QA finding: a genuine transport-level failure (GitLab literally unreachable -- no HTTP response
        // at all, unlike a 4xx/5xx) previously escaped withRetry429 as a raw RestClientException, breaking
        // WebhookReviewTriggerService's "never throws (WHR-07)" contract, which catches only
        // DiffFetchUnavailableException/DiffIntegrityException.
        diffMockServer.expect(requestTo(BASE_URL
                        + "/projects/10/repository/compare?from=aaaaaaa&to=bbbbbbb&unidiff=true"))
                .andRespond(request -> {
                    throw new java.io.IOException("connection refused");
                });

        assertThatThrownBy(() -> client.compareDiff(10L, "aaaaaaa", "bbbbbbb"))
                .isInstanceOf(DiffFetchUnavailableException.class);
    }

    @Test
    void compareDiffRetriesOn429AndSucceedsWithinTheRetryBudget() {
        // Retry-After: 0 keeps this test fast (sleepBounded(0) does not actually sleep).
        diffMockServer.expect(requestTo(BASE_URL
                        + "/projects/10/repository/compare?from=aaaaaaa&to=bbbbbbb&unidiff=true"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS)
                        .header("Retry-After", "0"));
        diffMockServer.expect(requestTo(BASE_URL
                        + "/projects/10/repository/compare?from=aaaaaaa&to=bbbbbbb&unidiff=true"))
                .andRespond(withSuccess("""
                        {"compare_timeout": false, "diffs": []}
                        """, MediaType.APPLICATION_JSON));

        GitLabClient.CompareResult result = client.compareDiff(10L, "aaaaaaa", "bbbbbbb");

        assertThat(result.files()).isEmpty();
        diffMockServer.verify(); // exactly the two expected requests -- not more, not fewer
    }

    @Test
    void compareDiffGivesUpAfterTheBoundedRetryBudgetIsExhausted() {
        // WHR-24: MAX_429_ATTEMPTS=3 total attempts -- a persistent 429 must NOT retry forever.
        for (int i = 0; i < 3; i++) {
            diffMockServer.expect(requestTo(BASE_URL
                            + "/projects/10/repository/compare?from=aaaaaaa&to=bbbbbbb&unidiff=true"))
                    .andRespond(withStatus(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS)
                            .header("Retry-After", "0"));
        }

        assertThatThrownBy(() -> client.compareDiff(10L, "aaaaaaa", "bbbbbbb"))
                .isInstanceOf(DiffFetchUnavailableException.class);
        diffMockServer.verify(); // exactly 3 attempts -- the bounded budget, not an unbounded loop
    }

    // ---- fetchOverflowFlag (WHR-16) ----

    @Test
    void fetchOverflowFlagReturnsTrueWhenSet() {
        diffMockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/changes"))
                .andRespond(withSuccess("{\"overflow\": true}", MediaType.APPLICATION_JSON));

        assertThat(client.fetchOverflowFlag(10L, 5L)).isTrue();
    }

    @Test
    void fetchOverflowFlag404IsIntegrityUnverifiable() {
        diffMockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/changes"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.fetchOverflowFlag(10L, 5L))
                .isInstanceOf(DiffIntegrityException.class)
                .extracting(ex -> ((DiffIntegrityException) ex).reason())
                .isEqualTo(DiffIntegrityException.Reason.DIFF_UNAVAILABLE);
    }

    // ---- headFileSize (WHR-15b) ----

    @Test
    void headFileSizeParsesTheGitlabSizeHeader() {
        diffMockServer.expect(requestTo(
                        BASE_URL + "/projects/10/repository/files/a.txt?ref=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"))
                .andExpect(method(org.springframework.http.HttpMethod.HEAD))
                .andRespond(withSuccess().header("X-Gitlab-Size", "408000"));

        long size = client.headFileSize(10L, "a.txt", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");

        assertThat(size).isEqualTo(408000L);
    }

    @Test
    void headFileSizeFailsClosedWhenHeaderMissing() {
        diffMockServer.expect(requestTo(
                        BASE_URL + "/projects/10/repository/files/a.txt?ref=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"))
                .andRespond(withSuccess());

        assertThatThrownBy(() -> client.headFileSize(10L, "a.txt", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"))
                .isInstanceOf(DiffIntegrityException.class)
                .extracting(ex -> ((DiffIntegrityException) ex).reason())
                .isEqualTo(DiffIntegrityException.Reason.DIFF_TOO_LARGE_OR_TRUNCATED);
    }

    @Test
    void headFileSizeFailsClosedOnNon2xx() {
        diffMockServer.expect(requestTo(
                        BASE_URL + "/projects/10/repository/files/a.txt?ref=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.headFileSize(10L, "a.txt", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"))
                .isInstanceOf(DiffIntegrityException.class);
    }

    @Test
    void headFileSizeRejectsAMalformedRefWithoutIssuingAnyRequest() {
        assertThatThrownBy(() -> client.headFileSize(10L, "a.txt", "not-a-sha"))
                .isInstanceOf(DiffIntegrityException.class);
        diffMockServer.verify();
    }

    // ---- listRecentNotes (WHT-20/§4.4/F-WH-03: never throws; ambiguous read != successful-and-empty) ----

    @Test
    void listRecentNotesReturnsAuthorAndBody() {
        diffMockServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withSuccess("""
                        [{"author": {"id": 35}, "body": "hello"}]
                        """, MediaType.APPLICATION_JSON));

        Optional<List<GitLabClient.Note>> notes = client.listRecentNotes(10L, 5L);

        assertThat(notes).isPresent();
        assertThat(notes.get()).hasSize(1);
        assertThat(notes.get().get(0).authorId()).isEqualTo(35L);
        assertThat(notes.get().get(0).body()).isEqualTo("hello");
    }

    /** F-WH-03: a genuinely successful read that finds zero notes must NOT be conflated with a failed read. */
    @Test
    void listRecentNotesReturnsAPresentEmptyListWhenThereAreGenuinelyNoNotes() {
        diffMockServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        Optional<List<GitLabClient.Note>> notes = client.listRecentNotes(10L, 5L);

        assertThat(notes).contains(List.of());
    }

    @Test
    void listRecentNotesReturnsEmptyOptionalOnFailureRatherThanThrowing() {
        diffMockServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withServerError());

        Optional<List<GitLabClient.Note>> notes = client.listRecentNotes(10L, 5L);

        assertThat(notes).isEmpty();
    }

    /**
     * F-WH-03/F-WH-07: hitting the page cap while GitLab still reports {@code X-Next-Page} is a possibly
     * -truncated read -- treated identically to any other read failure (ambiguous, {@code Optional.empty()}),
     * never as "successfully read everything and found N notes".
     */
    @Test
    void listRecentNotesTreatsHittingThePageCapAsAmbiguousNotAsASuccessfulPartialRead() {
        GatewayProperties onePage = new GatewayProperties();
        onePage.getGitlab().getDiff().setMaxPages(1);
        RestClient.Builder cappedDiffBuilder = RestClient.builder().baseUrl(BASE_URL)
                .defaultHeader("PRIVATE-TOKEN", "t");
        MockRestServiceServer cappedServer = MockRestServiceServer.bindTo(cappedDiffBuilder).build();
        GitLabClientImpl cappedClient = new GitLabClientImpl(
                RestClient.builder().baseUrl(BASE_URL).build(),
                RestClient.builder().baseUrl(BASE_URL).build(),
                cappedDiffBuilder.build(), new TextSanitizer(), onePage, new MetricsCounters());

        cappedServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withSuccess("""
                        [{"author": {"id": 35}, "body": "hello"}]
                        """, MediaType.APPLICATION_JSON).header("X-Next-Page", "2"));

        Optional<List<GitLabClient.Note>> notes = cappedClient.listRecentNotes(10L, 5L);

        assertThat(notes).isEmpty();
        cappedServer.verify(); // only page 1 was ever requested
    }

    // ---- listOpenMergeRequestsForReviewer (WHR-18/23) ----

    @Test
    void listOpenMergeRequestsForReviewerFollowsPaginationUpToTheBound() {
        diffMockServer.expect(requestTo(BASE_URL
                        + "/merge_requests?reviewer_username=ai-review-bot&state=opened&scope=all&per_page=100&page=1"))
                .andRespond(withSuccess("""
                        [{"project_id": 10, "iid": 5, "sha": "aaa"}]
                        """, MediaType.APPLICATION_JSON).header("X-Next-Page", "2"));
        diffMockServer.expect(requestTo(BASE_URL
                        + "/merge_requests?reviewer_username=ai-review-bot&state=opened&scope=all&per_page=100&page=2"))
                .andRespond(withSuccess("""
                        [{"project_id": 11, "iid": 6, "sha": "bbb"}]
                        """, MediaType.APPLICATION_JSON));

        List<GitLabClient.MergeRequestRef> refs =
                client.listOpenMergeRequestsForReviewer("ai-review-bot", null, 5, 100);

        assertThat(refs).hasSize(2);
        assertThat(refs.get(0).projectId()).isEqualTo(10L);
        assertThat(refs.get(1).projectId()).isEqualTo(11L);
    }

    @Test
    void listOpenMergeRequestsForReviewerStopsAtThePageCapEvenIfMorePagesExist() {
        diffMockServer.expect(requestTo(BASE_URL
                        + "/merge_requests?reviewer_username=ai-review-bot&state=opened&scope=all&per_page=100&page=1"))
                .andRespond(withSuccess("""
                        [{"project_id": 10, "iid": 5, "sha": "aaa"}]
                        """, MediaType.APPLICATION_JSON).header("X-Next-Page", "2"));

        List<GitLabClient.MergeRequestRef> refs =
                client.listOpenMergeRequestsForReviewer("ai-review-bot", null, 1, 100);

        assertThat(refs).hasSize(1);
        diffMockServer.verify(); // only one page was ever requested
    }

    // ---- B2: resolveProjectId (Prompt Model Layers v2) ----

    @Test
    void resolveProjectIdReturnsNumericId() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42"))
                .andExpect(method(GET))
                .andExpect(header("PRIVATE-TOKEN", "test-gitlab-prompt-token-01234567890"))
                .andRespond(withSuccess("{\"id\": 999999}", MediaType.APPLICATION_JSON));

        Long id = client.resolveProjectId("42");

        assertThat(id).isEqualTo(999999L);
        promptMockServer.verify();
    }

    @Test
    void resolveProjectIdUrlEncodesAGroupPath() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/org%2Fteam-a"))
                .andRespond(withSuccess("{\"id\": 777}", MediaType.APPLICATION_JSON));

        Long id = client.resolveProjectId("org/team-a");

        assertThat(id).isEqualTo(777L);
        promptMockServer.verify();
    }

    @Test
    void resolveProjectId404IsUnavailable() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/999"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.resolveProjectId("999"))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    @Test
    void resolveProjectIdServerErrorIsUnavailable() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42"))
                .andRespond(withServerError());

        assertThatThrownBy(() -> client.resolveProjectId("42"))
                .isInstanceOf(PromptSourceUnavailableException.class);
    }

    @Test
    void resolveProjectIdUsesPromptClientNotWriteClient() {
        promptMockServer.expect(requestTo(BASE_URL + "/projects/42"))
                .andExpect(header("PRIVATE-TOKEN", "test-gitlab-prompt-token-01234567890"))
                .andRespond(withSuccess("{\"id\": 123}", MediaType.APPLICATION_JSON));

        client.resolveProjectId("42");

        promptMockServer.verify();
        mockServer.verify(); // zero interactions on write-scoped client
    }

    // ---- B2: createMergedNote (Prompt Model Layers v2) ----

    @Test
    void createMergedNoteReturnsNoteIdOnSuccess() {
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/notes"))
                .andExpect(method(POST))
                .andExpect(content().json("{\"body\":\"notification\"}"))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andRespond(withSuccess("{\"id\": 55, \"body\": \"notification\"}", MediaType.APPLICATION_JSON));

        Optional<Long> noteId = client.createMergedNote(10L, 5L, "notification");

        assertThat(noteId).contains(55L);
        mockServer.verify();
    }

    @Test
    void createMergedNoteReturnsEmptyOnServerError() {
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/notes"))
                .andRespond(withServerError());

        Optional<Long> noteId = client.createMergedNote(10L, 5L, "notification");

        assertThat(noteId).isEmpty();
        mockServer.verify();
    }

    @Test
    void createMergedNoteReturnsEmptyOnEmptyBodyResponse() {
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/notes"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        Optional<Long> noteId = client.createMergedNote(10L, 5L, "notification");

        assertThat(noteId).isEmpty();
    }

    @Test
    void createMergedNoteNeverThrowsOnFailure() {
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/notes"))
                .andRespond(request -> {
                    throw new java.io.IOException("connection refused");
                });

        Optional<Long> noteId = client.createMergedNote(10L, 5L, "notification");

        assertThat(noteId).isEmpty();
        mockServer.verify();
    }

    // ---- B2: listMergedNotes (Prompt Model Layers v2) ----

    @Test
    void listMergedNotesReturnsNotesFromSinglePage() {
        mockServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andExpect(method(GET))
                .andExpect(header("PRIVATE-TOKEN", "test-gitlab-token-0123456789012345"))
                .andRespond(withSuccess("""
                        [{"id": 1, "body": "first", "author": {"id": 35, "username": "alice", "bot": false}},
                         {"id": 2, "body": "second", "author": {"id": 42, "username": "bot-1", "bot": true}}]
                        """, MediaType.APPLICATION_JSON));


        Optional<List<GitLabClient.MergedNote>> notes = client.listMergedNotes(10L, 5L);

        assertThat(notes).isPresent();
        assertThat(notes.get()).hasSize(2);
        assertThat(notes.get().get(0).id()).isEqualTo(1L);
        assertThat(notes.get().get(0).author().username()).isEqualTo("alice");
        assertThat(notes.get().get(0).author().bot()).isFalse();
        assertThat(notes.get().get(1).author().bot()).isTrue();
        mockServer.verify();
    }

    @Test
    void listMergedNotesPaginatesAcrossMultiplePages() {
        mockServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withSuccess("""
                        [{"id": 1, "body": "note-1", "author": {"id": 35, "username": "alice", "bot": false}}]
                        """, MediaType.APPLICATION_JSON).header("X-Next-Page", "2"));
        mockServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=2"))
                .andRespond(withSuccess("""
                        [{"id": 2, "body": "note-2", "author": {"id": 42, "username": "bob", "bot": false}}]
                        """, MediaType.APPLICATION_JSON));


        Optional<List<GitLabClient.MergedNote>> notes = client.listMergedNotes(10L, 5L);

        assertThat(notes).isPresent();
        assertThat(notes.get()).hasSize(2);
        assertThat(notes.get().get(0).id()).isEqualTo(1L);
        assertThat(notes.get().get(1).id()).isEqualTo(2L);
        mockServer.verify(); // three requests: pages 1, 2, 3 (empty)
    }

    @Test
    void listMergedNotesReturnsEmptyOnServerError() {
        mockServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withServerError());

        Optional<List<GitLabClient.MergedNote>> notes = client.listMergedNotes(10L, 5L);

        assertThat(notes).isEmpty();
        mockServer.verify();
    }

    @Test
    void listMergedNotesNeverThrowsOnFailure() {
        mockServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(request -> {
                    throw new java.io.IOException("connection refused");
                });

        Optional<List<GitLabClient.MergedNote>> notes = client.listMergedNotes(10L, 5L);

        assertThat(notes).isEmpty();
        mockServer.verify();
    }

    @Test
    void listMergedNotesEmptyPageReturnsPresentEmptyList() {
        mockServer.expect(requestTo(BASE_URL
                        + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        Optional<List<GitLabClient.MergedNote>> notes = client.listMergedNotes(10L, 5L);

        assertThat(notes).isPresent();
        assertThat(notes.get()).isEmpty();
    }

    @Test
    void listMergedNotesBoundedScanDoesNotClaimCompleteHistory() {
        // Each page returns exactly 20 items, so 11 pages would be needed to reach 201.
        // Verify that only 10 pages are requested and page 10 is the last one fetched.
        for (int page = 1; page <= new GatewayProperties().getGitlab().getDiff().getMaxPages(); page++) {
            final int p = page;
            mockServer.expect(requestTo(BASE_URL
                            + "/projects/10/merge_requests/5/notes?per_page=100&page=" + page))
                    .andRespond(withSuccess("""
                            [{"id": %d, "body": "note-%d", "author": {"id": 1, "username": "a", "bot": false}}]
                            """.formatted(p, p), MediaType.APPLICATION_JSON).header("X-Next-Page", Integer.toString(p + 1)));
        }

        Optional<List<GitLabClient.MergedNote>> notes = client.listMergedNotes(10L, 5L);

        assertThat(notes).isEmpty(); // A bounded scan cannot prove absence.
        mockServer.verify(); // exactly 10 pages requested
    }

    @Test
    void noteCreationPropagatesRateLimitForDurableRetry() {
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/notes"))
                .andRespond(withTooManyRequests().header("Retry-After", "120"));
        assertThatThrownBy(() -> client.createMergedNote(10L, 5L, "body"))
                .isInstanceOf(NotificationRateLimitedException.class);
        mockServer.verify();
    }

    @Test
    void historyRateLimitIsNotMistakenForEmptyHistory() {
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withTooManyRequests().header("Retry-After", "120"));
        assertThatThrownBy(() -> client.listMergedNotes(10L, 5L))
                .isInstanceOf(NotificationRateLimitedException.class);
        mockServer.verify();
    }

    @Test
    void invalidNoteIdMakesHistoryUnusable() {
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withSuccess("[{\"id\":0,\"body\":\"marker\"}]", MediaType.APPLICATION_JSON));
        assertThat(client.listMergedNotes(10L, 5L)).isEmpty();
        mockServer.verify();
    }

    @Test
    void nextLinkTriggersTrustedOriginPaginationWithoutFollowingItsUrl() {
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/notes?per_page=100&page=1"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON)
                        .header("Link", "<https://untrusted.invalid/notes?page=2>; rel=\"next\""));
        mockServer.expect(requestTo(BASE_URL + "/projects/10/merge_requests/5/notes?per_page=100&page=2"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        assertThat(client.listMergedNotes(10L, 5L)).contains(List.of());
        mockServer.verify();
    }
}
