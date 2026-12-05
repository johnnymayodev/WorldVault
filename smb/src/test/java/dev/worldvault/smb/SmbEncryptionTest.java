package dev.worldvault.smb;

import org.junit.jupiter.api.*;
import java.io.*;
import static org.junit.jupiter.api.Assertions.*;

class SmbEncryptionTest {
    @Test void requiredEncryptionAcceptsAnEncryptedSession() throws Exception {
        assertDoesNotThrow(() -> SmbVaultStore.requireEncryption(true, () -> true));
    }

    @Test void requiredEncryptionRejectsASessionWithoutEncryption() {
        var error = assertThrows(SmbVaultStore.EncryptionRequiredException.class,
                () -> SmbVaultStore.requireEncryption(true, () -> false));
        assertTrue(error.getMessage().contains("did not negotiate SMB encryption"));
    }

    @Test void optionalEncryptionAcceptsASessionWithoutEncryption() throws Exception {
        assertDoesNotThrow(() -> SmbVaultStore.requireEncryption(false, () -> false));
    }

    @Test void encryptionCheckFailureIsReported() {
        assertThrows(IOException.class, () -> SmbVaultStore.requireEncryption(true, () -> { throw new IOException("No encryption key"); }));
    }
}
