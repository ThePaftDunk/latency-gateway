# Development session: HTTP outage and recovery evidence

Date: 30 December 2026. Branch: `portfolio/http-outage-validation`, stacked on `portfolio/backend-work-admission`.

## Problem, alternatives and decision

The backend budget now has directed Java ownership tests, but needed an HTTP experiment connecting configuration, overload responses, cached reads and circuit recovery. Add one finite, owned loopback scenario instead of selecting new limits from a throughput number. The [experiment decision](adr-http-outage.md) compares direct tests, broad benchmarking and an external upstream, and specifies the phases and boundaries. Production Java code and operational defaults are unchanged.

## Reproduce and inspect

```sh
./scripts/test.sh
python3 -m json.tool build/outage-report.json
```

After compilation, the new `scripts/outage_check.py` can also run alone. It accepts no arguments, creates its own gateway/upstream and overrides any inherited upstream target. It uses ephemeral loopback ports and requires neither a Docker VM nor external credentials. CI runs it through the same test script and uploads `build/outage-report.json` as `http-outage-report`, including a failure report if this fixture reaches its guarded execution phase. It does not overwrite the frozen local report.

`./scripts/test.sh` passed eleven Java checks and all three HTTP suites on OpenJDK 24.0.2 / Python 3.9.6 / macOS arm64 with eight logical CPUs. Java compilation uses `--release 21`. The [raw local report](../reports/outage-2026-12-30.json), recorded at `2026-12-30T05:48:51.139391+00:00`, contains configuration, five passed phase checks, eleven metric snapshots and cleanup state. This record reports local validation; CI targets JDK 21 and its result must be checked separately.

The workload configures two backend slots, 32 handler slots, a ten-second deadline/HTTP timeout, 32 cache entries and a 60-second TTL. The fixed burst is eight distinct misses; each of three subsequent outage waves also contains eight distinct misses. These values are controls, not tuned limits.

| Phase | Observed result in the frozen run |
|---|---|
| Two held upstream calls occupy both local slots | Eight new misses return backend-capacity 503 with `Retry-After: 1`; capacity refusals increase by eight; no additional upstream call, loader timeout or handler refusal. The primed key is a matching HIT/200 and readiness is 200. |
| Held requests fail deadlines | Both return 503. Local slots reach zero while both remote handlers remain held. Only then does the harness release those handlers and wait for them to drain. |
| Three further failing upstream loads | Three 503s combine with the two held failures to open the circuit. Local slots drain to zero. |
| Three outage waves | All 24 misses return 503/`Retry-After: 1`; each wave's cached read and readiness return 200. This run records zero additional upstream calls in each wave and no handler-bulkhead refusals. |
| Upstream restored | Nineteen retry attempts receive 503 before one healthy MISS/200; the next read is an identical HIT/200. Circuit returns to CLOSED and local slots to zero. The retry count is an observation, not a fixed assertion. |

Final metric snapshot: seven quote responses with status 200, 56 with status 503, eight backend-capacity refusals, zero handler refusals, seven upstream calls, seven cache misses and five cache hits. The outer loader-timeout counter is zero in this run: a JDK HTTP timeout can win the race and become an upstream failure before the loader timer fires. Both held HTTP requests still failed their deadlines. The harness records this counter without asserting a particular timeout-path winner. It separately observes a remote-handler peak of two; sampled slot gauges are always between zero and two.

All five phase checks pass. The report records the gateway exited, the upstream server loop exited and remote handler invocations drained. The existing Java checks still cover ignored interruption, cancellation-before-start, retained slots, shutdown and neutral probe abandonment. The other HTTP suites retain validation/cache/deadline/circuit/admission coverage and fixed/chunked body limits, UTF-8 byte counting, truncation, failed-response caching and stalled-body deadlines. No deployment, external quote service or benchmark was run.

## Walkthrough for Shubham

Start with the eight capacity refusals: why can they increase without increasing upstream calls or timeouts? Explain why the HOT key bypasses backend admission, and why an upstream outage leaves readiness healthy. Then compare two snapshots: `heldFull` shows two local slots, while `localSlotsDrainedBeforeRemoteRelease` shows zero even though two remote handlers are still held. Local `fetch` execution has ended; the remote service may still be doing work. The separate Java uncooperative fixture tests the opposite local case, where a still-running invocation must retain its slot.

Finally, trace the five upstream failures that open the circuit and the later successful probe that closes it. A fast 503 and a useful cached 200 have different meanings; report errors alongside successful outcomes before discussing latency or throughput.

## Limits and next slice

This is one directed finite outage with three short waves, not steady-state load across many cooldowns or exhaustive scheduling. Slow runners may admit a failing cooldown probe between waves, so the harness records rather than fixes those upstream-call deltas. Gauge snapshots are not continuous peaks; the local budget does not bound remote/detached work, memory, socket objects or aggregate replica capacity. Cache expiry during a long outage is not exercised. Cooperative JDK HTTP cancellation does not replace the uncooperative Java lifetime checks.

Next, collect allocation/GC evidence under an explicit repeatable workload with success/error counts before comparing operational limits. Longer repeated outages and cache-expiry behavior remain queued. No capacity, percentile or SLO claim follows from this experiment.
