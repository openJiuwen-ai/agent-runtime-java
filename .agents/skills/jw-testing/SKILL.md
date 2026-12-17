---
name: jw-testing
description: "Select and run Maven tests for a service contract, including ingress validation, authorization, failure and cleanup behavior."
---

# Test a service contract

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/AGENTS.md), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Choose the artifact that owns the test file. A contract can be defined in `agent-service-spec`, bound in an adapter and exercised by a test in `agent-service-app`. The [index](../../agent-docs/specs/INDEX.md) lists test modules. Inspect the POM, the test class Javadoc and its tags first.

```sh
cd service
mvn clean install -DskipTests
mvn -pl agent-service-app -Dtest=QueryIngressSupportValidationTest test
mvn -pl agent-service-app -Dtest=AuthorizationRequestBuilderHandlerArgsTest test
mvn -pl agent-service-app '-Dtest=QueryMvcIntegrationTest#emptyMessageListReturnsBadRequest' test
```

Run the install when sibling artifacts need to be built. The three targeted commands are independent examples. Run them from `service/`, the reactor root for code.

Surefire includes `**/*Test.java`, `**/*Tests.java` and `**/*IT.java`, so integration tests run in the normal test phase. Some of them need Redis or another middleware; a test class documents that requirement in its Javadoc. No test group is excluded by default, and a tag such as `system-test` does not skip a test by itself. A compile with tests skipped cannot verify a behavior.

When a test in `agent-service-app` depends on a change in `agent-service-spec`, make the changed artifact visible to the build. Either add `-am` so Maven builds the upstream modules in the same reactor, or run `mvn -pl agent-service-spec install` first; without one of them `app` compiles against the artifact already in the local repository. Check the Surefire report for the actual method, failures and skips. Use the [testing lifecycle](references/testing-lifecycle.md), [result outline](assets/templates/testing.md) and [repository test guide](../../../.claude/rules/test-flow.md) for details.
