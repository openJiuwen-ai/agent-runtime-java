# Reviewing a diff

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Read the change against the intended base. Identify public callers, behavior contracts and the smallest test that would expose a regression. Trace changed lines into resource cleanup, errors and follow-up calls. Select the relevant review material.

| Artifact | Existing rubric |
| --- | --- |
| Requirements and specifications | [Specification review](../../../../.claude/skills/devflow-review/references/spec-review-rubric.md) |
| Design choices | [Design review](../../../../.claude/skills/devflow-review/references/design-review-rubric.md) |
| Implementation | [Code review](../../../../.claude/skills/devflow-review/references/code-review-rubric.md) |
| Regression coverage | [Test review](../../../../.claude/skills/devflow-review/references/test-review-rubric.md) |

Lead with reproducible findings. Give the location, triggering state and caller-visible consequence. Explain how an assertion or a smaller experiment could confirm the issue. Report remaining test gaps separately from demonstrated defects.
