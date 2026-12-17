# Behavior evidence

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

State a falsifiable claim, then name the input, operation and output that would contradict it. Keep the revision of the source and the test environment visible.

| Evidence | What it can establish |
| --- | --- |
| Controller branch and caller | Which requests reach the operation and which status leaves it. |
| JUnit assertion and Surefire result | That a specific path and expectation ran under a particular configuration. |
| Server integration test | That a real HTTP request produces the status and body a caller sees. |
| Example application | How a supported caller assembles the service. |

For example, the [validation tests](../../../agent-docs/specs/query_ingress/S_01_query-request-validation.md) establish that a request without a message is rejected. To claim that both stacks reject it, cite the Servlet and the reactive integration test separately. Include negative evidence when the test is disabled, filtered or still missing. A method name quoted in a specification must be read from the test file at the stated revision; the [specification checker](../../jw-design/tests/README.md) does not verify method names.
