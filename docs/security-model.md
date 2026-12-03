# Catalogue — Security model

## Authentication and authorisation

The library defines no security configuration. Its controllers are added to the servlet application
that includes it and can be switched off with `catalogue-lib.web.*.enabled`; the data request endpoint
is off unless enabled ([ADR 0002](decisions/0002-data-request-endpoint-disabled-by-default.md)).

## Responsibility of the consuming application

Guarding the library's REST paths is the responsibility of the application that includes it. Cover
every path in the application's security configuration: `/forms/**`, `/models/**` and, when enabled,
`/request/default` (relative to the context path; the model paths are served both at the root and
under `/forms`). A rule that only lists some of them leaves the rest open.

| Endpoint | Risk | Evidence | Recommended rule |
|---|---|---|---|
| `POST /request/default` (when enabled) | Outbound `GET` to a caller-chosen URL, response returned to the caller. Limited to public addresses and, when set, `allowed-hosts` | `controller/DataRequestController`, `service/DefaultDataRequestService` | Authenticated users at minimum |
| `POST/PUT/DELETE /forms/models**` and `/models**` | Changing models changes the validation rules for every resource | `FormsController` | Admin only |
| `POST /forms/resourceTypes` | Returns the resource type derived from a model, including the existing resource type it is merged onto; nothing is saved | `FormsController` | Admin only |

## Outbound requests from submitted data

Addresses are checked before the request and again on the addresses being connected to
([ADR 0003](decisions/0003-outbound-requests-to-submitted-urls-are-address-checked-at-connect-time.md)).
Strict URL checks skip the DNS lookup before the request and leave host names to the connect-time
check ([ADR 0005](decisions/0005-strict-url-checks-run-concurrently-within-a-time-budget.md)).

| Request | Target | Protection | Evidence |
|---|---|---|---|
| Data request | URL in the request body | `GET` only, no request body, only `allowed-headers` forwarded (default `Accept`, `Accept-Language`). Host must be in `allowed-hosts` when set. Only `http`/`https` URLs whose host resolves to public addresses. Loopback, private, link-local (including cloud metadata), carrier-grade NAT, multicast, IPv6 unique-local and IPv6 transition addresses embedding an IPv4 address (IPv4-compatible, NAT64, 6to4, Teredo) get 400, as do numeric hosts other than a dotted-decimal IPv4 address. The check runs before the request and again on the addresses being connected to, so a host that resolves differently the second time (DNS rebinding) is refused too. Redirects aren't followed. 10 s connect and 30 s response timeouts, 256 KB response cap | `DefaultDataRequestService`, `PublicAddressGuard`, `PublicAddressSelector`, `DefaultDataRequestServiceTest`, `PublicAddressSelectorTest` |
| URL field validation | Submitted URL values of fields with strict validation | Same address rules. Before the request, the scheme and the host's form are checked, and a host written as an IP address must be public; host names are resolved once, by the HTTP client, and the addresses connected to are checked, on every redirect hop too. A refused address always fails validation, even with `url.on-unavailable=accept` (a redirect to a non-public IP address or a non-http(s) URL is refused before it is followed and reported as a `status` failure with the 3xx code; a redirect to a host name is refused at connect time as `not-allowed`). At most 5 redirects, 3 s connect and 5 s response timeouts; per submission 8 at a time and 30 s in total, including host resolution; URLs not checked in that time fail. A GET fallback asks only for the first byte, and every check closes its connection after the status line without reading the body. Each submission holds its request thread while its URLs are checked, up to `total-timeout`, and nothing limits checks across submissions, so rate-limit submissions upstream. The `unknown-host` and `not-allowed` reasons tell a submitter whether a host name exists and resolves to a non-public address | `ModelResponseValidator#validateUrl`, `ModelResponseValidatorTest$UrlAddressGuard`, `ModelResponseValidatorTest$BlockedUrlsUnderLenientPolicy` |
| Vocabulary validation | Vocabulary URL from the model, or `catalogue-lib.model.validation.base-url` | Not address-checked: the host comes from configuration, and a model url parameter placed in the scheme or host is rejected, so submitted values never choose it. The submitted value is split on `/` and each part percent-encoded as a path segment (`.`/`..` rejected); url parameter values, read from other fields of the resource, are fully encoded. Redirects are followed within the same origin, or to public addresses. A value that is itself an absolute URL is accepted without a lookup | `ModelResponseValidator#vocabularyLookupUri`, `ModelResponseValidatorTest$VocabularyLookupUri` |

`catalogue-lib.data-request.allow-private-addresses` and
`catalogue-lib.model.validation.allow-private-addresses` turn the address check off for deployments
that need internal targets.

## Input validation

Model-driven validation covers types, patterns, required fields, dates, URLs and vocabularies, and
rejects fields not defined in the model. When no model, or more than one, exists for a
resource type, validation is skipped with a `WARN`.

## Error handling

`GenericExceptionController` handles exceptions for every controller of the application at highest
precedence. Unexpected exceptions return 500 with a generic message. Details are only logged.

## Logging and personal data

- With `DEBUG`, the full resource being validated is logged (`ModelResponseValidator#validate`).
  Avoid this in production for types holding personal data.
- Error responses include a trace ID.

## Secrets

The library holds none.
