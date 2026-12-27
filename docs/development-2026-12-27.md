# Development session: retained backend-operation admission

Date: 27 December 2026. Branch: `portfolio/backend-work-admission`, stacked on `portfolio/late-upstream-completion`.

## Problem, alternatives and decision

The [late-completion experiment](development-2026-12-24.md) showed a cancelled backend outliving its caller. Add an independent per-service budget held until actual task exit. Full capacity fails immediately before taking a circuit permit; cache hits and followers do not reserve another slot. The [ADR](adr-backend-admission.md) compares caller-lifetime release, retained per-key failures, queued admission and resetting permits. It records the availability cost of permanently occupied slots and the narrower local-invocation boundary.

`MAX_BACKEND_IN_FLIGHT` defaults to 64 and is exposed as chart `config.maxBackendInFlight`. Three bounded metrics report reservations, the limit and leader capacity refusals. Defaulting to 64 preserves the existing concurrency convention; it is not a measured optimum.

## Observed validation

`./scripts/test.sh` passes all eleven Java checks and both local HTTP suites on OpenJDK 24.0.2, compiling with `--release 21`. The four new check groups cover:

- Cancellation before execution returns one slot; late/repeated dispatch does not execute the cancelled callable or refund twice. Normal and exceptional completion also refund once.
- With one slot, a leader and three followers share the held backend. Their one deadline attempts interruption but an uncooperative invocation stays active and retains its slot. Two replacement misses are refused with no new upstream call/timeout or half-open transition. A cached value remains available. After releasing and joining the old task, the slot returns and a half-open probe succeeds. Peak active backend calls remains one; the priming, timed-out and recovery loads total three upstream calls, with two local capacity refusals.
- Shutdown delivers interruption but does not refund a running uncooperative task. Capacity returns after that task actually exits. The accepted caller may complete or reach its existing deadline; capacity correctness does not depend on which outcome wins.
- Executor rejection refunds a never-started task and abandons its half-open permit without reporting upstream failure. Generation changes prevent stale abandonment from clearing a replacement probe.

The prior seven checks still pass, including the two-call overlap case under the default larger budget. The HTTP smoke fixture sets a backend limit of two, verifies the metric/config wiring and bounds the observed slot gauge. The real-upstream suite explicitly sets the same budget and retains all body-limit, truncation/status, failure-caching and stalled-body checks. Ignored interruption and shutdown resource ownership are exercised in direct Java fixtures, not through a real remote service.

Helm 3.17.0 was downloaded to a temporary tool directory with its published SHA-256 checksum verified. `helm lint helm/latency-gateway` passes with zero failed charts; rendering with `--set config.maxBackendInFlight=3` emits `MAX_BACKEND_IN_FLIGHT` as `"3"`. The optional chart-icon recommendation remains. CI targets JDK 21; no unobserved CI result is assumed in this local record. HTTP scripts and Java fixtures drain their own processes/threads. No Docker VM, deployment, external upstream or new benchmark was used.

## Walkthrough for Shubham

Explain why a cancelled Future can be done while its callable still owns resources. Trace who owns the slot before circuit admission, after task construction, on cancellation before `run`, and after a running task finally returns. Then explain why local capacity refusal must not consume a half-open probe, and why a neutrally abandoned probe needs a new generation.

## Limits and next slice

The tests cover directed orders rather than every possible race. The budget bounds local invocation/reservation ownership per service instance; detached work, remote execution, socket buffers, pending cancelled task objects and aggregate replica capacity are outside it. A hung invocation can retain a slot indefinitely. No forced termination, permit expiry, queue fairness or fleet-wide admission is implemented. Deadlines and watchdogs in tests are controls, not SLO evidence.

Next, run a controlled sustained-outage workload through HTTP and record slot/rejection/error behavior before tuning limits or making capacity claims.
