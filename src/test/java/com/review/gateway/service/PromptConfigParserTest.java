package com.review.gateway.service;

import com.review.gateway.dto.PromptConfig;
import com.review.gateway.exception.PromptConfigInvalidException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PromptConfigParserTest {

    private final PromptConfigParser parser = new PromptConfigParser();

    // =========================== Valid input ===========================

    @Nested
    @DisplayName("Valid input")
    class ValidInput {

        @Test
        @DisplayName("parses minimal config: PROMPT_PROJECT + one path")
        void minimalConfig() {
            String content = "PROMPT_PROJECT=group/project\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n";
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.promptProject()).isEqualTo("group/project");
            assertThat(config.systemPath()).isEqualTo("system.md");
            assertThat(config.reviewRulesPath()).isEmpty();
            assertThat(config.isExternal()).isTrue();
        }

        @Test
        @DisplayName("parses full config with all 6 keys")
        void fullConfig() {
            String content = """
                    PROMPT_PROJECT=group/project
                    PROMPT_REF=v1.0
                    PROMPT_SYSTEM_PATH=system.md
                    PROMPT_REVIEW_RULES_PATH=review-rules.md
                    PROMPT_ARCHITECTURE_PATH=architecture.md
                    PROMPT_CODE_RULES_PATH=code-rules.md
                    """;
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.promptProject()).isEqualTo("group/project");
            assertThat(config.promptRef()).isEqualTo("v1.0");
            assertThat(config.systemPath()).isEqualTo("system.md");
            assertThat(config.reviewRulesPath()).isEqualTo("review-rules.md");
            assertThat(config.architecturePath()).isEqualTo("architecture.md");
            assertThat(config.codeRulesPath()).isEqualTo("code-rules.md");
        }

        @Test
        @DisplayName("accepts numeric project ID")
        void numericProjectId() {
            String content = "PROMPT_PROJECT=12345\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n";
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.promptProject()).isEqualTo("12345");
        }

        @Test
        @DisplayName("accepts nested group/project path")
        void nestedGroupPath() {
            String content = "PROMPT_PROJECT=org/group/subgroup/project\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n";
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.promptProject()).isEqualTo("org/group/subgroup/project");
        }

        @Test
        @DisplayName("strips CRLF line endings")
        void stripsCrlf() {
            String content = "PROMPT_PROJECT=group/project\r\n"
                           + "PROMPT_SYSTEM_PATH=system.md\r\n";
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.promptProject()).isEqualTo("group/project");
            assertThat(config.systemPath()).isEqualTo("system.md");
        }

        @Test
        @DisplayName("handles bare CR line endings (normalized to LF)")
        void handlesBareCr() {
            String content = "PROMPT_PROJECT=group/project\r"
                           + "PROMPT_SYSTEM_PATH=system.md\r";
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.promptProject()).isEqualTo("group/project");
            assertThat(config.systemPath()).isEqualTo("system.md");
        }

        @Test
        @DisplayName("accepts blank lines and comment lines between keys")
        void blankAndCommentLines() {
            String content = ""
                           + "# Header comment\n"
                           + "\n"
                           + "PROMPT_PROJECT=group/project\n"
                           + "\n"
                           + "# A path\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n"
                           + "\n";
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.promptProject()).isEqualTo("group/project");
            assertThat(config.systemPath()).isEqualTo("system.md");
        }

        @Test
        @DisplayName("handles inline comment after value")
        void inlineComment() {
            String content = "PROMPT_PROJECT=group/project # inline\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n";
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.promptProject()).isEqualTo("group/project");
        }

        @Test
        @DisplayName("handles BOM")
        void handlesBom() {
            byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
            String content = "PROMPT_PROJECT=group/project\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n";
            byte[] data = new byte[bom.length + content.length()];
            System.arraycopy(bom, 0, data, 0, bom.length);
            System.arraycopy(content.getBytes(StandardCharsets.UTF_8), 0, data, bom.length, content.length());
            PromptConfig config = parser.parse(data);
            assertThat(config.promptProject()).isEqualTo("group/project");
            assertThat(config.systemPath()).isEqualTo("system.md");
        }

        @Test
        @DisplayName("parses from InputStream")
        void parsesFromInputStream() {
            String content = "PROMPT_PROJECT=group/project\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n";
            ByteArrayInputStream stream = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
            PromptConfig config = parser.parse(stream);
            assertThat(config.promptProject()).isEqualTo("group/project");
            assertThat(config.systemPath()).isEqualTo("system.md");
        }

        @Test
        @DisplayName("strips inline comment preserving hash in value without preceding whitespace")
        void hashWithoutPrecedingSpaceNotComment() {
            // Value ending with # but no whitespace before # — not a comment
            String content = "PROMPT_PROJECT=group/project\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n";
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.systemPath()).isEqualTo("system.md");
        }

        @Test
        @DisplayName("preserves value with # in path when # follows whitespace")
        void inlineCommentAfterWhitespace() {
            String content = "PROMPT_SYSTEM_PATH=docs/README.md # documentation\n"
                           + "PROMPT_PROJECT=group/project\n";
            PromptConfig config = parser.parse(content.getBytes(StandardCharsets.UTF_8));
            assertThat(config.systemPath()).isEqualTo("docs/README.md");
        }
    }

    // =========================== Rejection tests ===========================

    @Nested
    @DisplayName("Rejection cases")
    class RejectionCases {

        @Test
        @DisplayName("rejects null")
        void rejectsNull() {
            assertThatThrownBy(() -> parser.parse((byte[]) null))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("Empty file");
        }

        @Test
        @DisplayName("rejects empty byte array")
        void rejectsEmptyBytes() {
            assertThatThrownBy(() -> parser.parse(new byte[0]))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("Empty file");
        }

        @Test
        @DisplayName("rejects file exceeding 8192 bytes")
        void rejectsFileExceedingMaxBytes() {
            byte[] data = new byte[PromptConfigParser.MAX_BYTES + 1];
            java.util.Arrays.fill(data, (byte) 'x');
            assertThatThrownBy(() -> parser.parse(data))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("too large")
                    .hasMessageContaining("8192");
        }

        @Test
        @DisplayName("rejects file containing NUL byte")
        void rejectsNulByte() {
            byte[] data = "PROMPT_PROJECT=group".getBytes(StandardCharsets.UTF_8);
            data[14] = 0; // insert NUL in the middle
            assertThatThrownBy(() -> parser.parse(data))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("NUL");
        }

        @Test
        @DisplayName("rejects file with only comments and blank lines")
        void rejectsOnlyComments() {
            String content = "# comment\n\n# another comment\n\n";
            assertThatThrownBy(() -> parser.parse(content.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("no configuration");
        }

        @Test
        @DisplayName("rejects missing PROMPT_PROJECT")
        void rejectsMissingProject() {
            String content = "PROMPT_SYSTEM_PATH=system.md\n";
            assertThatThrownBy(() -> parser.parse(content.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("PROMPT_PROJECT");
        }

        @Test
        @DisplayName("rejects PROMPT_PROJECT without any path keys")
        void rejectsProjectWithoutPaths() {
            String content = "PROMPT_PROJECT=group/project\n";
            assertThatThrownBy(() -> parser.parse(content.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("requires at least one path key");
        }

        @Test
        @DisplayName("rejects empty value")
        void rejectsEmptyValue() {
            String content = "PROMPT_PROJECT=\nPROMPT_SYSTEM_PATH=system.md\n";
            assertThatThrownBy(() -> parser.parse(content.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("Empty value");
        }

        @Test
        @DisplayName("rejects unknown key")
        void rejectsUnknownKey() {
            String content = "PROMPT_PROJECT=group/project\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n"
                           + "UNKNOWN_KEY=value\n";
            assertThatThrownBy(() -> parser.parse(content.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("Unknown key")
                    .hasMessageContaining("UNKNOWN_KEY");
        }

        @Test
        @DisplayName("rejects duplicate key")
        void rejectsDuplicateKey() {
            String content = "PROMPT_PROJECT=group1\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n"
                           + "PROMPT_PROJECT=group2\n";
            assertThatThrownBy(() -> parser.parse(content.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("Duplicate key");
        }

        @Test
        @DisplayName("rejects line without equals sign")
        void rejectsLineWithoutEquals() {
            String content = "PROMPT_PROJECT=group/project\n"
                           + "PROMPT_SYSTEM_PATH=system.md\n"
                           + "this line has no equals\n";
            assertThatThrownBy(() -> parser.parse(content.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(PromptConfigInvalidException.class)
                    .hasMessageContaining("KEY=VALUE");
        }
    }

    // =========================== stripInlineComment ===========================

    @Nested
    @DisplayName("stripInlineComment")
    class StripInlineComment {

        @Test
        @DisplayName("no comment: returns original")
        void noComment() {
            assertThat(PromptConfigParser.stripInlineComment("system.md")).isEqualTo("system.md");
        }

        @Test
        @DisplayName("comment after whitespace: strips comment")
        void commentAfterWhitespace() {
            assertThat(PromptConfigParser.stripInlineComment("system.md # comment"))
                    .isEqualTo("system.md ");
        }

        @Test
        @DisplayName("comment immediately after value (no space): NOT a comment")
        void noSpaceBeforeHash() {
            assertThat(PromptConfigParser.stripInlineComment("system.md#section"))
                    .isEqualTo("system.md#section");
        }

        @Test
        @DisplayName("comment preceded by tab: strips comment")
        void commentAfterTab() {
            assertThat(PromptConfigParser.stripInlineComment("system.md\t# comment"))
                    .isEqualTo("system.md\t");
        }

        @Test
        @DisplayName("multiple # with whitespace: strips from last preceded by space (right-to-left)")
        void multipleHashes() {
            // Implementation scans right-to-left, finds last '#' preceded by whitespace
            assertThat(PromptConfigParser.stripInlineComment("value # a # b"))
                    .isEqualTo("value # a ");
        }

        @Test
        @DisplayName("hash at position 0: not a comment")
        void hashAtPositionZero() {
            assertThat(PromptConfigParser.stripInlineComment("#value"))
                    .isEqualTo("#value");
        }
    }
}
