# Preserving a useful change record

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Use the [history index](../../../agent-docs/DOCUMENT_HISTORY_INDEX.md) when future maintainers will need to know why an observable behavior changed. Link a specific Git change or issue. Record what the previous behavior affected, which input distinguishes it from today's result and where the regression lives.

Keep current behavior in [the specification](../../../agent-docs/specs/INDEX.md) so later changes have one place to update. A fix record points to that specification instead of repeating it. If an old commit renamed a package, preserve its link and show today's package separately. Avoid copying private discussion, machine paths, credentials, complete logs or unrelated work notes.

The [empty message fix record](../../../agent-docs/bugfix/B_20261211_empty-message-returns-400.md) links the original change to the current validation contract and its regression tests.
