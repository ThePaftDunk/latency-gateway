package portfolio.gateway;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static portfolio.gateway.GatewayTest.check;

final class BackendAdmissionTest {
    static void await(BooleanSupplier condition, String message) {
        long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!condition.getAsBoolean() && System.nanoTime() - stop < 0) Thread.yield();
        check(condition.getAsBoolean(), message);
    }
    static void unavailable(Runnable action, String reason) {
        try { action.run(); throw new AssertionError("must refuse"); }
        catch (QuoteService.Unavailable expected) { check(expected.getMessage().equals(reason), "specific local refusal"); }
    }
    static void taskLifecycle() throws Exception {
        var slots = new Semaphore(1); var calls = new AtomicInteger();
        check(slots.tryAcquire(), "reserve before cancellation");
        var cancelled = new BackendTask<>(() -> calls.incrementAndGet(), slots::release);
        check(cancelled.cancel(true) && slots.availablePermits() == 1, "pre-start cancellation refunds slot");
        cancelled.run(); cancelled.cancel(true);
        check(calls.get() == 0 && slots.availablePermits() == 1, "late dispatch cannot execute or double-refund a cancelled task");
        check(slots.tryAcquire(), "reserve normal task");
        var normal = new BackendTask<>(() -> calls.incrementAndGet(), slots::release);
        normal.run(); normal.run();
        check(normal.get() == 1 && slots.availablePermits() == 1 && calls.get() == 1, "normal completion refunds exactly once");
        check(slots.tryAcquire(), "reserve failing task");
        var failed = new BackendTask<String>(() -> { throw new IllegalStateException("fixture"); }, slots::release);
        failed.run();
        try { failed.get(); throw new AssertionError("must fail"); }
        catch (ExecutionException expected) { check(expected.getCause() instanceof IllegalStateException, "original failure preserved"); }
        check(slots.availablePermits() == 1, "exceptional completion refunds slot");
    }
    static void heldSlotRecovery() throws Exception {
        var now = new AtomicLong(); var circuit = new CircuitBreaker(1, Duration.ofNanos(10), now::get);
        var entered = new CountDownLatch(1); var interrupted = new CountDownLatch(1); var release = new CountDownLatch(1);
        var heldThread = new AtomicReference<Thread>(); var attempts = new AtomicInteger();
        var active = new AtomicInteger(); var peak = new AtomicInteger();
        var service = new QuoteService(symbol -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                if (symbol.equals("HELD") && attempts.incrementAndGet() == 1) {
                    heldThread.set(Thread.currentThread()); entered.countDown();
                    for (;;) { try { release.await(); break; } catch (InterruptedException ignored) { interrupted.countDown(); } }
                    return "late";
                }
                return symbol.equals("CACHED") ? "cached" : "fresh";
            } finally { active.decrementAndGet(); }
        }, circuit, Duration.ofSeconds(3), Duration.ofMinutes(1), 4, 1, now::get);
        var clients = Executors.newVirtualThreadPerTaskExecutor();
        try {
            service.resolve("CACHED"); await(() -> service.backendInFlight() == 0, "priming task exited");
            var results = new ArrayList<Future<QuoteService.Result>>();
            results.add(clients.submit(() -> service.resolve("HELD")));
            check(entered.await(2, TimeUnit.SECONDS), "held backend entered");
            for (int i = 0; i < 3; i++) results.add(clients.submit(() -> service.resolve("HELD")));
            await(() -> service.shared.sum() == 3, "three followers share one backend slot");
            check(service.backendInFlight() == 1 && service.backendLimit() == 1, "one reservation for the shared flight");
            for (var result : results) {
                try { result.get(5, TimeUnit.SECONDS); throw new AssertionError("must time out"); }
                catch (ExecutionException expected) { check(expected.getCause() instanceof QuoteService.Unavailable, "shared failure"); }
            }
            check(interrupted.await(2, TimeUnit.SECONDS) && active.get() == 1 && service.backendInFlight() == 1, "timeout retains running backend slot");
            now.set(11);
            unavailable(() -> service.resolve("HELD"), "upstream capacity unavailable");
            unavailable(() -> service.resolve("OTHER"), "upstream capacity unavailable");
            check(circuit.state() == CircuitBreaker.State.OPEN && service.upstreamCalls.sum() == 2 && service.timeouts.sum() == 1,
                "local refusals do not enter a circuit probe or count as upstream calls/timeouts");
            check(service.resolve("CACHED").source().equals("HIT"), "cached data bypasses occupied backend capacity");
            String metrics = new Metrics().render(service);
            check(metrics.contains("gateway_backend_capacity_rejections_total 2\n") && metrics.contains("gateway_backend_in_flight 1\n") &&
                metrics.contains("gateway_backend_limit 1\n"), "bounded backend admission metrics");
            release.countDown(); heldThread.get().join(2000);
            check(!heldThread.get().isAlive() && service.backendInFlight() == 0, "actual exit restores capacity");
            var recovered = service.resolve("HELD");
            check(recovered.source().equals("MISS") && recovered.json().equals("fresh") && circuit.state() == CircuitBreaker.State.CLOSED,
                "freed slot permits the half-open recovery probe");
            await(() -> service.backendInFlight() == 0, "recovery task exited");
            check(peak.get() == 1 && service.upstreamCalls.sum() == 3 && service.backendRejected.sum() == 2 &&
                service.resolve("HELD").source().equals("HIT"), "backend concurrency stayed within one slot and recovery cached");
        } finally {
            release.countDown(); clients.shutdownNow(); service.close();
            check(clients.awaitTermination(5, TimeUnit.SECONDS), "budget test callers drained");
            Thread held = heldThread.get(); if (held != null) { held.join(2000); check(!held.isAlive(), "budget fixture drained"); }
        }
    }
    static void shutdownRetainsRunningSlot() throws Exception {
        var entered = new CountDownLatch(1); var interrupted = new CountDownLatch(1); var release = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        var service = new QuoteService(symbol -> {
            thread.set(Thread.currentThread()); entered.countDown();
            for (;;) { try { release.await(); return "late"; } catch (InterruptedException ignored) { interrupted.countDown(); } }
        }, GatewayTest.breaker(), Duration.ofSeconds(3), Duration.ZERO, 1, 1, System::nanoTime);
        var clients = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var caller = clients.submit(() -> service.resolve("A"));
            check(entered.await(2, TimeUnit.SECONDS), "shutdown backend entered");
            service.close();
            check(interrupted.await(2, TimeUnit.SECONDS) && service.backendInFlight() == 1, "shutdown cannot refund a running uncooperative task");
            release.countDown(); thread.get().join(2000);
            check(!thread.get().isAlive() && service.backendInFlight() == 0, "shutdown slot refunds on actual exit");
            try { caller.get(5, TimeUnit.SECONDS); }
            catch (ExecutionException expected) { check(expected.getCause() instanceof QuoteService.Unavailable, "shutdown caller may already have reached its deadline"); }
        } finally {
            release.countDown(); clients.shutdownNow(); service.close();
            check(clients.awaitTermination(5, TimeUnit.SECONDS), "shutdown callers drained");
            Thread held = thread.get(); if (held != null) { held.join(2000); check(!held.isAlive(), "shutdown fixture drained"); }
        }
    }
    static void shutdownRejectionAndProbeAbandonment() {
        var now = new AtomicLong(); var circuit = new CircuitBreaker(1, Duration.ofNanos(10), now::get);
        var stale = circuit.permit(); circuit.failure(stale); now.set(11);
        var probe = circuit.permit(); circuit.abandon(stale);
        check(circuit.permit() == null, "stale abandonment cannot release a newer probe");
        circuit.abandon(probe);
        var retry = circuit.permit(); circuit.abandon(probe);
        check(retry != null && circuit.permit() == null, "abandonment advances generation and cannot clear its replacement");
        circuit.abandon(retry);
        var service = new QuoteService(s -> s, circuit, Duration.ofSeconds(1), Duration.ZERO, 1, 1, now::get);
        service.close();
        unavailable(() -> service.resolve("A"), "service shutting down");
        check(service.backendInFlight() == 0 && service.upstreamCalls.sum() == 0 && service.timeouts.sum() == 0 &&
            circuit.state() == CircuitBreaker.State.HALF_OPEN, "executor rejection refunds capacity without upstream failure");
        var next = circuit.permit(); check(next != null, "rejected submission does not wedge half-open probe"); circuit.abandon(next);
    }
}
