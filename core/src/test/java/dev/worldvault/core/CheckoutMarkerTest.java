package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CheckoutMarkerTest {
    @TempDir Path root;

    @Test void deviceIdentitySurvivesRestart() throws Exception {
        Path file = root.resolve("worldvault/device.id");
        assertEquals(DeviceIdentity.load(file).id(), DeviceIdentity.load(file).id());
    }

    @Test void markerRoundTripTakeoverStalenessAndDeletion() throws Exception {
        var repository = new RevisionRepository(new LocalStore(root), new WorldArchive());
        UUID world = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-02T12:00:00Z");
        var marker = new CheckoutMarker(UUID.randomUUID(), "First device", now, now, 2);
        try (var lease = repository.lock(world)) {
            assertNull(repository.readCheckout(world, lease));
            repository.writeCheckout(world, marker, lease);
            assertEquals(marker, repository.readCheckout(world, lease));
            assertFalse(marker.stale(Clock.fixed(now.plusSeconds(599), ZoneOffset.UTC)));
            assertTrue(marker.stale(Clock.fixed(now.plusSeconds(600), ZoneOffset.UTC)));
            var takeover = new CheckoutMarker(UUID.randomUUID(), "Second device", now, now, 2);
            repository.writeCheckout(world, takeover, lease);
            assertEquals(takeover, repository.readCheckout(world, lease));
            Files.writeString(root.resolve("WorldVault/" + world + "/checkout.properties"), "damaged");
            assertNull(repository.readCheckout(world, lease).device());
            assertFalse(repository.readCheckout(world, lease).stale(Clock.fixed(now, ZoneOffset.UTC)));
        }
        Files.writeString(root.resolve("WorldVault/" + world + "/checkout-" + UUID.randomUUID() + ".tmp"), "interrupted");
        repository.deleteBackups(world);
        assertFalse(Files.exists(root.resolve("WorldVault/" + world)));
    }
}
