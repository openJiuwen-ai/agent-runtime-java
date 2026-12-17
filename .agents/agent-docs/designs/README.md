# Writing a service design note

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

First locate the affected [current contract](../specs/INDEX.md). For a documentation correction, update that contract directly. A separate design note helps when several choices remain plausible or a change crosses the `spec`, `adapters` and `app` boundary.

## Example of a design question

If an endpoint needs information that the runtime does not extract, should the runtime grow a new extension key or should the authorizer read the raw handler arguments? A useful note compares the cost for every authorizer against the cost for one. Compare [Authorization material assembly](../specs/security/S_01_authorization-request-assembly.md) before proposing a new key. The [feature record](../features/security/F_20261210_authorizer-handler-arguments.md) shows the outcome of that choice.

## File and lifecycle

1. Copy the [design outline](../../skills/jw-design/assets/templates/design.md) under `proposals/`. Choose a distinct, descriptive name. For a note with diagrams or fixtures use a directory with one entry page.
2. Link it from the [register](INDEX.md). Record unresolved alternatives, the proposed public behavior, compatibility costs and a test that could falsify each assumption.
3. When the team records a decision, link its evidence and reflect its actual status. On completion update the implementation and test links in the affected specifications. Preserve a route to the archived decision.

A design produced with `devflow-design` stays in the work item directory until a decision is made. Promote only the decision and its evidence, not the review rounds. See [document lifecycle](../../skills/jw-design/references/lifecycle.md).

For a detailed component or architecture review, the repository already has a [component template](../../../.claude/skills/devflow-design/references/devflow-component-design-template.md) and an [architecture template](../../../.claude/skills/devflow-design/references/devflow-ar-design-template.md). Use the depth appropriate to the change.
