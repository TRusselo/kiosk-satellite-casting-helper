// SPDX-License-Identifier: MIT
package casthelper.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** A tiny HTTP/1.1 server for the DIAL endpoints: one request per connection. */
public final class MiniHttpServer {
    public interface Handler { Response handle(Request r); }

    public static final class Request {
        public final String method, path, body;
        public final Map<String, String> query, headers;
        public Request(String method, String path, Map<String, String> query, Map<String, String> headers, String body) {
            this.method = method; this.path = path; this.query = query; this.headers = headers; this.body = body;
        }
    }

    public static final class Response {
        public final int status;
        public final Map<String, String> headers;
        public final String body;
        public Response(int status, Map<String, String> headers, String body) {
            this.status = status; this.headers = headers == null ? new HashMap<String, String>() : headers; this.body = body == null ? "" : body;
        }
    }

    private static final int MAX_BODY = 64 * 1024;
    private final int port;
    private final Handler handler;
    private volatile ServerSocket server;
    private ExecutorService pool;
    private Thread acceptor;

    public MiniHttpServer(int port, Handler handler) { this.port = port; this.handler = handler; }

    /** Binds on all interfaces and returns the bound port. */
    public synchronized int start() throws IOException {
        server = new ServerSocket(port, 16, (InetAddress) null);
        pool = Executors.newFixedThreadPool(4, r -> { Thread t = new Thread(r, "casthelper-http-worker"); t.setDaemon(true); return t; });
        acceptor = new Thread(this::acceptLoop, "casthelper-http");
        acceptor.setDaemon(true);
        acceptor.start();
        return server.getLocalPort();
    }

    public synchronized void stop() {
        ServerSocket s = server;
        server = null;
        if (s != null) { try { s.close(); } catch (IOException ignored) {} }
        if (pool != null) {
            pool.shutdownNow();
            try { pool.awaitTermination(200, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (acceptor != null) {
            try { acceptor.join(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private void acceptLoop() {
        while (true) {
            ServerSocket s = server;
            if (s == null) return;
            try {
                final Socket c = s.accept();
                pool.execute(() -> serve(c));
            } catch (SocketException closed) {
                return;
            } catch (Exception other) {
                if (server == null) return;
            }
        }
    }

    private void serve(Socket c) {
        try (Socket sock = c) {
            sock.setSoTimeout(5000);
            InputStream in = sock.getInputStream();
            String requestLine = readLine(in);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(), line.substring(colon + 1).trim());
            }
            int length = 0;
            try { length = Integer.parseInt(headers.getOrDefault("content-length", "0")); } catch (NumberFormatException ignored) {}
            length = Math.max(0, Math.min(length, MAX_BODY));
            byte[] body = new byte[length];
            int read = 0;
            while (read < length) {
                int n = in.read(body, read, length - read);
                if (n < 0) break;
                read += n;
            }
            String target = parts[1];
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            Map<String, String> query = q < 0 ? new HashMap<String, String>() : formDecode(target.substring(q + 1));
            Response r;
            try {
                r = handler.handle(new Request(parts[0], path, query, headers, new String(body, 0, read, StandardCharsets.UTF_8)));
            } catch (RuntimeException e) {
                r = new Response(500, null, "");
            }
            write(sock.getOutputStream(), r);
        } catch (IOException ignored) {
            // the client went away
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("line too long");
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void write(OutputStream out, Response r) throws IOException {
        byte[] body = r.body.getBytes(StandardCharsets.UTF_8);
        StringBuilder h = new StringBuilder("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n");
        boolean type = false;
        for (Map.Entry<String, String> e : r.headers.entrySet()) {
            h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            if (e.getKey().equalsIgnoreCase("Content-Type")) type = true;
        }
        if (!type && body.length > 0) h.append("Content-Type: text/xml; charset=\"utf-8\"\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\nConnection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 201: return "Created";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            default: return status >= 500 ? "Server Error" : "Status";
        }
    }

    /** Decodes application/x-www-form-urlencoded text. */
    public static Map<String, String> formDecode(String text) {
        Map<String, String> m = new HashMap<>();
        if (text == null || text.isEmpty()) return m;
        for (String kv : text.split("&")) {
            if (kv.isEmpty()) continue;
            int eq = kv.indexOf('=');
            try {
                String k = URLDecoder.decode(eq < 0 ? kv : kv.substring(0, eq), "UTF-8");
                String v = eq < 0 ? "" : URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                m.put(k, v);
            } catch (Exception ignored) {
                // skip a malformed pair
            }
        }
        return m;
    }
}
