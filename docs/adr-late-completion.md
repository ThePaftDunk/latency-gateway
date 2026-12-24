# ADR: deadline outcomes and backend lifetime

Status: existing outcome behavior validated, 24 December 2026. A separate backend-admission policy remains proposed; this session changes no production code.

## Problem

A successful interruption test proves that the cooperative fixture stopped. It does not prove what happens when an upstream ignores interruption, continues running after a caller's deadline and eventually returns an old value. The gateway needs evidence that a timed-out shared load does not poison a later flight, cache entry or circuit recovery.

## Decision and observed order

Add a controlled `QuoteService` experiment with one leader and three followers. A latch holds the first backend call; it records cancellation but deliberately ignores interruption. All four callers must fail with `Unavailable`, with one upstream call, one timeout, no cached value and an open circuit.

Advance the injected circuit clock past its cooldown while the first backend remains blocked. A new flight returns `fresh`, populates the cache and closes the circuit. The active-backend counter must observe a peak of two. Release the original backend to return `late`, then join its actual virtual thread before checking that the cache still holds `fresh`, the circuit stays closed and upstream/timeout counters remain two/one. Joining matters: an assertion made before the old task exits could miss a late write.

The existing implementation passes this order. Publication stays in the leader that successfully obtains the backend result before its deadline; the cancelled backend task cannot independently publish its late result. Shared callers receive the failed flight's outcome, and the failed flight is removed so a new leader can recover.

## Alternatives and next admission question

- Wait for backend termination before failing callers: rejected for the current deadline contract. An uncooperative operation could hold callers indefinitely.
- Keep the failed flight until its backend exits: could prevent overlap for that key, but an indefinitely running backend would also prevent a healthy replacement lookup. This changes recovery availability.
- Admit backend operations with a distinct capacity budget held until actual task exit: the next candidate. It can preserve a work bound while refusing replacement work when capacity is exhausted. Cancellation-before-start, permit release, shutdown, circuit-probe abandonment and local admission versus upstream failure accounting need their own design/tests.

The experiment does not change the admission contract. The HTTP semaphore still bounds active quote handlers. This direct service test does not pass through that semaphore and does not demonstrate an HTTP-limit violation. It observes that the cancelled task's lifetime overlaps its replacement; a caller finishing is not proof of resource reclamation. The custom fixture does not imply that the JDK HTTP client ignores cancellation.

## Validation and limits

The [walkthrough](development-2026-12-24.md) records seven Java checks and both local HTTP suites. The fixture uses latches, a fake cooldown clock and an actual thread join. The three-second deadline and finite watchdogs are test controls, not measured latency or SLOs. Cleanup always releases the held backend before draining callers and task threads.

This is one directed interleaving with one key. It does not establish arbitrary schedule safety, a total upstream-work bound, real remote cancellation behavior or production capacity. No benchmark or deployment result is claimed.
