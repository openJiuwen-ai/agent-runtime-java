---
title: "Metadata construction and header filtering"
author: fujilie
id: S_02_metadata-and-header-filtering
type: S
modules:
  - query-ingress
files:
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportLocaleTest.java
---

# Metadata construction and header filtering

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java), GitCode, 2026 (code repository).

Request metadata is attached to a `ServeRequest` for audit and telemetry. It carries headers, query parameters, the path and the body. Credential and session headers are removed before the metadata leaves the ingress, and the removal does not depend on the default locale of the process.

## Scope and entry point

[`QueryIngressSupport.buildMetadata`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java) takes the request headers, query parameters, path and parsed body. It lower-cases each header name with `Locale.ROOT`, keeps the first value of every header that is not excluded, and returns a new map. The excluded names are `authorization`, `cookie`, `set-cookie`, `x-api-key`, `proxy-authorization` and `x-csrf-token`.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| A credential header in any letter case | `buildMetadata` | The header is absent from `metadata.headers` | Other headers are unchanged |
| A non-credential header | `buildMetadata` | The header is present under its lower-cased name | The first value is kept |
| The process default locale maps `I` to a dotless letter | `buildMetadata` | The same result as under any other locale | No locale state is read |

The method returns a new map on every call and does not modify the passed headers. A caller that receives a metadata map can therefore not affect a later request through it.

The comparison must use a fixed locale. Under a Turkish default locale, the default-locale lower-casing turns `AUTHORIZATION` into a word with a dotless `i`, which does not match the excluded name and lets the credential through. [Fix record](../../bugfix/B_20261211_locale-root-header-filter.md) describes that defect.

## Implementation and regression checks

[`QueryIngressSupport`](../../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java)

- [`QueryIngressSupportLocaleTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportLocaleTest.java) · `turkishLocaleStillFiltersCredentialHeaders`
- [`QueryIngressSupportLocaleTest`](../../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportLocaleTest.java) · `turkishLocaleKeepsNonCredentialHeaders`

Both tests set the default locale to `tr_TR` for the duration of the call and restore it afterwards. They call the method directly with an `HttpHeaders` instance and assert on the returned map. The second test guards against removing too much: a request identifier header survives the same filter that removes credentials. The tests do not cover a multi-valued header, where only the first value is kept.
