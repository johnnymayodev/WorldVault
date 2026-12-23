package dev.worldvault.smb;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Obscured (not encrypted) password for the saved connection, kept outside Minecraft's config folder. */
public final class SavedPassword {
    private SavedPassword() { }

    public static void save(Path file, String identity, char[] password) throws IOException {
        Files.createDirectories(file.getParent());
        Properties p = new Properties();
        p.setProperty("identity", identity);
        p.setProperty("password", Base64.getEncoder().encodeToString(new String(password).getBytes(StandardCharsets.UTF_8)));
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(temporary);
        try { Files.createFile(temporary, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
        catch (UnsupportedOperationException e) { Files.createFile(temporary); }
        try (OutputStream out = Files.newOutputStream(temporary)) { p.store(out, null); }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Returns the password saved for this connection identity, or null when there is none. */
    public static char[] load(Path file, String identity) {
        if (!Files.exists(file)) return null;
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) { p.load(in); }
        catch (IOException | IllegalArgumentException e) { return null; }
        String encoded = p.getProperty("password");
        if (!identity.equals(p.getProperty("identity")) || encoded == null) return null;
        try { return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8).toCharArray(); }
        catch (IllegalArgumentException e) { return null; }
    }

    public static void delete(Path file) throws IOException { Files.deleteIfExists(file); }
}
