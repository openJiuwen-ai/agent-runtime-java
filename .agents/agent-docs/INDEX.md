# Service design and behavior guide

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Use this guide to move from an observed result to the Java classes that own it. The [architecture map](architecture/INDEX.md) explains the one-way module chain under `service/`. The [specifications](specs/INDEX.md) describe current endpoint and subsystem contracts and link regression methods. For runnable examples, start in [agent-service-demo](../../service/agent-service-demo/README.md).

## Find the right boundary

| What you observe | Where to investigate |
| --- | --- |
| A request is rejected before it reaches the agent | [Query request validation](specs/query_ingress/S_01_query-request-validation.md) → [Authorization material assembly](specs/security/S_01_authorization-request-assembly.md) |
| A credential header reaches the agent context | [Metadata construction and header filtering](specs/query_ingress/S_02_metadata-and-header-filtering.md) |
| An authorizer sees no resource ID for a body-bearing endpoint | [Authorization material assembly](specs/security/S_01_authorization-request-assembly.md) |
| A reset request is evaluated against the wrong conversation | [Reset conversation contract](specs/query_ingress/S_03_reset-conversation.md) |
| A service fails at startup without a model configuration | [Model configuration resolution](specs/lifecycle/S_01_model-configuration.md) |

## Choose what to write

- For a behavior that exists on the branch, update a [specification](specs/INDEX.md). Its implementation and test links are relative to the checkout. The source link identifies the revision originally inspected.
- For an option under discussion, use the [design register](designs/INDEX.md) and [design guide](designs/README.md). Empty lifecycle directories contain a Git placeholder only.
- For the history of a feature, use the [feature records](features/INDEX.md) and the [history index](DOCUMENT_HISTORY_INDEX.md). Each record links to the corresponding Java commit.
- For the reproduction and cause of a defect, use the [fix records](bugfix/README.md).
- For a public walkthrough, use the [user documentation](../../documents/zh/SUMMARY.md) and [contribution guide](../../CONTRIBUTING.md). The [workflow directory](../README.md) links the development and review skills.

## Scope

The directory names follow the agent-core convention. A topic here can involve a spec contract, an adapter binding and an application controller for the same behavior. Only Java evidence establishes the contract described here. An empty directory makes no claim about support for a feature in any release. Behavior owned by Agent Core itself is specified in the [agent-core-java guide](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents/agent-docs/INDEX.md).
