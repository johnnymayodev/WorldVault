package dev.worldvault.core;

@FunctionalInterface
public interface TransferProgress {
    TransferProgress NONE = (phase, bytes) -> { };
    void update(String phase, long bytes);
}
