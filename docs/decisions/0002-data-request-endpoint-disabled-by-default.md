---
status: accepted
date: 2026-11-26
---
# Data Request Endpoint Is Disabled by Default and Limited to Plain GETs

## Context and Problem Statement

`POST /request/default` makes the server fetch a URL supplied in the request body and returns the
(optionally JSONPath/XPath-extracted) response. It exists for `TypeInfo.prefill`. It was registered in
every servlet application that included the library, accepted any HTTP method, request body and
headers, and relied on the host to restrict who may call it. A host that did not list `/request/**` in
its security configuration exposed an anonymous proxy: callers could send arbitrary requests to any
public host from the server's address.

How should the library expose the endpoint?

## Decision Drivers

* Secure by default: a host that forgets a security rule must not expose an open fetcher.
* Hosts that use prefill should keep working through configuration, without code changes.
* The change must fit the 10.0.0 release.

## Considered Options

* Keep it enabled and unrestricted, leaving protection to the host
* Disable it by default and, when enabled, perform only plain `GET`s
* Resolve prefill from the stored model and field instead of a client-supplied URL
* Remove the endpoint

## Decision Outcome

Chosen option: "Disable it by default and, when enabled, perform only plain `GET`s", because it closes
the exposure for every host that does not use the endpoint and keeps the request format for hosts that
do, with a change small enough for 10.0.0.

- The endpoint is registered only when `catalogue-lib.web.data-request.enabled` is `true`.
- Only `GET` is performed; a missing method means `GET`. Other methods and a non-empty body get 400
  without a request being sent.
- Only headers in an allowlist are forwarded; the rest are dropped.
- An optional host allowlist refuses other hosts with 400.
- Responses over a size limit and upstream 5xx responses get 502.

### Consequences

* Good, because hosts that do not need the endpoint are no longer exposed, whatever their security
  configuration.
* Good, because, where enabled, the server cannot be used to send state-changing requests, nor, with
  the default header allowlist, to forward credentials.
* Good, because a host allowlist can restrict the endpoint to known prefill sources.
* Bad, because hosts that use the endpoint must enable it, and requests with another method, a body or
  other headers now fail.
* Bad, because the target URL is still chosen by the caller: when enabled, the host must restrict who
  may call `/request/default`, and without a host allowlist any public host can be fetched from the
  server's address.

### Confirmation

`CatalogueConfigurationTest#dataRequestEndpointIsOffUnlessEnabled`, and in
`DefaultDataRequestServiceTest`: `nonGetRequestIsRejectedWithoutBeingSent`,
`requestWithBodyIsRejectedWithoutBeingSent`, `missingMethodMeansGet`, `onlyAllowedHeadersAreForwarded`,
`hostOutsideAllowlistIsRejectedWithoutBeingSent`, `upstreamServerErrorBecomesBadGateway` and
`responseLargerThanTheLimitBecomesBadGateway`.

## Pros and Cons of the Options

### Keep it enabled and unrestricted, leaving protection to the host

* Good, because nothing changes for hosts.
* Bad, because every host that misses the security rule exposes an open proxy.

### Disable it by default and, when enabled, perform only plain `GET`s

* Good, because no host is exposed unless it opts in, and opted-in hosts keep the request format.
* Bad, because the caller still chooses the target URL when the endpoint is enabled.

### Resolve prefill from the stored model and field instead of a client-supplied URL

* Good, because the caller can no longer choose the URL, which removes the remaining exposure.
* Bad, because it needs a new request contract and frontend changes, more than 10.0.0 allows.

### Remove the endpoint

* Good, because there is no exposure at all.
* Bad, because hosts that use `TypeInfo.prefill` lose it with no replacement in 10.0.0.

## More Information

Targets are also limited to public addresses, checked before the request and at connect time
([ADR 0003](0003-outbound-requests-to-submitted-urls-are-address-checked-at-connect-time.md)). The
allowlists, size limit and timeouts are set with `catalogue-lib.data-request.*` (see
[configuration](../configuration.md)). Revisit when prefill can be resolved server-side.
