---
status: accepted
date: 2026-12-02
---
# Strict URL Checks of a Submission Run Concurrently Within a Time Budget

## Context and Problem Statement

Each URL field with strict validation is checked by requesting the submitted URL. The checks ran one
after another as the fields were validated, with long timeouts and no limit on redirects, so a
submission waited for the sum of its checks and had no upper bound. The same URL in several fields was
requested several times.

How should the URL checks of one submission be run and bounded?

## Decision Drivers

* The time a submission waits for URL checks must have a known upper bound.
* Outbound requests caused by one submission must stay limited, to protect the server and the hosts
  being checked.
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
per-submission time budget", because it bounds both the wait and the requests in flight without
rejecting submissions for their size.

- URLs are collected during the field walk, de-duplicated, and checked after it, a fixed number at a
  time, each within its own timeouts and redirect limit.
- A time budget covers all checks of a submission, host resolution included. URLs not checked within
  it always fail, whatever the setting of
  [ADR 0004](0004-unavailable-remote-ends-fail-validation-unless-accepted.md), so a submission can't get
  URLs stored unverified by including more than can be checked in time.
- Hosts are resolved by the HTTP client, which checks the addresses it connects to; the check before the
  request doesn't resolve them. Resolution then stops with the budget, and an unknown host can be told
  apart from a DNS timeout.
- A check reads only the status of the answer, never the body.
- There is no limit on the number of URLs; the budget bounds the work instead.

[Configuration](../configuration.md) lists the settings and their defaults.

### Consequences

* Good, because no submission waits longer than the budget, and one with few URLs waits about as long
  as its slowest.
* Good, because a URL used in several fields is requested once.
* Bad, because the per-URL timeouts are shorter than before, so a slow but valid URL that passed
  before can now fail.
* Bad, because a submission with many strict URLs, or slow hosts, can fail on the budget.
* Bad, because nothing limits checks across submissions: each concurrent submission runs its own.
* Bad, because vocabulary lookups are not covered: they still run one at a time with fixed timeouts.

### Confirmation

`ModelResponseValidatorTest$StrictUrlChecks` checks the concurrency, de-duplication, redirect limit,
budget and status-only requests. `ModelResponseValidatorStressTest` checks the concurrency limit, the
budget and the requests sent, under load.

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

For strict URL checks, this refines the pre-request check of
[ADR 0003](0003-outbound-requests-to-submitted-urls-are-address-checked-at-connect-time.md): the DNS
lookup is left to the connect-time check. Revisit if vocabulary lookups need the same treatment, or if
checks need a limit across submissions.
