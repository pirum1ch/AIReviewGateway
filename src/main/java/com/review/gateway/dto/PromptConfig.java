package com.review.gateway.dto;

/**
 * B1 (Prompt Model Layers): immutable snapshot of a parsed `.env-rev` file.
 *
 * <p>All path values are non-null but may be empty (the "not set" state).
 * {@code promptProject} is always non-null for a successfully-parsed config — the parser requires
 * it. {@code promptRef} may be empty (meaning "resolve to the external project's default branch").
 *
 * <p>At least one of the four path fields must be non-empty; otherwise the config is considered
 * empty and rejected by {@link com.review.gateway.service.PromptConfigParser}.
 */
public record PromptConfig(
        String promptProject,
        String promptRef,
        String systemPath,
        String reviewRulesPath,
        String architecturePath,
        String codeRulesPath
) {

    /**
     * @return true if this config specifies any external prompt source (at least one key present).
     */
    public boolean isExternal() {
        return !systemPath.isEmpty() || !reviewRulesPath.isEmpty()
                || !architecturePath.isEmpty() || !codeRulesPath.isEmpty();
    }

    /**
     * @return true if all four path fields are empty — a config that references an external
     * project but specifies no prompt paths is invalid, so this is only reachable when the parser
     * has already rejected it. Used by tests and defensive code.
     */
    public boolean isEmpty() {
        return !isExternal();
    }
}
