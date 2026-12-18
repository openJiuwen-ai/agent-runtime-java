# manager-server: parity with the Python service

This module is the Java port of `applications/manager/manager_server` from
[openJiuwen/agent-runtime](https://gitcode.com/openJiuwen/agent-runtime) (branch `develop`, code repository,
unverified against a tagged release). The Python tree is checked out read-only at
`reference/agent-runtime-py/applications/manager/manager_server`. The porting rules are in
[`../../PORTING.md`](../../PORTING.md).

The goal is behavioural parity: the same HTTP paths, status codes, JSON field names, error bodies, DB tables,
Redis keys and environment variables, so that the Java service can replace the Python one without changing
the frontend, the database or the configuration.

## How the port was verified

### Unit tests, ported per package

The Python unit tests (`tests/unit_tests/**`, `tests/test_*.py`, pytest) were ported to JUnit 5 + AssertJ +
Mockito, next to the Java package that holds the code under test. Each Java test class names the Python test
file it ports in its Javadoc. Redis is replaced by `jedis-mock`, the database by SQLite temp files or an
in-memory `DbHandler`, and HTTP peers by loopback servers.

Result of `mvn -o test` on 2026-12-18 (163 test classes, run by Surefire):

| Java package (`com.openjiuwen.manager.server.`…) | Test classes | Tests |
|---|---:|---:|
| (root: `App`, process group runner, start services) | 3 | 16 |
| `core.agentdefinition` | 1 | 16 |
| `core.applicationconfig` | 11 | 67 |
| `core.approval` | 2 | 38 |
| `core.authz` | 3 | 27 |
| `core.deployment` | 5 | 68 |
| `core.importexport` | 7 | 83 |
| `core.instance` | 9 | 88 |
| `core.instanceaccess` | 2 | 16 |
| `core.instanceresource` | 3 | 69 |
| `core.quota` | 6 | 63 |
| `core.skillupload` | 5 | 75 |
| `core.template` | 30 | 443 |
| `core.userconsole` | 4 | 46 |
| `infrastructure` | 15 | 164 |
| `infrastructure.errors` | 4 | 24 |
| `infrastructure.logmasking` | 1 | 12 |
| `infrastructure.web` | 2 | 6 |
| `managerconfigpush` | 3 | 135 |
| `models` | 1 | 5 |
| `routers` | 20 | 348 |
| `schedulers` | 2 | 9 |
| `schemas` | 16 | 132 |
| `security` | 8 | 121 |
| **Total** | **163** | **2071** (0 failed, 0 skipped) |

No test is disabled, and no test is tagged `integration`: the suite needs no external service.

Coverage of the 93 Python test files under `manager_server/tests`: 87 are referenced by name from Java tests.
The other six are:

| Python test file | Status |
|---|---|
| `integration/test_log_masking_integration.py` | Not ported. It needs a running service stack. The log-masking engine and routes are covered by `infrastructure.logmasking.EngineTest` and the application-config router tests. |
| `system_tests/test_manager_auth_http_e2e.py` | Not ported. It is an end-to-end test against a deployed service. Auth guards are covered by the router tests (`routers/AuthTestSupport`). |
| `unit_tests/test_manager_web_routing.py` | Not in this module. It tests `manager_web.py`, which is ported in `manager/manager-web`. |
| `unit_tests/manager/test_user_web_tls.py` | Not in this module. It tests a shell script under `deploy/`, not `manager_server` code. |
| `unit_tests/manager/test_deploy_tool_programmatic.py` | Not ported. It runs the deploy tool scripts (`render`, `down`) through `subprocess`; the Java side only launches those scripts (`core.deployment.DeployRunner`, covered by `DeployRunnerTest`). |
| `unit_tests/manager/test_agent_template_custom_config.py` | Not ported test-for-test. The `custom_config` round trip is covered in `core.template.AgentTemplateServiceTest` and `routers.TemplateRoutersTest`. |

Two test functions of `test_agent_template_dispatch.py` are only partly covered. Its table-migration part
(adding the `data` column without a reset) is covered by
`AgentDefinitionServiceTest.initTable_existingTableWithoutDataColumn_addsColumnWithoutReset`.
`test_agent_templates_do_not_use_registration_services` (the Keycloak registration routes answer 404) has no
Java counterpart.

### Build and boot check

- `mvn -o -q package -DskipTests` builds `target/manager-server-0.1.6.jar` and the executable
  `target/manager-server-0.1.6-exec.jar`.
- The executable jar was started from an empty directory with `MANAGER_REST_PORT=18765` and a fresh
  `MANAGER_SQLITE_PATH`. Spring Boot started in about 1.3 s, created the SQLite tables, and logged no error.
  Probes:
  - `GET /api/health` → `200 {"status":"ok"}`;
  - `GET /nope` → `404 {"detail":"Not Found"}`;
  - `GET /actuator/health` → `404 {"detail":"Not Found"}` (no actuator routes, as in Python);
  - `POST /api/v1/deployments/` without credentials → `401 {"detail":"unauthorized"}`.

### Python behaviour reproduced on purpose

These are not differences. They are listed because a reader of the Java code might take them for port bugs.

- `ServiceConfigContainerService.update` with a `container_id` rename renames the row but returns empty
  (HTTP 404). Python does the same, because `handler.update` re-reads by the old id. The test
  `update_renameUnbound_renamesRowButReturnsEmptyLikePython` records this.
- `record_/unrecord_service_template_ref_on_runtime` never index `service_config` slots in
  `jid_template_ref`, so the cluster lookup always falls back to the grant table, as in Python
  (`PushTemplateToRuntimeTest.recordAndUnrecord_serviceConfigSlotNotIndexed_noIndexRowAndNoGatewayPush`).
- No trailing-slash redirect: FastAPI runs with `redirect_slashes=False`, and Spring MVC 6+ does not match
  trailing slashes. The only `/` routes (`GET /`, `POST|GET /api/v1/instances/`, `POST|GET /api/v1/deployments/`)
  are the Python ones.
- The upstream test `test_template_ref_slot_contract.py` hard-codes the multi-value slot set without
  `source_config` and fails against its own sources. The Java tests (`TemplateRefTest`,
  `TemplateSlotSchemasTest`) assert the set that the Python backend and frontend actually use.

## Remaining known differences

The parity reviews found 57 items. The ones fixed since then are not listed: pydantic error types and messages
in 422 bodies, pydantic lax-mode JSON coercion (no number-to-string coercion, `dict[str, str]`, `list[str]`),
explicit `null` on defaulted fields, code-point `max_length`, pydantic boolean and integer query parsing,
`@Validated` on routers, code-point sort order, link mTLS (TLS 1.2 minimum, hostname check, DNS pin kept in
enforce mode, port-aware resolution, injectable trust store), the injected `Clock` in instance grants, httpx-style
URL encoding in approval display-name lookups, and the test file that did not compile.

Severity: **low** means only an error message, an error-case status or an exotic input differs; **none** means
no observable difference on the wire.

| # | Area | Difference | Impact | Why kept |
|---|---|---|---|---|
| 1 | Request validation (`routers/TemplateRouters*`, every `{template_id}`/`{policy_id}` handler with a body) | If both the path id is too long (>100 chars) and the body is invalid, FastAPI returns one 422 that lists both. Java returns only the body errors, because Spring validates the body before `checkTemplateId` runs in the handler. | Low. Only the error list of a request that is wrong twice differs; one invalid part gives the same 422 as Python. | Fixing it means binding raw JSON and validating by hand in about 50 handlers. |
| 2 | Request validation (`schemas/*` `priority` fields bound as `Integer`) | A value outside the 32-bit range (above `INT32_MAX` or below `INT32_MIN`) is rejected during JSON binding, so the 422 item is `int_type` "Input should be a valid integer". Pydantic reports `less_than_equal` / `greater_than_equal`. Status and `loc` are the same. | Low. Only `detail[].type` and `msg` differ. | The routers read these fields as `int`; widening them to `Long` touches the quota and instance-resource routers and services. |
| 3 | Request ordering (`routers/ApprovalRouters`) | FastAPI answers a malformed JSON body with 422 before it runs the auth dependencies. Java runs the guards first (in a `@ModelAttribute` method), so an unauthenticated malformed request gets 401/403. | Low. Only requests that are both unauthenticated and malformed differ. | Running the guards first is the safer order and needs no request buffering. |
| 4 | Datetime parsing (`schemas/CommonSchemas.LenientDateTimeDeserializer`) | Naive datetimes in request bodies become UTC `OffsetDateTime`s. Pydantic keeps them naive. | None on the wire: every Python consumer treats naive values as UTC. | `java.time` needs one type for the field; the two former copies were merged into one. |
| 5 | Template search (`core/template/{Permissions,ExecutionGuard,Embedding,AdvancedConfig,React}Template.text()`) | Python `str(x or "")` gives `""` for `0`/`False`; Java `Objects.toString(x, "")` gives `"0"`/`"false"`. | None in practice: only free-text search over string columns uses it. | No string column holds such values. |
| 6 | Template services (Java API only) | List methods return typed `Out` records, not `model_dump(mode="json")` dicts. | None on the wire: the records serialise to the same JSON (`@JsonInclude(ALWAYS)`, snake_case). | Only Java callers see the type. |
| 7 | Log masking (`infrastructure/logmasking/Engine.validatePattern`) | The text after `invalid regex pattern: ` is the Java `PatternSyntaxException` description and index, not the Python `re.error` text. | Low. Same 400 and prefix, different detail text. | Matching every `re.error` message would need a port of `sre_parse`. |
| 8 | K8s quantities (`infrastructure/K8sInventory`) | Python `int()` accepts non-ASCII digits (for example full-width `１２`) and raises `OverflowError` on `inf`; Java returns no value for both. 34 other quantity inputs were compared and match. | Low. Kubernetes does not emit such quantities. | Exotic inputs only. |
| 9 | Database path (`infrastructure/Db`) | A relative `MANAGER_SQLITE_PATH` resolves against the JVM working directory; Python resolves it against the `manager_server` project directory. | Same result when the service is started from the module directory, as the Python service is. Otherwise use an absolute path. | A jar has no package directory to resolve against. |
| 10 | Object storage (`infrastructure/ObsClient`) | A hand-written S3 SigV4 HEAD/GET client replaces the MinIO SDK. No unit test checks the signature against a reference vector. | Unknown until run against a real OBS/S3 endpoint; used by the approval and skill-upload flows. | No reference vector with the same signed headers was available. |
| 11 | JWT (`security/JwtVerify`) | Nimbus parses integer claims at or above 2^63 as `Double`, so such an `exp`/`iat` fails "integer timestamps required"; Python accepts it. | None for real timestamps. | Unreachable in practice. |
| 12 | JWT (`security/JwtVerify.pyInt`) | For string claims (for example `exp="123"`) Java strips every `_`; Python `int()` accepts `_` only between digits. | Low. The token is rejected in both; only the error message differs. | Edge case. |
| 13 | Identity proxy (`core/importexport/Cluster.identityRequest`) | A non-blank invalid JSON reply from the identity center gives "identity center returned invalid JSON"; Python returns the `json.JSONDecodeError` text. | Low. Only the error message differs. | The CPython decoder messages were not reproduced for this path. |
| 14 | Excel export (`core/importexport/Workbook.cellValue`) | Timezone-aware datetimes are written as naive UTC. openpyxl raises `TypeError` ("Excel does not support timezones"), which gives a 500. | Java succeeds where Python fails. Adapters normalise rows first, so no such value was seen. | The Java behaviour is more lenient; changing it would only add a failure. |
| 15 | Startup (`core/deployment/Service.onApplicationReady`) | If `sync_defaults_from_snapshot` fails, Python startup aborts; Java logs a warning and starts. | Low. Only a DB error at startup. | Rethrowing from an `ApplicationReadyEvent` listener does not cleanly abort Spring Boot startup. |
| 16 | Deployments (`core/deployment/DeployRunner.execute`) | An I/O error while creating the work dir or writing `.env.custom` fails the task at once (`部署执行异常: ...`, the verbatim Python message, meaning "deployment execution error"). Python leaves it `running` until `reconcile_stale` marks it `interrupted`. | Low. Only on disk-full or permission errors. | The Java result is clearer and ends in a terminal state either way. |
| 17 | Deployments (`core/deployment/DeployRunner.pump`) | No 64 KiB line limit on deploy-script output (asyncio `readline` stops at 64 KiB). Cancel and timeout kill the child's process tree (`ProcessHandle.descendants`) instead of `killpg` on a new session. | Low. Same effect for `deploy.sh` children. | The JDK has no `setsid`/`killpg`. |
| 18 | Shutdown (`core/deployment/Service.stopExecutorLoop`) | Java waits up to 10 s, then interrupts the workers, which kills running deploy scripts. Python cancels the loop task and leaves in-flight runs to be cancelled when the event loop closes. | Low. Timing only. | Bounded shutdown of an explicit executor. |
| 19 | Env parsing (`core/deployment/Toolkit.parseEnvText`, `EnvBuilder.isIdentifier`) | `str.isidentifier` and `splitlines` are approximated with Java `Character` classes. | None for ASCII keys; rare Unicode identifier code points may differ. | Env keys are ASCII in practice. |
| 20 | Quota usage (`core/quota/WorkspaceQuotaUsage.parseReportedAt`) | The compact ISO basic format (`20260101T120000`), which Python 3.11 `datetime.fromisoformat` accepts, falls back to the current time. The extended forms match. | Low. Only if the gateway sends basic-format timestamps; it does not. | Edge case. |
| 21 | SQL views (`core/userconsole/SharedViews.quote`) | Identifiers are always quoted; SQLAlchemy quotes only when needed. | None: the names are fixed lowercase identifiers, so the SQL means the same. | No functional difference. |
| 22 | Application config (`core/applicationconfig`) | Logging levels and languages are case-mapped with `Locale.ROOT`; Python uses Unicode `str.upper()`/`lower()`. | None for accepted values (all ASCII). | No accepted value changes. |
| 23 | Skill preview (`core/skillupload/Preview.mediaType`) | `mimetypes.guess_type` handles compound suffixes (`x.tar.gz`) and reads the host's `/etc/mime.types`; Java uses a fixed table plus `URLConnection`'s file-name map. | Low. Only the `Content-Type` of preview downloads for extensions outside the image/text tables. | Python's own result depends on the host. |
| 24 | Approvals (`core/approval/ApprovalService`, required string arguments) | Python calls `.strip()` on `None` and fails with `AttributeError` (500); Java treats `null` as empty and raises the `ValueError` equivalent (400). | None in practice: callers always pass strings. | The Java result is the intended validation error. |
| 25 | Approvals (`core/approval/ApprovalService`, `result_data` / `apply_data` columns) | Valid JSON that is not an object (for example a list) is treated as an empty map (400 or "not a sync retry"); Python raises `AttributeError` (500). | Low. Only for corrupted rows. | Edge case with corrupted data. |

## Sources

- Pydantic v2 conversion table and error types: <https://docs.pydantic.dev/latest/concepts/conversion_table/>,
  <https://docs.pydantic.dev/latest/errors/validation_errors/> (documentation, unverified against a tagged
  release).
- FastAPI request validation (`RequestValidationError`, 422 body): <https://fastapi.tiangolo.com/tutorial/handling-errors/>
  (documentation, unverified against a tagged release).
- CPython 3.11 `json`, `re`, `mimetypes`, `datetime.fromisoformat`: <https://github.com/python/cpython/tree/3.11/Lib>
  (code repository, unverified against a tagged release).
