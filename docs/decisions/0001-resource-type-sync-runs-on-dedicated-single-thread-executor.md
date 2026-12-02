---
status: accepted
date: 2026-11-23
---
# Resource Type Sync Runs on a Dedicated Single-Thread Executor

## Context and Problem Statement

With `catalogue-lib.model.resource-type-sync.on-update=true`, updating a model also updates its mapped
registry resource type, which rebuilds the resource type's index fields and can take long. The user
who saves the model should not wait for that, so the update runs in the background.

The background work previously ran on an unbounded `SimpleAsyncTaskExecutor` registered as an
`AsyncTaskExecutor` bean. That bean:

* could stop Spring Boot from creating the host's `applicationTaskExecutor`, which is only
  auto-configured while no other `Executor` bean exists;
* could be injected by type into host code asking for an `Executor`;
* started a new thread per update with no bound, and could apply the refreshes of two quick updates of
  the same model out of order, leaving the resource type built from the older model.

Which executor should run the background resource type updates?

## Decision Drivers

* Saving a model must not wait for the resource type rebuild.
* Successive updates of a model must reach its resource type in order.
* The library must not change the host's executor setup or by-type `Executor` injection.
* Resource use must be bounded.

## Considered Options

* Update the resource type synchronously in the request
* Use the host's `applicationTaskExecutor`
* Keep a dedicated unbounded `SimpleAsyncTaskExecutor` bean
* Use a dedicated, bounded, single-thread `ThreadPoolTaskExecutor` that is not a default autowire candidate

## Decision Outcome

Chosen option: "Use a dedicated, bounded, single-thread `ThreadPoolTaskExecutor` that is not a default
autowire candidate", named `catalogueResourceTypeSyncExecutor`, because it keeps the request
responsive and applies updates in order without affecting the host's executors.

- One thread by default: updates are applied in the order they were submitted.
- Bounded queue. When it is full, the update runs on the caller's thread: the request is delayed
  rather than the update dropped.
- Registered with `defaultCandidate = false` and after the task execution auto-configuration, so the
  host keeps its `applicationTaskExecutor` and by-type injection of `Executor` never resolves to it.
- Tasks run with the security context of the user who updated the model.
- On shutdown, queued updates are given time to finish.

### Consequences

* Good, because model updates return without waiting for the resource type rebuild.
* Good, because successive updates of a model reach the resource type in order.
* Good, because the host's executor configuration is unaffected.
* Bad, because a failed background update is only logged; the model and its resource type can drift
  until the model is saved again.
* Bad, because under sustained load beyond the queue capacity, model updates become synchronous.
* Bad, because updates of unrelated models are serialised behind each other on the single thread.

### Confirmation

`CatalogueConfigurationTest` checks that the host keeps its `applicationTaskExecutor` and that the
executor is single-threaded by default and configurable. `DefaultModelServiceTest` checks that a model
update returns before its resource type is updated.

## Pros and Cons of the Options

### Update the resource type synchronously in the request

* Good, because the resource type is up to date when the request returns, and failures reach the user.
* Bad, because saving a model waits for the index rebuild, which can take long.

### Use the host's `applicationTaskExecutor`

* Good, because no extra thread pool.
* Bad, because the host's pool is sized and shared for other work, and with several threads updates of
  one model can apply out of order.

### Keep a dedicated unbounded `SimpleAsyncTaskExecutor` bean

* Good, because it needs no change.
* Bad, because it can stop Boot from creating the host's `applicationTaskExecutor`, can be injected
  into host code by type, has no bound, and can apply updates out of order.

### Use a dedicated, bounded, single-thread `ThreadPoolTaskExecutor` that is not a default autowire candidate

* Good, because updates are ordered, resources are bounded, and the host's executors are untouched.
* Bad, because updates of unrelated models wait for each other.

## More Information

Thread count and queue capacity are set with
`catalogue-lib.model.resource-type-sync.executor.*` (see [configuration](../configuration.md)). A pool
size above 1 gives up the ordering guarantee.
