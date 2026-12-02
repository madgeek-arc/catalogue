# Catalogue — Testing

| Class | Test cases | Covers |
|---|---|---|
| `service/ModelResponseValidatorTest` | 79 (in `@Nested` classes, so surefire's summary line for the outer class shows 0) | Field-type validation (phone, email, patterns, numbers, dates, vocabularies, nested sections), an integration run against the test model and resource JSON, `dependsOn` lookups using the model of the current validation, URL fields pointing to non-public addresses (before the request, and at connect time for IP addresses and host names), encoding of vocabulary lookup URLs, same-origin redirect check; against a local server: strict URL statuses, HEAD→GET fallback (on 405 and other HEAD errors, not on 429), the body of a GET left unread, the User-Agent header, timeouts, refused, reset and closed connections, unknown hosts and DNS timeouts (through a stub resolver) and TLS failures under both `on-unavailable` settings, redirect limit, concurrent and de-duplicated checks, the total time limit (including host resolution) enforced under both settings, every failed URL reported, non-public addresses rejected under the lenient setting, unavailable vocabularies, vocabulary values sent encoded, classification of unknown hosts, DNS timeouts, guard refusals, timeouts, closed and reset connections (including the native transport's plain `IOException`), TLS and protocol failures |
| `service/ModelResourceTypeMapperTest` | 31 | Deriving registry resource types and index fields from models |
| `service/DefaultDataRequestServiceTest` | 14 | Non-public targets, non-GET methods, request bodies and hosts outside the allowlist refused before sending, a non-public address reached at connect time (DNS rebinding) refused with 400, header allowlist, parameter expansion and JSONPath extraction against a local server, no redirect following, response timeout, upstream 5xx and oversized responses as 502 |
| `http/PublicAddressGuardTest` | 56 | Address classification (including IPv6 transition and reserved ranges), non-canonical numeric hosts, blocked schemes and hosts, opt-out, the pre-request check without a DNS lookup |
| `http/PublicAddressSelectorTest` | 7 | Connect-time refusal of loopback literals and hostnames against a local server, opt-out, mixed and unresolved address lists |
| `UiElementsTest` | 1 | UI model construction |
| `controller/FormsControllerTest` | 4 | Model routes under both `/models` and `/forms/models`, DELETE → 204, no bulk delete, resource type preview only under `/forms` and returning 200 |
| `config/CatalogueConfigurationTest` | 11 | Auto-configuration: beans back off to host beans, no `ObjectMapper` contributed, host keeps `applicationTaskExecutor`, sync executor settings, web beans only in servlet applications and switchable, data request endpoint off unless enabled, host exception-advice subclass replaces the library's |
| `service/DefaultModelServiceTest` | 2 | Facets that are not indexed are rejected; a model update returns before its resource type update runs |
| `controller/GenericExceptionControllerTest` | 8 | Client disconnects get no error response, serialization and I/O failures are 500s, `invalidUrls` listed on URL validation errors |
| `service/SnippetTemplateCacheTest` | 9 | Snippet template caching and eviction on model writes |
| `domain/SnippetTemplateTest` | 4 | Snippet template rendering |

Fixtures: `src/test/resources/test-model.json`, `test-resource.json`. `application.yml` is empty.
HTTP calls in the validator tests go to a local `HttpServer` or are mocked.

## Running

```bash
mvn test
mvn test -Dtest='ModelResponseValidatorTest*'
```

Result on `version/10.0.0`: 226 tests, 0 failures. No external services are needed.

## Stress test

`service/ModelResponseValidatorStressTest` (3 tests, about 7 s) is tagged `stress` and left out of the
default build:

```bash
mvn test -Dtest=ModelResponseValidatorStressTest -Dgroups=stress -DexcludedGroups=
```

It runs strict URL checks against local servers that answer late, never answer, refuse HEAD (405, 501,
403), stream an endless body, redirect in a loop, refuse or drop connections, or answer 404, 410, 403,
429 and 5xx. It checks:

- the reason reported for every URL of a 120-URL submission, under both `on-unavailable` settings;
- that a submission whose checks outlast `total-timeout` fails every URL as `timeout` within the budget;
- 16 submissions at once through one validator, each with its own correct result;
- at most `concurrency` requests in flight per submission, counted on the client;
- that every endless body is abandoned rather than read.

There is no limit across submissions: 16 submissions at once reach 16 × 8 requests in flight.

## Not covered

Controller request handling beyond routing and status codes, the validator inside a running registry, the resource-type sync against a real registry and the Flyway
migration. There's no coverage tool and no CI configuration in the repository.
