# BASE_API: ms-base-infra (manager-server)

Ports of `manager_server/infrastructure/{http_relay,obs,jiuwenclaw_importer,template_ref,match_expr,k8s_inventory}.py`
and `infrastructure/log_masking/{__init__,engine}.py`. Package: `com.openjiuwen.manager.server.infrastructure`
(log masking: `...infrastructure.logmasking`).

## Conventions

- Python `ValueError` -> `IllegalArgumentException` with the **same message** (callers that turn it into a
  422 / AppError should catch `IllegalArgumentException`).
- Free-form inputs (`match_expr`, `template_ref`) are `Object`: `null`, `String`, `List`, `Map`, numbers,
  or Jackson `JsonNode` (converted internally). Python `str()` / `repr()` / `json.dumps` semantics are reproduced
  by the package-private helper `PyCompat`.
- A canonical `match_expr` is `List<String>` (empty = match-all, several = OR) or a single `String`.
- Python `(a, b)` tuples returned by iterators -> `List<Map.Entry<String, String>>`.

## MatchExpr (final, static) - `match_expr.py`

```java
Set<String> ALLOWED_MATCH_NAMES;          // user_id, group_id, bot_id
Set<String> AGENT_RESOURCE_MATCH_NAMES;   // user_id, group_id
Object  canonicalizeMatchExpr(Object value);
String  matchKey(Object expr);
Object  mergeMatchExprs(List<?> matchExprs);
boolean matchExprIsUnconditional(Object value);
Object  validateMatchExpr(Object value);                         // throws IllegalArgumentException("invalid match_expr: ...")
Object  validateMatchExpr(Object value, Set<String> allowedNames); // null -> ALLOWED_MATCH_NAMES
Object  validateAgentResourceMatchExpr(Object value);
boolean evaluateMatchExpr(Object value);
boolean evaluateMatchExpr(Object value, String userId, String groupId, String botId);
List<Map.Entry<String,String>> iterEqualityBinds(Object value);
List<Map.Entry<String,String>> iterFieldLiterals(Object value);
List<Map.Entry<String,String>> iterFieldLiterals(Object value, Set<String> fields);
boolean matchExprMentionsValue(Object value, String field, String literal);
```

`ast.parse(mode="eval")` is replaced by `MatchExprParser` (package-private), a Python-expression tokenizer and
parser. It was checked against CPython 3.9 on about 150 inputs: same validation messages, evaluation,
literal extraction and `match_key`.

## TemplateRef (final, static) - `template_ref.py`

```java
Set<String> KNOWN_SLOT_KEYS;                    // = TemplateSlotSchemas.TEMPLATE_REF_SLOTS
Set<String> SINGLE_VALUE_TEMPLATE_REF_SLOTS;
Map<String, List<String>> normalizeTemplateRef(Object value);          // LinkedHashMap, throws IAE
Map<String, List<String>> normalizeTemplateRefOptional(Object value);  // null -> null
void validateSingleValueTemplateRefSlots(Map<String, List<String>> templateRef);
Map<String, List<String>> readTemplateRefFromRow(Object row);          // row = Map<String,Object> DB row
Map<String, List<String>> mergeTemplateRef(Map<String, List<String>> base, Object patch);
Map<String, Object> applyTemplateRefToUpdates(Map<String, Object> updates, Object existingRow);
Map<String, Object> applyTemplateRefToUpdates(Map<String, Object> updates);
```

## HttpRelay (@Component) - `http_relay.py`

```java
static String encodedTail(HttpServletRequest request, String prefix, String decoded); // prefix e.g. "/idp/v1/"
static String quote(String value);                       // urllib.parse.quote(value, safe="/")
ResponseEntity<byte[]> relay(HttpServletRequest request, String upstreamUrl, String tag);
ResponseEntity<byte[]> relay(HttpServletRequest request, String upstreamUrl, String tag,
                             double timeoutSeconds, boolean followRedirects, String identityBase /* nullable */);
```

On transport failure it returns 502 with body `"<tag> relay failed"`, as Python does. It uses `java.net.http`
over HTTP/1.1 and no environment proxy. gzip/deflate bodies are decoded, as httpx does, and `content-encoding`
is dropped. Unknown codings are passed through still encoded, with the header kept.

## Obs (@Component) - `obs.py`

```java
Obs.ClientAndBucket getClient();   // record (ObsClient client, String bucket)
// throws ObsNotConfiguredError("object storage is not configured")
//        ObsEndpointInvalidError("object storage endpoint is invalid")
```

- `ObsError extends RuntimeException`. `ObsNotConfiguredError` and `ObsEndpointInvalidError` extend `ObsError`.
- `ObsClient` replaces `minio.Minio`. It signs requests with AWS SigV4 and supports path-style or
  virtual-host-style addressing.
  - `ObjectStat statObject(String bucket, String key) throws IOException`. `ObjectStat(Map<String,String> metadata, long size)`
    has lower-cased header keys, for example `x-amz-meta-sha256`.
  - `InputStream getObject(String bucket, String key) throws IOException`. The caller closes the stream.
  - An S3 error response throws `ObsStorageError extends ObsError`, with `code()` (e.g. `NoSuchKey`) and
    `status()`. This plays the part of `minio.error.S3Error`. An unexpected status with no error body throws
    `IOException`, which plays the part of minio's `ValueError`.
- TLS verification is on unless `JIUWENSWARM_SSL_VERIFY` is one of `""`, `0`, `false`, `no` or `off`.

## JiuwenclawImporter (@Component) - `jiuwenclaw_importer.py`

```java
List<String> REPO_ROOT_ENV_KEYS;
Optional<Path> resolveJiuwenclawRepoRoot();
Path ensureJiuwenclawImportable();            // throws IllegalStateException (Python ImportError)
Path ensureJiuwenclawImportable(Path repoRoot);
Path importJiuwenclawModule(String moduleSuffix); // returns the module's .py file; the JVM cannot import Python
```

## K8sInventory (@Component) - `k8s_inventory.py`

```java
static Map<String,String> COMPONENT_LABEL_SELECTORS;  // gateway, runtime, agentserver (ordered)
NamespaceInventory listComponentInventory(String namespace);   // never throws
static String formatCpuMillicores(String raw);    // null when unparseable
static String formatMemoryMib(String raw);
static String formatCpuFromNanocores(Object nano);
static String formatMemoryFromBytes(Object nbytes);
```

- `NamespaceInventory(String namespace, List<ComponentInventory> components, String k8sError)` is a record.
- `ComponentInventory` is a mutable class. It has `type()`, `pods()`, `podsError()`, `metricsError()` and
  setters.
- `PodInventoryItem(name, phase, ready, restarts, startedAt, cpu, memory, cpuLimit, memoryLimit)` is a record.
- Component types are plain strings: `"gateway"`, `"runtime"`, `"agentserver"`.
- It uses the fabric8 client. Credentials come from `MANAGER_DEPLOY_KUBECONFIG`, then from
  `MANAGER_DEPLOY_TOKEN` + `MANAGER_DEPLOY_API_SERVER`, then from the in-cluster service account.

## logmasking.Engine (final, static) - `log_masking/engine.py`

```java
String DEFAULT_REPLACEMENT = "******"; int MAX_PATTERN_LENGTH = 512; int MAX_REPLACEMENT_LENGTH = 64;
List<CompiledMaskingRule> compiledDefaultRules();
String normalizeRuleId(String ruleId);
String normalizeReplacement(String value);
void   validatePatternStructure(String pattern);
void   validatePatternPerformance(Pattern pattern);   // and (Pattern, double limitSec)
String validatePattern(String pattern);                // and (String, boolean checkStructure, boolean checkPerformance)
Pattern compilePythonRegex(String pythonPattern);      // Python re syntax -> java.util.regex
```

`CompiledMaskingRule(String ruleId, String pattern, Pattern compiled, String replacement, String name, int priority, boolean withFingerprint)`

- `pattern()` is the **Python** regex source, which is what Python's `rule.pattern.pattern` gives. Seed this
  text into the DB and push it to the Gateway.
- `compiled()` is the Java translation. Use it only for local checks.
