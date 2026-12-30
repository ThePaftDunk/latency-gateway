#!/usr/bin/env python3
"""Owned HTTP outage/recovery experiment; no external target arguments or capacity claim."""
import collections
import concurrent.futures
import datetime
import http.server
import json
import os
import pathlib
import platform
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

if len(sys.argv) != 1:
    raise SystemExit("This check owns its gateway/upstream and accepts no arguments")

root = pathlib.Path(__file__).resolve().parent.parent
report_path = root / "build/outage-report.json"
report_path.parent.mkdir(exist_ok=True)
java = subprocess.run(["java", "-version"], capture_output=True, text=True, check=True)
report = {
    "scenario": "owned HTTP backend-admission outage and recovery",
    "recordedAtUtc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
    "runtime": {"java": (java.stdout + java.stderr).strip().splitlines(),
                "python": platform.python_version(), "os": platform.system(),
                "machine": platform.machine(), "logicalCpus": os.cpu_count()},
    "config": {"backendLimit": 2, "handlerLimit": 32, "timeoutMs": 10000, "cacheTtlMs": 60000, "cacheCapacity": 32,
               "busyBurst": 8, "outageWaves": 3, "missesPerWave": 8},
    "checks": [], "metricSnapshots": {}, "error": None,
}
condition = threading.Condition()
release_held = threading.Event()
faulted = threading.Event()
remote_active = 0
held_active = 0
remote_peak = 0
received = collections.Counter()


class Upstream(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        global remote_active, held_active, remote_peak
        symbol = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query).get("symbol", [""])[0]
        held = symbol.startswith("HELD_")
        with condition:
            received[symbol] += 1
            remote_active += 1
            held_active += int(held)
            remote_peak = max(remote_peak, remote_active)
            condition.notify_all()
        try:
            if held and not release_held.wait(30):
                raise TimeoutError("fixture release watchdog")
            status = 503 if held or faulted.is_set() else 200
            body = json.dumps({"symbol": symbol, "fixture": "owned-outage", "healthy": status == 200}).encode()
            try:
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError):
                pass  # The gateway can cancel its local call while this handler remains held.
        finally:
            with condition:
                remote_active -= 1
                held_active -= int(held)
                condition.notify_all()


upstream = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Upstream)
upstream.daemon_threads = True
serving = threading.Thread(target=upstream.serve_forever, daemon=True)
serving.start()
with socket.socket() as reservation:
    reservation.bind(("127.0.0.1", 0))
    port = reservation.getsockname()[1]
process = None
clients = concurrent.futures.ThreadPoolExecutor(max_workers=12)
worker_log = root / "build/outage-gateway.log"
log = worker_log.open("w")


def get(path, timeout=15):
    try:
        response = urllib.request.urlopen(f"http://127.0.0.1:{port}{path}", timeout=timeout)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        return {"status": response.status, "cache": response.headers.get("X-Cache"),
                "retryAfter": response.headers.get("Retry-After"), "body": response.read().decode()}


def quote(symbol):
    return get("/quotes?symbol=" + symbol)


metric_names = ["gateway_backend_limit", "gateway_backend_in_flight", "gateway_backend_capacity_rejections_total",
                "gateway_bulkhead_rejections_total", "gateway_upstream_calls_total", "gateway_timeouts_total",
                "gateway_cache_hits_total", "gateway_cache_misses_total", "gateway_circuit_state",
                'gateway_requests_total{status="200"}', 'gateway_requests_total{status="503"}']


def metrics():
    response = get("/metrics", timeout=3)
    assert response["status"] == 200
    values = {}
    for line in response["body"].splitlines():
        if line and not line.startswith("#"):
            name, value = line.split()
            if name in metric_names:
                values[name] = int(float(value))
    assert set(values) == set(metric_names), "missing scalar metrics"
    assert values["gateway_backend_limit"] == 2
    assert 0 <= values["gateway_backend_in_flight"] <= 2
    return values


def await_check(predicate, label, seconds=5):
    stop = time.monotonic() + seconds
    while not predicate():
        if time.monotonic() >= stop:
            raise AssertionError("Timed out: " + label)
        time.sleep(.025)


def remote_wait(predicate, label):
    stop = time.monotonic() + 5
    with condition:
        while not predicate():
            remaining = stop - time.monotonic()
            assert remaining > 0, label
            condition.wait(remaining)


def snapshot(label):
    value = metrics()
    report["metricSnapshots"][label] = value
    return value


def passed(label, **evidence):
    report["checks"].append({"check": label, "status": "passed", "evidence": evidence})


def statuses(responses):
    return dict(sorted(collections.Counter(str(r["status"]) for r in responses).items()))


try:
    env = {**os.environ, "PORT": str(port), "MAX_IN_FLIGHT": "32", "MAX_BACKEND_IN_FLIGHT": "2",
           "UPSTREAM_TIMEOUT_MS": "10000", "CACHE_TTL_MS": "60000", "CACHE_CAPACITY": "32",
           "UPSTREAM_URL": f"http://127.0.0.1:{upstream.server_port}/quotes"}
    process = subprocess.Popen(["java", "-cp", str(root / "build/test-classes"), "portfolio.gateway.Main"],
                               cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
    def ready():
        assert process.poll() is None, "gateway exited before readiness"
        try:
            return get("/health/ready", timeout=1)["status"] == 200
        except OSError:
            return False
    await_check(ready, "gateway readiness", seconds=10)
    warm = quote("HOT")
    assert warm["status"] == 200 and warm["cache"] == "MISS"
    await_check(lambda: metrics()["gateway_backend_in_flight"] == 0, "priming task exit")
    faulted.set()
    first = clients.submit(quote, "HELD_A")
    second = clients.submit(quote, "HELD_B")
    remote_wait(lambda: held_active == 2, "two owned upstream handlers entered")
    full = snapshot("heldFull")
    assert full["gateway_backend_in_flight"] == 2
    responses = list(clients.map(quote, [f"BUSY_{i}" for i in range(8)]))
    assert all(r["status"] == 503 and r["retryAfter"] == "1" and
               json.loads(r["body"])["error"] == "upstream capacity unavailable" for r in responses)
    cached = quote("HOT")
    assert cached["status"] == 200 and cached["cache"] == "HIT" and cached["body"] == warm["body"]
    assert get("/health/ready")["status"] == 200
    after_burst = snapshot("afterCapacityBurst")
    assert after_burst["gateway_backend_in_flight"] == 2, "held phase exceeded its deadline window"
    assert after_burst["gateway_backend_capacity_rejections_total"] - full["gateway_backend_capacity_rejections_total"] == 8
    assert after_burst["gateway_bulkhead_rejections_total"] == full["gateway_bulkhead_rejections_total"]
    assert after_burst["gateway_upstream_calls_total"] == full["gateway_upstream_calls_total"]
    assert after_burst["gateway_timeouts_total"] == full["gateway_timeouts_total"]
    passed("full backend capacity rejects miss burst while cached reads serve", statuses=statuses(responses),
           cacheStatus=cached["status"], readinessStatus=200, localCapacityRefusals=8, extraUpstreamCalls=0, extraTimeouts=0)

    held_results = [first.result(timeout=15), second.result(timeout=15)]
    assert all(r["status"] == 503 for r in held_results)
    await_check(lambda: metrics()["gateway_backend_in_flight"] == 0, "local HTTP invocations exit")
    with condition:
        assert held_active == 2
        remaining_remote = held_active
    snapshot("localSlotsDrainedBeforeRemoteRelease")
    passed("local cancellation does not prove remote handler termination", statuses=statuses(held_results),
           localSlots=0, remoteHandlersStillHeld=remaining_remote)
    release_held.set()
    remote_wait(lambda: remote_active == 0, "held remote fixtures drained")

    failed = [quote(f"TRIP_{i}") for i in range(3)]
    assert all(r["status"] == 503 for r in failed)
    await_check(lambda: metrics()["gateway_circuit_state"] == 1 and metrics()["gateway_backend_in_flight"] == 0,
                "five failed loads open circuit and drain local slots")
    snapshot("circuitOpen")
    passed("outage failures open the circuit", statuses=statuses(failed), circuitState=1)
    wave_records = []
    for wave in range(3):
        before = snapshot(f"wave{wave}Before")
        cold = list(clients.map(quote, [f"W{wave}_{i}" for i in range(8)]))
        assert all(r["status"] == 503 and r["retryAfter"] == "1" for r in cold)
        hot = quote("HOT")
        assert hot["status"] == 200 and hot["cache"] == "HIT" and hot["body"] == warm["body"]
        assert get("/health/ready")["status"] == 200
        after = snapshot(f"wave{wave}After")
        assert after["gateway_bulkhead_rejections_total"] == before["gateway_bulkhead_rejections_total"]
        wave_records.append({"wave": wave, "missStatuses": statuses(cold), "cacheStatus": hot["status"], "readinessStatus": 200,
                             "upstreamCallDelta": after["gateway_upstream_calls_total"] - before["gateway_upstream_calls_total"]})
    passed("three bounded outage waves preserve cached reads", waves=wave_records)

    faulted.clear()
    recovery_results = []
    recovery_stop = time.monotonic() + 8
    while True:
        recovered = quote("RECOVER")
        recovery_results.append(recovered)
        if recovered["status"] == 200:
            break
        assert recovered["status"] == 503 and time.monotonic() < recovery_stop, "recovery did not complete"
        time.sleep(.1)
    assert recovered["cache"] == "MISS" and json.loads(recovered["body"])["healthy"] is True
    repeat = quote("RECOVER")
    assert repeat["status"] == 200 and repeat["cache"] == "HIT" and repeat["body"] == recovered["body"]
    await_check(lambda: metrics()["gateway_backend_in_flight"] == 0, "recovery task exit")
    final = snapshot("recovered")
    assert final["gateway_circuit_state"] == 0
    assert get("/health/ready")["status"] == 200
    passed("restored upstream recovers through a probe and caches the new value",
           recoveryStatuses=statuses(recovery_results), repeatCache=repeat["cache"], circuitState=0)
    with condition:
        report["upstreamFixture"] = {"requestsBySymbol": dict(sorted(received.items())), "observedHandlerPeak": remote_peak}
    report["limitations"] = ["finite directed outage, not a capacity/latency benchmark", "metric snapshots are not continuous peak samples",
                              "JDK HTTP cancellation is cooperative locally; retained uncooperative work has separate Java tests",
                              "cooldown probes may occur between outage waves; zero upstream calls during those waves is not assumed"]
except BaseException as error:
    report["error"] = f"{type(error).__name__}: {error}"
    raise
finally:
    release_held.set()
    clients.shutdown(wait=True)
    if process is not None:
        process.terminate()
        try:
            process.wait(timeout=8)
        except subprocess.TimeoutExpired:
            process.kill(); process.wait()
    upstream.shutdown(); upstream.server_close(); serving.join(timeout=2)
    with condition:
        handlers_drained = condition.wait_for(lambda: remote_active == 0, timeout=5)
    log.close()
    report["cleanup"] = {"gatewayExited": process is None or process.poll() is not None,
                         "servingThreadExited": not serving.is_alive(), "remoteHandlersDrained": handlers_drained}
    if not all(report["cleanup"].values()) and report["error"] is None:
        report["error"] = "owned HTTP check cleanup failed"
    report_path.write_text(json.dumps(report, indent=2) + "\n")
if not all(report["cleanup"].values()):
    raise AssertionError("owned HTTP check cleanup failed")
print(f"PASS: HTTP outage/recovery (capacity refusal, cache availability, local/remote lifetime, circuit waves/recovery); report: {report_path.relative_to(root)}")
