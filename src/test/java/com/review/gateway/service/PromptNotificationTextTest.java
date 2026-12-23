package com.review.gateway.service;

import com.review.gateway.model.enums.PromptBundleMode;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class PromptNotificationTextTest {
    @Test void disabledManagerReportsEmbeddedTemplate() {
        assertThat(PromptNotificationText.start(PromptManager.PromptResolution.none()))
                .contains("Worker default system template").doesNotContain("project=");
    }

    @Test void defaultModeExplicitlyWarnsAboutMissingProjectPrompts() {
        var resolution = new PromptManager.PromptResolution(PromptBundleMode.REPO, List.of(),
                0, false, List.of(), List.of(), "DEFAULT");
        assertThat(PromptNotificationText.start(resolution))
                .contains("Project prompts were not found", "default system and review rules");
    }

    @Test void missingMandatoryPairHasActionableSafeDiagnostic() {
        assertThat(PromptNotificationText.error("PROMPT_REQUIRED_SECTION_MISSING"))
                .contains("Review was not started", ".airg-prompts/system.md",
                        ".airg-prompts/review-rules.md", "PROMPT_SYSTEM_PATH", "PROMPT_REVIEW_RULES_PATH");
    }
}
