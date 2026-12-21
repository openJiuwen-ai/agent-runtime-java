# Recording a decision

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Capture the date, participants or documented decision source, affected interfaces, options considered and the reason the selected option fits the constraints. Mark unresolved items explicitly.

For a new endpoint, a useful decision record would state whether the resource identifier travels in the path or in the body and who checks that it is present. Cite the [authorization contract](../../../agent-docs/specs/security/S_01_authorization-request-assembly.md) and the discussion that established the intended behavior separately. A test demonstrates what the code does. It cannot establish who approved the choice.

Retain the previous decision when a later change supersedes it. Link the new evidence from both records and update the [register](../../../agent-docs/designs/INDEX.md).
