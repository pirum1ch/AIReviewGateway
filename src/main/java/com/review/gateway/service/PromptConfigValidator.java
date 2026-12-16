package com.review.gateway.service;

import com.review.gateway.dto.PromptConfig;

/**
 * B1 (Prompt Model Layers): shared, Spring-independent validation predicates for `.env-rev`
 * configuration values.
 *
 * <p>This class is stateless and thread-safe. It is used both by {@link PromptConfigParser}
 * (after parsing) and by {@link com.review.gateway.service.PromptSourceResolver} (before
 * external project access) to ensure consistent validation across the resolution pipeline.
 *
 * <p>Rules per spec §2:
 * <ul>
 *   <li>GitLab project ref: positive numeric ID or {@code group/subgroup/project} path.</li>
 *   <li>Ref name: {@code ^[A-Za-z0-9._/-]{1,255}$}, no {@code ..}, no {@code @}, no {@code :}, no scheme.</li>
 *   <li>Path: {@code ^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$}, ≤200 chars, no leading {@code /},
 *       no {@code ..}, no backslash, no {@code %}.</li>
 * </ul>
 */
public final class PromptConfigValidator {

    private PromptConfigValidator() {
        // utility class
    }

    /** Maximum length for a path value (spec §2, line 54). */
    static final int MAX_PATH_LENGTH = 200;

    /** Maximum length for a ref value (spec §2, line 55). */
    static final int MAX_REF_LENGTH = 255;

    /** Positive integer GitLab ID minimum (1). */
    private static final int MIN_PROJECT_ID = 1;

    /** Maximum reasonable GitLab numeric ID (practical ceiling). */
    private static final int MAX_PROJECT_ID = Integer.MAX_VALUE;

    /** Regex: positive numeric GitLab ID. */
    private static final java.util.regex.Pattern NUMERIC_PROJECT_ID = java.util.regex.Pattern.compile("^[0-9]+$");

    /** Regex: group/subgroup/project path (ASCII letters, digits, dots, hyphens, underscores, slashes). */
    private static final java.util.regex.Pattern PATH_PROJECT_REF = java.util.regex.Pattern.compile(
            "^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$");

    /** Regex: Git ref (branch, tag, or full SHA). */
    private static final java.util.regex.Pattern REF_FORMAT = java.util.regex.Pattern.compile(
            "^[A-Za-z0-9._/-]{1,255}$");

    /** Regex: file path within a Git repository (no leading slash, no dots-segments). */
    private static final java.util.regex.Pattern PATH_FORMAT = java.util.regex.Pattern.compile(
            "^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$");

    /**
     * Validates a GitLab project reference (numeric ID or group/project path).
     *
     * @param projectRef the value of {@code PROMPT_PROJECT} from the parsed config
     * @return null if valid, or an error message string if invalid
     */
    public static String validateProjectRef(String projectRef) {
        if (projectRef == null || projectRef.isEmpty()) {
            return "project reference must not be empty";
        }

        // Check for forbidden patterns
        if (projectRef.startsWith("-")) {
            return "project reference must not start with '-'";
        }
        if (projectRef.contains("//")) {
            return "project reference must not contain '//'";
        }
        if (projectRef.contains("@")) {
            return "project reference must not contain '@'";
        }
        if (projectRef.startsWith(":")) {
            return "project reference must not start with ':'";
        }

        if (NUMERIC_PROJECT_ID.matcher(projectRef).matches()) {
            // Numeric ID: must be positive
            try {
                long id = Long.parseLong(projectRef);
                if (id < MIN_PROJECT_ID || id > MAX_PROJECT_ID) {
                    return "project ID must be between " + MIN_PROJECT_ID + " and " + MAX_PROJECT_ID + ": " + id;
                }
            } catch (NumberFormatException e) {
                return "project ID is not a valid integer: " + projectRef;
            }
        } else {
            // Path format: group/subgroup/project
            if (!PATH_PROJECT_REF.matcher(projectRef).matches()) {
                return "project path must be 'group/subgroup/project' format: " + projectRef;
            }
        }

        return null; // valid
    }

    /**
     * Validates a Git ref (branch name, tag, or full SHA).
     *
     * @param ref the value of {@code PROMPT_REF} from the parsed config
     * @return null if valid (or ref is empty), or an error message string if invalid
     */
    public static String validateRef(String ref) {
        if (ref == null) {
            return "ref must not be null";
        }
        if (ref.isEmpty()) {
            return null; // empty ref means "use default branch" — valid
        }

        // URL check before colon check (https:// has :)
        if (ref.startsWith("http://") || ref.startsWith("https://")) {
            return "ref must not be a URL";
        }

        if (ref.length() > MAX_REF_LENGTH) {
            return "ref must be at most " + MAX_REF_LENGTH + " characters (got " + ref.length() + ")";
        }

        if (ref.contains("..")) {
            return "ref must not contain '..'";
        }
        if (ref.contains("@")) {
            return "ref must not contain '@'";
        }
        if (ref.contains(":")) {
            return "ref must not contain ':'";
        }

        if (!REF_FORMAT.matcher(ref).matches()) {
            return "ref contains invalid characters: " + ref;
        }

        return null; // valid
    }

    /**
     * Validates a file path within a Git repository (e.g., the value of {@code PROMPT_SYSTEM_PATH}).
     *
     * @param path the path value
     * @return null if valid, or an error message string if invalid
     */
    public static String validatePath(String path) {
        if (path == null || path.isEmpty()) {
            return "path must not be empty";
        }

        if (path.length() > MAX_PATH_LENGTH) {
            return "path must be at most " + MAX_PATH_LENGTH + " characters (got " + path.length() + ")";
        }

        // No leading slash
        if (path.startsWith("/")) {
            return "path must not start with '/'";
        }
        // No leading hyphen
        if (path.startsWith("-")) {
            return "path must not start with '-'";
        }
        // No backslash
        if (path.contains("\\")) {
            return "path must not contain backslash";
        }
        // No percent-encoding
        if (path.contains("%")) {
            return "path must not contain URL-encoding (%)";
        }
        // No empty segments (double slash)
        if (path.contains("//")) {
            return "path must not contain empty segments (no '//')";
        }
        // No dot segments
        String[] segments = path.split("/");
        for (String seg : segments) {
            if (seg.equals(".") || seg.equals("..")) {
                return "path must not contain '.' or '..' segments";
            }
        }

        if (!PATH_FORMAT.matcher(path).matches()) {
            return "path contains invalid characters: " + path;
        }

        return null; // valid
    }

    /**
     * Checks for self-reference: if {@code promptProject} is a numeric ID that matches
     * the reviewed project's numeric ID, reject as invalid (spec §2, line 55).
     *
     * @param promptProject the value from {@code PROMPT_PROJECT}
     * @param reviewedProjectId the numeric ID of the project being reviewed
     * @return null if valid (no self-reference), or an error message if self-referencing
     */
    public static String validateNoSelfReference(String promptProject, String reviewedProjectId) {
        if (promptProject == null || reviewedProjectId == null || reviewedProjectId.isEmpty()) {
            return null;
        }

        // Both must be numeric for a comparison
        if (!NUMERIC_PROJECT_ID.matcher(promptProject).matches()
                || !NUMERIC_PROJECT_ID.matcher(reviewedProjectId).matches()) {
            return null; // non-numeric, skip check
        }

        try {
            long promptId = Long.parseLong(promptProject);
            long reviewedId = Long.parseLong(reviewedProjectId);
            if (promptId == reviewedId) {
                return "PROMPT_PROJECT must not reference the same project being reviewed (ID " + promptId + ")";
            }
        } catch (NumberFormatException e) {
            // Should not happen after numeric check above
        }

        return null; // valid (no self-reference)
    }

    /**
     * Runs all format-level validations and returns the first error message (or null if all pass).
     *
     * @param config the parsed config to validate
     * @param reviewedProjectId the numeric ID of the project being reviewed (for self-reference check)
     * @return null if valid, or a single error message string
     */
    public static String validateAll(PromptConfig config, String reviewedProjectId) {
        String err = validateProjectRef(config.promptProject());
        if (err != null) return err;

        err = validateRef(config.promptRef());
        if (err != null) return err;

        err = validatePath(config.systemPath());
        if (err != null) return err;

        err = validatePath(config.reviewRulesPath());
        if (err != null) return err;

        err = validatePath(config.architecturePath());
        if (err != null) return err;

        err = validatePath(config.codeRulesPath());
        if (err != null) return err;

        err = validateNoSelfReference(config.promptProject(), reviewedProjectId);
        if (err != null) return err;

        return null; // all valid
    }
}
