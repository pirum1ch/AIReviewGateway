package com.review.gateway.service;

import com.review.gateway.dto.PromptConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B1 (Prompt Model Layers): unit tests for {@link PromptConfigValidator}.
 * <p>
 * Pure unit tests — no I/O, no Spring context.
 */
class PromptConfigValidatorTest {

    // =========================== validateProjectRef ===========================

    @Nested
    @DisplayName("validateProjectRef")
    class ValidateProjectRef {

        @Test
        @DisplayName("validates positive numeric ID")
        void numericId() {
            assertThat(PromptConfigValidator.validateProjectRef("1")).isNull();
            assertThat(PromptConfigValidator.validateProjectRef("123456")).isNull();
        }

        @Test
        @DisplayName("rejects numeric ID zero")
        void rejectsZeroId() {
            assertThat(PromptConfigValidator.validateProjectRef("0"))
                    .isEqualTo("project ID must be between 1 and 2147483647: 0");
        }

        @Test
        @DisplayName("rejects negative numeric ID")
        void rejectsNegativeId() {
            assertThat(PromptConfigValidator.validateProjectRef("-1"))
                    .isEqualTo("project reference must not start with '-'");
        }

        @Test
        @DisplayName("validates group/subgroup/project path")
        void pathFormat() {
            assertThat(PromptConfigValidator.validateProjectRef("group/project")).isNull();
            assertThat(PromptConfigValidator.validateProjectRef("a/b/c")).isNull();
            assertThat(PromptConfigValidator.validateProjectRef("org/micro/org/project-name")).isNull();
            assertThat(PromptConfigValidator.validateProjectRef("group.with.dots/project_name")).isNull();
        }

        @Test
        @DisplayName("rejects empty project ref")
        void rejectsEmpty() {
            assertThat(PromptConfigValidator.validateProjectRef(""))
                    .isEqualTo("project reference must not be empty");
        }

        @Test
        @DisplayName("rejects null")
        void rejectsNull() {
            assertThat(PromptConfigValidator.validateProjectRef(null))
                    .isEqualTo("project reference must not be empty");
        }

        @Test
        @DisplayName("rejects path with double slash")
        void rejectsDoubleSlash() {
            assertThat(PromptConfigValidator.validateProjectRef("group//project"))
                    .isEqualTo("project reference must not contain '//'");
        }

        @Test
        @DisplayName("rejects path with @")
        void rejectsAtSign() {
            assertThat(PromptConfigValidator.validateProjectRef("group@project"))
                    .isEqualTo("project reference must not contain '@'");
        }
    }

    // =========================== validateRef ===========================

    @Nested
    @DisplayName("validateRef")
    class ValidateRef {

        @Test
        @DisplayName("accepts simple branch name")
        void simpleBranch() {
            assertThat(PromptConfigValidator.validateRef("main")).isNull();
            assertThat(PromptConfigValidator.validateRef("develop")).isNull();
        }

        @Test
        @DisplayName("accepts full SHA")
        void fullSha() {
            assertThat(PromptConfigValidator.validateRef("a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0"))
                    .isNull();
        }

        @Test
        @DisplayName("accepts tag with slashes")
        void tagWithSlashes() {
            assertThat(PromptConfigValidator.validateRef("v1.0.0")).isNull();
            assertThat(PromptConfigValidator.validateRef("release/2024.01"))
                    .isNull();
        }

        @Test
        @DisplayName("accepts empty ref (use default branch)")
        void emptyRefAllowed() {
            assertThat(PromptConfigValidator.validateRef("")).isNull();
        }

        @Test
        @DisplayName("rejects null")
        void rejectsNull() {
            assertThat(PromptConfigValidator.validateRef(null)).isEqualTo("ref must not be null");
        }

        @Test
        @DisplayName("rejects ref with ..")
        void rejectsDotsDots() {
            assertThat(PromptConfigValidator.validateRef("v1..0"))
                    .isEqualTo("ref must not contain '..'");
        }

        @Test
        @DisplayName("rejects ref with @")
        void rejectsAtSign() {
            assertThat(PromptConfigValidator.validateRef("ref@commit"))
                    .isEqualTo("ref must not contain '@'");
        }

        @Test
        @DisplayName("rejects ref with colon")
        void rejectsColon() {
            assertThat(PromptConfigValidator.validateRef("ref:commit"))
                    .isEqualTo("ref must not contain ':'");
        }

        @Test
        @DisplayName("rejects ref starting with http")
        void rejectsUrl() {
            assertThat(PromptConfigValidator.validateRef("https://example.com"))
                    .isEqualTo("ref must not be a URL");
        }

        @Test
        @DisplayName("rejects ref exceeding 255 characters")
        void rejectsTooLong() {
            assertThat(PromptConfigValidator.validateRef("a".repeat(256)))
                    .isEqualTo("ref must be at most 255 characters (got 256)");
        }

        @Test
        @DisplayName("rejects ref with invalid characters")
        void rejectsInvalidChars() {
            assertThat(PromptConfigValidator.validateRef("ref/name with spaces"))
                    .isEqualTo("ref contains invalid characters: ref/name with spaces");
            assertThat(PromptConfigValidator.validateRef("ref/name#tag"))
                    .isEqualTo("ref contains invalid characters: ref/name#tag");
        }
    }

    // =========================== validatePath ===========================

    @Nested
    @DisplayName("validatePath")
    class ValidatePath {

        @Test
        @DisplayName("accepts simple file name")
        void simpleFileName() {
            assertThat(PromptConfigValidator.validatePath("system.md")).isNull();
            assertThat(PromptConfigValidator.validatePath("review-rules.md")).isNull();
        }

        @Test
        @DisplayName("accepts path with segments")
        void pathWithSegments() {
            assertThat(PromptConfigValidator.validatePath("docs/system.md")).isNull();
            assertThat(PromptConfigValidator.validatePath("prompt/corporate/system.md"))
                    .isNull();
        }

        @Test
        @DisplayName("accepts path with hyphens and underscores")
        void specialCharacters() {
            assertThat(PromptConfigValidator.validatePath("my-system_prompt.md"))
                    .isNull();
        }

        @Test
        @DisplayName("rejects null")
        void rejectsNull() {
            assertThat(PromptConfigValidator.validatePath(null))
                    .isEqualTo("path must not be empty");
        }

        @Test
        @DisplayName("rejects empty string")
        void rejectsEmpty() {
            assertThat(PromptConfigValidator.validatePath(""))
                    .isEqualTo("path must not be empty");
        }

        @Test
        @DisplayName("rejects path starting with slash")
        void rejectsLeadingSlash() {
            assertThat(PromptConfigValidator.validatePath("/system.md"))
                    .isEqualTo("path must not start with '/'");
        }

        @Test
        @DisplayName("rejects path with backslash")
        void rejectsBackslash() {
            assertThat(PromptConfigValidator.validatePath("docs\\system.md"))
                    .isEqualTo("path must not contain backslash");
        }

        @Test
        @DisplayName("rejects path with percent-encoding")
        void rejectsPercent() {
            assertThat(PromptConfigValidator.validatePath("system%20.md"))
                    .isEqualTo("path must not contain URL-encoding (%)");
        }

        @Test
        @DisplayName("rejects path with double slash")
        void rejectsDoubleSlash() {
            assertThat(PromptConfigValidator.validatePath("docs//system.md"))
                    .isEqualTo("path must not contain empty segments (no '//')");
        }

        @Test
        @DisplayName("rejects path with . segment")
        void rejectsDotSegment() {
            assertThat(PromptConfigValidator.validatePath("./system.md"))
                    .isEqualTo("path must not contain '.' or '..' segments");
            assertThat(PromptConfigValidator.validatePath("docs/./system.md"))
                    .isEqualTo("path must not contain '.' or '..' segments");
        }

        @Test
        @DisplayName("rejects path with .. segment")
        void rejectsDotDotSegment() {
            assertThat(PromptConfigValidator.validatePath("docs/../system.md"))
                    .isEqualTo("path must not contain '.' or '..' segments");
        }

        @Test
        @DisplayName("rejects path exceeding 200 characters")
        void rejectsTooLong() {
            assertThat(PromptConfigValidator.validatePath("a".repeat(201)))
                    .isEqualTo("path must be at most 200 characters (got 201)");
        }

        @Test
        @DisplayName("rejects path starting with hyphen")
        void rejectsLeadingHyphen() {
            assertThat(PromptConfigValidator.validatePath("-system.md"))
                    .isEqualTo("path must not start with '-'");
        }
    }

    // =========================== validateNoSelfReference ===========================

    @Nested
    @DisplayName("validateNoSelfReference")
    class ValidateNoSelfReference {

        @Test
        @DisplayName("rejects self-reference by numeric ID")
        void rejectsNumericSelfReference() {
            assertThat(PromptConfigValidator.validateNoSelfReference("12345", "12345"))
                    .isEqualTo("PROMPT_PROJECT must not reference the same project being reviewed (ID 12345)");
        }

        @Test
        @DisplayName("accepts different numeric IDs")
        void acceptsDifferentIds() {
            assertThat(PromptConfigValidator.validateNoSelfReference("12345", "67890")).isNull();
        }

        @Test
        @DisplayName("accepts path-based project ref (no self-reference check)")
        void acceptsPathProjectRef() {
            assertThat(PromptConfigValidator.validateNoSelfReference("group/project", "12345")).isNull();
        }

        @Test
        @DisplayName("accepts null reviewed project ID")
        void nullReviewedId() {
            assertThat(PromptConfigValidator.validateNoSelfReference("12345", null)).isNull();
            assertThat(PromptConfigValidator.validateNoSelfReference("12345", "")).isNull();
        }
    }

    // =========================== validateAll ===========================

    @Nested
    @DisplayName("validateAll")
    class ValidateAll {

        @Test
        @DisplayName("returns null for fully valid config")
        void validConfig() {
            PromptConfig config = new PromptConfig(
                    "group/project", "v1.0",
                    "system.md", "review-rules.md",
                    "architecture.md", "code-rules.md"
            );
            assertThat(PromptConfigValidator.validateAll(config, "99999")).isNull();
        }

        @Test
        @DisplayName("returns first error found")
        void returnsFirstError() {
            PromptConfig config = new PromptConfig(
                    "", "v1.0",
                    "system.md", "review-rules.md",
                    "", ""
            );
            String err = PromptConfigValidator.validateAll(config, "99999");
            assertThat(err).isNotNull();
            assertThat(err).contains("project reference must not be empty");
        }
    }
}
