package dev.worldvault.smb;

import dev.worldvault.core.VaultStore;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public record SmbEndpoint(String host, String share, String subfolder, String username, String domain,
                          boolean encryptionRequired) {
    public SmbEndpoint {
        if (host == null || host.isBlank() || host.contains("/") || host.contains("\\")
                || share == null || share.isBlank() || share.contains("/") || share.contains("\\")
                || username == null || username.isBlank() || domain == null || subfolder == null) {
            throw new IllegalArgumentException("Enter a host, share, and username");
        }
        if (!subfolder.isEmpty()) VaultStore.path(subfolder);
    }

    public String identity() {
        String value = host.toLowerCase(Locale.ROOT) + "\n" + share.toLowerCase(Locale.ROOT) + "\n" + subfolder
                + "\n" + domain + "\n" + username;
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();
    }

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Properties p = new Properties();
        p.setProperty("host", host);
        p.setProperty("share", share);
        p.setProperty("subfolder", subfolder);
        p.setProperty("username", username);
        p.setProperty("domain", domain);
        p.setProperty("encryptionRequired", Boolean.toString(encryptionRequired));
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try (OutputStream out = Files.newOutputStream(temporary)) { p.store(out, null); }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public static SmbEndpoint load(Path file) throws IOException {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) { p.load(in); }
        try {
            return new SmbEndpoint(p.getProperty("host"), p.getProperty("share"), p.getProperty("subfolder", ""),
                    p.getProperty("username"), p.getProperty("domain", ""), Boolean.parseBoolean(p.getProperty("encryptionRequired", "false")));
        } catch (IllegalArgumentException e) { throw new IOException("Invalid saved connection details", e); }
    }
}
