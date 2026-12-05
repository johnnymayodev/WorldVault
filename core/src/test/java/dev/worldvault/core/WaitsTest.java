package dev.worldvault.core;

import org.junit.jupiter.api.*;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class WaitsTest {
    @Test void neverCompletingFutureFailsWhenNoLongerAlive() {
        var future = new CompletableFuture<String>();
        AtomicInteger checks = new AtomicInteger();
        var error = assertThrows(IOException.class, () -> Waits.await(future, () -> checks.incrementAndGet() > 2, Duration.ofMillis(5)));
        assertTrue(error.getMessage().contains("world closed"));
        assertTrue(future.isCancelled());
    }

    @Test void completedFutureReturnsValue() throws Exception {
        assertEquals("done", Waits.await(CompletableFuture.completedFuture("done"), () -> true, Duration.ofMillis(50)));
    }

    @Test void exceptionalFutureRethrowsCause() {
        var error = assertThrows(IOException.class,
                () -> Waits.await(CompletableFuture.failedFuture(new IOException("save failed")), () -> true, Duration.ofMillis(50)));
        assertEquals("save failed", error.getMessage());
    }

    @Test void lateCompletionReturnsValue() throws Exception {
        var future = new CompletableFuture<String>();
        new Thread(() -> {
            try { Thread.sleep(20); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            future.complete("late");
        }).start();
        assertEquals("late", Waits.await(future, () -> true, Duration.ofMillis(10)));
    }

    @Test void interruptionCancelsFutureAndPreservesFlag() throws Exception {
        var future = new CompletableFuture<String>();
        var started = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        Thread waiter = new Thread(() -> {
            started.countDown();
            try { Waits.await(future, () -> true, Duration.ofSeconds(10)); }
            catch (IOException e) { interrupted.set(Thread.currentThread().isInterrupted()); }
            finally { finished.countDown(); }
        });
        waiter.start();
        assertTrue(started.await(1, TimeUnit.SECONDS));
        Thread.sleep(50);
        waiter.interrupt();
        assertTrue(finished.await(2, TimeUnit.SECONDS));
        assertTrue(interrupted.get());
        assertTrue(future.isCancelled());
    }
}
