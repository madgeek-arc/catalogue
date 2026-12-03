# Catalogue — Integrations

| Direction | Counterpart | Protocol | Purpose | Configuration key | Evidence path/symbol |
|---|---|---|---|---|---|
| consumed | registry 5.0.0 (service beans in the same application) | Java: `GenericResourceService`, `ResourceTypeService`, `SearchService`, `ResourceService`, `ParserService` | Persist and search models, create and update resource types | the host's `registry.*` | `config/CatalogueConfiguration#modelService`, `service/DefaultModelService` |
| provided | registry (`ResourceValidator`) | Java SPI | Validate resources against their model on create/update | `catalogue-lib.model.validation.*` | `service/ModelResponseValidator` |
| provided | registry (resource-type initialisation) | Classpath resource `resourceTypes/model.json` | Registers the `model` type | `registry.resource-type-init.location` (registry side, default `classpath*:resourceTypes`) | `src/main/resources/resourceTypes/model.json` |
| provided | registry database | Flyway repeatable migration | Rewrites resource-type `class` properties from the 9.x package names | the registry's Flyway | `src/main/resources/db/migration/R__Catalogue_Migrate_model_package_in_resource_type_class.sql` |
| provided | Frontends / HTTP clients via the host | REST JSON | Models, resource type preview, data requests (when enabled) | host `server.*` | `controller/*` |
| consumed | Vocabulary endpoints referenced in models | HTTP GET (`WebClient`, 10 s connect and response timeouts). Value percent-encoded into the path; url parameters filled from other fields of the resource, a query parameter left out when its field is empty, a placeholder elsewhere in the url requiring a value and never allowed in the scheme or host; redirects followed within the same origin or to public addresses | Check vocabulary values | `catalogue-lib.model.validation.base-url`, `.enabled` | `service/ModelResponseValidator#validateVocabulary` |
| consumed | URLs submitted in URL fields with strict validation | HTTP HEAD, then GET for the first byte (`Range: bytes=0-0`) when the HEAD answer is not a success, a redirect or 429; only the status line is read. 3 s connect (also bounding the TLS handshake) and 5 s response timeouts, up to 8 URLs at a time and 30 s per submission, including host resolution. Public addresses only, up to 5 redirects, followed only to public addresses | Check that submitted URLs respond | `catalogue-lib.model.validation.allow-private-addresses`, `catalogue-lib.model.validation.url.*` | `service/ModelResponseValidator#validateUrl`, `#runUrlChecks`, `http/PublicAddressGuard` |
| consumed | Endpoint given in a `DataRequest` | HTTP GET without body, allowlisted headers only. Public addresses (and `allowed-hosts` when set) only, redirects not followed, response capped at `max-response-size`. Endpoint off unless `catalogue-lib.web.data-request.enabled=true` | Fetch remote data and extract values with JSONPath/XPath | `catalogue-lib.data-request.*` | `service/DefaultDataRequestService#retrieve` |
| provided | Frontend build | `target/catalogue-model.d.ts` | Shared TypeScript model types | — | `pom.xml` typescript-generator |

## Overriding library beans

`CatalogueConfiguration` is an auto-configuration without component scan. Each bean below
backs off when the host defines a bean of the listed type:

| Host bean type | Replaces |
|---|---|
| `ModelService` | `DefaultModelService` |
| `IdGenerator` | `StringIdGenerator` |
| `ResourceValidator` (registry) | `ModelResponseValidator` |
| `ModelResourceTypeMapper` | the default mapper (subclass it to customise index fields) |
| `SnippetTemplateCache` | the default cache |
| `DataRequestService` | `DefaultDataRequestService` |
| `FormsController`, `DataRequestController` | the library's controller (or set `catalogue-lib.web.<name>.enabled=false`) |
| `GenericExceptionController`, including a subclass | the library's exception advice |

The library does not contribute an `ObjectMapper` and does not affect the host's
`applicationTaskExecutor`. Background resource type updates use its own
`catalogueResourceTypeSyncExecutor` ([ADR 0001](decisions/0001-resource-type-sync-runs-on-dedicated-single-thread-executor.md)).

## Failure behaviour

| Situation | Behaviour | Evidence |
|---|---|---|
| No model for the resource type | Validation skipped with `WARN` | `ModelResponseValidator#validate` |
| Several models for the resource type | Validation skipped with `WARN` | same |
| Validation errors | `ValidationException` → 400 problem detail | `GenericExceptionController` |
| URL field value points to a non-public address | Validation error ("is not allowed"), no request sent | `ModelResponseValidator#validateUrl`, `ModelResponseValidatorTest$UrlAddressGuard` |
| Strict URL unavailable (timeout, including a TLS handshake timeout; refused, reset or prematurely closed connection; DNS timeout; 5xx/408/429) | Validation failure by default; accepted with `WARN` when `catalogue-lib.model.validation.url.on-unavailable=accept` | `ModelResponseValidator#runUrlChecks`, `ModelResponseValidatorTest$StrictUrlChecks` |
| Strict URL not checked within `catalogue-lib.model.validation.url.total-timeout` | Validation failure (`timeout`), whatever `on-unavailable` says | `ModelResponseValidatorTest$StrictUrlChecks` |
| Strict URL fails for any other reason, such as an unknown host, a failed TLS handshake or a malformed answer | Validation failure, whatever `on-unavailable` says. Every failed URL of the submission is listed in the `invalidUrls` property of the problem detail | same |
| Strict URL points to a non-public address, directly, at connect time or through a redirect | Validation failure, whatever `on-unavailable` says (a redirect refused before it is followed, to a non-public IP address or a non-http(s) URL, is reported with its 3xx status; one to a host name is refused at connect time as `not-allowed`) | `ModelResponseValidatorTest$BlockedUrlsUnderLenientPolicy` |
| Vocabulary unavailable | Validation failure by default; for vocabularies with an absolute URL, accepted with `WARN` when `catalogue-lib.model.validation.vocabulary.on-unavailable=accept`. An unknown vocabulary host always fails | `ModelResponseValidatorTest$UnavailableVocabulary` |
| Data request with a non-GET method, a body, a host outside `allowed-hosts`, a non-public address or an unresolvable host | 400, no request sent | `DefaultDataRequestService`, `DefaultDataRequestServiceTest` |
| Data request target returns 4xx | Mapped to `ResourceException(400)` | `DefaultDataRequestService#retrieve` |
| Data request target returns 5xx, or a response larger than `max-response-size` | Mapped to `ResourceException(502)` | `DefaultDataRequestService#retrieve`, `DefaultDataRequestServiceTest` |
| Data request target slow | Fails after `catalogue-lib.data-request.connect-timeout` (10 s) or `response-timeout` (30 s) | `DefaultDataRequestServiceTest` |
| Automatic resource-type update after a model update fails | Logged at `ERROR`. The model update stands | `DefaultModelService#updateMappedResourceTypeAsync` |
| Background resource-type update queue full | The update runs in the request thread | `CatalogueConfiguration#catalogueResourceTypeSyncExecutor` |
