package com.review.gateway.service;

import com.review.gateway.config.GatewayProperties;
import com.review.gateway.model.ReviewPromptNotification;
import com.review.gateway.model.enums.*;
import com.review.gateway.repository.ReviewPromptNotificationRepository;
import com.review.gateway.repository.ReviewRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** Durable first-comment outbox. All HTTP is outside the short claim/confirmation transactions. */
@Service
public class PromptNotificationService {
    private static final Logger log = LoggerFactory.getLogger(PromptNotificationService.class);
    private final ReviewPromptNotificationRepository repository;
    private final ReviewRepository reviews;
    private final GitLabClient gitlab;
    private final GatewayProperties properties;
    private final JdbcTemplate jdbc;
    private final TaskScheduler scheduler;
    private final TransactionTemplate transaction;
    private final java.util.concurrent.atomic.AtomicBoolean delivering = new java.util.concurrent.atomic.AtomicBoolean();

    public PromptNotificationService(ReviewPromptNotificationRepository repository, ReviewRepository reviews,
            GitLabClient gitlab, GatewayProperties properties, JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager, TaskScheduler scheduler) {
        this.repository = repository;
        this.reviews = reviews;
        this.gitlab = gitlab;
        this.properties = properties;
        this.jdbc = jdbc;
        this.scheduler = scheduler;
        transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
    }

    /** Called inside the same transaction that persists the review and its immutable snapshots. */
    public void writeStart(Long reviewId, Long projectId, Long mr, String head, String body) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("START requires the review creation transaction");
        }
        insert(reviewId, projectId, mr, head, "START", sha256("start/" + reviewId), body);
        jdbc.update("""
            UPDATE review_prompt_notifications SET status='SUPERSEDED', lease_owner=NULL, lease_expires_at=NULL
            WHERE project_id=? AND merge_request_id=? AND head_sha=? AND type='ERROR'
              AND status IN ('PENDING','UNCERTAIN','SENDING')
            """, projectId, mr, head);
        scheduleAfterCommit();
    }

    /** A rejection has no review transaction; persist its notification independently. */
    public void writeError(Long projectId, Long mr, String head, String code, String fingerprint, String body) {
        // A known changed/closed MR must never enqueue a stale diagnostic. Unverified heads
        // remain pending for delivery-time verification, preserving the original CI error.
        try {
            var currentHead = gitlab.fetchNotificationHead(projectId, mr);
            if (currentHead.isPresent() && !currentHead.get().equals(head)) return;
        } catch (RuntimeException unavailable) {
            log.debug("Error notification head verification deferred");
        }
        transaction.executeWithoutResult(status -> {
            insert(null, projectId, mr, head, "ERROR",
                    sha256("error/" + projectId + "/" + mr + "/" + head + "/" + code + "/" + fingerprint + "/" + sha256(body)), body);
            scheduleAfterCommit();
        });
    }

    private void insert(Long reviewId, Long project, Long mr, String head, String type, String key, String body) {
        jdbc.update("""
            INSERT INTO review_prompt_notifications(review_id,project_id,merge_request_id,head_sha,type,body,dedup_key,next_attempt_at)
            VALUES (?,?,?,?,?,?,?,now()) ON CONFLICT (dedup_key) DO NOTHING
            """, reviewId, project, mr, head, type, body + "\n\n" + marker(key), key);
    }

    private void scheduleAfterCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try { scheduler.schedule(PromptNotificationService.this::deliverPending, Instant.now()); }
                catch (RuntimeException unavailable) { log.warn("Notification fast delivery deferred to scheduler"); }
            }
        });
    }

    public boolean startConfirmed(Long reviewId) {
        return repository.countUnconfirmedStart(reviewId) == 0;
    }

    public boolean startSuperseded(Long reviewId) {
        return repository.countSupersededStart(reviewId) > 0;
    }

    @Scheduled(fixedDelayString = "#{@gatewayProperties.scheduler.publishRetryInterval.toMillis()}")
    public void deliverPending() {
        if (!delivering.compareAndSet(false, true)) return;
        try {
            // Claim one at a time: later rows never expire while earlier HTTP calls are running.
            for (int i = 0; i < properties.getNotification().getMaxBatchSize(); i++) {
                Claimed claimed = transaction.execute(status -> claim());
                if (claimed == null) return;
                deliver(claimed);
            }
        } catch (RuntimeException failure) {
            log.warn("Prompt notification tick deferred: {}", failure.getClass().getSimpleName());
        } finally {
            delivering.set(false);
        }
    }

    private Claimed claim() {
        Instant now = Instant.now();
        var rows = repository.claimable(now, 1);
        if (rows.isEmpty()) return null;
        var row = rows.getFirst();
        boolean reconcile = row.getStatus() != NotificationStatus.PENDING;
        row.setStatus(NotificationStatus.SENDING);
        row.setLeaseOwner(UUID.randomUUID().toString());
        row.setLeaseExpiresAt(now.plus(properties.getNotification().getLeaseDuration()));
        row.incrementAttemptCount();
        return new Claimed(row, row.getLeaseOwner(), reconcile);
    }

    private void deliver(Claimed claimed) {
        var row = claimed.row();
        try {
            if (superseded(row)) {
                finish(claimed, NotificationStatus.SUPERSEDED, null, null);
                return;
            }
            // Use the WRITE credential for identity and head reads: webhook credentials are optional.
            var head = gitlab.fetchNotificationHead(row.getProjectId(), row.getMergeRequestId());
            if (head.isEmpty()) { finish(claimed, NotificationStatus.UNCERTAIN, null, "MR_UNVERIFIED"); return; }
            if (!head.get().equals(row.getHeadSha())) {
                finish(claimed, NotificationStatus.SUPERSEDED, null, null); return;
            }
            if (claimed.reconcile()) {
                var author = gitlab.currentWriteUserId();
                var notes = gitlab.listMergedNotes(row.getProjectId(), row.getMergeRequestId());
                if (author.isEmpty() || notes.isEmpty()) {
                    finish(claimed, NotificationStatus.UNCERTAIN, null, "RECONCILIATION_UNAVAILABLE"); return;
                }
                var existing = notes.get().stream().filter(n -> n.author() != null
                        && author.get().equals(n.author().id()) && n.body() != null
                        && n.body().contains(marker(row.getDedupKey()))).findFirst();
                if (existing.isPresent()) {
                    finish(claimed, NotificationStatus.SENT, existing.get().id(), null); return;
                }
            }
            // Recheck ownership immediately before write; expired owners may reconcile but cannot post.
            if (claimed.reconcile()) {
                var latest = gitlab.fetchNotificationHead(row.getProjectId(), row.getMergeRequestId());
                if (latest.isEmpty()) { finish(claimed, NotificationStatus.UNCERTAIN, null, "MR_UNVERIFIED"); return; }
                if (!latest.get().equals(row.getHeadSha())) {
                    finish(claimed, NotificationStatus.SUPERSEDED, null, null); return;
                }
            }
            if (superseded(row) || !renewLeaseForWrite(claimed)) return;
            var note = gitlab.createMergedNote(row.getProjectId(), row.getMergeRequestId(), row.getBody());
            finish(claimed, note.isPresent() ? NotificationStatus.SENT : NotificationStatus.UNCERTAIN,
                    note.orElse(null), note.isPresent() ? null : "DELIVERY_UNCERTAIN");
        } catch (NotificationRateLimitedException limited) {
            finish(claimed, NotificationStatus.UNCERTAIN, null, "RATE_LIMITED", Duration.ofSeconds(limited.retryAfterSeconds()));
        } catch (RuntimeException failure) {
            finish(claimed, NotificationStatus.UNCERTAIN, null, "DELIVERY_UNAVAILABLE");
        }
    }

    private boolean superseded(ReviewPromptNotification row) {
        if (row.getReviewId() != null) {
            return reviews.findById(row.getReviewId()).map(r -> r.getStatus() == ReviewStatus.OBSOLETE
                    || r.getStatus() == ReviewStatus.CANCELLED).orElse(true);
        }
        return reviews.findByProjectIdAndMergeRequestIdAndHeadShaAndStatusIn(row.getProjectId(),
                row.getMergeRequestId(), row.getHeadSha(), List.of(ReviewStatus.NEW, ReviewStatus.QUEUED,
                ReviewStatus.RUNNING, ReviewStatus.COMPLETED, ReviewStatus.PUBLISHED)).isPresent();
    }

    private boolean renewLeaseForWrite(Claimed claimed) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            var current = repository.lockById(claimed.row().getId());
            if (current.isEmpty()) return false;
            var row = current.get();
            Instant now = Instant.now();
            if (row.getStatus() != NotificationStatus.SENDING
                    || !claimed.token().equals(row.getLeaseOwner())
                    || row.getLeaseExpiresAt() == null || !row.getLeaseExpiresAt().isAfter(now)
                    || superseded(row)) return false;
            row.setLeaseExpiresAt(now.plus(properties.getNotification().getLeaseDuration()));
            return true;
        }));
    }

    private void finish(Claimed claimed, NotificationStatus result, Long noteId, String error) {
        finish(claimed, result, noteId, error, Duration.ZERO);
    }

    private void finish(Claimed claimed, NotificationStatus result, Long noteId, String error, Duration retryAfter) {
        transaction.executeWithoutResult(status -> repository.lockById(claimed.row().getId()).ifPresent(row -> {
            if (row.getStatus() != NotificationStatus.SENDING || !claimed.token().equals(row.getLeaseOwner()) || !row.getLeaseExpiresAt().isAfter(Instant.now())) return;
            row.setStatus(result);
            row.setLeaseOwner(null);
            row.setLeaseExpiresAt(null);
            row.setLastErrorCode(error);
            if (result == NotificationStatus.SENT) {
                row.setGitLabNoteId(noteId);
                row.setConfirmedAt(Instant.now());
            } else if (result == NotificationStatus.UNCERTAIN) {
                row.setNextAttemptAt(Instant.now().plus(calculateBackoff(row.getAttemptCount(),
                        properties.getNotification().getInitialBackoff()).compareTo(retryAfter) >= 0
                        ? calculateBackoff(row.getAttemptCount(), properties.getNotification().getInitialBackoff()) : retryAfter));
            }
        }));
    }

    static Duration calculateBackoff(int attempt, Duration initial) {
        long base = Math.max(1000, Math.min(initial.toMillis(), 900000));
        return Duration.ofMillis(Math.min(900000, base * (1L << Math.min(20, Math.max(0, attempt - 1)))));
    }

    static String marker(String key) { return "<!-- airg-prompt-notification:" + key + " -->"; }
    static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private record Claimed(ReviewPromptNotification row, String token, boolean reconcile) {}
}
