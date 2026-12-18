package com.review.gateway.model.enums;

/**
 * B3 (Prompt Model Layers): delivery status of a {@link com.review.gateway.model.ReviewPromptNotification}.
 *
 * <p>PENDING — ready for delivery, not yet leased.
 * SENDING — leased by a delivery worker (FOR UPDATE SKIP LOCKED acquired).
 * UNCERTAIN — delivery response unclear (timeout/429); retry with author verification.
 * SENT — delivery confirmed (GitLab note ID recorded).
 * SUPERSEDED — replaced (e.g., new review for same MR supersersedes old notification).
 */
public enum NotificationStatus {
    PENDING,
    SENDING,
    UNCERTAIN,
    SENT,
    SUPERSEDED;
}
