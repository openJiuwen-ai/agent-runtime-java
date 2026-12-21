# Feature design checklist

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

For a change to an endpoint or to a type in `agent-service-spec`, include a before-and-after caller example and the expected result. Consider each of the following only where it applies.

- Compare the Servlet and reactive controllers. A change to shared validation reaches both.
- Cover omitted, explicit and invalid configuration, and the auto-configuration conditions that select the path.
- State how a request that is in flight during a restart is handled, and what a stored task or checkpoint from the previous version means to the new one.
- Trace synchronous, streaming and error outcomes, including cancellation and the status and body of each rejection.
- Identify which example under `agent-service-demo` and which user guide under `documents/zh/` change.
- Define the smallest regression test and the first integration check.

Use the [design outline](../assets/templates/design.md) to record the chosen solution and the [feature record](../../jw-dev/assets/templates/feature.md) to summarize it after implementation.
