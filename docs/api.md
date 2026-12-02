# Catalogue — API

Catalogue's controllers are registered in servlet **host applications** by the `CatalogueConfiguration`
auto-configuration and share the host's base URL, context path, security filter chain and springdoc
OpenAPI document. Each can be switched off with `catalogue-lib.web.<name>.enabled` or replaced by a
host bean of the same type.

| Item | Value |
|---|---|
| Base URL | The host's |
| Authentication | None. The consuming application guards the paths below (see [security-model.md](security-model.md)) |
| OpenAPI | Included in the host's springdoc document (`/v3/api-docs` by default) |
| Errors | RFC 7807 `ProblemDetail` with the trace ID, from `GenericExceptionController` |

## Endpoint groups

`FormsController` serves the model paths both at the root and under `/forms` (for example `/models`
and `/forms/models`); the resource type preview exists only under `/forms`. `DataRequestController` is registered only when
`catalogue-lib.web.data-request.enabled=true`.

| Group | Paths | Purpose | Controller |
|---|---|---|---|
| Models | `POST/GET /forms/models`, `GET/PUT/DELETE /forms/models/{id}` | Manage form models. `DELETE` returns 204 | `FormsController` |
| Resource types | `POST /forms/resourceTypes` (body: a `Model`) | Return the registry resource type derived from a model (200), merged onto the existing resource type of the same name. Nothing is saved | `FormsController` |
| Data request (off by default) | `POST /request/default` (body `DataRequest`: method, url, headers, body, params, expression, contentType) | Perform an outbound `GET` to a public address and extract a value with JSONPath/XPath. Other methods, a request body, non-public targets and hosts outside `catalogue-lib.data-request.allowed-hosts` get 400; only allowlisted headers are forwarded; upstream 5xx and oversized responses get 502 | `DataRequestController` |

## Errors

`GenericExceptionController` is a `@RestControllerAdvice` at **highest precedence** with a catch-all
handler, so it handles exceptions for every controller of the host application, not only catalogue's.
A host advice for the same exception types wins only with a higher precedence.

| Exception | Status |
|---|---|
| `ValidationException`, `ServiceException`, `UnsupportedSearchParameterException` | 400 (a validation error caused by URL field values also lists them in `invalidUrls`, see [URL validation errors](#url-validation-errors)) |
| `InsufficientAuthenticationException` | 401 |
| `AccessDeniedException` | 403 |
| `ResourceNotFoundException` | 404 |
| `ResourceAlreadyExistsException` | 409 |
| `MissingResourceEmbeddingsException`, `SQLException`, `DataAccessException` | 422 |
| `UnsupportedOperationException` | 501 |
| `ResourceException`, `HttpClientErrorException` | their own status |
| `MethodArgumentNotValidException` and other Spring `ErrorResponse` exceptions | their own status |
| Anything else | 500, with a generic message. The exception is logged at `ERROR` |

### URL validation errors

Strict URL checks run after the other field validations of a submission pass. When they fail, the
problem detail carries every failed URL, in field order, in an `invalidUrls` property:

```json
"invalidUrls": [
  { "field": "webpage", "url": "https://example.org/missing", "reason": "status", "status": 404 },
  { "field": "logo", "url": "http://169.254.169.254/", "reason": "not-allowed" }
]
```

`reason` is one of `not-allowed` (non-public address, before the request or at connect time, including
a redirect to a host name that resolves to one), `status` (non-success answer, too many redirects, or a
redirect to a non-public IP address or a non-http(s) URL, with the 3xx code), `unknown-host`, `unavailable` (only when `catalogue-lib.model.validation.url.on-unavailable`
is `reject`), `timeout` (not checked within `catalogue-lib.model.validation.url.total-timeout`) and
`error` (any other failure, such as a failed TLS handshake or a malformed answer). `status` is present
for `status` and for `unavailable` answers.
