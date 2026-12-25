package dev.worldvault.smb;

import com.hierynomus.mserref.NtStatus;
import com.hierynomus.msfscc.fileinformation.*;
import com.hierynomus.mssmb2.SMB2MessageCommandCode;
import com.hierynomus.mssmb2.SMBApiException;
import dev.worldvault.core.VaultStore;
import org.junit.jupiter.api.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SmbVaultStoreTest {
    @Test void failedProbeReadRemovesBothTestFiles() {
        FakeStore store = new FakeStore();
        store.failRead = true;
        assertThrows(IOException.class, () -> SmbVaultStore.testConnection(store));
        assertTrue(store.files.isEmpty());
    }

    @Test void failedProbeRenameRemovesTheUploadedTestFile() {
        FakeStore store = new FakeStore();
        store.failRename = true;
        assertThrows(IOException.class, () -> SmbVaultStore.testConnection(store));
        assertTrue(store.files.isEmpty());
    }

    @Test void failedProbeUploadCollisionPreservesTheExistingFile() {
        FakeStore store = new FakeStore();
        store.collideUpload = true;
        assertThrows(IOException.class, () -> SmbVaultStore.testConnection(store));
        Map.Entry<String, byte[]> reserved = store.files.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith("WorldVault/probe-")).findFirst().orElseThrow();
        assertArrayEquals(new byte[]{9, 9}, reserved.getValue());
    }

    @Test void failedProbeRenameCollisionPreservesTheDestination() {
        FakeStore store = new FakeStore();
        store.collideRename = true;
        assertThrows(IOException.class, () -> SmbVaultStore.testConnection(store));
        String renamed = store.files.keySet().stream().filter(name -> name.endsWith(".renamed")).findFirst().orElseThrow();
        assertArrayEquals(new byte[]{7, 7}, store.files.get(renamed));
        assertTrue(store.files.keySet().stream().noneMatch(name -> name.startsWith("WorldVault/probe-") && !name.endsWith(".renamed")));
    }

    @Test void successfulProbeRemovesItsTestFiles() throws IOException {
        FakeStore store = new FakeStore();
        SmbVaultStore.testConnection(store);
        assertTrue(store.files.isEmpty());
    }

    @Test void onlySharingViolationsMeanTheWorldIsBusy() {
        for (var status : List.of(NtStatus.STATUS_SHARING_VIOLATION, NtStatus.STATUS_ACCESS_DENIED)) {
            var failure = SmbVaultStore.lockFailure(new SMBApiException(status.getValue(), SMB2MessageCommandCode.SMB2_CREATE, null));
            assertEquals(status == NtStatus.STATUS_SHARING_VIOLATION, failure instanceof VaultStore.BusyException);
        }
        assertFalse(SmbVaultStore.lockFailure(new IllegalStateException("disconnected")) instanceof VaultStore.BusyException);
    }

    /** The bytes a server sends for a folder listing (MS-FSCC FileIdBothDirectoryInformation). */
    private static byte[] listing(Map<String, Long> files) {
        ByteBuffer buffer = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        int start = 0;
        var names = files.entrySet().iterator();
        while (names.hasNext()) {
            var file = names.next();
            byte[] name = file.getKey().getBytes(StandardCharsets.UTF_16LE);
            int length = (104 + name.length + 7) / 8 * 8;
            buffer.putInt(start, names.hasNext() ? length : 0);
            buffer.putLong(start + 40, file.getValue());
            buffer.putLong(start + 48, 1 << 20);
            buffer.putInt(start + 60, name.length);
            buffer.put(start + 104, name);
            start += length;
        }
        return Arrays.copyOf(buffer.array(), start);
    }

    @Test void folderListingGivesExactSizes() throws Exception {
        String hash = "a1".repeat(32);
        Map<String, Long> files = new LinkedHashMap<>();
        files.put(".", 0L);
        files.put("..", 0L);
        files.put(hash, 5_000_000_000L);
        files.put(hash + ".damaged", 3L);
        var entries = FileInformationFactory.parseFileInformationList(listing(files),
                FileInformationFactory.getDecoder(FileIdBothDirectoryInformation.class));
        assertEquals(Map.of(hash, 5_000_000_000L, hash + ".damaged", 3L), SmbVaultStore.sizes(entries));
    }

    private static final class FakeStore implements VaultStore {
        final Map<String, byte[]> files = new HashMap<>();
        boolean failRead;
        boolean failRename;
        boolean collideUpload;
        boolean collideRename;

        public List<String> list(String directory) { return List.copyOf(files.keySet()); }
        public Map<String, Long> sizes(String directory) {
            Map<String, Long> sizes = new HashMap<>();
            files.forEach((name, data) -> sizes.put(name, (long) data.length));
            return sizes;
        }
        public void mkdirs(String directory) { }
        public InputStream read(String path) throws IOException {
            if (failRead) throw new IOException("Read failed");
            byte[] data = files.get(path);
            if (data == null) throw new FileNotFoundException(path);
            return new ByteArrayInputStream(data);
        }
        public Upload upload(String path) throws IOException {
            if (collideUpload) {
                files.put(path, new byte[]{9, 9});
                throw new IOException("File already exists");
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            return new Upload() {
                public OutputStream stream() { return buffer; }
                public void flush() { }
                public long size() { return buffer.size(); }
                public void close() { files.put(path, buffer.toByteArray()); }
            };
        }
        public void rename(String source, String target) throws IOException {
            if (collideRename) {
                files.put(target, new byte[]{7, 7});
                throw new IOException("File already exists");
            }
            if (failRename) throw new IOException("Rename failed");
            byte[] data = files.remove(source);
            if (data == null) throw new FileNotFoundException(source);
            files.put(target, data);
        }
        public void delete(String path) throws IOException {
            if (files.remove(path) == null) throw new FileNotFoundException(path);
        }
        public void deleteDirectory(String directory) { }
        public Lease acquire(String path) {
            return new Lease() {
                public void check() { }
                public void close() { }
            };
        }
        public void close() { }
    }
}
