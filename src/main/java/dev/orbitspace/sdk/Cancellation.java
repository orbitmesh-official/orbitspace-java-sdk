package dev.orbitspace.sdk;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Local observation/request lifetime. Closing it never cancels a remote Task. */
public final class Cancellation implements AutoCloseable {
    private static final ScheduledExecutorService CLOCK = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "orbitspace-deadlines"); t.setDaemon(true); return t; });
    private final ConcurrentHashMap<Hook, Boolean> hooks = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final long deadline;
    private final ScheduledFuture<?> timer;
    private Cancellation(Duration duration) {
        if (duration == null || duration.isNegative() || duration.isZero() || duration.compareTo(Duration.ofDays(365)) > 0) throw new IllegalArgumentException("A bounded positive lifetime is required");
        deadline = System.nanoTime() + duration.toNanos();
        timer = CLOCK.schedule(this::close, duration.toNanos(), TimeUnit.NANOSECONDS);
    }
    public static Cancellation after(Duration duration) { return new Cancellation(duration); }
    public boolean isCancelled() { return closed.get() || System.nanoTime() >= deadline; }
    void check() throws IOException {
        if (System.nanoTime() >= deadline) throw new HttpTimeoutException("Operation lifetime exceeded");
        if (closed.get()) throw new java.io.InterruptedIOException("Local operation cancelled");
    }
    void pause(long nanos) throws IOException, InterruptedException {
        if (nanos <= 0) { check(); return; }
        CountDownLatch wake = new CountDownLatch(1);
        try (Hook ignored = register(wake::countDown)) { wake.await(nanos, TimeUnit.NANOSECONDS); }
        check();
    }
    Hook register(AutoCloseable action) throws IOException {
        Hook hook = new Hook(action);
        hooks.put(hook, true);
        if (isCancelled()) { hooks.remove(hook); hook.run(); check(); }
        return hook;
    }
    final class Hook implements AutoCloseable {
        final AutoCloseable action;
        final AtomicBoolean active = new AtomicBoolean(true);
        Hook(AutoCloseable action) { this.action = action; }
        void run() { if (active.compareAndSet(true, false)) try { action.close(); } catch (Exception ignored) {} }
        /** Deregisters without running the cancellation action. */
        @Override public void close() { active.set(false); hooks.remove(this); }
    }
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (timer != null) timer.cancel(false);
        hooks.keySet().forEach(Hook::run); hooks.clear();
    }
}
