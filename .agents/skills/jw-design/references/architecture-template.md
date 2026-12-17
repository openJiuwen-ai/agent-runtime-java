# Architecture page outline

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

## Boundaries

Identify the Maven modules, packages, public surfaces and adjacent SPIs. Give each dependency arrow a single meaning and check it against the module POMs. State whether a relationship is a declared dependency, a Spring bean wiring or an ownership transfer.

## Sequence and state

Trace one useful successful call and one interrupted call. Label the conversation or session key, the thread or executor, the saved state and the point of cleanup. A table of transitions can replace a diagram where it expresses the behavior more precisely.

## Checks

Link the existing specifications and the fixtures for both paths. Name gaps such as an integration that ran only against an in-memory store. The [security overview](../../../agent-docs/architecture/security/overview.md) illustrates how to scope a sequence.
