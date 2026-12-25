package dev.worldvault.smb;

import org.junit.jupiter.api.*;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Uses the sockets that SMB connections use, against a local server that answers late or never. */
// A blocked socket ignores interrupts, so a broken timeout would hang the build without a separate thread.
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ReplyTimeoutSocketTest {
    private ServerSocket listener;
    private Socket client;
    private Socket server;

    @BeforeEach void connect() throws IOException {
        listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        client = new SmbVaultStore.ConnectTimeoutSocketFactory().createSocket(listener.getInetAddress(), listener.getLocalPort());
        server = listener.accept();
    }

    @AfterEach void close() throws IOException {
        client.close();
        server.close();
        listener.close();
    }

    private void answerAfter(long milliseconds, int answer) {
        CompletableFuture.delayedExecutor(milliseconds, TimeUnit.MILLISECONDS).execute(() -> {
            try { server.getOutputStream().write(answer); } catch (IOException ignored) { }
        });
    }

    @Test void aQuietConnectionStaysOpen() throws IOException {
        client.setSoTimeout(200);
        answerAfter(900, 200);
        assertEquals(200, client.getInputStream().read());
    }

    @Test void aConnectionIsQuietAgainOnceItsRequestWasAnswered() throws IOException {
        client.setSoTimeout(500);
        client.getOutputStream().write(1);
        answerAfter(0, 7);
        assertEquals(7, client.getInputStream().read());
        answerAfter(1200, 8);
        assertEquals(8, client.getInputStream().read());
    }

    @Test void anUnansweredRequestStillTimesOut() throws IOException {
        client.setSoTimeout(400);
        long start = System.nanoTime();
        client.getOutputStream().write(1);
        assertThrows(SocketTimeoutException.class, () -> client.getInputStream().read());
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(waited >= 400, "Gave up after " + waited + " ms");
        assertTrue(client.isClosed());
    }

    @Test void theLimitRunsFromTheFirstUnansweredRequest() throws Exception {
        client.setSoTimeout(2000);
        var answer = CompletableFuture.runAsync(() -> assertThrows(SocketTimeoutException.class, () -> client.getInputStream().read()));
        Thread.sleep(1000);
        long start = System.nanoTime();
        client.getOutputStream().write(1);
        Thread.sleep(1000);
        client.getOutputStream().write(2);
        answer.get();
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(waited >= 2000 && waited < 2800, "Gave up after " + waited + " ms");
    }

    @Test void aRequestAfterAQuietTimeGetsTheFullLimit() throws Exception {
        client.setSoTimeout(1500);
        var answer = CompletableFuture.supplyAsync(() -> {
            try { return client.getInputStream().read(); } catch (IOException e) { throw new UncheckedIOException(e); }
        });
        Thread.sleep(1200);
        client.getOutputStream().write(1);
        answerAfter(700, 9);
        assertEquals(9, answer.get());
    }

    @Test void aServerThatStopsReadingCannotBlockAnUploadForever() throws Exception {
        client.setSoTimeout(400);
        var upload = CompletableFuture.runAsync(() -> {
            try { while (true) client.getOutputStream().write(new byte[1 << 20]); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        });
        assertThrows(SocketTimeoutException.class, () -> client.getInputStream().read());
        assertInstanceOf(UncheckedIOException.class, assertThrows(ExecutionException.class, upload::get).getCause());
    }

    @Test void aServerThatHangsUpIsNoticedAtOnce() throws IOException {
        client.setSoTimeout(20_000);
        server.close();
        assertEquals(-1, client.getInputStream().read());
    }
}
