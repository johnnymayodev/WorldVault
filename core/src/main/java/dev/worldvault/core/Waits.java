package dev.worldvault.core;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

public final class Waits {
    private Waits() { }

    public static <T> T await(CompletableFuture<T> future, BooleanSupplier alive, Duration poll) throws IOException {
        while (true) {
            try { return future.get(poll.toMillis(), TimeUnit.MILLISECONDS); }
            catch (TimeoutException e) {
                if (!alive.getAsBoolean()) {
                    future.cancel(false);
                    throw new IOException("The world closed before its backup could be saved");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(false);
                throw new IOException("Interrupted while waiting for the world", e);
            } catch (ExecutionException e) { throw failure(e); }
        }
    }

    /** The original failure as an IOException; unchecked failures are thrown as they are. */
    static IOException failure(ExecutionException e) {
        Throwable cause = e.getCause();
        if (cause instanceof IOException io) return io;
        if (cause instanceof RuntimeException runtime) throw runtime;
        if (cause instanceof Error error) throw error;
        return new IOException(cause);
    }

    /** Cancels remaining work and returns only once every thread has finished, keeping the interrupt flag. */
    static void stop(ExecutorService pool) {
        pool.shutdownNow();
        boolean interrupted = false;
        while (true) {
            try { if (pool.awaitTermination(1, TimeUnit.MINUTES)) break; }
            catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
