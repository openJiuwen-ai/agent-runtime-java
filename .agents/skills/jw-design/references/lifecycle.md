# Keeping the documentation current

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

| Event | Update |
| --- | --- |
| An investigation finds an undocumented behavior | Add source and regression evidence to the relevant [specification](../../../agent-docs/specs/INDEX.md). |
| The team is considering a behavior change | Draft a [proposal](../../../agent-docs/designs/README.md) and link the existing contract. |
| A decision is made | Record the decision link and consequences in the design register. |
| A change lands | Update the applicable contract, examples and user guides. Add a dated record if the decision or failure is worth retaining. |
| A defect is corrected | Add a [fix record](../../../agent-docs/bugfix/README.md) with the reproduction, the cause and the regression. |
| A design is withdrawn or replaced | Keep its outcome and a link to the successor in the archive. |

If a class moves without a behavior change, update the header paths and live links. Historical change links still point at the original commit. Check new entries against the [history index](../../../agent-docs/DOCUMENT_HISTORY_INDEX.md).

## From a DevFlow work item

A [DevFlow](../../../../.claude/skills/using-devflow/SKILL.md) work item keeps its working files under `features/<id>/`. They are the state of one delivery. This table names what to keep afterwards and where.

| Working file | Keep | Destination |
| --- | --- | --- |
| `spec.md` | The accepted behavior, reduced to what the branch now does | A [specification](../../../agent-docs/specs/INDEX.md) |
| `design.md` | Only a decision that still constrains later work | The [design register](../../../agent-docs/designs/INDEX.md) |
| `component-design-draft.md` | A revised module boundary | The [architecture map](../../../agent-docs/architecture/INDEX.md) |
| `reviews/` | Nothing | Stays with the work item |
| `plan.md`, `traceability.md` | Nothing | Stays with the work item |
| `closeout.md` | What a caller can now observe, once | A [feature record](../../../agent-docs/features/INDEX.md) or [fix record](../../../agent-docs/bugfix/README.md) |

DevFlow resolves its working paths relative to the component repository root and allows an `AGENTS.md` to override the default `features/` and `docs/` locations. This repository's [AGENTS.md](../../../../AGENTS.md#documentation-main-line) declares such an override: the work item directory stays at `features/<id>/`, while the long-lived destinations are the ones in the table above. Run `java .agents/skills/jw-design/scripts/CheckSpecs.java` after adding or renaming a specification.
