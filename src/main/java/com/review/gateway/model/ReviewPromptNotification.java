package com.review.gateway.model;

import com.review.gateway.model.enums.NotificationStatus;
import com.review.gateway.model.enums.NotificationType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;

/**
 * B3 (Prompt Model Layers): async notification delivery queue for GitLab MR updates.
 *
 * <p>Each row represents one notification (START or ERROR) that needs to be delivered to GitLab.
 * Delivery is handled asynchronously by {@code PromptNotificationService} via a scheduled job
 * that uses {@code FOR UPDATE SKIP LOCKED} for lease-based concurrency control.
 *
 * <p>The {@code dedup_key} column prevents duplicate notifications for the same review/type.
 * When a new review is created for the same MR, existing PENDING/UNCERTAIN notifications are
 * superseded (marked SUPERSEDED) by {@code markSuperseded(reviewId)}.
 *
 * <p>ponytail: no retention/purge job for SENT notifications yet — they accumulate as audit trail.
 * At ~2 notifications × 30 MR/day = ~60 rows/year per project, this is negligible. Add purge
 * once volume warrants it.
 */
@Entity
@Table(name = "review_prompt_notifications")
public class ReviewPromptNotification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "review_id")
    private Long reviewId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "merge_request_id", nullable = false)
    private Long mergeRequestId;

    @Column(name = "head_sha", nullable = false, length = 64)
    private String headSha;

    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, length = 16)
    private NotificationType type;

    @Column(name = "body", nullable = false, columnDefinition = "TEXT")
    private String body;

    @Column(name = "dedup_key", nullable = false, length = 64)
    private String dedupKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private NotificationStatus status;

    @Column(name = "attempt_count", nullable = false)
    private Integer attemptCount;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "lease_owner", length = 128)
    private String leaseOwner;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "gitlab_note_id")
    private Long gitLabNoteId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    @Column(name = "last_error_code", length = 64)
    private String lastErrorCode;

    /** Required by JPA. */
    protected ReviewPromptNotification() {
    }

    public ReviewPromptNotification(Long reviewId, Long projectId, Long mergeRequestId,
                                    String headSha, NotificationType type, String body,
                                    String dedupKey, NotificationStatus status) {
        this.reviewId = reviewId;
        this.projectId = Objects.requireNonNull(projectId, "projectId");
        this.mergeRequestId = Objects.requireNonNull(mergeRequestId, "mergeRequestId");
        this.headSha = Objects.requireNonNull(headSha, "headSha");
        this.type = Objects.requireNonNull(type, "type");
        this.body = Objects.requireNonNull(body, "body");
        this.dedupKey = Objects.requireNonNull(dedupKey, "dedupKey");
        this.status = Objects.requireNonNull(status, "status");
        this.attemptCount = 0;
        this.nextAttemptAt = Instant.now();  // immediately eligible
    }

    @PrePersist
    void onCreate() {
        if (this.createdAt == null) {
            this.createdAt = Instant.now();
        }
    }

    public Long getId() {
        return id;
    }

    public Long getReviewId() {
        return reviewId;
    }

    public void setReviewId(Long reviewId) {
        this.reviewId = reviewId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getMergeRequestId() {
        return mergeRequestId;
    }

    public String getHeadSha() {
        return headSha;
    }

    public NotificationType getType() {
        return type;
    }

    public String getBody() {
        return body;
    }

    public String getDedupKey() {
        return dedupKey;
    }

    public NotificationStatus getStatus() {
        return status;
    }

    public void setStatus(NotificationStatus status) {
        this.status = status;
    }

    public Integer getAttemptCount() {
        return attemptCount;
    }

    public void incrementAttemptCount() {
        this.attemptCount = (this.attemptCount == null ? 0 : this.attemptCount) + 1;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public void setNextAttemptAt(Instant nextAttemptAt) {
        this.nextAttemptAt = nextAttemptAt;
    }

    public String getLeaseOwner() {
        return leaseOwner;
    }

    public void setLeaseOwner(String leaseOwner) {
        this.leaseOwner = leaseOwner;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public void setLeaseExpiresAt(Instant leaseExpiresAt) {
        this.leaseExpiresAt = leaseExpiresAt;
    }

    public Long getGitLabNoteId() {
        return gitLabNoteId;
    }

    public void setGitLabNoteId(Long gitLabNoteId) {
        this.gitLabNoteId = gitLabNoteId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getConfirmedAt() {
        return confirmedAt;
    }

    public void setConfirmedAt(Instant confirmedAt) {
        this.confirmedAt = confirmedAt;
    }

    public String getLastErrorCode() {
        return lastErrorCode;
    }

    public void setLastErrorCode(String lastErrorCode) {
        this.lastErrorCode = lastErrorCode;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ReviewPromptNotification other)) {
            return false;
        }
        return id != null && id.equals(other.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "ReviewPromptNotification[id=" + id + ", type=" + type + ", status=" + status
                + ", dedupKey=" + dedupKey + ", reviewId=" + reviewId + ", headSha=<masked>" + "]";
    }
}
