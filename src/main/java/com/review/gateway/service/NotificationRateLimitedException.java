package com.review.gateway.service;

/** Internal safe transport signal; does not retain GitLab response text. */
public final class NotificationRateLimitedException extends RuntimeException {
    private final long retryAfterSeconds;
    public NotificationRateLimitedException(long seconds) {
        super("GitLab notification rate limited");
        retryAfterSeconds = Math.max(1, Math.min(900, seconds));
    }
    public long retryAfterSeconds() { return retryAfterSeconds; }
}
