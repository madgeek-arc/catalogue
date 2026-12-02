---
status: accepted
date: 2026-12-02
---
# Unavailable Remote Ends Fail Validation Unless a Deployment Accepts Them per Check Kind

## Context and Problem Statement

Two validations depend on another service answering: a URL field with strict validation is checked by
requesting the submitted URL, and a vocabulary field by looking the value up in the vocabulary's
endpoint. When the remote end is unavailable (it times out, refuses or drops the connection, or answers
that it is overloaded or failing), the value can't be verified either way, and validation failed. While
a referenced service was down, every edit of a resource that referenced it was blocked.

URL checks reach addresses chosen by whoever submits the resource, and a refusal by the address guard
([ADR 0003](0003-outbound-requests-to-submitted-urls-are-address-checked-at-connect-time.md)) also
surfaces as a failed request.

What should validation do with a value it could not verify because the remote end was unavailable?

## Decision Drivers

* Where a deployment accepts it, an outage of a referenced service should not block edits.
* Deployments that rely on verification must keep it without configuration changes.
* No setting may let a submitted URL reach, or be accepted for, a non-public address.
* A value that is known to be wrong, or a failure that can't be told apart from one, must never be
  accepted.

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

- URL checks and vocabulary lookups each have a setting to reject (the default) or accept a value whose
  remote end is unavailable. An accepted value is stored unverified, with a warning.
- Only failures that say nothing about the value count as unavailable. A refused address, an unknown
  host, an answer that the resource is missing or forbidden, a failed TLS handshake and any failure that
  can't be classified always fail.
- Only vocabularies with their own absolute URL can be accepted unverified. Lookups resolved against
  the configured base URL reach the host application's own endpoints, where a failure is a fault to
  surface.

[Configuration](../configuration.md) lists the settings and which failures count as unavailable.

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

`ModelResponseValidatorTest` checks each kind of failure under both settings, including refused
addresses under `accept`, and the classification of failures. `ModelResponseValidatorStressTest`
checks the same under load.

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

How long a URL check may take before it counts as unavailable is decided in
[ADR 0005](0005-strict-url-checks-run-concurrently-within-a-time-budget.md). Revisit if re-validation
of stored values becomes possible.
