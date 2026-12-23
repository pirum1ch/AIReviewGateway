# Architecture: PromptManager (v2 — Prompt Model Layers)

Status: **UNDER ACTIVE DEVELOPMENT** — v1 (Prompt Manager V3, PMR-01..30) is complete. This document
extends it with the `.env-rev` / `.airg-prompts/` / GitLab MR notification features introduced in the
`feature/prompt_model_layers` branch.

## 0. Corrections applied after the appsec threat-model round

See v1 — `prompt-manager-threat-model.md` (PMT-01..25 / PMR-01..30) for the original security
requirements applied during prompt-manager V3 implementation. All corrections from that round
(project-section ref = default branch, two GitLab tokens, project references instead of free-form URLs,
preamble/trailer, fail-closed claim, bounded semaphore, MULTI default) remain in effect.

## 1. Summary

### 1a. v1 (Prompt Manager V3 — complete)
Synchronously assembles each system prompt from a repository bundle or configured fallback sources
(corporate + project sections). Persisted in PostgreSQL; Worker receives rendered messages at claim time.

### 1b. v2 (Prompt Model Layers — current branch)
Adds **three new capabilities** on top of v1:

1. **`.env-rev` project-level config** — the reviewed project declares its prompt sources via a
   `.env-rev` file in its default branch root. Six keys map to section kinds.
2. **`.airg-prompts/` local override** — the reviewed project's default branch may contain a
   `.airg-prompts/` directory with `system.md`, `review-rules.md`, `architecture.md`, `code-rules.md`
   as local overrides.
3. **GitLab MR notification** — Gateway posts a first note in the MR describing the chosen prompt
   composition (START) or explaining why the review could not start (ERROR). The review cannot reach
   `PUBLISHED` status until the START notification is confirmed SENT.

The old `.ai-review/` directory and `gateway.prompt.project.overrides` are **excluded** from the
resolution search for new Reviews (historistical reviews keep working via their snapshots).

**Design principle (from spec):** No API for per-project configuration, no cache layer, no message
broker, no new service, no Worker changes, no forced re-review, no configuration parameters per
connected project. One Gateway installation, one set of corporate defaults.

## 2. New Components

### 2a. Prompt Config Layer

| Component | Responsibility |
|---|---|
| `PromptConfig` (record) | Immutable snapshot of parsed `.env-rev` values: `promptProject`, `promptRef`, `systemPath`, `reviewRulesPath`, `architecturePath`, `codeRulesPath`. All paths nullable; `promptProject` non-null for project-external mode. |
| `PromptConfigParser` | Reads raw bytes (≤8192), validates UTF-8, rejects BOM with data after it, rejects NUL, parses `KEY=VALUE` lines (supports `#` comments, strips CRLF), validates 6 known keys only. Returns `PromptConfig` or throws `PromptConfigInvalidException` with line number. |
| `PromptConfigValidator` | Shared, Spring-independent predicate methods: `isValidGitLabProjectRef(String)`, `isValidRef(String)`, `isValidPath(String)`, `validateNoSelfReference(String projectId)`. Used by both parser (for project-ref) and resolution (for corporate project). |

**Parsing rules (spec §2):**
- Max 8192 bytes (before decoding). Streams with bounded reader.
- Strict UTF-8. Single BOM at position 0 allowed.
- Allowed line endings: LF, CRLF.
- Reject NUL byte anywhere → `PROMPT_CONFIG_INVALID`.
- Skip empty lines and lines where first non-whitespace char is `#`.
- Split on first `=` only. Strip surrounding whitespace.
- Inline `#` comments: only after a whitespace-delimited `#` (not mid-value).
- No quotes, no `export`, no interpolation, no escaping, no line continuation.
- Exactly 6 known keys (case-sensitive): `PROMPT_PROJECT`, `PROMPT_REF`, `PROMPT_SYSTEM_PATH`, `PROMPT_REVIEW_RULES_PATH`, `PROMPT_ARCHITECTURE_PATH`, `PROMPT_CODE_RULES_PATH`.
- Each key appears at most once. Duplicate → `PROMPT_CONFIG_INVALID` at line N.
- Unknown key → `PROMPT_CONFIG_INVALID` at line N.
- `PROMPT_PROJECT` + at least one path key required. If only `PROMPT_PROJECT` present with no paths → invalid.
- Empty file (no key=value lines) → `PROMPT_CONFIG_INVALID`.
- Empty value (e.g., `PROMPT_PROJECT=`) → `PROMPT_CONFIG_INVALID`.

**Validation rules:**
- `PROMPT_PROJECT`: positive numeric GitLab ID or `group/subgroup/project` path. Same regex as `GatewayProperties` corporate project check.
- `PROMPT_REF`: existing trusted format: `^[A-Za-z0-9._/-]{1,255}$`, no `..`, no `@`, no `:`, no scheme.
- Paths: `^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$`, ≤200 chars, no leading `/`, no `..`, no `\`, no `%`.
- Self-reference check: if `PROMPT_PROJECT` numeric ID matches reviewed project ID → reject.

### 2b. Resolution Priority

Per-section priority (applied independently to each of the 4 section kinds):

```
1. Explicit .env-rev path → fetch from external project (PROMPT_PROJECT) at resolved PROMPT_REF SHA
2. Local .airg-prompts/<name>.md → fetch from reviewed project's pinned default branch SHA
3. Corporate fallback (if no .env-rev AND no known local files exist) → gateway.prompt.corporate.*
```

**Resolution algorithm:**
1. Pin reviewed project's default branch + SHA (via `resolveDefaultBranch` + `resolveDefaultBranchCommitSha`).
2. Fetch `.env-rev` at pinned SHA. 404 = no config.
3. If `.env-rev` exists: validate fully **before** any external project access.
4. For each section key in `.env-rev`: fetch from external project at resolved ref SHA.
5. For keys NOT in `.env-rev`: check `.airg-prompts/<name>.md` at reviewed project's pinned SHA.
6. If NO `.env-rev` AND all 4 local files returned 404: fetch corporate fallback.
7. If `.env-rev` references a project but mandatory sections (system + review-rules) are absent → `PROMPT_REQUIRED_SECTION_MISSING` (422).
8. `SKIP_OPTIONAL` (spec §7): only auto-discovered local optional sections can be dropped. Explicitly `.env-rev` sections are never dropped.

**Exclusion rules:**
- `.ai-review/` directory: NEVER read for new Reviews.
- `gateway.prompt.project.overrides`: NEVER applied for new Reviews.
- Hidden files (`gitkeep`, README, etc.) are not prompt sections.
- Empty `.airg-prompts/` directory (all 4 files 404) behaves the same as no directory.

### 2c. GitLab MR Notification

| Component | Responsibility |
|---|---|
| `ReviewPromptNotification` (entity) | Row in `review_prompt_notifications` table: `id`, `dedupKey`, `reviewId` (nullable FK), `projectId`, `mergeRequestId`, `headSha`, `type` (START/ERROR), `body`, `status` (PENDING/SENDING/UNCERTAIN/SENT/SUPERSEDED), `attemptCount`, `nextAttemptAt`, `leaseOwner`, `leaseExpiresAt`, `gitLabNoteId`, `createdAt`, `confirmedAt`, `lastErrorCode`. |
| `ReviewPromptNotificationRepository` | JPA repository with `findByStatusAndNextAttemptAtLessThanEqual()`, `findForUpdateSkipLocked()`, `countByReviewId()`, CRUD. |
| `PromptNotificationService` | Writes START (in `persistNewReview` tx), ERROR (separate tx), manages lease, triggers delivery. |
| `GitLabClient.createMergedNote()` | New method: POST `/projects/{id}/merge_requests/{iid}/notes` → returns note ID. |
| `GitLabClient.listMergedNotes()` | New method: GET `/projects/{id}/merge_requests/{iid}/notes?per_page=20` → returns list of (id, author, body). |

**START notification:**
- Written in the SAME transaction as `persistNewReview` (Review + chunks + jobs + sections + notification).
- Dedup key: `start/<reviewId>`.
- Race: losing tx rolls back. Repeated createReview for same reviewId/sections/retry → no duplicate notification.

**ERROR notification:**
- Written in a SEPARATE short transaction.
- Dedup key: SHA-256 of canonical (projectId, mergeRequestId, headSha, errorCode, sorted section types, config fingerprint).
- `ON CONFLICT DO NOTHING` for idempotency.
- Verification before writing: project/IID/head are valid (trust GitLab). If verification unavailable → still write as PENDING (check again before delivery).
- If MR is closed or head changed → do NOT write notification.

**Delivery mechanism:**
- Triggered after commit via existing `ScheduledJobs` + `PublishRetryService` pattern.
- Low-latency: async executor starts delivery after commit; periodic sweep is fallback.
- Lease: `FOR UPDATE SKIP LOCKED` → set `status=SENDING`, `leaseOwner=<processId>`, `leaseExpiresAt=<now+30s>`.
- HTTP call outside transaction. On completion, update row only by matching `leaseOwner`.
- Lease duration must cover HTTP timeout with margin.

**Status flow:**
```
PENDING → SENDING → UNCERTAIN → (retry) → SENDING → ...
                       ↓
                    SENT (noteId recorded)
                       ↓
                    SUPERSEDED (if review head changes)
```

**Uncertain handling:**
- After uncertain or expired lease, first check MR note history.
- If found → mark SENT. If not found → retry.
- Author check: verify both the bot's auth marker and numeric bot user ID. Use the publish account's ID from GitLab API (not username).
- For 429: respect Retry-After header.
- For 401/403: log operator-visible error, keep retrying.

### 2d. GitLabPublisher Barrier

- In `GitLabPublisher.publishReview`: after checking `COMPLETED` and before iterating comments, check if START notification for this `reviewId` is `SENT`.
- If not `SENT` → defer all publication, including `PUBLISHED` status transition with zero comments.
- Existing Reviews without START continue with old logic.
- Notifications do NOT consume comment rate limit or increase `commentCount`.
- Before sending: cancel SUPERSEDED notifications for `CANCELLED/OBSOLETE` reviews or changed heads.
- For `COMPLETED` with changed head: use existing obsolescence procedure, exclude eternal repeat.
- For `FAILED` after acceptance: allowed to send summary without claiming successful completion.

## 3. Data Model (Flyway V8)

### 3a. New Migration: V8__prompt_notifications.sql

```sql
CREATE TABLE review_prompt_notifications (
    id                BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    dedup_key         VARCHAR(64)  NOT NULL UNIQUE,          -- start/<reviewId> or SHA-256 of ERROR canonical
    review_id         BIGINT,                                 -- null for ERROR before review creation
    project_id        BIGINT       NOT NULL,
    merge_request_iid BIGINT       NOT NULL,
    head_sha          VARCHAR(64)  NOT NULL,
    type              VARCHAR(16)  NOT NULL
        CONSTRAINT chk_notification_type CHECK (type IN ('START','ERROR')),
    body              TEXT         NOT NULL,                   -- safe, pre-rendered notification body
    status            VARCHAR(16)  NOT NULL DEFAULT 'PENDING'
        CONSTRAINT chk_notification_status CHECK (status IN
            ('PENDING','SENDING','UNCERTAIN','SENT','SUPERSEDED')),
    attempt_count     INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at   TIMESTAMPTZ,
    lease_owner       VARCHAR(128),                            -- process ID / worker identifier
    lease_expires_at  TIMESTAMPTZ,
    gitlab_note_id    BIGINT,                                  -- null until confirmed SENT
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    confirmed_at      TIMESTAMPTZ,
    last_error_code   VARCHAR(64),
    CONSTRAINT chk_start_has_review CHECK (type <> 'START' OR review_id IS NOT NULL),
    CONSTRAINT chk_error_no_review CHECK (type = 'ERROR' OR review_id IS NULL)
);

-- Partial unique index: one START per reviewId
CREATE UNIQUE INDEX ux_notification_start_review
    ON review_prompt_notifications (review_id)
    WHERE type = 'START';

-- Partial index: rows ready for processing (PENDING/UNCERTAIN with next_attempt_at ≤ now or NULL)
CREATE INDEX ix_notification_ready
    ON review_prompt_notifications (next_attempt_at, status)
    WHERE status IN ('PENDING', 'UNCERTAIN')
      AND (next_attempt_at IS NULL OR next_attempt_at <= now());

-- Grant: app DB user needs SELECT, INSERT, UPDATE on review_prompt_notifications + USAGE on sequence
```

### 3b. Entity and Repository

```java
// Entity: ReviewPromptNotification
@Entity
@Table(name = "review_prompt_notifications")
public class ReviewPromptNotification {
    @Id @GeneratedValue Long id;
    @Column(unique = true, length = 64) String dedupKey;
    Long reviewId;           // FK to reviews, nullable
    Long projectId;
    Long mergeRequestId;
    @Column(length = 64) String headSha;
    @Enumerated STRING String type;   // START | ERROR
    @Column(length = 5000) String body; // safe text, never raw prompts
    @Enumerated STRING String status;  // PENDING | SENDING | UNCERTAIN | SENT | SUPERSEDED
    int attemptCount;
    @Column(name = "next_attempt_at") Instant nextAttemptAt;
    @Column(name = "lease_owner", length = 128) String leaseOwner;
    @Column(name = "lease_expires_at") Instant leaseExpiresAt;
    @Column(name = "gitlab_note_id") Long gitLabNoteId;
    @Column(name = "created_at") Instant createdAt;
    @Column(name = "confirmed_at") Instant confirmedAt;
    @Column(name = "last_error_code", length = 64) String lastErrorCode;
}

// Repository methods
Optional<ReviewPromptNotification> findByDedupKey(String key);
List<ReviewPromptNotification> findByStatusAndNextAttemptAtLessThanEqual(Instant time, Pageable page);
ReviewPromptNotification findForUpdateSkipLocked(Long id, String leaseOwner, Instant expiresAt);
void markSent(Long id, String leaseOwner, Long gitLabNoteId);
void markSending(Long id, String leaseOwner, Instant expiresAt);
void markUncertain(Long id, String leaseOwner, String errorCode);
void markSuperseded(Long reviewId);  // for head change
int countByReviewId(Long reviewId);
```

## 4. Notification Service (`PromptNotificationService`)

### 4a. Writing START

- Called from within `ReviewService.persistNewReview` transaction, after all Review/chunks/sections are persisted.
- Creates row with `type=START`, `dedupKey="start/<reviewId>"`, `status=PENDING`.
- Sets `nextAttemptAt = now()` for immediate delivery.
- If transaction rolls back (duplicate reviewId → losing tx) → row is rolled back. Safe.

### 4b. Writing ERROR

- Called from a separate short transaction in `ReviewService` error path.
- Dedup key: SHA-256 of `(projectId, mergeRequestId, headSha, errorCode, sortedSectionTypes, configFingerprint)`.
- `ON CONFLICT DO NOTHING` — if same error already queued, do not duplicate.
- If MR verification fails (project/IID/head): still write as PENDING. Delivery handler checks MR before sending.
- If MR is closed: do not write.

### 4c. Delivery

- Triggered via existing `ScheduledJobs` + `PublishRetryService` pattern.
- Low-latency: async executor triggers delivery after commit; periodic sweep is fallback.
- Lease: `FOR UPDATE SKIP LOCKED` → `status=SENDING`, `leaseOwner=<pid>`, `leaseExpiresAt=<now+30s>`.
- HTTP outside transaction. On completion, update row only by matching `leaseOwner`.

### 4d. Body Templates

**START body** (rendered at creation time, safe text):
```
**AI Code Review · review #1842 · commit 28320ab2 · v3**

Prompt configuration selected for review.

| Section | Source | File |
|---|---|---|
| System | External GitLab | `Global/system_prompt.md` |
| Review Rules | External GitLab | `Global/ReviewRules.md` |
| Architecture | Current project | `.airg-prompts/architecture.md` |
| Code Rules | Not set | — |
```

- For corporate defaults: show "Project prompts not found. Corporate system prompt and review rules used."
- For NONE mode (manager disabled): show "Built-in Worker template, no prompt config."
- For ERROR: show error reason and action (e.g., "Review not started. Review rules missing. Add `.airg-prompts/review-rules.md` or set `PROMPT_REVIEW_RULES_PATH` in `.env-rev`.")

**Error handling:**
- Do NOT output: URLs, full external SHA, raw Markdown from repo, user mentions, prompt text.
- Only show: section name, source type (External/Current project), verified path.
- For `NONE` mode: mention built-in template without fake section composition.

## 5. Resolution Sequence (Updated)

```
1. Pin reviewed project's default branch name + SHA.
   All local file reads and .env-rev fetch happen at this SHA.

2. Fetch .env-rev at the pinned SHA.
   - 404 = no config → proceed to corporate fallback path.
   - Any other error → PromptSourceUnavailableException (502).
   - If found: validate fully BEFORE any external project access.

3. If .env-rev exists:
   a. Validate project reference (must not self-reference).
   b. Resolve external project + ref → commit SHA.
   c. For each explicit key in .env-rev: fetch from external project.
   d. For keys NOT in .env-rev: check local .airg-prompts/<name>.md at reviewed project's pinned SHA.

4. If no .env-rev:
   a. Check all 4 local .airg-prompts/<name>.md at reviewed project's pinned SHA.
   b. If all 4 returned 404: fetch corporate fallback (gateway.prompt.corporate.*).
   c. If any known local file existed (even empty or 404 that was checked): skip corporate.

5. Merge:
   - Each section: .env-rev path > local file > corporate fallback (if reached).
   - Check mandatory sections: system + review-rules must both be present.
   - If missing → PROMPT_REQUIRED_SECTION_MISSING (422).

6. Assemble:
   - Apply TextSanitizer to each section.
   - Add source notices for local/external project sections.
   - Wrap PROJECT_* sections in delimiters.
   - Estimate tokens (sections + preamble/trailer/delimiters).
   - If over budget: SKIP_OPTIONAL may drop locally found optional sections.
   - If still over budget → PROMPT_TOO_LARGE (422).

7. Persist:
   - ReviewPromptSection rows with source/project/path/ref/commit/status/hash/tokens.
   - ReviewPromptNotification START row (same tx as persistNewReview).
   - Prompt section audit event.
```

**GitLab call budget per resolution:**
- Local mode (no .env-rev, corporate fallback): ~7 calls (1 branch + 1 sha + 1 .env-rev + 4 local files + 1 corp ref + 2 corp files).
- External mode (.env-rev present): ~8-10 calls (1 branch + 1 sha + 1 .env-rev + 1 project metadata + 1 external sha + up to 4 external files).
- Never more than ~10 calls. No nested .env-rev reads.

## 6. Error Taxonomy (Extended)

| Exception | HTTP | Code | Trigger |
|---|---|---|---|
| `PromptConfigInvalidException` (NEW) | 422 | `PROMPT_CONFIG_INVALID` | `.env-rev` parsing failure: unknown key, duplicate, empty file, invalid project/ref/path |
| `PromptRequiredSectionMissingException` (NEW) | 422 | `PROMPT_REQUIRED_SECTION_MISSING` | After merge: mandatory system.md or review-rules.md absent |
| `PromptSourceUnavailableException` (existing) | 502 | `PROMPT_RESOLUTION_FAILED` | Network/timeout/5xx/401/403 on any resolution call |
| `PromptSourceMissingException` (existing) | 422 | `PROMPT_SOURCE_MISSING` | 404 on mandatory file with project+ref proven reachable |
| `PromptSourceInvalidException` (existing) | 422 | `PROMPT_SOURCE_INVALID` | File exceeds max-file-bytes, invalid UTF-8, NUL, empty content |
| `PromptTooLargeException` (existing) | 422 | `PROMPT_TOO_LARGE` | Assembled system prompt exceeds max-system-prompt-tokens |
| `PromptResolutionSaturatedException` (existing) | 503 | `PROMPT_RESOLUTION_SATURATED` | Concurrent resolution permits exhausted |
| `PromptSectionsMissingException` (existing) | — | `PROMPT_SECTIONS_MISSING` | Claim-time: REPO mode but zero CORPORATE_* rows |

**Response body rules:**
- Never echo: raw config values, tokens, stack traces, file contents, availability of foreign projects.
- Show: section name, error type, one-line action (e.g., "Add `.airg-prompts/review-rules.md` or set `PROMPT_REVIEW_RULES_PATH` in `.env-rev`").

## 7. `GitLabClient` Extension

```java
public interface GitLabClient {
    // Existing
    String postDiscussion(Long projectId, Long mergeRequestId, String body);

    // New: metadata + project info
    String resolveCommitSha(String projectRef, String ref);          // already exists
    Optional<String> fetchRawFile(String projectRef, String filePath, String commitSha, int maxBytes);  // already exists
    String resolveDefaultBranch(Long projectId);                     // already exists

    // New: .env-rev resolution
    String resolveProjectId(String projectRef);                      // GET /projects/{ref} → id (numeric)
    Optional<String> fetchRawFile(String projectRef, String filePath, String commitSha, int maxBytes, int maxRedirects);  // extended with redirect tracking

    // New: MR notes
    Optional<Long> createMergedNote(Long projectId, Long mergeRequestId, String body);  // POST /merge_requests/{iid}/notes
    List<MergedNote> listMergedNotes(Long projectId, Long mergeRequestId);  // GET /merge_requests/{iid}/notes
}

record MergedNote(Long id, String body, Author author) {}
record Author(Long id, String username, boolean bot);
```

**Implementation notes:**
- New `createMergedNote` uses the existing `gitLabRestClient` bean (same as `postDiscussion`).
- New `listMergedNotes` paginates with `per_page=20` to get all notes for author verification.
- Both use the same `GITLAB_TOKEN` (write-scoped) — not the read-only prompt token.
- `resolveProjectId` returns numeric ID for self-reference checking.

## 8. PromptMessageFormatter Extension

The formatter must also render notification bodies for the MR message.

- `renderNotificationStart(ReviewPromptSection[] sections, Review review)` → safe notification body text.
- `renderNotificationError(String errorCode, List<String> missingSections)` → error notification body text.
- Both are pure functions, no I/O, no template engine.

## 9. Transaction Ordering

```
ReviewService.createReview:
  ├─ [TX: persistNewReview]
  │   ├─ CREATE Review
  │   ├─ CREATE ReviewInput (immutable)
  │   ├─ CREATE ReviewChunks (if chunked)
  │   ├─ CREATE ReviewJobs (queue entries)
  │   ├─ CREATE ReviewPromptSection rows (4 max, with provenance)
  │   └─ CREATE ReviewPromptNotification (START) ← same tx, idempotent by reviewId
  └─ END TX (commit → triggers async notification delivery)

  If resolution fails (before persistNewReview):
  ├─ Write ERROR notification in separate short TX
  ├─ Delete notification if MR verification fails during delivery
  └─ Return HTTP 422/502 to CI
```

**Barrier in GitLabPublisher:**
```
GitLabPublisher.publishReview:
  ├─ Verify COMPLETED
  ├─ Check START notification for reviewId:
  │   ├─ If SENT → proceed to comment publication
  │   └─ If not SENT → defer: keep RUNNING, schedule retry, do NOT set PUBLISHED
  ├─ Publish all review comments
  ├─ If no comments AND START SENT → set PUBLISHED
  └─ If not START SENT → keep RUNNING (barrier not cleared)
```

## 10. Configuration Changes

### 10a. GatewayProperties additions

```yaml
gateway:
  prompt:
    # ... existing ...
    env-rev:
      max-bytes: 8192           # raw byte limit for .env-rev fetch
    notifications:
      lease-duration-seconds: 30  # lease TTL for delivery
      initial-delay-seconds: 1    # async delivery delay after commit
      retry:
        max-delay-seconds: 900      # 15 minutes max retry delay
        base-interval-seconds: 2    # exponential backoff base
```

### 10b. New error exceptions

```java
// PROMPT_CONFIG_INVALID (422)
public class PromptConfigInvalidException extends RuntimeException {
    public PromptConfigInvalidException(String message) { super(message); }
}

// PROMPT_REQUIRED_SECTION_MISSING (422)
public class PromptRequiredSectionMissingException extends RuntimeException {
    public PromptRequiredSectionMissingException(String message) { super(message); }
}
```

### 10c. GlobalExceptionHandler additions

```java
@ExceptionHandler(PromptConfigInvalidException.class)
public ResponseEntity<ErrorResponse> handlePromptConfigInvalid(PromptConfigInvalidException ex) {
    return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
            .body(new ErrorResponse("PROMPT_CONFIG_INVALID", ex.getMessage()));
}

@ExceptionHandler(PromptRequiredSectionMissingException.class)
public ResponseEntity<ErrorResponse> handlePromptRequiredSectionMissing(PromptRequiredSectionMissingException ex) {
    return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
            .body(new ErrorResponse("PROMPT_REQUIRED_SECTION_MISSING", ex.getMessage()));
}
```

## 11. Integration Points

### 11a. ReviewService.createReview

```java
public CreateReviewResponse createReview(CreateReviewRequest request) {
    // 1. Dedup check (existing)
    // 2. Diff size validation (existing)
    // 3. [NEW] Prompt resolution:
    //    a. Pin default branch + SHA
    //    b. Fetch .env-rev → validate
    //    c. Resolve sections (external > local > corporate)
    //    d. Assemble, sanitize, estimate tokens
    //    e. Validate mandatory sections
    //    f. If budget exceeded → SKIP_OPTIONAL or 422
    // 4. persistNewReview (with notification)
}
```

### 11b. ScheduledJobs

Existing scheduler gains notification handling:
```java
@Scheduled(fixedDelay = 5000)  // every 5 seconds
public void processPromptNotifications() {
    // 1. Fetch ready notifications (PENDING/UNCERTAIN, next_attempt_at <= now)
    // 2. Acquire lease (FOR UPDATE SKIP LOCKED)
    // 3. Deliver via GitLabClient
    // 4. Update status (SENT/UNCERTAIN/SUPERSEDED)
}
```

### 11c. PublishRetryService

Existing retry service extended to handle notification delivery retries alongside comment publication.

## 12. Testing Strategy

### Unit tests (no GitLab I/O)
- `PromptConfigParserTest`: valid/invalid files, BOM, NUL, comments, CRLF, line limits, known/unknown keys, empty file, too large.
- `PromptConfigValidatorTest`: project ref format, ref format, path format, self-reference detection.
- `PromptMessageFormatterTest`: notification body rendering for START/ERROR, NONE mode, corporate defaults.

### Integration tests (with HTTP stubs / embedded Postgres)
- `PromptSourceResolverTest`: resolution priority matrix (16 external × 16 local × 4 scenarios).
- `PromptNotificationServiceTest`: START/ERROR writing, dedup, lease acquisition, status transitions.
- `GitLabPublisherTest`: barrier behavior — review stays RUNNING until START is SENT.

### Error matrix (spec §7)
- T01–T22: all 22 scenarios from the spec.
- Publication/recovery: race conditions, lost commits, bot auth, MR state changes.


