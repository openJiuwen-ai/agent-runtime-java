# Writing a behavior contract

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Lead with one observable outcome and its scope. Name the endpoint or method, the object that owns the state and the next boundary where a caller can observe it. Put alternatives into a small table when changing one input produces different outcomes.

## Example of scope

"A query request whose message list is empty after normalization is rejected with status 400 before the handler is called" is a testable statement. Link [Query request validation](../../../agent-docs/specs/query_ingress/S_01_query-request-validation.md) and the test that sends such a request. A statement that the service "validates input" cannot be falsified and belongs in no specification.

Use present tense for current behavior. Label a proposed change and an untested inference explicitly. Include a repository link, author or contributors, year, source type and revision for material adapted from another project. Redact secrets and use synthetic identifiers in examples.

Confirm every class name, path and test method against the branch before writing it. A user guide is not evidence that code exists; the [README correction](../../../agent-docs/bugfix/B_20261211_readme-model-configuration.md) describes a guide that described a removed handler.
