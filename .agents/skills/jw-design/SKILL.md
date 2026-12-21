---
name: jw-design
description: "Document a current service behavior, explain a subsystem boundary or develop a proposal for agent-runtime-java."
---

# Design and document service behavior

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/AGENTS.md), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Start from a caller and a concrete branch revision. Use [module boundaries](../../agent-docs/architecture/INDEX.md) and [current specifications](../../agent-docs/specs/INDEX.md) to find the implementation and a regression case. Check the module POM for dependency direction.

1. Describe the current observable behavior and its evidence. Use the [specification outline](../jw-dev/references/spec-template.md) and [metadata guide](references/document-metadata.md).
2. For a system overview, use the [overview](references/overview-template.md) and [architecture](references/architecture-template.md) outlines. State who owns mutable state and how a failure crosses an interface.
3. For an open question, compare options in a [design note](assets/templates/design.md). The [feature checklist](references/feature-design-template.md) covers public behavior. Separate the [decision evidence](references/decision-records.md) from the implemented result.
4. Update the appropriate index using the [lifecycle guide](references/lifecycle.md). Check the [scope and wording](references/writing-guide.md) before review.

From the repository root, run `java .agents/skills/jw-design/scripts/CheckSpecs.java` for specification references. The [check guide](tests/README.md) explains its limits. Use [jw-testing](../jw-testing/SKILL.md) to exercise implementation behavior.
