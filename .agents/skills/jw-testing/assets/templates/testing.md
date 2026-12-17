# Verification record outline

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Use a short record that another maintainer can reproduce.

| Item | Record |
| --- | --- |
| Revision and scope | Git revision, Maven module and contract link. |
| Inputs | JDK, relevant flags, service dependencies and synthetic data. |
| Command | Exact invocation with secrets removed. |
| Observation | Test class and method, expected result and observed output. |
| Totals | Passed, failed, errored and skipped. |
| Limits | Unrun checks, environmental assumptions, cleanup and a reproducible next step. |

For a failure, include the smallest relevant trace with its cause and omit private data. See [the test workflow](../../references/testing-lifecycle.md).
