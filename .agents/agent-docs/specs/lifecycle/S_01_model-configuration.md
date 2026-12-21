---
title: "Model configuration resolution"
author: fujilie
id: S_01_model-configuration
type: S
modules:
  - lifecycle
files:
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/config/llm/LlmConfigResolver.java
  - service/agent-service-demo/src/main/java/com/openjiuwen/service/demo/DemoAgentApplication.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/config/llm/LlmConfigResolverTest.java
---

# Model configuration resolution

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/service/agent-service-app/src/main/java/com/openjiuwen/service/app/config/llm/LlmConfigResolver.java), GitCode, 2026 (code repository).

An application that calls a model needs an API key, an API base and a model name. A caller that cannot proceed without them asks for a required resolution, and the process fails at startup when one is missing. This is the reason the demo does not start without a model configuration.

## Scope and entry point

[`LlmConfigResolver`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/config/llm/LlmConfigResolver.java) reads the `openjiuwen.service.llm` properties and, when configured, the file named by `OPENJIUWEN_API_CONFIG`. `resolve()` returns a configuration with defaults applied where a value is absent. `resolveRequired()` adds a check for the three outbound properties. [`DemoAgentApplication`](../../../../service/agent-service-demo/src/main/java/com/openjiuwen/service/demo/DemoAgentApplication.java) calls the required variant while creating its handler bean.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| The three properties have values | `resolveRequired` | A resolved configuration | The handler bean is created |
| `api-key`, `api-base` or `model-name` is missing or blank | `resolveRequired` | `IllegalStateException` naming the property | The application context does not start |
| A value is absent | `resolve` | A configuration with the default for that value | The caller decides whether the default is usable |

The exception message names the missing property, for example `openjiuwen.service.llm.api-key is required for an outbound LLM agent`. The check runs during bean creation, so a missing value surfaces at startup and not on the first request.

Spring properties take precedence over values from the configuration file. After the properties are supplied, the application starts without further change; no persisted state is involved.

## Implementation and regression checks

[`LlmConfigResolver`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/config/llm/LlmConfigResolver.java) · [`DemoAgentApplication`](../../../../service/agent-service-demo/src/main/java/com/openjiuwen/service/demo/DemoAgentApplication.java)

- [`LlmConfigResolverTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/config/llm/LlmConfigResolverTest.java) · `resolveRequired_rejectsMissingOutboundProperties`
- [`LlmConfigResolverTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/config/llm/LlmConfigResolverTest.java) · `resolveRequired_rejectsBlankApiKey`
- [`LlmConfigResolverTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/config/llm/LlmConfigResolverTest.java) · `resolveRequired_rejectsMissingApiBase`
- [`LlmConfigResolverTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/config/llm/LlmConfigResolverTest.java) · `resolve_prefersSpringPropertiesOverFileValues`
- [`LlmConfigResolverTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/config/llm/LlmConfigResolverTest.java) · `resolve_appliesRuntimeDefaults`

The tests construct the resolver with properties and temporary files and call the two methods directly. The demo registers a deterministic echo model inside its own tests, so no test here starts the demo with a real model. The startup failure of the demo application itself is established by running it without configuration, which is a manual check. [Fix record](../../bugfix/B_20261211_readme-model-configuration.md) describes the documentation that previously claimed otherwise.
