package com.review.gateway.service;

/** Only provenance metadata is rendered; prompt content and exception messages are never exposed. */
final class PromptNotificationText {
    private PromptNotificationText() {}
    static String start(PromptManager.PromptResolution resolution) {
        return start(resolution, null);
    }
    static String start(PromptManager.PromptResolution resolution, Long reviewedProjectId) {
        StringBuilder text = new StringBuilder("Review prompt sources: ").append(resolution.sourceMode()).append("\n");
        if (resolution.mode() == com.review.gateway.model.enums.PromptBundleMode.NONE) {
            return text.append("Prompt Manager is disabled; the Worker default system template is used.").toString();
        }
        if ("DEFAULT".equals(resolution.sourceMode())) text.append("Project prompts were not found; Gateway default system and review rules are used.\n");
        for (var section : resolution.sections()) {
            text.append("- ").append(section.kind()).append(": ").append(section.status());
            if (section.status() == com.review.gateway.model.enums.PromptSectionStatus.PRESENT) {
                if ("DEFAULT".equals(resolution.sourceMode())) text.append("; Gateway default");
                else text.append(reviewedProjectId != null && reviewedProjectId.toString().equals(section.sourceProject())
                        ? "; current project: " : "; external GitLab: ").append(safe(section.sourcePath()));
            }
            text.append("\n");
        }
        if (resolution.degraded()) text.append("Optional local context was skipped; required instructions and review rules remain in use.\n");
        return text.toString();
    }
    private static String safe(String value) {
        if (value == null) return "unknown";
        StringBuilder out = new StringBuilder();
        value.codePoints().limit(256).forEach(c -> {
            if (Character.isLetterOrDigit(c) || c == '/' || c == '-' || c == '_' || c == '.') out.appendCodePoint(c);
            else out.append("&#").append(c).append(';');
        });
        return out.toString();
    }
    static String errorCode(RuntimeException failure) {
        return switch (failure.getClass().getSimpleName()) {
            case "PromptConfigInvalidException" -> "PROMPT_CONFIG_INVALID";
            case "PromptRequiredSectionMissingException" -> "PROMPT_REQUIRED_SECTION_MISSING";
            case "PromptSourceInvalidException" -> "PROMPT_SOURCE_INVALID";
            case "PromptSourceMissingException" -> "PROMPT_SOURCE_MISSING";
            case "PromptSourceUnavailableException" -> "PROMPT_SOURCE_UNAVAILABLE";
            case "PromptTooLargeException" -> "PROMPT_TOO_LARGE";
            case "PromptResolutionSaturatedException" -> "PROMPT_RESOLUTION_SATURATED";
            default -> null;
        };
    }

    static String error(String code) {
        String action = switch (code) {
            case "PROMPT_REQUIRED_SECTION_MISSING" -> "Provide both system instructions and review rules using .airg-prompts/system.md and .airg-prompts/review-rules.md or PROMPT_SYSTEM_PATH and PROMPT_REVIEW_RULES_PATH in .env-rev.";
            case "PROMPT_CONFIG_INVALID" -> "Correct the keys, project, ref and file paths in .env-rev.";
            case "PROMPT_SOURCE_MISSING", "PROMPT_SOURCE_INVALID" -> "Check the configured prompt files; explicit external paths must exist and contain valid nonempty text.";
            case "PROMPT_TOO_LARGE" -> "Reduce prompt size to fit the Gateway prompt budget.";
            default -> "Prompt sources are temporarily unavailable. Retry the review after access is restored.";
        };
        return "Review was not started. " + code + ". " + action;
    }
}
