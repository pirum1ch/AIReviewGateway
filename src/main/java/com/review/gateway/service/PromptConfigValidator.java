package com.review.gateway.service;

import com.review.gateway.dto.PromptConfig;
import java.util.List;
import java.util.regex.Pattern;

/** Pure format checks that never echo source values. */
public final class PromptConfigValidator {
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*");
    private PromptConfigValidator() { }

    public static String validateProjectRef(String value) {
        if (value == null || value.length() > 256) return "Invalid project reference";
        if (value.matches("[0-9]+")) {
            try {
                return Long.parseLong(value) > 0 ? null : "Invalid project reference";
            } catch (NumberFormatException failure) { return "Invalid project reference"; }
        }
        return value.contains("/") && validSegments(value) ? null : "Invalid project reference";
    }

    public static String validateRef(String value) {
        if (value == null) return "Invalid Git ref";
        if (value.isEmpty()) return null;
        return value.length() <= 255 && validSegments(value) && !value.contains("..") ? null : "Invalid Git ref";
    }

    public static String validatePath(String value) {
        return value != null && value.length() <= 200 && validSegments(value) ? null : "Invalid prompt path";
    }

    private static boolean validSegments(String value) {
        if (!PATH.matcher(value).matches()) return false;
        for (String segment : value.split("/")) {
            if (segment.equals(".") || segment.equals("..") || segment.startsWith("-")) return false;
        }
        return true;
    }

    public static String validateNoSelfReference(String external, String reviewed) {
        try {
            return Long.parseLong(external) == Long.parseLong(reviewed) ? "External source must be a different project" : null;
        } catch (NumberFormatException failure) { return null; }
    }

    public static String validateAll(PromptConfig config, String reviewed) {
        String error = validateProjectRef(config.promptProject());
        if (error != null) return error;
        error = validateRef(config.promptRef());
        if (error != null) return error;
        for (String path : List.of(config.systemPath(), config.reviewRulesPath(), config.architecturePath(), config.codeRulesPath())) {
            if (!path.isEmpty() && (error = validatePath(path)) != null) return error;
        }
        return validateNoSelfReference(config.promptProject(), reviewed);
    }
}
