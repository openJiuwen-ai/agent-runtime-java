# Fix records

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

A fix record keeps the reproduction and the cause of a defect after the issue is closed. Each record separates the observed failure from the correction and names the regression that would fail if the defect returned. The behavior that holds after the fix lives in a [specification](../specs/INDEX.md); link it instead of restating it.

| Commit date | Topic | Record | Git evidence |
| --- | --- | --- | --- |
| 2026-12-11 | Query ingress | [Credential header survived filtering under a Turkish default locale](B_20261211_locale-root-header-filter.md) | [0f1d3cab4](https://gitcode.com/openJiuwen/agent-runtime-java/commit/0f1d3cab423ae37e101d5cf0487585473a0f439d) |
| 2026-12-11 | Query ingress | [A request without a message failed with 500 instead of 400](B_20261211_empty-message-returns-400.md) | [4a865158e](https://gitcode.com/openJiuwen/agent-runtime-java/commit/4a865158ecbc891a3611467bf178eebbe4dce4aa) |
| 2026-12-11 | Lifecycle | [The root README described a mock demo that had been removed](B_20261211_readme-model-configuration.md) | [35d38f427](https://gitcode.com/openJiuwen/agent-runtime-java/commit/35d38f427aa00335a8a3b347c77d2f158855e0c6) |

Write a record with the [fix outline](../../skills/jw-dev/assets/templates/bugfix.md) and add it to this table and the [history index](../DOCUMENT_HISTORY_INDEX.md).
