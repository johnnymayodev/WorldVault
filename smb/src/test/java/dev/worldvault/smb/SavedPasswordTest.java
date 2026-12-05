package dev.worldvault.smb;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class SavedPasswordTest {
    @TempDir Path root;

    @Test void roundTripsOnlyForTheSameConnection() throws Exception {
        Path file = root.resolve("worldvault/connection.secret");
        SavedPassword.save(file, "endpoint-a", "p@ss wörd=:#!".toCharArray());
        assertArrayEquals("p@ss wörd=:#!".toCharArray(), SavedPassword.load(file, "endpoint-a"));
        assertNull(SavedPassword.load(file, "endpoint-b"));
        assertFalse(Files.readString(file).contains("p@ss"));
    }

    @Test void replacingAndDeletingForgetsThePassword() throws Exception {
        Path file = root.resolve("connection.secret");
        SavedPassword.save(file, "endpoint-a", "old".toCharArray());
        SavedPassword.save(file, "endpoint-a", "new".toCharArray());
        assertArrayEquals("new".toCharArray(), SavedPassword.load(file, "endpoint-a"));
        SavedPassword.delete(file);
        assertNull(SavedPassword.load(file, "endpoint-a"));
    }
}
