package dev.worldvault.smb;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class SmbEndpointTest {
    @TempDir Path root;
    @Test void profileRoundTripsWithoutCredentials() throws Exception {
        var endpoint = new SmbEndpoint("nas.local", "worlds", "games/minecraft", "player", "", true);
        Path config = root.resolve("config/endpoint.properties");
        endpoint.save(config);
        assertEquals(endpoint, SmbEndpoint.load(config));
        assertFalse(Files.readString(config).toLowerCase().contains("password"));
    }
    @Test void rejectsEscapingSubfolders() {
        for (String path : new String[]{"../other", "/other", "a/../b", "a\\b", "a//b", "C:/worlds"}) {
            assertThrows(IllegalArgumentException.class, () -> new SmbEndpoint("nas", "share", path, "user", "", false));
        }
    }
    @Test void endpointIdentitySeparatesSharesAndAccounts() {
        var a = new SmbEndpoint("nas", "share", "", "one", "", false);
        var b = new SmbEndpoint("nas", "share", "", "two", "", false);
        var c = new SmbEndpoint("nas", "other", "", "one", "", false);
        assertNotEquals(a.identity(), b.identity());
        assertNotEquals(a.identity(), c.identity());
    }

    @Test void malformedEscapeIsAnInvalidFileRatherThanACrash() throws Exception {
        Path config = root.resolve("endpoint.properties");
        Files.writeString(config, "host=nas\nshare=worlds\nusername=CORP\\user\n");
        assertThrows(java.io.IOException.class, () -> SmbEndpoint.load(config));
        Path secret = root.resolve("connection.secret");
        Files.writeString(secret, "identity=a\npassword=\\user\n");
        assertNull(SavedPassword.load(secret, "a"));
    }
}
