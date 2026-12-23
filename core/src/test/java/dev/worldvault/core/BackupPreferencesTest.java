package dev.worldvault.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class BackupPreferencesTest {
    @TempDir Path root;
    final UUID owner = UUID.randomUUID();

    @Test void createdStartsFreshEnabledHistoryAndPersists() throws Exception {
        Path file = root.resolve("backups.properties");
        var preferences = new BackupPreferences(file);
        var first = preferences.created("First", "nas", owner);
        var created = preferences.created("World", "nas", owner);
        assertNotEquals(first.worldId(), created.worldId());
        assertTrue(created.enabled());
        assertEquals(0, created.revision());
        assertNull(created.fingerprint());
        assertEquals(created, new BackupPreferences(file).find("World", "nas", owner).orElseThrow());
    }

    @Test void createdRejectsEveryExistingDirectoryWithoutChangingFile() throws Exception {
        Path file = root.resolve("backups.properties");
        var preferences = new BackupPreferences(file);
        var existing = preferences.toggle("World", "other-nas", UUID.randomUUID(), false);
        String original = Files.readString(file);
        assertTrue(preferences.hasDirectory("World"));
        assertFalse(preferences.hasDirectory("Missing"));
        assertThrows(java.io.IOException.class, () -> preferences.created("World", "nas", owner));
        assertEquals(original, Files.readString(file));
        assertEquals(existing, preferences.list(existing.endpoint(), existing.owner()).get(0));
        assertTrue(new BackupPreferences(file).hasDirectory("World"));
    }

    @Test void failedCreatedWriteLeavesDirectoryUnrecorded() throws Exception {
        Path file = root.resolve("backups.properties");
        var preferences = new BackupPreferences(file);
        preferences.created("First", "nas", owner);
        String original = Files.readString(file);
        Files.createDirectory(root.resolve("backups.properties.tmp"));
        assertThrows(java.io.IOException.class, () -> preferences.created("World", "nas", owner));
        assertFalse(preferences.hasDirectory("World"));
        assertEquals(original, Files.readString(file));
    }

    @Test void defaultsOffAndPersistsToggleAcrossRestarts() throws Exception {
        Path file = root.resolve("backups.properties");
        var preferences = new BackupPreferences(file);
        assertTrue(preferences.find("World", "nas", owner).isEmpty());
        var enabled = preferences.toggle("World", "nas", owner, true);
        var restarted = new BackupPreferences(file);
        assertTrue(restarted.find("World", "nas", owner).orElseThrow().enabled());
        var disabled = restarted.toggle("World", "nas", owner, false);
        assertEquals(enabled.worldId(), disabled.worldId());
        assertFalse(new BackupPreferences(file).find("World", "nas", owner).orElseThrow().enabled());
    }

    @Test void disablingKeepsBackupHistoryUntilExplicitDeletion() throws Exception {
        var preferences = new BackupPreferences(root.resolve("backups.properties"));
        var setting = preferences.toggle("World", "nas", owner, true);
        preferences.published(setting, 2);
        setting = preferences.toggle("World", "nas", owner, false);
        assertEquals(2, setting.revision());
        var deleted = preferences.deleted(setting);
        assertEquals(0, deleted.revision());
        assertFalse(deleted.enabled());
        assertNotEquals(setting.worldId(), deleted.worldId());
    }

    @Test void deletionRequiresDisabledBackups() throws Exception {
        var preferences = new BackupPreferences(root.resolve("backups.properties"));
        var enabled = preferences.toggle("World", "nas", owner, true);
        assertThrows(java.io.IOException.class, () -> preferences.deleted(enabled));
    }

    @Test void endpointAndAccountPreferencesAreIndependent() throws Exception {
        var preferences = new BackupPreferences(root.resolve("backups.properties"));
        var a = preferences.toggle("World", "nas-a", owner, true);
        var b = preferences.toggle("World", "nas-b", owner, false);
        assertNotEquals(a.worldId(), b.worldId());
        assertTrue(preferences.find("World", "nas-a", UUID.randomUUID()).isEmpty());
        assertEquals(1, preferences.list("nas-b", owner).size());
    }

    @Test void formatOneLoadsAndFormatTwoPersistsFingerprint() throws Exception {
        Path file = root.resolve("backups.properties");
        UUID id = UUID.randomUUID();
        Files.writeString(file, "format=1\nworlds=" + id + "\n" + id + ".directory=World\n" + id + ".endpoint=nas\n"
                + id + ".owner=" + owner + "\n" + id + ".enabled=true\n" + id + ".revision=1\n");
        var preferences = new BackupPreferences(file);
        var setting = preferences.find("World", "nas", owner).orElseThrow();
        assertNull(setting.fingerprint());
        String fingerprint = "a".repeat(64);
        preferences.downloaded(setting, 2, fingerprint);
        assertEquals(fingerprint, new BackupPreferences(file).find("World", "nas", owner).orElseThrow().fingerprint());
        assertTrue(Files.readString(file).contains("format=2"));
        assertFalse(Files.exists(root.resolve("backups.properties.tmp")));
    }

    @Test void failedAtomicWriteKeepsMemoryAndOriginalFile() throws Exception {
        Path file = root.resolve("backups.properties");
        var preferences = new BackupPreferences(file);
        var setting = preferences.toggle("World", "nas", owner, true);
        String original = Files.readString(file);
        Files.createDirectory(root.resolve("backups.properties.tmp"));
        assertThrows(java.io.IOException.class, () -> preferences.published(setting, 1, "a".repeat(64)));
        assertEquals(original, Files.readString(file));
        assertEquals(setting, preferences.find("World", "nas", owner).orElseThrow());
    }

    @Test void corruptPreferencesAreReportedRatherThanReset() throws Exception {
        Path file = root.resolve("backups.properties");
        Files.writeString(file, "format=99\n");
        assertThrows(java.io.IOException.class, () -> new BackupPreferences(file));
        assertEquals("format=99\n", Files.readString(file));
    }

    @Test void malformedEscapeIsReportedAsInvalidPreferences() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("preferences", ".properties");
        try {
            java.nio.file.Files.writeString(file, "format=2\nworlds=\\user\n");
            assertThrows(java.io.IOException.class, () -> new BackupPreferences(file));
        } finally { java.nio.file.Files.delete(file); }
    }
}
