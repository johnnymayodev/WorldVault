package dev.worldvault.core;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Format 1 holds a whole world. Format 2 holds a manifest and only the contents the NAS lacked. */
public record SessionRecord(UUID id, String endpoint, Revision revision, long base, State state, int format) {
    public enum State { PREPARING, PLAYING, READY, PUBLISHING, CONFLICT }

    public SessionRecord {
        Objects.requireNonNull(id);
        Objects.requireNonNull(endpoint);
        Objects.requireNonNull(revision);
        Objects.requireNonNull(state);
        if (format != 1 && format != 2) throw new IllegalArgumentException("Unsupported session format");
        if (base < 0 || revision.number() != base + 1) throw new IllegalArgumentException("Invalid base revision");
    }

    public SessionRecord(UUID id, String endpoint, Revision revision, long base, State state) { this(id, endpoint, revision, base, state, 1); }

    public SessionRecord withState(State next) { return new SessionRecord(id, endpoint, revision, base, next, format); }

    public void save(Path directory) throws IOException {
        Files.createDirectories(directory);
        Properties p = new Properties();
        p.setProperty("format", Integer.toString(format));
        p.setProperty("id", id.toString());
        p.setProperty("endpoint", endpoint);
        p.setProperty("world", revision.worldId().toString());
        p.setProperty("revision", Long.toString(revision.number()));
        p.setProperty("name", revision.name());
        p.setProperty("minecraft", revision.minecraftVersion());
        p.setProperty("dataVersion", Integer.toString(revision.dataVersion()));
        p.setProperty("owner", revision.owner().toString());
        p.setProperty("base", Long.toString(base));
        p.setProperty("state", state.name());
        Path temporary = directory.resolve("session.properties.tmp");
        try (OutputStream out = Files.newOutputStream(temporary)) { p.store(out, null); }
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
        Files.move(temporary, directory.resolve("session.properties"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public static SessionRecord load(Path directory) throws IOException {
        Properties p = new Properties();
        try (InputStream input = Files.newInputStream(directory.resolve("session.properties"))) {
            p.load(input);
            Revision revision = new Revision(UUID.fromString(p.getProperty("world")), Long.parseLong(p.getProperty("revision")),
                    p.getProperty("name"), p.getProperty("minecraft"), Integer.parseInt(p.getProperty("dataVersion")),
                    UUID.fromString(p.getProperty("owner")));
            return new SessionRecord(UUID.fromString(p.getProperty("id")), p.getProperty("endpoint"), revision,
                    Long.parseLong(p.getProperty("base")), State.valueOf(p.getProperty("state")),
                    Integer.parseInt(p.getProperty("format")));
        } catch (IllegalArgumentException | NullPointerException e) { throw new IOException("Invalid session record", e); }
    }
}
