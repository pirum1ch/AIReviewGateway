CREATE TABLE review_prompt_notifications (
    id                          BIGSERIAL PRIMARY KEY,
    review_id                   BIGINT REFERENCES reviews(id),                          -- FK to reviews, nullable (ERROR path may lack review)
    project_id                  BIGINT NOT NULL,
    merge_request_id            BIGINT NOT NULL,
    head_sha                    VARCHAR(64) NOT NULL,
    type                        VARCHAR(16) NOT NULL
                                    CHECK (type IN ('START','ERROR')),
    body                        TEXT NOT NULL,                   -- safe notification text, never raw prompts
    dedup_key                   VARCHAR(64) NOT NULL,            -- "start/<reviewId>" or SHA256(error fingerprint)
    status                      VARCHAR(20) NOT NULL DEFAULT 'PENDING'
                                    CHECK (status IN ('PENDING','SENDING','UNCERTAIN','SENT','SUPERSEDED')),
    attempt_count               INT NOT NULL DEFAULT 0,
    next_attempt_at             TIMESTAMPTZ,                     -- when the next delivery attempt is eligible
    lease_owner                 VARCHAR(128),                    -- hostname/pid of the delivery worker holding the lease
    lease_expires_at            TIMESTAMPTZ,                     -- lease TTL (usually 30s)
    gitlab_note_id              BIGINT,                          -- server-assigned note id after successful delivery
    created_at                  TIMESTAMPTZ NOT NULL DEFAULT now(),
    confirmed_at                TIMESTAMPTZ,                     -- when delivery confirmed stable
    last_error_code             VARCHAR(64)                      -- last failure code (e.g., "RATE_LIMITED", "FORBIDDEN")
,
    CONSTRAINT ck_notification_review CHECK ((type = 'START' AND review_id IS NOT NULL) OR (type = 'ERROR' AND review_id IS NULL))
);

-- Unique deduplication: only one active notification per review/type
CREATE UNIQUE INDEX ux_review_prompt_notifications_dedup
    ON review_prompt_notifications (dedup_key);
CREATE UNIQUE INDEX ux_notification_start_review ON review_prompt_notifications(review_id) WHERE type = 'START';

-- Lookup by review
CREATE INDEX ix_review_prompt_notifications_review
    ON review_prompt_notifications (review_id);

-- Delivery worker: fetch ready notifications, ordered by creation time
CREATE INDEX ix_review_prompt_notifications_delivery
    ON review_prompt_notifications (status, next_attempt_at)
    WHERE status IN ('PENDING', 'UNCERTAIN');
