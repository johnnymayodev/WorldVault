package dev.worldvault.core;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.*;

/**
 * Re-reads a little of a world's NAS backup once a backup is complete. A disk can damage a file long after it was
 * uploaded and checked, and it is best found while this device still has a good copy. Each check continues where the last
 * one stopped, so every file gets its turn.
 */
public final class SpotCheck {
    private static final System.Logger LOGGER = System.getLogger("WorldVault.SpotCheck");
    private static final long MAX_BYTES = 64_000_000;
    private static final long MAX_NANOS = 2_000_000_000;
    private final Path positions;
    private final BooleanSupplier closing;
    private final BooleanSupplier waiting;
    private final LongSupplier clock;

    /**
     * @param positions folder that remembers where each world's last check stopped
     * @param closing stops the check at once, except for a repair that already started
     * @param waiting ends the check after the current file, because other work needs the NAS
     */
    public SpotCheck(Path positions, BooleanSupplier closing, BooleanSupplier waiting) { this(positions, closing, waiting, System::nanoTime); }

    SpotCheck(Path positions, BooleanSupplier closing, BooleanSupplier waiting, LongSupplier clock) {
        this.positions = positions;
        this.closing = closing;
        this.waiting = waiting;
        this.clock = clock;
    }

    /**
     * Checks at least one stored file and repairs damaged ones from the local world. Call it without a lease, after the
     * backup was confirmed: a failure here is only logged.
     *
     * @return how many damaged files could not be repaired
     */
    public int run(RevisionRepository repository, UUID world, Path local) {
        if (closing.getAsBoolean()) return 0;
        LeaseHeartbeat stopWhenClosing = lease -> { if (closing.getAsBoolean()) throw new CancellationException(); };
        String finished = position(world), position = finished;
        int unrepaired = 0;
        try (var lease = repository.lock(world)) {
            NavigableMap<String, Long> contents = repository.contents(world);
            List<String> order = new ArrayList<>(contents.tailMap(position, false).keySet());
            order.addAll(contents.headMap(position, true).keySet());
            long start = clock.getAsLong(), bytes = 0;
            for (String hash : order) {
                bytes += contents.get(hash);
                boolean enough = bytes > MAX_BYTES || clock.getAsLong() - start >= MAX_NANOS || waiting.getAsBoolean();
                if (enough && !hash.equals(order.get(0))) break;
                // Moves on even if this file makes the NAS fail, or no later check would get past it.
                position = hash;
                if (!repository.intact(world, hash, lease, stopWhenClosing) && !repair(repository, world, hash, local, lease)) unrepaired++;
                finished = hash;
            }
        } catch (CancellationException e) {
            position = finished;
        } catch (IOException | RuntimeException e) {
            LOGGER.log(System.Logger.Level.INFO, "WorldVault stopped checking the NAS backup of " + local.getFileName(), e);
        }
        save(world, position);
        return unrepaired;
    }

    private static boolean repair(RevisionRepository repository, UUID world, String hash, Path local, VaultStore.Lease lease) {
        String name = "damaged file " + hash + " in the NAS backup of " + local.getFileName();
        try {
            boolean repaired = repository.repair(world, hash, local, lease);
            LOGGER.log(System.Logger.Level.WARNING, repaired ? "WorldVault repaired " + name : "WorldVault has no good copy of " + name);
            return repaired;
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.WARNING, "WorldVault could not repair " + name, e);
            return false;
        }
    }

    /** Any text works: the check continues with the first hash that sorts after it. */
    private String position(UUID world) {
        try { return Files.readString(positions.resolve(world.toString())); }
        catch (IOException e) { return ""; }
    }

    private void save(UUID world, String position) {
        try {
            Files.createDirectories(positions);
            Files.writeString(positions.resolve(world.toString()), position);
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.WARNING, "WorldVault could not remember which NAS files it checked", e);
        }
    }
}
