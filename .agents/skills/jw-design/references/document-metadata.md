# Document metadata

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

The [specification index](../../../agent-docs/specs/INDEX.md) groups contracts by directory. Each record under `agent-docs` has a YAML header. Copy a nearby header and adjust all fields for the new behavior.

| Field | Meaning |
| --- | --- |
| `title` | Human-readable page title, matching its first heading. |
| `author` | Author of this document, independent of the Java package ownership. |
| `id` | Filename without `.md`. The directory disambiguates identical local numbers. |
| `type` | `S` for a current specification, `F` for a feature record or `B` for a fix record. |
| `modules` | Logical topic IDs from [MODULES.yaml](../../../agent-docs/architecture/MODULES.yaml). |
| `files` | Repository-relative paths to the relevant Java implementation and tests. |
| `commit` | In retrospective records, the full Java commit ID of the change being described. |
| `issue` | In retrospective records, the issue or pull request that requested the change, when one exists. |

A path in `files` is rooted at the repository. A Markdown link is relative to the page itself. A pinned source link records the revision inspected. Update it when a material revision changes the contract. See the [specification outline](../../jw-dev/references/spec-template.md).

Record prefixes: `S_` for specifications under `specs/<topic>/`, `F_` under `features/<topic>/` and `B_` under `bugfix/`. A retrospective record is named `F_` or `B_` followed by the commit date and a short slug.
