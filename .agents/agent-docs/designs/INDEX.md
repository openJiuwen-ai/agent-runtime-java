# Service design register

> Source · openJiuwen
> contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622),
> GitCode, 2026 (code repository). Layout adapted
> from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents),
> GitCode, 2026 (code repository).

This register is reserved for service decisions and proposals with a traceable source. The initial inventory records
implemented behavior in [specifications](../specs/INDEX.md), selected changes in
the [history index](../DOCUMENT_HISTORY_INDEX.md) and defect corrections in the [fix records](../bugfix/README.md). No
proposal or approval status has been inferred from source code.

| Directory    | What belongs here                                                       |
|--------------|-------------------------------------------------------------------------|
| `proposals/` | An option with an open design question and links to affected contracts. |
| `active/`    | A selected design with evidence of the decision and work in progress.   |
| `archive/`   | A completed, withdrawn or superseded design with its outcome.           |

## Notes

| Status   | Note                                                                                                                                            | Question it answers                                                                                                                                                                                                                                                                           |
|----------|-------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Proposal | [Enterprise capability migration](proposals/enterprise-migration/design.md)                                                                     | How `jiuwenswarm/enterprise` moves into `agent-service-adapters-agentcore`, and how the gateway and runtime links behave on Java.                                                                                                                                                             |
| Active   | [Permission policy of the AgentServer: three layers, a stateless rail and a section writer](active/D_20261224_agentserver-permission-policy.md) | Where the permission policy lives, who reads it and who writes it: the rail decides from a policy handed to it per tool call and reports remembered decisions to a sink; the instance owns the three layer files and replaces the `permissions` section of `config.yaml` as text. Issue #167. |
| Active   | [Enterprise memory local integration: tenant scope and local orchestration](active/D_20261228_memory-tenant-local-integration.md)               | How request-scoped tenant identity reaches the `jiuwen2` adapter and how the local orchestrator validates the memory service.                                                                                                                                                                 |

Use the [authoring guide](README.md) and [template](../../skills/jw-design/assets/templates/design.md). Link a real
issue or pull request when one exists.
