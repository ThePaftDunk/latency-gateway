package portfolio.gateway;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns an already-reserved backend slot, including cancellation before execution. */
final class BackendTask<V> extends FutureTask<V> {
    private final Runnable release;
    private final AtomicBoolean released = new AtomicBoolean();
    private boolean started;

    BackendTask(Callable<V> callable, Runnable release) { super(callable); this.release = release; }
    private void releaseOnce() { if (released.compareAndSet(false, true)) release.run(); }

    @Override public void run() {
        synchronized (this) {
            if (started) return;
            started = true;
            if (isCancelled()) { releaseOnce(); return; }
        }
        // done() may run during cancellation while the callable still ignores interruption.
        try { super.run(); } finally { releaseOnce(); }
    }
    @Override protected void done() {
        synchronized (this) { if (!started) releaseOnce(); }
    }
}
