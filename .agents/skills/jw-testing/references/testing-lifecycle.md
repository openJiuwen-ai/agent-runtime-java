# From a contract to a JUnit result

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

1. **Choose the fixture.** Follow the test link in the specification. Read its annotations, setup and teardown. Select the Maven module from the test path. A package name alone cannot tell you the artifact.
2. **Prepare dependencies.** Use the [repository instructions](../../../../AGENTS.md) to build upstream modules if needed. A test that depends on Redis or another service documents that need; a real model is not required by the module tests.
3. **Run the boundary.** For example, from `service/` run `mvn -pl agent-service-app '-Dtest=ResetConversationMvcIntegrationTest#resetUnknownConversationIdReturnsOk' test`. Inspect the assertion that observes the status.
4. **Check isolation.** For a test that changes a global setting such as the default locale, confirm that the value is restored after the test. For a stream, synchronize the point of cancellation and assert that a later request can make progress.
5. **Read the report.** Inspect `service/<module>/target/surefire-reports/`. Record actual counts, tags, skipped methods and prerequisites separately. A selected method can be filtered out before test execution.

See the [test quality guide](../../../../.claude/skills/devflow-tdd/references/test-quality.md) for further review.
