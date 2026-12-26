# Feature records

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

These retrospective notes point to specific changes in Java history. Dates refer to the commits. Each record separates the original change from the current implementation and its regression checks.

| Commit date | Topic | Record | Git evidence |
| --- | --- | --- | --- |
| 2026-12-25 | Harness permissions | [Tool calls pass through three permission layers, four approval actions and thirteen policy RPCs](./security/F_20261225_tool-call-permissions.md) | [2490bf1d7](https://gitcode.com/openJiuwen/agent-runtime-java/commit/2490bf1d7ead8254f263505a0a10ccb4f9ded435) |
| 2026-12-10 | Security | [Authorizers receive body identifiers and handler arguments](security/F_20261210_authorizer-handler-arguments.md) | [144625b4a](https://gitcode.com/openJiuwen/agent-runtime-java/commit/144625b4ab7bd6723d9c4e466e20db93be785507) |

See [current contracts](../specs/INDEX.md), [fix records](../bugfix/README.md), [designs](../designs/INDEX.md) or the [documentation guide](../INDEX.md).
