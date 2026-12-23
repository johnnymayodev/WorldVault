package dev.worldvault.core;

/** Keeps the checkout marker fresh while a long publication holds the world's exclusive lease. */
@FunctionalInterface
public interface LeaseHeartbeat {
    LeaseHeartbeat NONE = lease -> { };
    void beat(VaultStore.Lease lease);
}
