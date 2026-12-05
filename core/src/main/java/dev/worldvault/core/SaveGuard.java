package dev.worldvault.core;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class SaveGuard {
    private static final System.Logger LOGGER = System.getLogger("WorldVault.SaveGuard");
    private final Path saves;
    private final Path markers;
    private final Map<String, AtomicLong> failures = new ConcurrentHashMap<>();
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();
    private final Set<String> dirty = ConcurrentHashMap.newKeySet();
    private final Object lock = new Object();

    public SaveGuard(Path saves, Path markers) {
        this.saves = saves.toAbsolutePath().normalize();
        this.markers = markers.toAbsolutePath().normalize();
    }

    public void record(Path path) {
        String directory = directory(path);
        if (directory == null) return;
        synchronized (lock) {
            failures.computeIfAbsent(directory, ignored -> new AtomicLong()).incrementAndGet();
            dirty.add(directory);
            Path marker = markers.resolve(directory);
            try {
                Files.createDirectories(markers);
                if (!Files.exists(marker)) Files.createFile(marker);
            } catch (IOException e) {
                LOGGER.log(System.Logger.Level.WARNING, "WorldVault could not persist the save-failure marker for " + directory, e);
            }
        }
    }

    public void begin(String directory) {
        synchronized (lock) { sessions.put(directory, counter(directory)); }
    }

    public boolean finish(String directory, boolean closedCleanly) {
        synchronized (lock) {
            Long started = sessions.remove(directory);
            boolean clean = closedCleanly && started != null && started == counter(directory);
            if (clean) {
                try {
                    Files.deleteIfExists(markers.resolve(directory));
                    dirty.remove(directory);
                } catch (IOException e) {
                    dirty.add(directory);
                    LOGGER.log(System.Logger.Level.WARNING, "WorldVault could not remove the save-failure marker for " + directory, e);
                    return false;
                }
            }
            return clean;
        }
    }

    public boolean guarded(String directory) {
        synchronized (lock) {
            return dirty.contains(directory) || Files.exists(markers.resolve(directory), LinkOption.NOFOLLOW_LINKS);
        }
    }

    private long counter(String directory) {
        AtomicLong count = failures.get(directory);
        return count == null ? 0 : count.get();
    }

    private String directory(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(saves)) return null;
        Path relative = saves.relativize(normalized);
        if (relative.getNameCount() == 0) return null;
        return relative.getName(0).toString();
    }
}
