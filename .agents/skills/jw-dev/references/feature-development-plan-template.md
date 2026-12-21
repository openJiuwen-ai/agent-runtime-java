# Implementation planning outline

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Use this outline when a change spans `spec`, `adapters` and `app`, adds an endpoint or needs a staged migration.

1. Give one caller example, such as an HTTP request, and the observable difference after the change.
2. List the public types in `agent-service-spec`, configuration properties, stored fields and module dependencies touched. Check the [module map](../../../agent-docs/architecture/INDEX.md).
3. Sequence the smallest changes that can be exercised independently. For each, identify the responsible class and a regression method.
4. Describe how data written by the previous version is read and how resources are released after a failed startup.
5. Name the Maven commands and external services needed for verification. List the specifications, user guides under `documents/zh/` and examples under `agent-service-demo` that need edits.

A new dependency in `agent-service-spec/pom.xml` needs a justification in the pull request, because external service developers compile against that module. The existing [test-driven plan](../../../../.claude/skills/devflow-tdd/references/plan-template.md) is available for a more detailed task breakdown.
