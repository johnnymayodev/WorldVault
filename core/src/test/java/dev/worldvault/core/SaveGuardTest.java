package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.Locale;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class SaveGuardTest {
    @TempDir Path root;
    Path saves;
    Path markers;
    SaveGuard guard;

    @BeforeEach void setup() throws IOException {
        saves = Files.createDirectories(root.resolve("saves"));
        markers = root.resolve("worldvault/save-failures");
        guard = new SaveGuard(saves, markers);
    }

    @Test void nestedPathGuardsItsWorldAndOutsidePathsAreIgnored() throws IOException {
        Files.createDirectories(saves.resolve("A/DIM-1/region"));
        guard.record(saves.resolve("A/DIM-1/region"));
        assertTrue(guard.guarded("A"));
        assertFalse(guard.guarded("B"));
        guard.record(root.resolve("elsewhere/A/region"));
        assertFalse(guard.guarded("elsewhere"));
    }

    @Test void failureDuringSessionKeepsGuard() {
        guard.begin("A");
        guard.record(saves.resolve("A/level.dat"));
        assertFalse(guard.finish("A", true));
        assertTrue(guard.guarded("A"));
    }

    @Test void cleanSessionClearsGuardAndMarker() throws IOException {
        guard.begin("A");
        guard.record(saves.resolve("A/level.dat"));
        guard.finish("A", true);
        guard.begin("A");
        assertTrue(guard.finish("A", true));
        assertFalse(guard.guarded("A"));
        assertFalse(Files.exists(markers.resolve("A")));
    }

    @Test void failureBeforeBeginStaysGuardedUntilAProperCleanSession() {
        guard.record(saves.resolve("A/level.dat"));
        assertFalse(guard.finish("A", true));
        assertTrue(guard.guarded("A"));
        guard.begin("A");
        assertTrue(guard.finish("A", true));
        assertFalse(guard.guarded("A"));
    }

    @Test void failureBetweenBeginAndServerStartIsUnclean() {
        guard.begin("A");
        guard.record(saves.resolve("A/level.dat"));
        assertFalse(guard.finish("A", true));
    }

    @Test void worldsAreIndependent() {
        guard.begin("A");
        guard.begin("B");
        guard.record(saves.resolve("B/level.dat"));
        assertTrue(guard.finish("A", true));
        assertFalse(guard.finish("B", true));
        assertFalse(guard.guarded("A"));
        assertTrue(guard.guarded("B"));
    }

    @Test void uncleanFinishKeepsGuard() {
        guard.begin("A");
        guard.record(saves.resolve("A/level.dat"));
        assertFalse(guard.finish("A", false));
        assertTrue(guard.guarded("A"));
    }

    @Test void markerPersistsForAFreshInstance() throws IOException {
        guard.record(saves.resolve("A/level.dat"));
        SaveGuard restarted = new SaveGuard(saves, markers);
        assertTrue(restarted.guarded("A"));
        restarted.begin("A");
        assertTrue(restarted.finish("A", true));
        assertFalse(restarted.guarded("A"));
    }

    @Test void markerWriteFailureStillGuardsInMemory() throws IOException {
        Files.createDirectories(markers.getParent());
        Files.writeString(markers, "not a directory");
        guard.record(saves.resolve("A/level.dat"));
        assertTrue(guard.guarded("A"));
        assertFalse(guard.finish("A", true));
    }

    @Test void markerDeleteUnderAFileKeepsGuardOnPosix() throws IOException {
        Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"));
        Files.createDirectories(markers.getParent());
        Files.writeString(markers, "not a directory");
        guard.record(saves.resolve("A/level.dat"));
        assertFalse(guard.finish("A", true));
        guard.begin("A");
        assertFalse(guard.finish("A", true));
        assertTrue(guard.guarded("A"));
    }

    @Test void failedMarkerDeletionKeepsGuardAndReportsUnclean() throws IOException {
        Files.createDirectories(markers.resolve("A"));
        Files.writeString(markers.resolve("A/trap"), "x");
        guard.begin("A");
        assertFalse(guard.finish("A", true));
        assertTrue(guard.guarded("A"));
    }

    @Test void concurrentRecordAndFinishCannotEraseFailure() throws Exception {
        for (int i = 0; i < 50; i++) {
            String directory = "A" + i;
            Path world = Files.createDirectories(saves.resolve(directory));
            guard.begin(directory);
            var start = new CountDownLatch(1);
            var done = new CountDownLatch(2);
            Thread record = new Thread(() -> {
                await(start);
                guard.record(world.resolve("level.dat"));
                done.countDown();
            });
            Thread finish = new Thread(() -> {
                await(start);
                guard.finish(directory, true);
                done.countDown();
            });
            record.start();
            finish.start();
            start.countDown();
            assertTrue(done.await(2, TimeUnit.SECONDS));
            assertTrue(guard.guarded(directory), "Failure was erased in iteration " + i);
        }
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
