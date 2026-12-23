package com.review.gateway.service;

import com.review.gateway.config.GatewayProperties;
import com.review.gateway.exception.PromptRequiredSectionMissingException;
import com.review.gateway.model.enums.PromptSectionKind;
import com.review.gateway.model.enums.PromptSectionStatus;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PromptResolutionMatrixTest {
    private static final String[] FILES = {"system.md", "review-rules.md", "architecture.md", "code-rules.md"};
    private static final String[] KEYS = {"PROMPT_SYSTEM_PATH", "PROMPT_REVIEW_RULES_PATH",
            "PROMPT_ARCHITECTURE_PATH", "PROMPT_CODE_RULES_PATH"};
    private static final PromptSectionKind[] KINDS = {PromptSectionKind.CORPORATE_BASE,
            PromptSectionKind.CORPORATE_REVIEW_RULES, PromptSectionKind.PROJECT_ARCHITECTURE,
            PromptSectionKind.PROJECT_CODE_RULES};
    private static final String LOCAL_SHA = "a".repeat(40);
    private static final String EXTERNAL_SHA = "b".repeat(40);
    private static final String CORPORATE_SHA = "c".repeat(40);

    static Stream<Integer> combinations() {
        return IntStream.range(0, 256).boxed();
    }

    @ParameterizedTest(name = "source combination {0}")
    @MethodSource("combinations")
    void selectsExternalThenLocalAndUsesCorporateOnlyForEmptyProject(int combination) {
        int external = combination >>> 4;
        int local = combination & 15;
        var properties = new GatewayProperties();
        properties.getPrompt().setEnabled(true);
        properties.getPrompt().getCorporate().setProject("platform/defaults");
        properties.getPrompt().getCorporate().setRef("main");
        properties.getPrompt().getCorporate().setBasePromptPath("base.md");
        properties.getPrompt().getCorporate().setReviewRulesPath("rules.md");
        var gitLab = mock(GitLabClient.class);
        when(gitLab.resolveDefaultBranch("1042")).thenReturn("main");
        when(gitLab.resolveDefaultBranchCommitSha("1042", "main")).thenReturn(LOCAL_SHA);
        when(gitLab.resolveProjectId("private/prompts")).thenReturn(77L);
        when(gitLab.resolveCommitSha("77", "release")).thenReturn(EXTERNAL_SHA);
        when(gitLab.resolveCommitSha("private/prompts", "release")).thenReturn(EXTERNAL_SHA);
        when(gitLab.resolveCommitSha("platform/defaults", "main")).thenReturn(CORPORATE_SHA);
        StringBuilder config = new StringBuilder("PROMPT_PROJECT=private/prompts\nPROMPT_REF=release\n");
        for (int i = 0; i < 4; i++) {
            if ((external & (1 << i)) != 0) {
                config.append(KEYS[i]).append("=external/").append(FILES[i]).append('\n');
            }
        }
        when(gitLab.fetchRawFile(anyString(), anyString(), anyString(), anyInt())).thenAnswer(call -> {
            String project = call.getArgument(0);
            String path = call.getArgument(1);
            String sha = call.getArgument(2);
            if (path.equals(".env-rev")) {
                assertThat(project).isEqualTo("1042");
                assertThat(sha).isEqualTo(LOCAL_SHA);
                return external == 0 ? Optional.empty() : Optional.of(config.toString());
            }
            if (project.equals("platform/defaults")) {
                assertThat(external | local).isZero();
                return Optional.of("Corporate " + path);
            }
            for (int i = 0; i < 4; i++) {
                if (path.equals("external/" + FILES[i])) {
                    assertThat(sha).isEqualTo(EXTERNAL_SHA);
                    return Optional.of("External " + FILES[i]);
                }
                if (path.equals(".airg-prompts/" + FILES[i])) {
                    assertThat(external & (1 << i)).isZero();
                    assertThat(sha).isEqualTo(LOCAL_SHA);
                    return (local & (1 << i)) == 0 ? Optional.empty() : Optional.of("Local " + FILES[i]);
                }
            }
            throw new AssertionError("Unexpected prompt path " + path);
        });
        var manager = new PromptManager(properties, gitLab, new PromptSourceResolver(properties),
                new PromptAssembler(properties, new DiffSizeValidator(properties)), new TextSanitizer());
        int union = external | local;
        if (union != 0 && (union & 3) != 3) {
            assertThatThrownBy(() -> manager.resolve(1042L))
                    .isInstanceOf(PromptRequiredSectionMissingException.class);
            return;
        }
        var result = manager.resolve(1042L);
        for (int i = 0; i < 4; i++) {
            final int index = i;
            var present = result.sections().stream()
                    .filter(section -> section.kind() == KINDS[index] && section.status() == PromptSectionStatus.PRESENT)
                    .findFirst();
            boolean expected = union == 0 ? i < 2 : (union & (1 << i)) != 0;
            assertThat(present.isPresent()).isEqualTo(expected);
            if (expected) {
                String prefix = union == 0 ? "Corporate " : (external & (1 << i)) != 0 ? "External " : "Local ";
                assertThat(present.orElseThrow().content()).contains(prefix);
            }
        }
        if (union != 0) {
            verify(gitLab, never()).resolveCommitSha(eq("platform/defaults"), anyString());
        }
        verify(gitLab).resolveDefaultBranchCommitSha("1042", "main");
    }
}
