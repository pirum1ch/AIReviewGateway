package com.review.gateway.service;

import com.review.gateway.exception.PromptConfigInvalidException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PromptConfigStrictDecodingTest {
    private final PromptConfigParser parser = new PromptConfigParser();

    @Test
    void rejectsMalformedUtf8EvenInComments() {
        byte[] prefix = "PROMPT_PROJECT=42\nPROMPT_SYSTEM_PATH=system.md\n#".getBytes(StandardCharsets.UTF_8);
        byte[] bytes = java.util.Arrays.copyOf(prefix, prefix.length + 1);
        bytes[bytes.length - 1] = (byte) 0xff;
        assertThatThrownBy(() -> parser.parse(bytes)).isInstanceOf(PromptConfigInvalidException.class);
    }

    @Test
    void rejectsCommentOnlyAndProjectOnlyManifests() {
        for (String value : new String[]{"# empty", "PROMPT_PROJECT=42"}) {
            assertThatThrownBy(() -> parser.parse(value.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(PromptConfigInvalidException.class);
        }
    }

    @Test
    void rejectsControlCharactersInComments() {
        assertThatThrownBy(() -> parser.parse("# hidden\u0000".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(PromptConfigInvalidException.class);
    }
}
