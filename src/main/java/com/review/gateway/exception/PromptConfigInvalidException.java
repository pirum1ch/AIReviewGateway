package com.review.gateway.exception;

/**
 * B1 (Prompt Model Layers): thrown when the `.env-rev` file fails structural validation — unknown key,
 * duplicate key, empty file, file containing only comments, values that fail format checks (project ref,
 * ref name, path), or self-reference (project references the same project being reviewed). Maps to
 * {@code HTTP 422 PROMPT_CONFIG_INVALID} at the controller layer. The response body contains only the
 * line number and a fixed error type; the raw value is never echoed.
 */
public class PromptConfigInvalidException extends RuntimeException {

    /** The 1-based line number where the error was found, or 0 if the error is not line-specific (e.g. empty file). */
    private final int lineNumber;

    public PromptConfigInvalidException(String message) {
        super(message);
        this.lineNumber = 0;
    }

    public PromptConfigInvalidException(String message, int lineNumber) {
        super(message + " (line " + lineNumber + ")");
        this.lineNumber = lineNumber;
    }

    public int getLineNumber() {
        return lineNumber;
    }
}
