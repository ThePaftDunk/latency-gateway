package portfolio.gateway;

import java.time.Duration;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class GatewayTest {
    public static void main(String[] args) throws Exception {
        breakerRecovery(); cacheExpiryAndCapacity(); singleFlight(); timeoutCancellation();
        bodyBoundaryAndDecoding(); bodyOverflowCancellation(); lateCompletionRecovery();
        BackendAdmissionTest.taskLifecycle(); BackendAdmissionTest.heldSlotRecovery();
        BackendAdmissionTest.shutdownRetainsRunningSlot(); BackendAdmissionTest.shutdownRejectionAndProbeAbandonment();
        System.out.println("PASS: 11 Java invariants (breaker generations, cache bounds/TTL, coalescing, deadline cancellation, body byte boundary/decoding, overflow cancellation, late completion isolation/recovery, backend task lifecycle, retained-slot recovery, shutdown retention, rejection/probe abandonment)");
    }
    static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    static CircuitBreaker breaker() { return new CircuitBreaker(5, Duration.ofSeconds(1), System::nanoTime); }
    static void breakerRecovery() {
        AtomicLong now = new AtomicLong();
        var b = new CircuitBreaker(2, Duration.ofNanos(10), now::get);
        var stale = b.permit(); var one = b.permit(); var two = b.permit();
        b.failure(one); b.failure(two); check(b.state() == CircuitBreaker.State.OPEN, "must open");
        b.success(stale); check(b.state() == CircuitBreaker.State.OPEN, "stale success must not close");
        check(b.permit() == null, "must reject while cooling"); now.set(11);
        var probe = b.permit(); check(probe != null && b.permit() == null, "one half-open probe");
        b.failure(stale); check(b.state() == CircuitBreaker.State.HALF_OPEN, "old failure must not poison probe");
        b.success(probe); check(b.state() == CircuitBreaker.State.CLOSED, "probe must recover");
    }
    static void cacheExpiryAndCapacity() {
        AtomicLong now = new AtomicLong();
        try (var service = new QuoteService(s -> s, breaker(), Duration.ofSeconds(1), Duration.ofNanos(10), 2, now::get)) {
            check(service.resolve("A").source().equals("MISS"), "initial miss");
            check(service.resolve("A").source().equals("HIT"), "cache hit");
            now.set(11); check(service.resolve("A").source().equals("MISS"), "expiry");
            service.resolve("B"); service.resolve("C"); check(service.cacheSize() == 2, "bounded cache");
            check(service.resolve("A").source().equals("MISS"), "LRU eviction");
        }
    }
    static void singleFlight() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        try (var service = new QuoteService(s -> { entered.countDown(); if (!release.await(2, TimeUnit.SECONDS)) throw new IllegalStateException(); return s; }, breaker(), Duration.ofSeconds(3), Duration.ofSeconds(1), 16, System::nanoTime);
             var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<Future<QuoteService.Result>>();
            results.add(clients.submit(() -> service.resolve("A")));
            check(entered.await(1, TimeUnit.SECONDS), "leader entered");
            for (int i = 0; i < 9; i++) results.add(clients.submit(() -> service.resolve("A")));
            long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (service.shared.sum() < 9 && System.nanoTime() < stop) Thread.yield();
            release.countDown();
            for (var result : results) check(result.get(2, TimeUnit.SECONDS).json().equals("A"), "same result");
            check(service.upstreamCalls.sum() == 1, "one upstream call");
            check(service.shared.sum() == 9, "all concurrent waiters coalesced");
        } finally { release.countDown(); }
    }
    static void timeoutCancellation() throws Exception {
        CountDownLatch cancelled = new CountDownLatch(1);
        try (var service = new QuoteService(s -> { try { new CountDownLatch(1).await(); return s; } catch (InterruptedException e) { cancelled.countDown(); throw e; } }, breaker(), Duration.ofMillis(30), Duration.ZERO, 2, System::nanoTime)) {
            try { service.resolve("A"); throw new AssertionError("must timeout"); } catch (QuoteService.Unavailable expected) {}
            check(cancelled.await(1, TimeUnit.SECONDS), "cancel backend work");
            check(service.cacheSize() == 0 && service.timeouts.sum() == 1, "no timeout cached");
        }
    }
    static void lateCompletionRecovery() throws Exception {
        AtomicLong now = new AtomicLong();
        var circuit = new CircuitBreaker(1, Duration.ofNanos(10), now::get);
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1), releaseLate = new CountDownLatch(1);
        AtomicReference<Thread> lateThread = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger(), active = new AtomicInteger(), peak = new AtomicInteger();
        var service = new QuoteService(symbol -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                if (calls.incrementAndGet() == 1) {
                    lateThread.set(Thread.currentThread()); entered.countDown();
                    // Deliberately uncooperative fixture; the release latch always ends it during cleanup.
                    for (;;) {
                        try { releaseLate.await(); break; }
                        catch (InterruptedException ignored) { interrupted.countDown(); }
                    }
                    return "late";
                }
                return "fresh";
            } finally { active.decrementAndGet(); }
        }, circuit, Duration.ofSeconds(3), Duration.ofMinutes(1), 2, now::get);
        var clients = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var results = new ArrayList<Future<QuoteService.Result>>();
            results.add(clients.submit(() -> service.resolve("LATE")));
            check(entered.await(2, TimeUnit.SECONDS), "late backend entered");
            for (int i = 0; i < 3; i++) results.add(clients.submit(() -> service.resolve("LATE")));
            long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (service.shared.sum() < 3 && System.nanoTime() - stop < 0) Thread.yield();
            check(service.shared.sum() == 3, "followers joined the load before its deadline");
            for (var result : results) {
                try { result.get(5, TimeUnit.SECONDS); throw new AssertionError("timed-out group must fail"); }
                catch (ExecutionException expected) { check(expected.getCause() instanceof QuoteService.Unavailable, "shared callers fail as unavailable"); }
            }
            check(interrupted.await(2, TimeUnit.SECONDS), "cancellation reached the uncooperative backend");
            check(lateThread.get().isAlive() && active.get() == 1, "caller failure did not terminate backend work");
            check(service.cacheSize() == 0 && service.timeouts.sum() == 1 && service.upstreamCalls.sum() == 1, "failed shared load is not cached or counted per follower");
            check(circuit.state() == CircuitBreaker.State.OPEN, "deadline opens the circuit");

            now.set(11); // Advance the injected cooldown clock; no wall-clock recovery sleep.
            var recovered = service.resolve("LATE");
            check(recovered.source().equals("MISS") && recovered.json().equals("fresh"), "new flight recovers with fresh data");
            check(circuit.state() == CircuitBreaker.State.CLOSED && peak.get() == 2, "recovery overlaps the still-running old backend");
            releaseLate.countDown();
            lateThread.get().join(2000);
            check(!lateThread.get().isAlive() && active.get() == 0, "old backend task actually exited");
            var cached = service.resolve("LATE");
            check(cached.source().equals("HIT") && cached.json().equals("fresh"), "late completion cannot overwrite the recovered cache");
            check(circuit.state() == CircuitBreaker.State.CLOSED && service.timeouts.sum() == 1 &&
                service.upstreamCalls.sum() == 2 && service.misses.sum() == 2, "late completion cannot disturb recovered circuit or outcomes");
        } finally {
            releaseLate.countDown(); clients.shutdownNow(); service.close();
            check(clients.awaitTermination(5, TimeUnit.SECONDS), "test callers drained");
            Thread late = lateThread.get();
            if (late != null) { late.join(2000); check(!late.isAlive(), "test backend drained"); }
        }
    }
    static final class Subscription implements Flow.Subscription {
        boolean cancelled;
        public void request(long count) {}
        public void cancel() { cancelled = true; }
    }
    static void bodyBoundaryAndDecoding() throws Exception {
        byte[] bytes = "a€b".getBytes(StandardCharsets.UTF_8);
        var body = new BoundedBodyHandler.Subscriber(HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8), bytes.length);
        var subscription = new Subscription();
        var result = body.getBody().toCompletableFuture();
        body.onSubscribe(subscription);
        body.onNext(List.of(ByteBuffer.wrap(bytes, 0, 2))); // Split the multibyte character.
        body.onNext(List.of(ByteBuffer.wrap(bytes, 2, 1), ByteBuffer.wrap(bytes, 3, 2)));
        body.onComplete();
        check(result.get(1, TimeUnit.SECONDS).equals("a€b"), "decode an exact byte boundary across buffers");
        check(!subscription.cancelled, "normal completion keeps the subscription");
    }
    static void bodyOverflowCancellation() throws Exception {
        var body = new BoundedBodyHandler.Subscriber(HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8), 4);
        var subscription = new Subscription();
        body.onSubscribe(subscription);
        body.onNext(List.of(ByteBuffer.wrap(new byte[3])));
        body.onNext(List.of(ByteBuffer.wrap(new byte[1]), ByteBuffer.wrap(new byte[1])));
        check(subscription.cancelled, "cancel at the first overflowing batch");
        body.onComplete(); // A late terminal callback must not turn a rejected body into success.
        try {
            body.getBody().toCompletableFuture().get(1, TimeUnit.SECONDS);
            throw new AssertionError("overflow must fail");
        } catch (ExecutionException expected) {
            check(expected.getCause() instanceof java.io.IOException, "body failure must propagate");
        }
    }
}
