# Feature record outline

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Add [record metadata](../../../jw-design/references/document-metadata.md) and a link to the implementation commit. Use the actual commit date.

## Capability and caller

Give the affected entry point and one request that now has a different outcome. Describe any opt-in setting, dependency or migration. Say whether the change is visible to an external service developer who compiles against `agent-service-spec`.

## Evidence and limits

Link the current specification and the tests that distinguish this behavior. State whether the check used a real backend, a fake or an isolated configuration. Mention any remaining unsupported cases.

Add the record to [features](../../../../agent-docs/features/INDEX.md) and the [history index](../../../../agent-docs/DOCUMENT_HISTORY_INDEX.md).
