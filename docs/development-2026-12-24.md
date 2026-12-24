# Development session: recovery after late backend completion

Date: 24 December 2026. Branch: `portfolio/late-upstream-completion`, stacked on `portfolio/upstream-body-limit`.

## Problem and choice

The existing cancellation test uses a cooperative backend. Validate the distinct case where cancellation is delivered but the backend remains active, then returns after a successful replacement lookup. This is a bounded recovery experiment for Latency Gateway while the CDC managed-schema work remains queued. The [ADR](adr-late-completion.md) compares waiting for actual exit, retaining the failed flight and a separate backend-work budget.

Production code is unchanged. The contribution is a directed concurrency regression test and a documented admission boundary; it is not presented as a runtime bug fix.

## Observed validation

`./scripts/test.sh` passed all seven Java checks, the existing HTTP smoke suite and the real HTTP upstream suite. Compilation uses `--release 21`; the local runtime is OpenJDK 24.0.2 on macOS/Apple silicon. CI targets JDK 21; no unobserved CI result is assumed here.

In the new check:

1. One backend enters a latch, with three followers confirmed on the same flight before its deadline. Cancellation is observed, then intentionally ignored by the fixture.
2. The leader and all three followers fail as `Unavailable`. There is one timeout and one upstream call, the cache is empty and the threshold-one circuit is open. The backend thread is still alive and its active counter is one.
3. Advancing the fake cooldown clock permits a replacement load. It returns `fresh` with `MISS`, closes the circuit and observes two backend calls active together while the old one remains held.
4. The held backend returns `late`. Its actual task thread is joined before the final assertions. The next response is a `HIT` containing `fresh`; the circuit remains closed, with two upstream calls, two misses and one timeout.

The existing HTTP suites still pass validation, caching, deadlines, circuit recovery, handler admission, metrics, exact fixed/chunked byte limits, streaming overflow, UTF-8 byte accounting, truncation/status failures and stalled-body behavior. They do not exercise the new uncooperative fixture through HTTP.

The test's `finally` releases the latch, shuts down/drains caller tasks and joins the held backend. The seven-check pass line appears after that cleanup returns. No Docker VM, cloud service or external upstream is used for this session; HTTP fixtures run locally and their scripts clean up their own processes.

## Walkthrough for Shubham

Explain why receiving an interrupt and stopping work are different events. Show why all followers should share one failed load rather than count as separate upstream failures. Then show the replacement success and why waiting for the original task's actual exit makes the cache/circuit assertions meaningful. Finally distinguish the request-handler budget from the lifetime of backend work after a timeout.

## Limits and next slice

The observed peak of two is a witness for this pair of overlapping backend calls, not a capacity benchmark or proof of unbounded concurrency. The three-second deadline and watchdogs only coordinate the test. This case does not validate all schedules or cancellation behavior of arbitrary remote systems.

Next, decide whether to add a distinct backend-operation admission budget retained until actual execution ends. Test cancellation before task start, normal completion, ignored interruption, shutdown and half-open circuit behavior before claiming that bound. Existing benchmark results and deployment status are unchanged.
