package dev.worldvault.core;

import java.io.IOException;
import java.util.List;

public final class BackupStatus {
    public enum Kind { CHECKING, NO_BACKUP, UP_TO_DATE, OUTDATED, CLOUD_NEWER, BOTH_CHANGED, MISSING_HISTORY, PENDING_UPLOAD, RECOVERY_NEEDED, UNKNOWN, WORLD_OPEN, QUEUED, BACKING_UP, SYNCING, BACKUP_FAILED }
    public record Result(Kind kind, String detail) {
        public Result(Kind kind) { this(kind, ""); }
    }
    @FunctionalInterface public interface Fingerprint { String read() throws IOException; }

    public static Result evaluate(BackupPreferences.Setting setting, List<SessionRecord> pending,
                                  RevisionRepository repository, Fingerprint fingerprint, boolean open) {
        try {
            boolean upload = false;
            for (SessionRecord record : pending) {
                if (!record.endpoint().equals(setting.endpoint()) || !record.revision().owner().equals(setting.owner())
                        || !record.revision().worldId().equals(setting.worldId())) continue;
                if (record.state() == SessionRecord.State.PREPARING) continue;
                if (record.state() == SessionRecord.State.PUBLISHING && record.revision().number() <= setting.revision()) continue;
                if (record.state() != SessionRecord.State.READY && record.state() != SessionRecord.State.PUBLISHING)
                    return new Result(Kind.RECOVERY_NEEDED);
                upload = true;
            }
            if (upload) return new Result(Kind.PENDING_UPLOAD);
            long latest = repository.latestReadOnly(setting.worldId());
            if (latest < setting.revision()) return new Result(Kind.MISSING_HISTORY);
            if (latest > setting.revision()) {
                if (open) return new Result(Kind.CLOUD_NEWER);
                if (setting.fingerprint() == null) return new Result(Kind.BOTH_CHANGED);
                String local = fingerprint.read();
                return new Result(local != null && local.equals(setting.fingerprint()) ? Kind.CLOUD_NEWER : Kind.BOTH_CHANGED);
            }
            if (latest == 0) return new Result(Kind.NO_BACKUP);
            if (open) return new Result(Kind.WORLD_OPEN);
            if (setting.fingerprint() == null) return new Result(Kind.UNKNOWN);
            String local = fingerprint.read();
            if (local == null) return new Result(Kind.UNKNOWN);
            return new Result(local.equals(setting.fingerprint()) ? Kind.UP_TO_DATE : Kind.OUTDATED);
        } catch (IOException e) { return new Result(Kind.UNKNOWN, e.getMessage() == null ? "" : e.getMessage()); }
    }
}
