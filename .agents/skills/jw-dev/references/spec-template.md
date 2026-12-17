# Specification outline

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Copy the [metadata](../../jw-design/references/document-metadata.md) of a neighboring page and choose the next free ID in the same topic. Use the same title in the header and the first heading. Put the new link in [the index](../../../agent-docs/specs/INDEX.md).

## Scope and entry point

State the observable outcome in a sentence. Name the endpoint or method, the owning module and the configuration that select this path. Link the revision inspected and list the boundaries covered elsewhere.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| Valid input | Main entry | Value or stream | Resources still owned |
| Controlled failure | Failing step | Exception or event | Rollback and retry state |

For an endpoint, give the HTTP status and the error body. State whether the handler ran.

## Implementation and regression checks

Link the implementation file and the test file relative to this page. Include the precise method name with each test link. Explain what a fake, skipped test or partial assertion leaves unverified. See [Query request validation](../../../agent-docs/specs/query_ingress/S_01_query-request-validation.md) for an example.
