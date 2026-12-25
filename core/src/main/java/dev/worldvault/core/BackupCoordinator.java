package dev.worldvault.core;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public final class BackupCoordinator {
    private final BackupPreferences preferences;
    private final RevisionRepository repository;
    private final SessionManager sessions;
    private final String endpoint;
    private final UUID owner;
    private final Path replaced;

    public BackupCoordinator(BackupPreferences preferences, RevisionRepository repository, SessionManager sessions, String endpoint, UUID owner, Path replaced) {
        this.preferences = preferences;
        this.repository = repository;
        this.sessions = sessions;
        this.endpoint = endpoint;
        this.owner = owner;
        this.replaced = replaced;
    }

    public void backup(String directory, Path source, String name, String version, int dataVersion) throws IOException {
        backup(directory, source, name, version, dataVersion, () -> { });
    }

    public void backup(String directory, Path source, String name, String version, int dataVersion, SessionManager.CaptureConfirmation captured) throws IOException {
        backup(directory, source, name, version, dataVersion, captured, LeaseHeartbeat.NONE);
    }

    public void backup(String directory, Path source, String name, String version, int dataVersion, SessionManager.CaptureConfirmation captured,
                       LeaseHeartbeat heartbeat) throws IOException {
        BackupPreferences.Setting setting = preferences.find(directory, endpoint, owner).orElse(null);
        if (setting == null || !setting.enabled()) return;
        List<SessionRecord> incomplete = new ArrayList<>();
        for (SessionRecord pending : sessions.pending()) {
            if (!pending.revision().worldId().equals(setting.worldId())) continue;
            if (pending.state() == SessionRecord.State.PREPARING) { incomplete.add(pending); continue; }
            if (pending.state() == SessionRecord.State.PUBLISHING && pending.revision().number() <= setting.revision()) {
                sessions.retire(pending, replaced.resolve("published-" + pending.id()));
                continue;
            }
            if (pending.state() != SessionRecord.State.READY && pending.state() != SessionRecord.State.PUBLISHING) {
                throw new IOException("A previous backup needs recovery. Its local copy has been preserved.");
            }
            BackupPreferences.Setting previous = setting;
            try (var recovered = sessions.recover(pending, version, dataVersion, owner, source)) {
                recovered.publish(() -> preferences.published(previous, pending.revision().number(), recovered.fingerprint()), heartbeat);
            } catch (SessionManager.IncompleteException e) { incomplete.add(pending); continue; }
            setting = preferences.find(directory, endpoint, owner).orElseThrow();
        }
        Revision target = new Revision(setting.worldId(), setting.revision() + 1, name, version, dataVersion, owner);
        BackupPreferences.Setting current = setting;
        try (var backup = sessions.backupWorld(source, target, captured)) {
            backup.publish(() -> preferences.published(current, target.number(), backup.fingerprint()), heartbeat);
        }
        for (SessionRecord record : incomplete) sessions.retire(record, replaced.resolve("incomplete-" + record.id()));
    }

    public void delete(BackupPreferences.Setting setting) throws IOException {
        BackupPreferences.Setting current = preferences.find(setting.directory(), endpoint, owner).orElseThrow(() -> new IOException("Backup preference is missing"));
        if (!current.worldId().equals(setting.worldId()) || current.enabled()) throw new IOException("Disable backups before deleting NAS data");
        // A waiting snapshot may share files with the NAS that are about to be deleted.
        for (SessionRecord pending : sessions.pending()) {
            if (pending.revision().worldId().equals(current.worldId())) sessions.completeWorld(pending, List.of());
        }
        repository.deleteBackups(current.worldId());
        preferences.deleted(current);
    }
}
