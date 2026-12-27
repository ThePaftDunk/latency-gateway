# ADR: retain backend capacity through actual execution

Status: accepted for the demo, 27 December 2026. Supersedes the queued admission proposal in [the late-completion record](adr-late-completion.md).

## Problem and boundary

A request deadline can finish callers while a backend ignores interruption and continues running. The earlier experiment observed an old backend overlap its replacement. A handler semaphore limits callers; it cannot alone bound those remaining backend invocations.

Add a separate per-`QuoteService` budget, configured by `MAX_BACKEND_IN_FLIGHT` (default 64). The budget bounds admitted local backend operations, including reservations before execution. Each leader tries to reserve a slot after its cache recheck and before requesting a circuit permit. Full capacity fails immediately with `Unavailable("upstream capacity unavailable")`, through the existing HTTP 503/Retry-After path. Followers share their leader's result without reserving another slot. Cache hits bypass this budget.

The default matches the existing handler-limit default for continuity; it has not been tuned from production or new benchmark measurements. It is independently configurable.

This is a process/service-instance bound on local `Backend.fetch` invocations, not a fleet-wide quota, remote-side cancellation guarantee, socket/thread-object bound or total memory cap. Replicas each have their own budget. Backend code that launches detached work and returns is outside this invocation-lifetime contract.

## Ownership and cancellation

The resolving thread owns a reservation until either a circuit refusal refunds it or a `BackendTask` takes ownership. The task's `run` wrapper returns the slot once after execution exits, on normal or exceptional completion. If cancelled before execution, its completion hook refunds the slot and a later dispatch cannot execute the callable. Executor submission rejection cancels the never-started task to refund its slot.

The task synchronizes entry with cancellation bookkeeping and uses one release flag. A repeated `run` invocation cannot execute or refund a running task again. Cancellation after entry retains capacity until the wrapper exits, including the race where cancellation happens before the superclass invokes the callable. This can conservatively retain a slot even when no backend invocation began; it never intentionally returns capacity while one is still executing.

Refunding solely from `FutureTask.done()` would be incorrect for running uncooperative work: Java documents that the hook also runs on cancellation, and `isDone` includes cancellation ([JDK 21 reference](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/FutureTask.html)). Request timeout, interruption and shutdown still attempt cancellation; none resets occupied capacity while the body ignores it.

## Circuit outcomes and metrics

Capacity refusal occurs before obtaining a circuit permit. It increments `gateway_backend_capacity_rejections_total`, without another upstream call, deadline timeout or circuit failure. A local executor rejection abandons its permit neutrally. Abandoning a half-open probe advances its generation, so old completion/abandonment cannot clear a replacement probe; a new probe can be attempted without pretending the upstream failed or recovered.

`gateway_backend_in_flight` reports reserved/queued/running slot ownership, not only code currently inside `fetch`. `gateway_backend_limit` reports the configured budget. Snapshot gauges can change between reads. Existing HTTP bulkhead rejection metrics remain separate; the capacity-rejection counter counts leader admission failures, not every follower or HTTP 503.

## Alternatives and tradeoffs

- Release on caller completion: rejected because timed-out backend execution may remain active.
- Keep failed per-key flights until backend exit: would block replacement for that key, even if spare process capacity exists. It does not supply a distinct total budget across keys.
- Queue requests waiting for capacity: deferred; fail-fast admission keeps waiting work out of this budget and preserves a clear overload response.
- Reset or expire occupied permits: rejected because that could admit overlapping work beyond the configured bound.

An indefinitely stuck invocation can retain a slot indefinitely. If all slots are held, new misses fail while unexpired cache hits remain usable. This deliberately favors a work bound over replacement availability; it does not force termination. Operators need timeout/rejection/slot metrics and backend diagnostics. Admission fairness and fleet-wide coordination are not implemented.

## Validation and next slice

The [walkthrough](development-2026-12-27.md) records eleven Java checks, both HTTP suites and chart validation. Directed checks cover cancellation-before-start, normal/exceptional release, retained capacity after ignored interruption, cached reads/coalescing, half-open recovery after actual exit, shutdown retention and neutral executor-rejection/probe abandonment. This is not proof for every possible interleaving or production capacity.

Next, exercise the HTTP path under a controlled sustained outage and record slot/rejection/error behavior before selecting operational limits or making performance claims.
