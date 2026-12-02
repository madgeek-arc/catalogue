# Catalogue — Configuration

Properties are bound by `src/main/java/gr/uoa/di/madgik/catalogue/config/CatalogueLibProperties.java`
(`@ConfigurationProperties("catalogue-lib")`, `@Validated`) and set in the host application. The jar
publishes their metadata, so IDEs show the descriptions.

| Property | Required | Default | Description |
|---|---|---|---|
| `catalogue-lib.model.validation.enabled` | No | `true` | Validate created and updated resources against their model |
| `catalogue-lib.model.validation.base-url` | **Yes** when validation is enabled | — | Base URL for relative vocabulary lookups. Startup fails if it's missing |
| `catalogue-lib.model.validation.allow-private-addresses` | No | `false` | Let URL field values point to loopback, private, link-local and other non-public addresses. Vocabulary lookups aren't affected |
| `catalogue-lib.model.snippet-template-ttl` | No | `10m` | Maximum age of a cached snippet template |
| `catalogue-lib.model.validation.url.on-unavailable` | No | `reject` | `reject` or `accept` a strict URL whose host is unavailable: timeout (including a TLS handshake timeout), refused, reset or prematurely closed connection, DNS timeout, or a 5xx, 408 or 429 answer. A URL pointing to a non-public address, with an unknown host or a failed TLS handshake, or not checked within `total-timeout`, is rejected either way ([ADR 0004](decisions/0004-unavailable-remote-ends-fail-validation-unless-accepted.md)) |
| `catalogue-lib.model.validation.url.connect-timeout` | No | `3s` | Connect timeout of strict URL checks, also applied to the TLS handshake |
| `catalogue-lib.model.validation.url.response-timeout` | No | `5s` | Response timeout of strict URL checks |
| `catalogue-lib.model.validation.url.concurrency` | No | `8` | Strict URLs of one submission checked at the same time |
| `catalogue-lib.model.validation.url.total-timeout` | No | `30s` | Time limit for all strict URL checks of one submission, including resolving their hosts. URLs still unchecked fail validation, whatever `url.on-unavailable` says ([ADR 0005](decisions/0005-strict-url-checks-run-concurrently-within-a-time-budget.md)) |
| `catalogue-lib.model.validation.url.max-redirects` | No | `5` | Redirects followed while checking a URL; a longer chain fails the URL |
| `catalogue-lib.model.validation.url.user-agent` | No | `Mozilla/5.0 (compatible; CatalogueLinkChecker)` | `User-Agent` header of strict URL checks; some sites refuse requests without a recognisable one |
| `catalogue-lib.model.validation.vocabulary.on-unavailable` | No | `reject` | `reject` or `accept` a value whose vocabulary is unavailable. Only vocabularies with an absolute URL; lookups resolved against `base-url` always fail when unavailable. A 404 always fails |
| `catalogue-lib.model.resource-type-sync.on-create` | No | `false` | Create the derived registry resource type when a model is created |
| `catalogue-lib.model.resource-type-sync.on-update` | No | `false` | Update the derived registry resource type, in the background, when a model is updated |
| `catalogue-lib.model.resource-type-sync.executor.pool-size` | No | `1` | Threads applying background resource type updates. Above 1, updates of the same model may apply out of order ([ADR 0001](decisions/0001-resource-type-sync-runs-on-dedicated-single-thread-executor.md)) |
| `catalogue-lib.model.resource-type-sync.executor.queue-capacity` | No | `100` | Pending background updates; when full, the update runs in the request thread |
| `catalogue-lib.web.forms.enabled` | No | `true` | Register `FormsController` (servlet applications only) |
| `catalogue-lib.web.data-request.enabled` | No | `false` | Register `DataRequestController` (`POST /request/default`) ([ADR 0002](decisions/0002-data-request-endpoint-disabled-by-default.md)) |
| `catalogue-lib.web.error-handler.enabled` | No | `true` | Register `GenericExceptionController`. It also backs off when the host defines a bean of that type |
| `catalogue-lib.data-request.allow-private-addresses` | No | `false` | Let `POST /request/default` target non-public addresses (turns off both the pre-request and the connect-time check) |
| `catalogue-lib.data-request.connect-timeout` | No | `10s` | Connect timeout of data requests |
| `catalogue-lib.data-request.response-timeout` | No | `30s` | Response timeout of data requests |
| `catalogue-lib.data-request.allowed-hosts` | No | empty (any public host) | Hosts data requests may target, matched case-insensitively |
| `catalogue-lib.data-request.allowed-headers` | No | `Accept`, `Accept-Language` | Request headers forwarded to the target; others are dropped |
| `catalogue-lib.data-request.max-response-size` | No | `256KB` | Larger responses fail with 502 |

### Accepting values while a remote end is down

Strict URL checks and lookups in vocabularies with an absolute URL fail validation when the remote
end is unavailable. To store such values unverified instead, with a `WARN` for each:

```yaml
catalogue-lib:
  model:
    validation:
      url:
        on-unavailable: accept
      vocabulary:
        on-unavailable: accept
```

URLs pointing to non-public addresses, unknown hosts, error answers other than 5xx, 408 and 429,
failed TLS handshakes, and URLs not checked within `url.total-timeout` still fail
([ADR 0004](decisions/0004-unavailable-remote-ends-fail-validation-unless-accepted.md)).

## Registry settings

Catalogue reads no `registry.*` keys itself. Settings that affect it:

- `registry.resource-type-init.location` (default `classpath*:resourceTypes`) loads the bundled
  `model` resource type.
- `registry.jaxb.include-packages` builds the `JAXBContext` used for XML payloads.
- `spring.flyway.enabled` runs catalogue's repeatable migration on the registry database.

## Example (placeholders only)

```properties
catalogue-lib.model.validation.base-url=https://<host>/<context-path>
catalogue-lib.model.resource-type-sync.on-create=true
catalogue-lib.model.resource-type-sync.on-update=true
```

## Environments

- Tests: `src/test/resources/application.yml` is empty. Tests construct objects directly, except
  `CatalogueConfigurationTest`, which sets properties on an `ApplicationContextRunner`.
- Hosts: values are set per deployment through environment variables or an external configuration.
  They aren't stored in the repository.

## Secrets

None. Vocabulary endpoints are called without credentials. (`ModelResponseValidator`)
