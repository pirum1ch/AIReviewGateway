package com.review.gateway.exception;

import java.util.List;

/**
 * B1 (Prompt Model Layers): thrown when, after resolution and merging of all prompt sources
 * (external `.env-rev`, local `.airg-prompts/`, corporate fallback), one or both mandatory sections
 * — `CORPORATE_BASE` (system) and `CORPORATE_REVIEW_RULES` (review rules) — are absent. Maps to
 * {@code HTTP 422 PROMPT_REQUIRED_SECTION_MISSING} at the controller layer. The message lists the
 * missing section kinds so the caller can produce a targeted error notification.
 */
public class PromptRequiredSectionMissingException extends RuntimeException {

    /** Ordered list of missing mandatory section kinds (always contains at least one of CORPORATE_BASE, CORPORATE_REVIEW_RULES). */
    private final List<String> missingSections;

    public PromptRequiredSectionMissingException(String message, List<String> missingSections) {
        super(message);
        this.missingSections = List.copyOf(missingSections);
    }

    public List<String> getMissingSections() {
        return missingSections;
    }
}
