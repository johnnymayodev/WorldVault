package dev.worldvault.core;

import java.util.UUID;

public record Revision(UUID worldId, long number, String name, String minecraftVersion,
                       int dataVersion, UUID owner) {
    public Revision {
        if (worldId == null || owner == null || number < 1 || name == null || name.isBlank()
                || name.length() > 256 || minecraftVersion == null || minecraftVersion.isBlank()
                || dataVersion < 0) {
            throw new IllegalArgumentException("Invalid world revision");
        }
    }

    public Revision next() {
        return new Revision(worldId, Math.addExact(number, 1), name, minecraftVersion, dataVersion, owner);
    }
}
