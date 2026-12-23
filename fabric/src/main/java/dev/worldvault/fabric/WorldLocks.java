package dev.worldvault.fabric;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.path.SymlinkValidationException;
import net.minecraft.world.level.storage.*;

/**
 * Vanilla storage locks held by background work on closed worlds. Java throws when one process locks the same file twice,
 * so taking a lock and vanilla's Select World probe never overlap here.
 */
public final class WorldLocks {
    private static final Set<Path> HELD = new HashSet<>();
    private WorldLocks() { }

    public static Held open(String directory) throws IOException, SymlinkValidationException {
        synchronized (HELD) {
            LevelStorage.Session session = MinecraftClient.getInstance().getLevelStorage().createSession(directory);
            Path world = key(session.getDirectory(WorldSavePath.ROOT));
            HELD.add(world);
            return new Held(session, world);
        }
    }

    /** A world that is only being read in the background stays listed and playable; opening it queues behind that work. */
    public static boolean isLocked(Path world) throws IOException {
        synchronized (HELD) { return !HELD.contains(key(world)) && SessionLock.isLocked(world); }
    }

    /** Vanilla callers handle this IOException, but not the unchecked exception a second lock would throw. */
    public static SessionLock create(Path world) throws IOException {
        synchronized (HELD) {
            if (HELD.contains(key(world))) throw SessionLock.AlreadyLockedException.create(world);
            return SessionLock.create(world);
        }
    }

    private static Path key(Path world) { return world.toAbsolutePath().normalize(); }

    public static final class Held implements AutoCloseable {
        private final LevelStorage.Session session;
        private final Path world;
        private boolean closed;
        private Held(LevelStorage.Session session, Path world) { this.session = session; this.world = world; }
        public Path world() { return world; }
        @Override public void close() throws IOException {
            synchronized (HELD) {
                if (closed) return;
                closed = true;
                try { session.close(); }
                finally { HELD.remove(world); }
            }
        }
    }
}
