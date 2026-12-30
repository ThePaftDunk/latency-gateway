# Decision: validate admission through an owned HTTP outage

Status: accepted as a validation experiment, 30 December 2026. No production defaults change.

## Problem and alternatives

The retained-slot Java fixtures exercise an intentionally uncooperative backend and precise task lifetimes. The existing HTTP suites cover individual deadlines and body failures, but do not record how the new backend budget, cached reads and circuit recovery interact across one controlled outage.

Keeping only direct-service checks would leave the HTTP/configuration/metrics boundary less exercised. A throughput benchmark alone could hide useful work behind fast 503 responses, and would need warmup, resource profiling and repeated comparable runs before supporting tuning. An external upstream would make fault ownership and reproducibility unclear.

Use a finite, owned loopback gateway/upstream fixture with status assertions and metric snapshots. Preserve the Java uncooperative-work checks: the JDK HTTP operation cooperates with local interruption, so these tests answer different lifetime questions.

## Workload and decision

[`scripts/outage_check.py`](../scripts/outage_check.py) accepts no target arguments and overrides `UPSTREAM_URL` with its own ephemeral loopback server. It runs after compilation and the existing suites in `./scripts/test.sh`. The fixture uses two backend slots, 32 handler slots, a ten-second loader/HTTP timeout, a 60-second cache TTL and 32 cache entries. These are test controls that separate handler saturation from backend saturation and keep one primed value valid during the finite outage.

1. Prime `HOT`. Hold two remote handlers without returning headers. While both local backend slots are occupied, submit eight distinct misses concurrently. Require eight backend-capacity 503s with `Retry-After: 1`, eight capacity-counter increments, no extra upstream calls/timeouts and no handler-bulkhead refusals. The cached value and readiness must still return 200.
2. Let both held calls fail their deadlines. Wait for local slots to drain while the two remote handlers are still held, then explicitly release the remote fixture. This witnesses the local/remote lifetime distinction; remote cancellation is not inferred from a local metric.
3. Return 503 from three more upstream loads. Together with the two held failures, these open the five-failure circuit. Send three concurrent waves of eight distinct misses; require 503s while `HOT` remains a matching cache HIT and readiness remains 200. Record upstream-call deltas without requiring zero: a slow runner could cross a cooldown and attempt a failing probe.
4. Restore the upstream and retry one uncached key within a bounded recovery window. Require a healthy MISS, a subsequent identical HIT, a closed circuit, zero local slots and healthy readiness.

The harness writes `build/outage-report.json` with runtime/configuration, status counts, metric snapshots, upstream fixture counts, failures and cleanup state. CI uploads this report even when a later assertion fails; a failure before this fixture starts can leave no report. A frozen local result is kept separately under `reports/`. The fixture releases held requests, terminates its gateway, stops its server loop and checks that remote handler invocations drain.

## Interpretation and limits

`gateway_backend_capacity_rejections_total` counts local leader refusals, not upstream failures or every 503. `gateway_backend_in_flight` includes reserved/running local work, not remote handlers. The two local timeout paths can race, so the report records the timeout counter without requiring a particular split between JDK HTTP timeout and outer loader timeout. Circuit state 0 means CLOSED; 1 means OPEN.

The [local walkthrough and raw result](development-2026-12-30.md) record what was observed. Metric snapshots assert sampled values within the configured bound; they are not continuous peak sampling. The upstream fixture separately observes its handler peak. The finite waves do not establish steady-state behavior across many cooldowns, cache expiry, arbitrary schedules, fleet-wide limits, memory bounds, percentiles or production capacity. No limit or timeout should be tuned from these results alone.

Next, measure allocation/GC behavior with an explicit repeatable workload and error counts before comparing operational limits. Longer repeated outages and cache-expiry behavior remain additional experiments.
