package dev.worldvault.core;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

public final class BackupPreferences {
    public record Setting(String directory, String endpoint, UUID owner, UUID worldId, boolean enabled, long revision, String fingerprint) {
        public Setting(String directory, String endpoint, UUID owner, UUID worldId, boolean enabled, long revision) {
            this(directory, endpoint, owner, worldId, enabled, revision, null);
        }
        public Setting {
            if (fingerprint != null && !fingerprint.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid fingerprint");
            if (directory == null || directory.isBlank() || directory.contains("/") || directory.contains("\\")
                    || directory.equals(".") || directory.equals("..") || endpoint == null || endpoint.isBlank()
                    || owner == null || worldId == null || revision < 0) throw new IllegalArgumentException("Invalid backup preference");
        }
    }

    private final Path file;
    private final Map<UUID, Setting> settings = new LinkedHashMap<>();

    public BackupPreferences(Path file) throws IOException {
        this.file = file;
        if (!Files.exists(file)) return;
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) { p.load(in); }
        catch (IllegalArgumentException e) { throw new IOException("Invalid backup preferences", e); }
        if (!Set.of("1", "2").contains(p.getProperty("format", ""))) throw new IOException("Unsupported backup preferences");
        try {
            for (String id : p.getProperty("worlds", "").split(",")) {
                if (id.isEmpty()) continue;
                UUID uuid = UUID.fromString(id);
                String enabled = p.getProperty(id + ".enabled");
                if (!"true".equals(enabled) && !"false".equals(enabled)) throw new IllegalArgumentException("Invalid backup toggle");
                Setting setting = new Setting(p.getProperty(id + ".directory"), p.getProperty(id + ".endpoint"),
                        UUID.fromString(p.getProperty(id + ".owner")), uuid, Boolean.parseBoolean(enabled),
                        Long.parseLong(p.getProperty(id + ".revision")), p.getProperty(id + ".fingerprint"));
                if (find(setting.directory(), setting.endpoint(), setting.owner()).isPresent()) throw new IllegalArgumentException("Duplicate backup preference");
                settings.put(uuid, setting);
            }
        } catch (IllegalArgumentException | NullPointerException e) { throw new IOException("Invalid backup preferences", e); }
    }

    public synchronized List<Setting> list(String endpoint, UUID owner) {
        return settings.values().stream().filter(s -> s.endpoint().equals(endpoint) && s.owner().equals(owner)).toList();
    }

    public synchronized Optional<Setting> find(String directory, String endpoint, UUID owner) {
        return settings.values().stream().filter(s -> s.directory().equals(directory) && s.endpoint().equals(endpoint) && s.owner().equals(owner)).findFirst();
    }

    public synchronized boolean hasDirectory(String directory) {
        return settings.values().stream().anyMatch(s -> s.directory().equals(directory));
    }

    public synchronized boolean hasDirectoryIgnoreCase(String directory) {
        return settings.values().stream().anyMatch(s -> s.directory().equalsIgnoreCase(directory));
    }

    public synchronized Setting created(String directory, String endpoint, UUID owner) throws IOException {
        if (hasDirectory(directory)) throw new IOException("World directory already has a backup preference");
        UUID id = UUID.randomUUID();
        return replace(id, new Setting(directory, endpoint, owner, id, true, 0));
    }

    public synchronized Setting toggle(String directory, String endpoint, UUID owner, boolean enabled) throws IOException {
        Setting current = find(directory, endpoint, owner).orElse(new Setting(directory, endpoint, owner, UUID.randomUUID(), false, 0));
        return replace(current.worldId(), new Setting(directory, endpoint, owner, current.worldId(), enabled, current.revision(), current.fingerprint()));
    }

    public synchronized Setting published(Setting setting, long revision) throws IOException {
        return published(setting, revision, null);
    }

    public synchronized Setting published(Setting setting, long revision, String fingerprint) throws IOException {
        Setting current = settings.get(setting.worldId());
        if (current == null || revision < current.revision()) throw new IOException("Backup preference changed");
        return replace(current.worldId(), new Setting(current.directory(), current.endpoint(), current.owner(), current.worldId(), current.enabled(), revision, fingerprint));
    }

    public synchronized Setting downloaded(Setting setting, long revision, String fingerprint) throws IOException {
        return published(setting, revision, fingerprint);
    }

    public synchronized Setting restart(Setting setting) throws IOException {
        Setting current = settings.get(setting.worldId());
        if (current == null) throw new IOException("Backup preference changed");
        return replace(current.worldId(), new Setting(current.directory(), current.endpoint(), current.owner(), UUID.randomUUID(), current.enabled(), 0));
    }

    public synchronized Setting link(String directory, String endpoint, UUID owner, UUID worldId, long revision, String fingerprint) throws IOException {
        if (settings.containsKey(worldId) || find(directory, endpoint, owner).isPresent()) throw new IOException("World is already linked");
        return replace(worldId, new Setting(directory, endpoint, owner, worldId, true, revision, fingerprint));
    }

    public synchronized Setting relink(Setting setting, String directory, long revision, String fingerprint) throws IOException {
        if (!setting.equals(settings.get(setting.worldId()))) throw new IOException("Backup preference changed");
        var occupied = find(directory, setting.endpoint(), setting.owner()).orElse(null);
        if (occupied != null && !occupied.worldId().equals(setting.worldId())) throw new IOException("World directory is already linked");
        return replace(setting.worldId(), new Setting(directory, setting.endpoint(), setting.owner(), setting.worldId(), true, revision, fingerprint));
    }

    public synchronized Setting deleted(Setting setting) throws IOException {
        Setting current = settings.get(setting.worldId());
        if (current == null || current.enabled()) throw new IOException("Disable backups before deleting NAS data");
        return replace(current.worldId(), new Setting(current.directory(), current.endpoint(), current.owner(), UUID.randomUUID(), false, 0));
    }

    private Setting replace(UUID previousId, Setting next) throws IOException {
        Map<UUID, Setting> updated = new LinkedHashMap<>(settings);
        updated.remove(previousId);
        updated.put(next.worldId(), next);
        Properties p = new Properties();
        p.setProperty("format", "2");
        p.setProperty("worlds", String.join(",", updated.keySet().stream().map(UUID::toString).toList()));
        for (Setting setting : updated.values()) {
            String id = setting.worldId().toString();
            p.setProperty(id + ".directory", setting.directory());
            p.setProperty(id + ".endpoint", setting.endpoint());
            p.setProperty(id + ".owner", setting.owner().toString());
            p.setProperty(id + ".enabled", Boolean.toString(setting.enabled()));
            p.setProperty(id + ".revision", Long.toString(setting.revision()));
            if (setting.fingerprint() != null) p.setProperty(id + ".fingerprint", setting.fingerprint());
        }
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try (OutputStream out = Files.newOutputStream(temporary)) { p.store(out, null); }
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        settings.clear();
        settings.putAll(updated);
        return next;
    }
}
