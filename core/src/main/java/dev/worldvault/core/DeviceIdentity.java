package dev.worldvault.core;

import java.io.*;
import java.net.InetAddress;
import java.nio.file.*;
import java.util.UUID;

public record DeviceIdentity(UUID id, String name) {
    public static DeviceIdentity load(Path file) throws IOException {
        UUID id;
        if (Files.exists(file)) {
            try { id = UUID.fromString(Files.readString(file).trim()); }
            catch (IllegalArgumentException e) { throw new IOException("Invalid device identity", e); }
        } else {
            Files.createDirectories(file.toAbsolutePath().getParent());
            id = UUID.randomUUID();
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temporary, id.toString());
            try (var channel = java.nio.channels.FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
        }
        String name;
        try { name = InetAddress.getLocalHost().getHostName(); }
        catch (IOException e) { name = "Unknown device"; }
        return new DeviceIdentity(id, name.isBlank() ? "Unknown device" : name);
    }
}
