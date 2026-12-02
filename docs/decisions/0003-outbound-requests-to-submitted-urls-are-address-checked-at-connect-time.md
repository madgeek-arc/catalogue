---
status: accepted
date: 2026-11-26
---
# Outbound Requests to Submitted URLs Are Address-Checked at Connect Time

## Context and Problem Statement

The server fetches URLs that come from request data: the target of a data request and the value of
a URL field with strict validation. Fetching an internal address on a caller's behalf (server-side
request forgery) can reach cloud metadata endpoints, admin interfaces and other services that trust
the server's network position.

`PublicAddressGuard` refused URLs whose host resolved to a non-public address, but only before the
request. The HTTP client resolved the host again when connecting, and redirects were followed without
a check, so a host that answered differently the second time (DNS rebinding), or a public URL that
redirected inward, still reached internal addresses.

Where should the address check run so that the addresses checked are the addresses used?

## Decision Drivers

* No request built from submitted data may reach a non-public address, including after DNS changes
  and through redirects.
* Refusals should be clear to the caller, without disclosing internal DNS answers.
* Deployments that need internal targets must be able to turn the check off.

## Considered Options

* Check the URL only before the request
* Resolve once and connect to the checked IP address
* Check the addresses the HTTP client is about to connect to, in addition to the pre-request check
* Route outbound requests through an egress proxy that enforces the policy

## Decision Outcome

Chosen option: "Check the addresses the HTTP client is about to connect to, in addition to the
pre-request check", because it checks exactly the addresses used, for every connection including
redirect hops, while keeping the descriptive early refusal.

- Clients that fetch submitted URLs install a resolved-address selector that refuses the connection
  unless every resolved address is public. The refusal does not name the resolved address.
- The pre-request check stays, for an early refusal with a descriptive message.
- Redirects of submitted URLs are either not followed or followed only to URLs the check allows.
- Hosts configured by the deployment, such as vocabulary endpoints, are not address-checked.
- Each kind of request has a setting to allow non-public addresses.

### Consequences

* Good, because DNS rebinding and inward redirects are refused at the point of connection.
* Good, because the check uses the same address classification before the request and at connect
  time.
* Bad, because neither check applies when requests go through an HTTP proxy, which resolves the target
  itself.
* Bad, because a host whose DNS answers include any non-public address is refused, even if a public
  address would have been used.

### Confirmation

`PublicAddressGuardTest`;
`DefaultDataRequestServiceTest#privateAddressReachedAfterThePreRequestCheckIsRefusedWith400WithoutBeingSent`
and `#redirectsAreNotFollowed`;
`ModelResponseValidatorTest$UrlAddressGuard#privateAddressReachedAfterThePreRequestCheckIsRejectedWithoutBeingFetched`.
New HTTP clients for submitted URLs must be built with `PublicAddressGuard#applyTo`; reviewers check
this.

## Pros and Cons of the Options

### Check the URL only before the request

* Good, because it is simple and gives a descriptive refusal.
* Bad, because the client resolves the host again, so DNS rebinding and redirects bypass it.

### Resolve once and connect to the checked IP address

* Good, because the address checked is the address used.
* Bad, because rewriting the URL to an IP address breaks TLS server name checks and virtual hosting,
  and every redirect hop needs the same treatment.

### Check the addresses the HTTP client is about to connect to, in addition to the pre-request check

* Good, because it covers every connection, including redirect hops, without changing the URL.
* Bad, because it depends on an HTTP client hook, so each client has to be built with it.

### Route outbound requests through an egress proxy that enforces the policy

* Good, because the policy is enforced outside the application for all outbound traffic.
* Bad, because it requires infrastructure that a library cannot assume.

## More Information

Applies to the data request endpoint
([ADR 0002](0002-data-request-endpoint-disabled-by-default.md)) and to strict URL validation. The
opt-outs are `catalogue-lib.data-request.allow-private-addresses` and
`catalogue-lib.model.validation.allow-private-addresses` (see [configuration](../configuration.md)).
For strict URL checks, [ADR 0005](0005-strict-url-checks-run-concurrently-within-a-time-budget.md)
leaves the DNS lookup to the connect-time check.
