# Failure boundaries in the service runtime

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

- **Ingress validation.** A request that reaches the handler has passed every required-field check. A field added to the request without a check fails inside the agent as a server error. See [Query request validation](../../../agent-docs/specs/query_ingress/S_01_query-request-validation.md).
- **Authorization material.** The runtime passes what it can read and does not stop a request when extraction fails. An authorizer that needs a field must reject its absence. See [Authorization material assembly](../../../agent-docs/specs/security/S_01_authorization-request-assembly.md).
- **Startup.** A required model configuration fails while the handler bean is created, before the service accepts traffic. See [Model configuration resolution](../../../agent-docs/specs/lifecycle/S_01_model-configuration.md).
- **Asynchronous work.** A stream that is reset must stop before its session state is cleared. See [Reset conversation](../../../agent-docs/specs/query_ingress/S_03_reset-conversation.md).
- **Auto-configuration.** A new auto-configuration that is missing from `AutoConfiguration.imports` loads silently not at all. Check the [architecture rules](../../../../.claude/rules/architecture.md).

Review the existing [Java security rules](../../../../.claude/rules/java-security.md) and [logging rules](../../../../.claude/rules/logging.md) when handling credentials or external input. Credential headers are removed from request metadata but are present in the material passed to an authorizer; do not log that map.
