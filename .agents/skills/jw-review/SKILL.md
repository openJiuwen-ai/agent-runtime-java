---
name: jw-review
description: "Review agent-runtime-java diffs for caller-visible regressions, module boundary violations, concurrency and test coverage."
---

# Review service changes

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/AGENTS.md), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Read the requested diff with its surrounding declarations. Trace the highest-risk path using the [review map](references/technical-route.md). Check the closest [current contract](../../agent-docs/specs/INDEX.md) against production code and the actual assertions.

For a documentation change, follow links from the index, check that examples use the named package and compare stated failure behavior to the tests. Identify disabled or unexecuted cases. A claim that a class or endpoint exists must be confirmed against the branch; a guide can outlive the code it describes. For a behavior change, review the module boundary, ownership, compatibility and error propagation before presentation details.

Use the [review workflow](references/review-workflow.md) to report reproducible findings with location, preconditions, effect and supporting evidence. Distinguish a verified defect from a gap in coverage. The [extended review guide](../../../.claude/skills/devflow-review/SKILL.md) provides additional rubrics.
