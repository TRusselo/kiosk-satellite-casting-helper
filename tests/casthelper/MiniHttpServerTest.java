package casthelper;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicReference;
import casthelper.net.MiniHttpServer;
import casthelper.net.MiniHttpServer.Request;
import casthelper.net.MiniHttpServer.Response;

public final class MiniHttpServerTest {
    public static void main(String[] args) throws Exception {
        AtomicReference<Request> seen = new AtomicReference<>();
        MiniHttpServer s = new MiniHttpServer(0, r -> {
            seen.set(r);
            HashMap<String, String> h = new HashMap<>();
            h.put("X-Test", "1");
            return new Response(201, h, "hello");
        });
        int port = s.start();
        assert port > 0;
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/apps/YouTube?a=b%20c").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "text/plain");
        try (OutputStream o = c.getOutputStream()) { o.write("x=1".getBytes(StandardCharsets.UTF_8)); }
        assert c.getResponseCode() == 201 : c.getResponseCode();
        assert "1".equals(c.getHeaderField("X-Test"));
        try (InputStream in = c.getInputStream()) {
            assert "hello".equals(new String(readAll(in), StandardCharsets.UTF_8));
        }
        Request r = seen.get();
        assert "POST".equals(r.method) && "/apps/YouTube".equals(r.path) : r.method + " " + r.path;
        assert "b c".equals(r.query.get("a")) : r.query;
        assert "x=1".equals(r.body) : r.body;
        assert "text/plain".equals(r.headers.get("content-type")) : r.headers;
        long t0 = System.nanoTime();
        s.stop();
        assert System.nanoTime() - t0 < 1_000_000_000L : "stop took too long";
        System.out.println("MiniHttpServerTest ok");
    }

    static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }
}
