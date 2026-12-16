package com.review.gateway.service;

import com.review.gateway.dto.PromptConfig;
import com.review.gateway.exception.PromptConfigInvalidException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * B1 (Prompt Model Layers): parses the raw bytes of a `.env-rev` file into an immutable
 * {@link PromptConfig}.
 *
 * <p>Parsing rules (spec §2):
 * <ul>
 *   <li>Max 8192 bytes (before decoding). Enforced by the caller via {@code maxBytes} parameter.</li>
 *   <li>Strict UTF-8. Single BOM at position 0 allowed, but data after BOM must also be UTF-8.</li>
 *   <li>Allowed line endings: LF, CRLF.</li>
 *   <li>Reject NUL byte anywhere → {@code PROMPT_CONFIG_INVALID}.</li>
 *   <li>Skip empty lines and lines where first non-whitespace char is {@code #}.</li>
 *   <li>Split on first {@code =} only. Strip surrounding whitespace from key and value.</li>
 *   <li>Inline {@code #} comments: only after a whitespace-delimited {@code #} (not mid-value).</li>
 *   <li>No quotes, no {@code export}, no interpolation, no escaping, no line continuation.</li>
 *   <li>Exactly 6 known keys (case-sensitive): {@code PROMPT_PROJECT}, {@code PROMPT_REF},
 *       {@code PROMPT_SYSTEM_PATH}, {@code PROMPT_REVIEW_RULES_PATH},
 *       {@code PROMPT_ARCHITECTURE_PATH}, {@code PROMPT_CODE_RULES_PATH}.</li>
 *   <li>Each key appears at most once. Duplicate → error at line N.</li>
 *   <li>Unknown key → error at line N.</li>
 *   <li>{@code PROMPT_PROJECT} + at least one path key required.
 *       If only {@code PROMPT_PROJECT} with no paths → invalid.</li>
 *   <li>Empty file (no key=value lines) → {@code PROMPT_CONFIG_INVALID}.</li>
 * </ul>
 *
 * <p>This class is stateless and thread-safe. All validation is done at parse time; the caller
 * must invoke {@link PromptConfigValidator} methods for format-level checks (project ref, ref
 * name, path format, self-reference).
 */
public class PromptConfigParser {

    /** Maximum allowed raw byte size for .env-rev (spec §2, line 51). */
    public static final int MAX_BYTES = 8192;

    /** UTF-8 BOM: EF BB BF. */
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    /** Known keys in declaration order. */
    private static final String KEY_PROJECT = "PROMPT_PROJECT";
    private static final String KEY_REF = "PROMPT_REF";
    private static final String KEY_SYSTEM_PATH = "PROMPT_SYSTEM_PATH";
    private static final String KEY_REVIEW_RULES_PATH = "PROMPT_REVIEW_RULES_PATH";
    private static final String KEY_ARCHITECTURE_PATH = "PROMPT_ARCHITECTURE_PATH";
    private static final String KEY_CODE_RULES_PATH = "PROMPT_CODE_RULES_PATH";

    /** All known keys in a Set for O(1) lookup. */
    private static final java.util.Set<String> KNOWN_KEYS = java.util.Set.of(
            KEY_PROJECT, KEY_REF, KEY_SYSTEM_PATH, KEY_REVIEW_RULES_PATH,
            KEY_ARCHITECTURE_PATH, KEY_CODE_RULES_PATH
    );

    /**
     * Parses the raw bytes of a `.env-rev` file into a {@link PromptConfig}.
     *
     * @param rawBytes the raw bytes read from the `.env-rev` file (must be ≤ 8192 bytes)
     * @return a validated {@link PromptConfig}
     * @throws PromptConfigInvalidException if the file fails any validation rule
     */
    public PromptConfig parse(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new PromptConfigInvalidException("Empty file: no configuration found");
        }

        // 1. Reject if exceeds max bytes
        if (rawBytes.length > MAX_BYTES) {
            throw new PromptConfigInvalidException(
                    "File too large: " + rawBytes.length + " bytes (max " + MAX_BYTES + ")", 0);
        }

        // 2. Check for NUL byte (must reject before decoding)
        if (hasNulByte(rawBytes)) {
            throw new PromptConfigInvalidException(
                    "File contains NUL byte which is not allowed", 0);
        }

        // 3. Handle BOM
        byte[] data = rawBytes;
        if (rawBytes.length >= 3 && isUtf8Bom(rawBytes)) {
            data = new byte[rawBytes.length - 3];
            System.arraycopy(rawBytes, 3, data, 0, rawBytes.length - 3);
        }

        // 4. Decode to UTF-8 (will throw if invalid UTF-8)
        String content;
        try {
            content = new String(data, StandardCharsets.UTF_8);
            // Force re-decode to catch invalid UTF-8
            new String(data, StandardCharsets.UTF_8).codePoints();
        } catch (Exception e) {
            throw new PromptConfigInvalidException(
                    "File is not valid UTF-8", 0);
        }

        // 5. Parse lines
        return parseContent(content);
    }

    /**
     * Internal: parse the UTF-8 decoded content string.
     */
    private PromptConfig parseContent(String content) {
        // Normalize all line endings to LF (\n) — handles CRLF, bare CR, LF
        content = content.replace("\r\n", "\n").replace("\r", "\n");
        String project = null;
        String ref = null;
        String systemPath = null;
        String reviewRulesPath = null;
        String architecturePath = null;
        String codeRulesPath = null;
        boolean projectSet = false;
        boolean refSet = false;
        boolean systemPathSet = false;
        boolean reviewRulesPathSet = false;
        boolean architecturePathSet = false;
        boolean codeRulesPathSet = false;
        int lineCount = 0;
        int keyValueCount = 0;
        int lineNum = 0;

        // Use a line-by-line approach — handle LF, CRLF, and bare CR
        int start = 0;
        while (start < content.length()) {
            int end = content.indexOf('\n', start);
            if (end == -1) {
                end = content.length();
            }

            // Strip trailing CR (CRLF or bare CR)
            int lineEnd = end;
            while (lineEnd > start && content.charAt(lineEnd - 1) == '\r') {
                lineEnd--;
            }

            lineNum++;
            lineCount++;
            String line = content.substring(start, lineEnd).trim();

            start = end + 1;

            // Skip empty lines
            if (line.isEmpty()) {
                continue;
            }

            // Skip comment lines (first non-whitespace is #)
            if (line.charAt(0) == '#') {
                continue;
            }

            // Parse KEY=VALUE
            int eqIdx = line.indexOf('=');
            if (eqIdx == -1) {
                // Line without '=' — not a valid key=value, but also not a comment or empty.
                // This could be a malformed line. Per spec, we should reject it.
                throw new PromptConfigInvalidException("Expected KEY=VALUE format, got: " + line, lineNum);
            }

            String key = line.substring(0, eqIdx).trim();
            String rawValue = line.substring(eqIdx + 1);

            // Handle inline comments: # only after whitespace
            String value = stripInlineComment(rawValue);
            value = value.trim();

            // Validate key
            if (!KNOWN_KEYS.contains(key)) {
                throw new PromptConfigInvalidException("Unknown key: " + key, lineNum);
            }

            // Check for duplicate keys
            boolean alreadySet = switch (key) {
                case KEY_PROJECT -> projectSet;
                case KEY_REF -> refSet;
                case KEY_SYSTEM_PATH -> systemPathSet;
                case KEY_REVIEW_RULES_PATH -> reviewRulesPathSet;
                case KEY_ARCHITECTURE_PATH -> architecturePathSet;
                case KEY_CODE_RULES_PATH -> codeRulesPathSet;
                default -> false;
            };
            if (alreadySet) {
                throw new PromptConfigInvalidException("Duplicate key: " + key, lineNum);
            }

            // Check for empty value
            if (value.isEmpty()) {
                throw new PromptConfigInvalidException("Empty value for key: " + key, lineNum);
            }

            // Assign value to field and mark as set
            switch (key) {
                case KEY_PROJECT -> { project = value; projectSet = true; }
                case KEY_REF -> { ref = value; refSet = true; }
                case KEY_SYSTEM_PATH -> { systemPath = value; systemPathSet = true; }
                case KEY_REVIEW_RULES_PATH -> { reviewRulesPath = value; reviewRulesPathSet = true; }
                case KEY_ARCHITECTURE_PATH -> { architecturePath = value; architecturePathSet = true; }
                case KEY_CODE_RULES_PATH -> { codeRulesPath = value; codeRulesPathSet = true; }
            }

            keyValueCount++;
        }

        // 6. Validate: at least one key=value pair
        if (keyValueCount == 0) {
            throw new PromptConfigInvalidException(
                    "File contains only comments or empty lines: no configuration found");
        }

        // 7. Validate: PROMPT_PROJECT is required
        if (project == null) {
            throw new PromptConfigInvalidException(
                    "Required key PROMPT_PROJECT is missing");
        }

        // 8. Validate: at least one path key must be present
        if (systemPath == null && reviewRulesPath == null
                && architecturePath == null && codeRulesPath == null) {
            throw new PromptConfigInvalidException(
                    "PROMPT_PROJECT requires at least one path key: "
                    + "PROMPT_SYSTEM_PATH, PROMPT_REVIEW_RULES_PATH, "
                    + "PROMPT_ARCHITECTURE_PATH, or PROMPT_CODE_RULES_PATH");
        }

        // 9. Default empty strings for unset paths
        if (ref == null) ref = "";
        if (systemPath == null) systemPath = "";
        if (reviewRulesPath == null) reviewRulesPath = "";
        if (architecturePath == null) architecturePath = "";
        if (codeRulesPath == null) codeRulesPath = "";

        return new PromptConfig(project, ref, systemPath, reviewRulesPath, architecturePath, codeRulesPath);
    }

    /**
     * Strips inline comments from a value string.
     *
     * <p>A {@code #} is treated as starting a comment only if preceded by at least one whitespace
     * character. This means {@code path/to/file.md} is preserved while
     * {@code path/to/file.md # comment} has the comment stripped.
     */
    static String stripInlineComment(String raw) {
        // Find '#' that is preceded by whitespace
        for (int i = raw.length() - 1; i >= 0; i--) {
            if (raw.charAt(i) == '#') {
                // Check if there's whitespace before it
                if (i > 0 && Character.isWhitespace(raw.charAt(i - 1))) {
                    return raw.substring(0, i);
                }
                // # at position 0 is not a comment in a value
                // # without preceding whitespace is part of the value
                break;
            }
        }
        return raw;
    }

    /** Checks if the byte array starts with UTF-8 BOM (EF BB BF). */
    private static boolean isUtf8Bom(byte[] data) {
        return data.length >= 3
                && data[0] == UTF8_BOM[0]
                && data[1] == UTF8_BOM[1]
                && data[2] == UTF8_BOM[2];
    }

    /** Checks if the byte array contains a NUL byte (0x00). */
    private static boolean hasNulByte(byte[] data) {
        for (byte b : data) {
            if (b == 0) return true;
        }
        return false;
    }

    /**
     * Convenience: parse from an InputStream (bounded at MAX_BYTES).
     * The caller is responsible for ensuring the stream doesn't exceed MAX_BYTES.
     *
     * @param stream input stream to read from (will be closed)
     * @return parsed {@link PromptConfig}
     * @throws PromptConfigInvalidException if parsing fails or stream exceeds MAX_BYTES
     */
    public PromptConfig parse(InputStream stream) {
        try {
            byte[] buffer = new byte[MAX_BYTES + 1]; // One extra to detect overflow
            int totalRead = 0;
            int bytesRead;
            while ((bytesRead = stream.read(buffer, totalRead, buffer.length - totalRead)) != -1) {
                totalRead += bytesRead;
                if (totalRead >= buffer.length) {
                    // Read beyond max — reject
                    throw new PromptConfigInvalidException(
                            "File too large: exceeds " + MAX_BYTES + " bytes", 0);
                }
            }
            byte[] data = new byte[totalRead];
            System.arraycopy(buffer, 0, data, 0, totalRead);
            return parse(data);
        } catch (IOException e) {
            throw new PromptConfigInvalidException(
                    "Error reading .env-rev file: " + e.getMessage(), 0);
        } finally {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
    }
}
