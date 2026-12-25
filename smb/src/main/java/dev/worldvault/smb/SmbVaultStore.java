package dev.worldvault.smb;

import com.hierynomus.mserref.NtStatus;
import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.*;
import com.hierynomus.mssmb2.*;
import com.hierynomus.smbj.*;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import dev.worldvault.core.VaultStore;
import java.io.*;
import java.net.*;
import javax.net.SocketFactory;
import java.util.*;
import java.util.concurrent.TimeUnit;

public final class SmbVaultStore implements VaultStore {
    private final SMBClient client;
    private final Connection connection;
    private final Session session;
    private final DiskShare share;
    private final String prefix;

    private SmbVaultStore(SMBClient client, Connection connection, Session session, DiskShare share, String prefix) {
        this.client = client;
        this.connection = connection;
        this.session = session;
        this.share = share;
        this.prefix = prefix.isEmpty() ? "" : prefix + "/";
    }

    public static SmbVaultStore connect(SmbEndpoint endpoint, char[] password) throws IOException {
        SmbConfig config = SmbConfig.builder().withSigningRequired(true)
                .withEncryptData(endpoint.encryptionRequired()).withTimeout(30, TimeUnit.SECONDS)
                .withSoTimeout(30, TimeUnit.SECONDS).withSocketFactory(new ConnectTimeoutSocketFactory()).build();
        SMBClient client = new SMBClient(config);
        Connection connection = null;
        try {
            connection = client.connect(endpoint.host());
            Session session = connection.authenticate(new AuthenticationContext(endpoint.username(), password, endpoint.domain()));
            requireEncryption(endpoint.encryptionRequired(), session::shouldEncryptData);
            var connected = session.connectShare(endpoint.share());
            if (!(connected instanceof DiskShare disk)) throw new IOException("Select an SMB disk share");
            return new SmbVaultStore(client, connection, session, disk, endpoint.subfolder());
        } catch (IOException | RuntimeException e) {
            forceClose(client, connection);
            if (e instanceof EncryptionRequiredException encryption) throw encryption;
            throw failure(e);
        } finally { Arrays.fill(password, '\0'); }
    }

    @FunctionalInterface interface EncryptionCheck { boolean encrypted() throws IOException; }

    static final class EncryptionRequiredException extends IOException {
        EncryptionRequiredException() {
            super("The server did not negotiate SMB encryption. Turn off Require encryption or enable SMB 3 encryption on the NAS.");
        }
    }

    static void requireEncryption(boolean required, EncryptionCheck check) throws IOException {
        if (required && !check.encrypted()) throw new EncryptionRequiredException();
    }

    private String remote(String relative) { return (prefix + VaultStore.path(relative)).replace('/', '\\'); }

    @Override public List<String> list(String directory) throws IOException {
        return List.copyOf(sizes(directory).keySet());
    }

    @Override public Map<String, Long> sizes(String directory) throws IOException {
        try { return sizes(share.list(remote(directory))); }
        catch (RuntimeException e) { throw failure(e); }
    }

    /** The server sends sizes with the names, so this costs no extra request. */
    static Map<String, Long> sizes(List<FileIdBothDirectoryInformation> entries) {
        Map<String, Long> sizes = new LinkedHashMap<>();
        for (var entry : entries) {
            String name = entry.getFileName();
            if (!name.equals(".") && !name.equals("..")) sizes.put(name, entry.getEndOfFile());
        }
        return sizes;
    }

    @Override public void mkdirs(String directory) throws IOException {
        String full = prefix + VaultStore.path(directory);
        String current = "";
        try {
            for (String part : full.split("/")) {
                current = current.isEmpty() ? part : current + "\\" + part;
                if (!share.folderExists(current)) {
                    try { share.mkdir(current); }
                    catch (RuntimeException e) { if (!share.folderExists(current)) throw e; }
                }
            }
        } catch (RuntimeException e) { throw failure(e); }
    }

    private File open(String path, EnumSet<AccessMask> access, EnumSet<SMB2ShareAccess> sharing,
                      SMB2CreateDisposition disposition) throws IOException {
        try {
            return share.openFile(remote(path), access, EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), sharing,
                    disposition, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
        } catch (RuntimeException e) { throw failure(e); }
    }

    @Override public InputStream read(String path) throws IOException {
        File file = open(path, EnumSet.of(AccessMask.GENERIC_READ), EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN);
        return new FilterInputStream(file.getInputStream()) {
            @Override public int read() throws IOException { try { return super.read(); } catch (RuntimeException e) { throw failure(e); } }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                try { return super.read(b, off, len); } catch (RuntimeException e) { throw failure(e); }
            }
            @Override public void close() throws IOException { try { super.close(); } finally { file.close(); } }
        };
    }

    @Override public Upload upload(String path) throws IOException {
        File file = open(path, EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.FILE_READ_ATTRIBUTES),
                EnumSet.noneOf(SMB2ShareAccess.class), SMB2CreateDisposition.FILE_CREATE);
        OutputStream output = file.getOutputStream();
        return new Upload() {
            public OutputStream stream() {
                return new FilterOutputStream(output) {
                    @Override public void write(byte[] b, int off, int len) throws IOException {
                        try { out.write(b, off, len); } catch (RuntimeException e) { throw failure(e); }
                    }
                    @Override public void write(int b) throws IOException { try { out.write(b); } catch (RuntimeException e) { throw failure(e); } }
                };
            }
            public void flush() throws IOException {
                try { output.flush(); file.flush(); } catch (RuntimeException e) { throw failure(e); }
            }
            public long size() throws IOException {
                try { return file.getFileInformation(FileStandardInformation.class).getEndOfFile(); }
                catch (RuntimeException e) { throw failure(e); }
            }
            public void close() throws IOException {
                try { output.close(); } finally { file.close(); }
            }
        };
    }

    @Override public void rename(String source, String target) throws IOException {
        try (File file = open(source, EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_WRITE),
                EnumSet.noneOf(SMB2ShareAccess.class), SMB2CreateDisposition.FILE_OPEN)) {
            file.rename(remote(target), false);
        } catch (RuntimeException e) { throw failure(e); }
    }

    @Override public void delete(String path) throws IOException {
        try { share.rm(remote(path)); } catch (RuntimeException e) { throw failure(e); }
    }

    @Override public void deleteDirectory(String directory) throws IOException {
        try { share.rmdir(remote(directory), false); } catch (RuntimeException e) { throw failure(e); }
    }

    @Override public Lease acquire(String path) throws IOException {
        File file;
        try {
            file = share.openFile(remote(path), EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), EnumSet.noneOf(SMB2ShareAccess.class),
                    SMB2CreateDisposition.FILE_OPEN_IF, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
        } catch (RuntimeException e) { throw lockFailure(e); }
        return new Lease() {
            boolean lost;
            public synchronized void check() throws IOException {
                if (lost) throw new IOException("NAS lock lost. Save locally, reconnect, and recover this session.");
                try { file.getFileInformation(FileStandardInformation.class); }
                catch (RuntimeException e) { lost = true; throw failure(e); }
            }
            public synchronized void close() throws IOException {
                lost = true;
                try { file.close(); } catch (RuntimeException e) { throw failure(e); }
            }
        };
    }

    public void testConnection() throws IOException { testConnection(this); }

    static void testConnection(VaultStore store) throws IOException {
        store.mkdirs("WorldVault");
        String path = "WorldVault/probe-" + UUID.randomUUID();
        String renamed = path + ".renamed";
        boolean ownsPath = false;
        boolean ownsRenamed = false;
        try {
            VaultStore.Upload upload = store.upload(path);
            ownsPath = true;
            try (upload) {
                upload.stream().write(new byte[]{87, 86});
                upload.flush();
                if (upload.size() != 2) throw new IOException("NAS did not confirm test write");
            }
            store.rename(path, renamed);
            ownsPath = false;
            ownsRenamed = true;
            try (InputStream input = store.read(renamed)) {
                if (!Arrays.equals(input.readAllBytes(), new byte[]{87, 86})) throw new IOException("NAS test read mismatch");
            }
            store.delete(renamed);
            ownsRenamed = false;
        } catch (IOException e) { throw new IOException("Share must permit read, write, flush, rename, and delete", e); }
        finally {
            if (ownsRenamed) try { store.delete(renamed); } catch (IOException ignored) { }
            if (ownsPath) try { store.delete(path); } catch (IOException ignored) { }
        }
    }

    @Override public void close() {
        try {
            share.close();
            session.close();
            connection.close();
        } catch (IOException | RuntimeException e) {
            forceClose(client, connection);
        } finally {
            try { client.close(); } catch (RuntimeException ignored) { }
        }
    }

    private static void forceClose(SMBClient client, Connection connection) {
        if (connection != null) try { connection.close(true); } catch (IOException | RuntimeException ignored) { }
        try { client.close(); } catch (RuntimeException ignored) { }
    }

    static final class ConnectTimeoutSocketFactory extends SocketFactory {
        private static final int CONNECT_TIMEOUT = (int) TimeUnit.SECONDS.toMillis(10);
        @Override public Socket createSocket() { return new Socket(); }
        @Override public Socket createSocket(String host, int port) throws IOException {
            return connected(new InetSocketAddress(host, port));
        }
        @Override public Socket createSocket(InetAddress host, int port) throws IOException {
            return connected(new InetSocketAddress(host, port));
        }
        @Override public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            throw new IOException("Local socket binding is not supported");
        }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress localHost, int localPort) throws IOException {
            throw new IOException("Local socket binding is not supported");
        }
        private static Socket connected(InetSocketAddress address) throws IOException {
            Socket socket = new ReplyTimeoutSocket();
            try { socket.connect(address, CONNECT_TIMEOUT); return socket; }
            catch (IOException e) { socket.close(); throw e; }
        }
    }

    static IOException lockFailure(RuntimeException e) {
        return e instanceof SMBApiException smb && smb.getStatus() == NtStatus.STATUS_SHARING_VIOLATION
                ? new BusyException(e) : failure(e);
    }

    private static IOException failure(Exception e) {
        if (e instanceof SMBApiException smb) {
            return new IOException("SMB " + smb.getStatus() + ": check credentials, share permissions, network, or whether this world is busy");
        }
        return new IOException("SMB connection or transfer failed. Check the host and network, then try again.");
    }
}
