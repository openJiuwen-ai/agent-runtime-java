---
title: Credential header survived filtering under a Turkish default locale
author: fujilie
id: B_20261211_locale-root-header-filter
type: B
modules:
  - query-ingress
commit: 0f1d3cab423ae37e101d5cf0487585473a0f439d
issue: https://gitcode.com/openJiuwen/agent-runtime-java/issues/155
files:
  - service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java
  - service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportLocaleTest.java
---

# Credential header survived filtering under a Turkish default locale

> Change · openJiuwen contributors, [0f1d3cab4](https://gitcode.com/openJiuwen/agent-runtime-java/commit/0f1d3cab423ae37e101d5cf0487585473a0f439d), GitCode, 2026-12-11 (code repository).

The query ingress removes credential headers before request metadata reaches the agent context. Under a Turkish default locale, an upper-case `Authorization` header was not recognized and passed into the metadata. The comparison now uses a fixed locale.

## Reproduction and cause

Start the service with the default locale set to `tr_TR` and send a query request with an `Authorization` header. The header is expected to be absent from the request metadata. It was present.

The filter lower-cased each header name with the no-argument `toLowerCase`, which follows the default locale. Turkish maps a dotted upper-case `I` to a dotless lower-case `i`. The resulting name did not equal any entry of the excluded set, so the header was copied into the metadata.

## Correction and regression

The name is now lower-cased once with `Locale.ROOT` and the result is used for both the comparison and the stored key. [Metadata construction and header filtering](../specs/query_ingress/S_02_metadata-and-header-filtering.md) holds the current contract.

[`QueryIngressSupport`](../../../service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/query/QueryIngressSupport.java) · [`QueryIngressSupportLocaleTest`](../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportLocaleTest.java)

- [`QueryIngressSupportLocaleTest`](../../../service/agent-service-app/src/test/java/com/openjiuwen/service/app/controller/query/QueryIngressSupportLocaleTest.java) · `turkishLocaleStillFiltersCredentialHeaders`

The commit also changes five other lower-casing sites, in four files, that compare configuration keywords or protocol names. The change adds six `Locale.ROOT` lower-casing calls in production code in total, one of them in the filter above. Those other sites have no dedicated locale test. The fix changes no public type or configuration key. Under any locale other than Turkish and Lithuanian the produced names are identical to before.
