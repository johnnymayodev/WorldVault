package dev.worldvault.core;

import java.time.*;
import java.util.UUID;

public record CheckoutMarker(UUID device, String name, Instant since, Instant heartbeat, long base) {
    public static final Duration STALE_AFTER = Duration.ofMinutes(10);
    public static CheckoutMarker unknown() { return new CheckoutMarker(null, "Unknown device", Instant.EPOCH, Instant.MAX, 0); }
    public boolean stale(Clock clock) { return device != null && !heartbeat.isAfter(clock.instant().minus(STALE_AFTER)); }
}
