# AppSec SAST report for project-owned Prompt Manager bundles

Scope covers the Gateway working tree on `feature/in-repo-prompt-override`, including resolver, assembler, claim formatter, audit event writer, and Flyway V7. The release criteria are PMR-31 through PMR-37 in [the Prompt Manager threat model](../prompt-manager-threat-model.md).

## Method and evidence

Manual static review followed the reviewed project identity through GitLab calls, sanitized assembly, immutable snapshot storage, claim rendering, and event persistence. The review also checked the migration sequence and compared the dependency manifest, Worker pin, and existing security workflow against HEAD. Those files have no feature delta.

`git diff --check` passed. Semgrep and gitleaks were unavailable on the local PATH. The existing CI security gate remains the source of automated Semgrep, secret-scan, and dependency-scan results. A live GitLab review and branch protection settings were outside this static pass.

## Findings and controls

| ID | Severity | Observation and disposition |
|---|---|---|
| F-PBO-01 | High | The interrupted change recorded an enum value that PostgreSQL's `ck_event_type` rejected, rolling back a review creation with a repository override. Closed in static review. V7 appends `PROMPT_SOURCE_OVERRIDE` to the prior check vocabulary, and event details are assembled from enum names in the review transaction. |
| F-PBO-02 | Medium | The interrupted implementation mixed repository and fallback rules and inferred reviewed-project provenance from a project ID at claim time. Closed in static review. The resolver selects a whole bundle from the exact system path at a pinned default-branch SHA, and the assembler persists the Gateway source notice inside the affected messages before token estimation. The formatter renders the stored messages with no source lookup. |
| F-PBO-03 | Medium | A default-branch writer can alter the system instructions and resulting review quality for that project. Accepted deployment prerequisite recorded in the threat model. Protect the default branch and require trusted approval of prompt-file changes. The Gateway-owned notice identifies origin and cannot replace repository authorization. |
| F-PBO-04 | Low | An older Gateway formatter can emit an empty rules message when claiming a new bundle review whose rules row is intentionally absent. Operational compatibility condition. Drain repository-bundle reviews before downgrading or letting an older Gateway claim the same queue. |
| F-PBO-05 | Medium | Default-branch name normalization and generic commit resolution do not guarantee the selected commit is the head of the GitLab default branch. The sanitizer can change a valid Git ref, and the [GitLab commits endpoint](https://docs.gitlab.com/api/commits/#retrieve-a-commit) accepts branch and tag names. Closed in static re-review. The Gateway rejects branch names changed by sanitization, uses the [GitLab branch endpoint](https://docs.gitlab.com/api/branches/#retrieve-a-repository-branch), requires `default: true`, and validates the returned commit SHA. New mocked HTTP tests cover changed branch names, branch URI encoding, a default-branch change, and an invalid SHA. |

## Requirements verification

- PMR-31 and PMR-36. Repository base and review-rules bodies are sanitized, must contain content after sanitization, and carry a fixed source notice before budgeting and hashing. Existing file limits and project-context delimiters remain in use.
- PMR-32, PMR-33, and PMR-35. Reviewed-project identity and fixed paths select the probe. The commit is reused for companion reads and legacy default-branch reads on fallback. Exact default-branch resolution now uses the branch endpoint and rejects a branch that GitLab no longer marks as default. Only a system-file 404 selects fallback. Every outbound lookup is preceded by the existing deadline check under the resolution permit.
- PMR-34 and PMR-37. The event includes rendered repository section kinds. Claim requires a present base and a present rules row or an explicit absence with matching bundle paths and source provenance. A missing rules row fails closed. Present legacy snapshots retain their contents.

Manual static gate passed after re-review of F-PBO-05. Automated CI and rollout controls remain independent release checks.
