---
status: accepted
date: 2026-12-02
---
# Unavailable Remote Ends Fail Validation Unless a Deployment Accepts Them per Check Kind

## Context and Problem Statement

Two validations depend on another service answering. A URL field with strict validation is checked by
requesting the submitted URL. A vocabulary field is checked by looking the submitted value up in the
vocabulary's endpoint. When the request can't be completed (a timeout, a refused, reset or prematurely
closed connection, a DNS lookup that timed out, or a 5xx, 408 or 429 answer), the value can't be
verified either way, and validation failed. While a referenced service was down, every create and
update of a resource that referenced it was blocked.

URL checks reach addresses chosen by whoever submits the resource, and a refusal by the address guard
([ADR 0003](0003-outbound-requests-to-submitted-urls-are-address-checked-at-connect-time.md)) also
surfaces as a failed request.

What should validation do with a value it could not verify because the remote end was unavailable?

## Decision Drivers

* Where a deployment accepts it, an outage of a referenced service should not block edits.
* Deployments that rely on verification must keep it without configuration changes.
* No setting may let a submitted URL reach, or be accepted for, a non-public address.
* A value that is known to be wrong (unknown host, 404) must never be accepted.

## Considered Options

* Fail validation whenever a check can't be completed
* Configure the policy per check kind for the deployment, failing by default
* Configure leniency per field in the model
* Accept the value and flag it for re-validation later
* Retry with backoff before failing

## Decision Outcome

Chosen option: "Configure the policy per check kind for the deployment, failing by default", because
it lets a deployment keep accepting edits during an outage while deployments that rely on
verification keep it, and it fits the existing configuration without changes to models or storage.

- URL checks and vocabulary lookups each have an `on-unavailable` setting, `reject` (default) or
  `accept`. With `accept`, the unverified value is stored and a warning is logged.
- An address refused by the address guard always fails, whatever the setting.
- An unknown host, a 404 and any non-success answer other than 5xx, 408 and 429 always fail.
- Only the failures listed in the context count as unavailable, including a TLS handshake that timed out. A
  failed TLS handshake (such as an expired or untrusted certificate), a malformed answer and any other
  failure always fail: they say something about the URL, or can't be told apart from a fault.
- Only vocabularies with an absolute URL can be accepted unverified. Lookups resolved against the
  configured base URL reach the host application's own endpoints, where a failure is a fault to
  surface.

### Consequences

* Good, because a deployment can keep accepting edits while a referenced service is down, by opting in.
* Good, because the default keeps failing, so deployments that rely on verification are unaffected.
* Good, because leniency never extends to addresses the guard refuses.
* Bad, because with `accept`, unverified values are stored and nothing re-checks them later.
* Bad, because with `accept`, a host that times out on purpose, such as a filtered port, passes strict
  validation.
* Bad, because the setting applies to every field of a kind; a model can't ask for a stricter or
  laxer policy on one field.

### Confirmation

`ModelResponseValidatorTest$StrictUrlChecks` (unavailable statuses, timeouts, refused, closed and
reset connections, unknown hosts, DNS timeouts and TLS failures under both settings, including
`unknownHostIsRejectedUnderEitherPolicy`, `dnsTimeoutFollowsThePolicy`,
`tlsFailureIsAnErrorUnderEitherPolicy`, `connectionClosedWithoutAnAnswerFollowsThePolicy` and
`connectionResetFollowsThePolicy`), `$BlockedUrlsUnderLenientPolicy` (refused addresses before the
request, at connect time and on a redirect, under `accept`), `$UnavailableVocabulary` and
`$FailureClassification` (unknown hosts and DNS timeouts, including an unknown vocabulary host under
`accept`, and TLS and protocol failures). `ModelResponseValidatorStressTest` checks the outcome of every
kind of failure under both settings, under load.

## Pros and Cons of the Options

### Fail validation whenever a check can't be completed

* Good, because no unverified value is ever stored.
* Bad, because an outage of any referenced service blocks every edit that references it.

### Configure the policy per check kind for the deployment, failing by default

* Good, because the deployment that knows its dependencies decides, and the default is unchanged.
* Bad, because it is coarse: all URL fields, or all vocabularies with an absolute URL, share one
  policy.

### Configure leniency per field in the model

* Good, because model authors can decide per field, next to the existing per-field strict validation.
* Bad, because it needs a model schema change, frontend support and model updates in every
  deployment, and it puts a deployment concern (which services are reliable) into shared models.

### Accept the value and flag it for re-validation later

* Good, because edits are never blocked and unverified values are eventually checked.
* Bad, because it needs storage for the flag, a background job and a way to report late failures,
  none of which exist.

### Retry with backoff before failing

* Good, because short glitches no longer fail validation.
* Bad, because it lengthens every submission during a real outage and still fails afterwards.

## More Information

The settings are `catalogue-lib.model.validation.url.on-unavailable` and
`catalogue-lib.model.validation.vocabulary.on-unavailable` (see [configuration](../configuration.md)).
How long a URL check may take before it counts as unavailable is decided in
[ADR 0005](0005-strict-url-checks-run-concurrently-within-a-time-budget.md). Revisit if re-validation
of stored values becomes possible.
