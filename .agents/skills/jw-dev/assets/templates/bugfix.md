# Fix record outline

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Add [record metadata](../../../jw-design/references/document-metadata.md), a verified change link and the affected entry point. Store the record under `agent-docs/bugfix/` with a `B_` prefix and list it in the [fix records](../../../../agent-docs/bugfix/README.md).

## Reproduction and cause

Give the smallest triggering input or event order, expected result, observed failure and the line of responsibility. Separate a hypothesis from a cause demonstrated by a reproducer.

## Correction and regression

Explain the state change or cleanup that prevents recurrence. Link the focused test and the current contract. Include the behavior on retry or a second call if that was part of the fault. State who observed a different result after the fix.

Use this outline in the related issue or pull request. The [full investigation template](../../../../../.claude/skills/devflow-fix/references/fix-template.md) covers a longer diagnosis.
