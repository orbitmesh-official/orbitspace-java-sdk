package dev.orbitspace.sdk;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

final class Observations {
    private Observations() {}
    static <T> OrbitSpaceClient.Observation<T> run(OrbitSpaceClient client, String path, Callable<T> snapshot, Function<T, String> status,
            Cancellation cancellation, SseStream.Options options, Consumer<OrbitSpaceClient.Observation<T>> observer) throws IOException, InterruptedException {
        T initial = client.cancellable(cancellation, snapshot);
        AtomicReference<OrbitSpaceClient.Observation<T>> last = new AtomicReference<>(new OrbitSpaceClient.Observation<>(initial, OrbitSpaceClient.state(status.apply(initial)), ""));
        observer.accept(last.get());
        if (OrbitSpaceClient.stopped(last.get().state())) return last.get();
        java.util.concurrent.atomic.AtomicLong lastRead = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
        SseStream.watch(client, path, cancellation, options, event -> {
            T value;
            try { cancellation.pause(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(500) - (System.nanoTime() - lastRead.get())); value = client.cancellable(cancellation, snapshot); lastRead.set(System.nanoTime()); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new java.io.InterruptedIOException("Observation interrupted"); }
            last.set(new OrbitSpaceClient.Observation<>(value, OrbitSpaceClient.state(status.apply(value)), event.id()));
            observer.accept(last.get());
            return !OrbitSpaceClient.stopped(last.get().state());
        });
        if (!OrbitSpaceClient.stopped(last.get().state())) throw new IOException("Execution stream ended before an intervention or terminal state");
        return last.get();
    }
}
