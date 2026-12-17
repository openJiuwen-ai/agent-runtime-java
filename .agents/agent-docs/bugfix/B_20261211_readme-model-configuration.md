---
title: The root README described a mock demo that had been removed
author: fujilie
id: B_20261211_readme-model-configuration
type: B
modules:
  - lifecycle
commit: 35d38f427aa00335a8a3b347c77d2f158855e0c6
issue: https://gitcode.com/openJiuwen/agent-runtime-java/issues/158
files:
  - service/agent-service-demo/src/main/java/com/openjiuwen/service/demo/DemoAgentApplication.java
---

# The root README described a mock demo that had been removed

> Change · openJiuwen contributors, [35d38f427](https://gitcode.com/openJiuwen/agent-runtime-java/commit/35d38f427aa00335a8a3b347c77d2f158855e0c6), GitCode, 2026-12-11 (code repository).

The root README told a new user to run the demo and expect a fixed `demo:hello` reply without any configuration. The demo has no mock handler. It requires a model configuration and stops at startup without one. The documentation now states the requirement and gives the configuration steps.

## Reproduction and cause

On a clean checkout, follow the root README: run the demo module and send a query. The expected result was the reply named in the README. The observed result was a startup failure with the message `openjiuwen.service.llm.api-key is required for an outbound LLM agent`.

The README was written when the demo contained a mock handler that answered without a model. A later change removed that handler and made the demo use the real Agent Core pipeline. The demo README was updated in that change. The root README and several development guides were not.

## Correction and regression

This was a documentation defect; no Java code changed. The root README in both languages, the service guide and three development documents now describe the model requirement and no longer reference the removed classes. [Model configuration resolution](../specs/lifecycle/S_01_model-configuration.md) holds the behavior the documentation must match.

[`DemoAgentApplication`](../../../service/agent-service-demo/src/main/java/com/openjiuwen/service/demo/DemoAgentApplication.java)

There is no automated regression for this record. A search for the removed handler names and the former reply text across Markdown files returns no result at this revision. Repeat that search when a demo class is removed or renamed.
