# Diagnose latency and upstream failure

1. Inspect HTTP status counts and client percentiles together. A fast 503 does not improve useful latency.
2. Compare cache hit rate, upstream calls, single-flight waiters, timeouts, and bulkhead rejections. A hot cache benchmark does not measure upstream capacity.
3. If the circuit is open (`gateway_circuit_state=1`), restore the upstream and wait for its cooldown. One successful half-open probe closes it. Repeated restarts erase useful state and create fresh upstream traffic.
4. If the request bulkhead rejects, check real arrival rate and upstream latency before increasing `MAX_IN_FLIGHT`. A higher limit can move the queue into a database or remote API.
5. Check cache TTL against freshness expectations. Compare equivalent cached/uncached workloads with explicit warmup and longer runs before making an SLO claim.
6. During deployment, readiness drops before HTTP draining; keep the termination grace period longer than the drain interval. Verify rolling shutdown under your ingress behavior.
7. The real HTTP upstream has a 65,536-byte response-body limit. Oversized, truncated and non-200 bodies become uncached upstream failures and contribute to the circuit breaker. Check upstream response sizes and transport errors when 503s rise without deadline timeouts. The public error deliberately omits upstream payloads; it does not identify each failure subtype.
8. Compare `gateway_backend_in_flight` with `gateway_backend_limit` and `gateway_backend_capacity_rejections_total`. Slots include reservations and work still running after caller timeouts. Capacity refusal is local admission failure and does not itself open the upstream circuit. Check stuck backend invocations before raising `MAX_BACKEND_IN_FLIGHT`; each replica has its own budget and unexpired cache hits can still serve while it is full. See [the admission boundary](adr-backend-admission.md).

For a local reproduction, run `./scripts/test.sh` and inspect `build/outage-report.json` (or the CI `http-outage-report` artifact). The [controlled outage decision](adr-http-outage.md) explains the sampled slot gauges, distinct capacity/handler rejection counters and recovery phases. Its remote handlers can remain held after local slots drain: investigate upstream-side work separately. The fixture's 60-second TTL and short waves do not validate cache availability throughout a longer outage or justify increasing limits.

Synthetic failure commands:

```sh
curl -i 'http://localhost:8080/quotes?symbol=SLOW'
curl -i 'http://localhost:8080/quotes?symbol=FAIL0'
curl http://localhost:8080/metrics
```

Before production: authenticated ingress, HTTP connection/body bounds, upstream response validation, distributed capacity planning, load tests including outages, and a freshness contract reviewed with API consumers.
