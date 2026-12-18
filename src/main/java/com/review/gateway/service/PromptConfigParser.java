package com.review.gateway.service;

import com.review.gateway.dto.PromptConfig;
import com.review.gateway.exception.PromptConfigInvalidException;
import java.io.InputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;
import java.util.LinkedHashMap;
import java.util.Set;

/** Parses the bounded, non-executable project prompt manifest. */
public class PromptConfigParser {
    public static final int MAX_BYTES = 8192;
    private static final Set<String> KEYS = Set.of("PROMPT_PROJECT", "PROMPT_REF", "PROMPT_SYSTEM_PATH",
            "PROMPT_REVIEW_RULES_PATH", "PROMPT_ARCHITECTURE_PATH", "PROMPT_CODE_RULES_PATH");

    public PromptConfig parse(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new PromptConfigInvalidException("Configuration size is invalid");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalid) {
            throw new PromptConfigInvalidException("Configuration is not valid UTF-8");
        }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        var values = new LinkedHashMap<String, String>();
        String[] lines = text.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.codePoints().anyMatch(c -> (Character.isISOControl(c) && c != '\t')
                    || Character.getType(c) == Character.FORMAT)) {
                throw new PromptConfigInvalidException("Forbidden configuration character", i + 1);
            }
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int separator = line.indexOf('=');
            if (separator <= 0) throw new PromptConfigInvalidException("Expected KEY=VALUE", i + 1);
            String key = line.substring(0, separator).strip();
            String value = line.substring(separator + 1).replaceFirst("\\s+#.*$", "").strip();
            if (!KEYS.contains(key)) throw new PromptConfigInvalidException("Unknown configuration key", i + 1);
            if (values.containsKey(key)) throw new PromptConfigInvalidException("Duplicate configuration key", i + 1);
            if (value.isEmpty()) throw new PromptConfigInvalidException("Empty configuration value", i + 1);
            String error = key.equals("PROMPT_PROJECT") ? PromptConfigValidator.validateProjectRef(value)
                    : key.equals("PROMPT_REF") ? PromptConfigValidator.validateRef(value)
                    : PromptConfigValidator.validatePath(value);
            if (error != null) throw new PromptConfigInvalidException(error, i + 1);
            values.put(key, value);
        }
        if (!values.containsKey("PROMPT_PROJECT") || values.keySet().stream().noneMatch(k -> k.endsWith("_PATH"))) {
            throw new PromptConfigInvalidException("Project and at least one prompt path are required");
        }
        return new PromptConfig(values.get("PROMPT_PROJECT"), values.getOrDefault("PROMPT_REF", ""),
                values.getOrDefault("PROMPT_SYSTEM_PATH", ""), values.getOrDefault("PROMPT_REVIEW_RULES_PATH", ""),
                values.getOrDefault("PROMPT_ARCHITECTURE_PATH", ""), values.getOrDefault("PROMPT_CODE_RULES_PATH", ""));
    }

    public PromptConfig parse(InputStream stream) {
        try (stream) {
            return parse(stream.readNBytes(MAX_BYTES + 1));
        } catch (IOException failure) {
            throw new PromptConfigInvalidException("Could not read configuration");
        }
    }
    static String stripInlineComment(String value) {
        return value.replaceFirst("\\s+#.*$", "").strip();
    }
}
