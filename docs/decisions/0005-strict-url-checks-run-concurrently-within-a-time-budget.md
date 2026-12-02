---
status: accepted
date: 2026-12-02
---
# Strict URL Checks of a Submission Run Concurrently Within a Time Budget

## Context and Problem Statement

Each URL field with strict validation is checked by requesting the submitted URL. The checks ran one
after another as the fields were validated, each with 10 s connect and response timeouts and no limit
on redirects, so a submission with several slow URLs waited for the sum of them, and a submission with
many URLs had no upper bound at all. The same URL in several fields was requested several times.

How should the URL checks of one submission be run and bounded?

## Decision Drivers

* The time a submission waits for URL checks must have a known upper bound.
* Outbound requests caused by one submission must stay limited, to protect the shared HTTP connection
  pool and the hosts being checked.
* A time limit must not become a way to have URLs accepted without a check.
* Every URL must still go through the address guard.

## Considered Options

* Check URLs one at a time during the field walk
* Check all URLs of a submission at once, without a limit
* Check URLs concurrently with a fixed concurrency, within per-URL timeouts and a per-submission time
  budget
* Cap the number of URLs per submission

## Decision Outcome

Chosen option: "Check URLs concurrently with a fixed concurrency, within per-URL timeouts and a
per-submission time budget", because the wait shrinks to that of the slowest URLs taken a fixed number
at a time, within a fixed upper bound, while the number of requests in flight stays limited.

- URLs are collected while the fields are walked, de-duplicated, and checked after the walk, a fixed
  number at a time.
- Before the request, the address guard checks the scheme and the host's form, without a DNS lookup.
  The host is resolved once, by the HTTP client, and the addresses it connects to are checked then, as
  [ADR 0003](0003-outbound-requests-to-submitted-urls-are-address-checked-at-connect-time.md) requires.
  An unknown host and a DNS timeout can then be told apart, and resolution stops when the budget runs
  out.
- Each check requests the URL with HEAD, and with a GET for the first byte when the HEAD answer is
  not a success, a redirect or throttling. Only the status line is read: the connection is closed
  without reading the body, so a server that ignores the range can't make the check download a file.
- Per URL: connect and response timeouts (the connect timeout also bounds the TLS handshake) and a
  redirect limit. Per submission: a time budget that covers host resolution.
- URLs not checked within the budget always fail, whatever the `on-unavailable` setting
  ([ADR 0004](0004-unavailable-remote-ends-fail-validation-unless-accepted.md)), so a submission can't
  get URLs stored unverified by including more of them than can be checked in time.
- There is no limit on the number of URLs; the budget bounds the work instead.

### Consequences

* Good, because a submission with no more URLs than the concurrency waits about as long as its slowest
  URL, and no submission waits longer than the budget.
* Good, because a URL used in several fields is requested once.
* Bad, because the per-URL timeouts are shorter than before, so a slow but valid URL that passed
  before can now fail.
* Bad, because a submission with many strict URLs, or slow hosts, can fail on the budget.
* Bad, because outbound requests per submission are limited only by the concurrency and the budget,
  not by a count.
* Bad, because nothing limits checks across submissions: concurrent submissions each run their own
  checks, so 16 submissions at once can have 128 requests in flight.
* Bad, because vocabulary lookups are not covered: they still run one at a time with fixed timeouts.

### Confirmation

`ModelResponseValidatorTest$StrictUrlChecks`: `urlsAreCheckedConcurrently`,
`sameUrlInSeveralFieldsIsCheckedOnce`, `redirectsBeyondTheLimitAreRejected`,
`urlsUncheckedWithinTheTotalTimeoutAlwaysFail`, `resolvingHostsCountsTowardsTheTotalTimeout`,
`headRejectedFallsBackToGetForTheFirstByte`, `headErrorFallsBackToGet` and
`getFallbackClosesTheConnectionWithoutReadingTheBody`; `$BlockedUrlsUnderLenientPolicy`:
`hostNameResolvingToANonPublicAddressIsRejectedWithoutBeingFetched`. `ModelResponseValidatorStressTest`
checks the concurrency limit per submission, the budget, the requests sent for each kind of answer and
that bodies are left unread, under load.

## Pros and Cons of the Options

### Check URLs one at a time during the field walk

* Good, because it is simple and puts the least load on the checked hosts.
* Bad, because the wait is the sum of all checks, with no upper bound.

### Check all URLs of a submission at once, without a limit

* Good, because the wait is as short as possible.
* Bad, because a large submission opens as many connections at once as it has URLs, and sends a burst
  of requests to the checked hosts, inviting 429 answers.

### Check URLs concurrently with a fixed concurrency, within per-URL timeouts and a per-submission time budget

* Good, because the wait and the requests in flight are both bounded.
* Bad, because the budget can fail submissions with many URLs.

### Cap the number of URLs per submission

* Good, because it bounds the number of requests with a clear error before any request.
* Bad, because the budget already bounds the work once host resolution counts towards it, and a count
  limit adds a setting that rejects otherwise valid resources.

## More Information

The settings are `catalogue-lib.model.validation.url.concurrency`, `.connect-timeout`,
`.response-timeout`, `.total-timeout`, `.max-redirects` and `.user-agent` (see [configuration](../configuration.md)).
Failed URLs are reported together in the `invalidUrls` property of the error response (see
[API](../api.md#url-validation-errors)). For strict URL checks, this refines the pre-request check of
[ADR 0003](0003-outbound-requests-to-submitted-urls-are-address-checked-at-connect-time.md): the DNS
lookup is left to the connect-time check. Revisit if vocabulary lookups need the same treatment.
