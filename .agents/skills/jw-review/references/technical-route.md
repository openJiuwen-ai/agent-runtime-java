# Review by technical risk

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

| Risk | Follow the change |
| --- | --- |
| Module boundary | Compare the package of the changed class with its new imports. Check the edge against the [architecture rules](../../../../.claude/rules/architecture.md) and the [dependency rules](../../../../.claude/rules/dependency-management.md). |
| Public contract | For a type in `agent-service-spec`, compare external callers and examples. A new dependency there needs a stated justification. |
| Concurrency | Identify a conflicting pair of operations and the synchronization between them. Check [executor and thread guidance](../../../../.claude/rules/concurrency.md). |
| Serialized data | Compare old and new readers, defaults and recovery after a partial write. See [serialization rules](../../../../.claude/rules/json-serialization.md). |
| Errors and diagnostics | Trace the cause through completion or stream termination. Review [error codes](../../../../.claude/rules/error-codes-standard.md) and [redaction and logging](../../../../.claude/rules/logging.md). |
| Credentials | Confirm what the ingress removes from request metadata and what still reaches an authorizer. See [Java security rules](../../../../.claude/rules/java-security.md). |

For each suspected issue, name a feasible input that reaches the changed line before proposing a correction.
