package com.review.gateway.model.enums;

/**
 * B3 (Prompt Model Layers): the type of a {@link com.review.gateway.model.ReviewPromptNotification}.
 *
 * <p>START — review has started, prompt configuration selected (sent once after prompt resolution).
 * ERROR — prompt resolution failed with a recoverable error (sent when resolution cannot proceed).
 */
public enum NotificationType {
    START,
    ERROR;
}
