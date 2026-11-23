package casthelper;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import casthelper.lounge.LoungeHttp;

/** Closing a long-poll from another thread must not wait for the blocked reader (seen on device: 24 s). */
public final class UrlLoungeHttpTest {
    public static void main(String[] args) throws Exception {
        final ServerSocket server = new ServerSocket(0);
        final CountDownLatch release = new CountDownLatch(1);
        Thread srv = new Thread(() -> {
            try (Socket c = server.accept()) {
                InputStream in = c.getInputStream();
                byte[] buf = new byte[4096];
                in.read(buf); // the request
                OutputStream o = c.getOutputStream();
                o.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n"
                    + "5\r\nhello\r\n").getBytes(StandardCharsets.UTF_8));
                o.flush();
                release.await(10, TimeUnit.SECONDS); // hold the long-poll open
            } catch (Exception ignored) {
            }
        });
        srv.setDaemon(true);
        srv.start();

        final LoungeHttp.Stream s = new LoungeHttp.UrlLoungeHttp().open("http://127.0.0.1:" + server.getLocalPort() + "/bind");
        assert "hello".equals(s.nextChunk());
        final CountDownLatch readerDone = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            try { s.nextChunk(); } catch (Exception expected) {}
            readerDone.countDown();
        });
        reader.setDaemon(true);
        reader.start();
        Thread.sleep(300); // the reader is now blocked inside read

        long t0 = System.nanoTime();
        s.close();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assert ms < 500 : "close() blocked for " + ms + " ms";
        // The reader must come back now, not at the server's next keep-alive (it lingered up to 60 s).
        assert readerDone.await(500, TimeUnit.MILLISECONDS) : "the reader is still blocked after close()";
        release.countDown();
        server.close();
        System.out.println("UrlLoungeHttpTest ok");
    }
}
