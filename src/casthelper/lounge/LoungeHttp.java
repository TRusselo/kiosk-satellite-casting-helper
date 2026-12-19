// SPDX-License-Identifier: MIT
package casthelper.lounge;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** The HTTP the lounge needs, behind an interface so tests can script it. */
public interface LoungeHttp {
    final class Response {
        public final int status;
        public final String body;
        public Response(int status, String body) { this.status = status; this.body = body; }
    }

    /** A long-poll response, read piece by piece. nextChunk returns null at the end. */
    interface Stream extends Closeable {
        String nextChunk() throws IOException;
    }

    final class HttpStatusException extends IOException {
        public final int status;
        public final String body;
        public HttpStatusException(int status) { this(status, ""); }
        public HttpStatusException(int status, String body) {
            super("HTTP " + status);
            this.status = status;
            this.body = body == null ? "" : body;
        }
    }

    Response get(String url) throws IOException;
    Response post(String url, Map<String, String> form) throws IOException;
    Stream open(String url) throws IOException;

    static String form(Map<String, String> form) {
        StringBuilder b = new StringBuilder();
        try {
            for (Map.Entry<String, String> e : form.entrySet()) {
                if (b.length() > 0) b.append('&');
                b.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=').append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), "UTF-8"));
            }
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
        return b.toString();
    }

    /** HttpURLConnection, which Android and the JVM both have. */
    final class UrlLoungeHttp implements LoungeHttp {
        private static final int CONNECT_MS = 10_000;
        private static final int READ_MS = 15_000;
        private static final int POLL_READ_MS = 60_000;

        @Override public Response get(String url) throws IOException {
            HttpURLConnection c = connect(url, READ_MS);
            try { return new Response(c.getResponseCode(), read(c)); } finally { c.disconnect(); }
        }

        @Override public Response post(String url, Map<String, String> form) throws IOException {
            HttpURLConnection c = connect(url, READ_MS);
            try {
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                byte[] body = form(form).getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream o = c.getOutputStream()) { o.write(body); }
                return new Response(c.getResponseCode(), read(c));
            } finally {
                c.disconnect();
            }
        }

        /**
         * The long-poll runs on a socket of our own: HttpURLConnection can't be cut from another
         * thread (its close waits for the blocked read, 24 s on a Lenovo display), a socket can.
         */
        @Override public Stream open(String url) throws IOException {
            final URL u = new URL(url);
            final boolean tls = "https".equals(u.getProtocol());
            final int port = u.getPort() > 0 ? u.getPort() : (tls ? 443 : 80);
            final java.net.Socket plain = new java.net.Socket();
            final java.net.Socket sock;
            try {
                plain.connect(new java.net.InetSocketAddress(u.getHost(), port), CONNECT_MS);
                plain.setSoTimeout(POLL_READ_MS);
                if (tls) {
                    javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket)
                        ((javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault())
                            .createSocket(plain, u.getHost(), port, true); // sets SNI
                    // The handshake itself checks the certificate is for this host.
                    javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
                    params.setEndpointIdentificationAlgorithm("HTTPS");
                    ssl.setSSLParameters(params);
                    ssl.startHandshake();
                    // Android's default verifier is a real one too (the desktop JVM's refuses everything).
                    boolean android = String.valueOf(System.getProperty("java.vendor")).toLowerCase(java.util.Locale.ROOT).contains("android");
                    if (android && !javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(u.getHost(), ssl.getSession())) {
                        ssl.close();
                        throw new IOException("certificate doesn't match " + u.getHost());
                    }
                    sock = ssl;
                } else {
                    sock = plain;
                }
                String target = u.getFile().isEmpty() ? "/" : u.getFile();
                OutputStream o = sock.getOutputStream();
                o.write(("GET " + target + " HTTP/1.1\r\nHost: " + u.getHost() + "\r\nUser-Agent: casting-helper\r\n"
                    + "Accept-Encoding: identity\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                o.flush();
            } catch (IOException | RuntimeException e) {
                try { plain.close(); } catch (IOException ignored) {}
                throw e instanceof IOException ? (IOException) e : new IOException(e);
            }
            final InputStream in = new java.io.BufferedInputStream(sock.getInputStream());
            String status = Chunked.line(in);
            String[] parts = status == null ? new String[0] : status.split(" ");
            int code = parts.length > 1 ? parseInt(parts[1]) : 0;
            boolean chunked = false;
            long length = -1;
            String h;
            while ((h = Chunked.line(in)) != null && !h.isEmpty()) {
                String lower = h.toLowerCase(java.util.Locale.ROOT);
                if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) chunked = true;
                if (lower.startsWith("content-length:")) length = parseInt(h.substring(15).trim());
            }
            if (code != 200) { sock.close(); throw new HttpStatusException(code); }
            InputStream body = chunked ? new Chunked(in) : length >= 0 ? new Limited(in, length) : in;
            final Reader reader = new InputStreamReader(body, StandardCharsets.UTF_8);
            return new Stream() {
                final char[] buf = new char[4096];
                volatile boolean closed;
                @Override public String nextChunk() throws IOException {
                    if (closed) return null;
                    int n;
                    try {
                        n = reader.read(buf);
                    } catch (IOException e) {
                        if (closed) return null;
                        throw e;
                    }
                    return n < 0 || closed ? null : new String(buf, 0, n);
                }
                /** Closing the socket ends a blocked read at once, on any thread. */
                @Override public void close() {
                    closed = true;
                    try { plain.close(); } catch (IOException | RuntimeException ignored) {}
                    if (sock != plain) {
                        Thread t = new Thread(() -> {
                            try { sock.close(); } catch (IOException | RuntimeException ignored) {}
                        }, "lounge-close-tls");
                        t.setDaemon(true);
                        t.start();
                    }
                }
            };
        }

        private static int parseInt(String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return 0; }
        }

        private static HttpURLConnection connect(String url, int readMs) throws IOException {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(readMs);
            c.setUseCaches(false);
            return c;
        }

        private static String read(HttpURLConnection c) throws IOException {
            InputStream in = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "";
            try (InputStream s = in) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = s.read(buf)) > 0) b.write(buf, 0, n);
                return new String(b.toByteArray(), StandardCharsets.UTF_8);
            }
        }
    }

    /** HTTP/1.1 chunked transfer decoding. */
    final class Chunked extends InputStream {
        private final InputStream in;
        private long remaining;
        private boolean needCrlf, ended;

        Chunked(InputStream in) { this.in = in; }

        static String line(InputStream in) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) >= 0) {
                if (c == '\n') break;
                if (c != '\r') b.write(c);
                if (b.size() > 8192) throw new IOException("line too long");
            }
            if (c < 0 && b.size() == 0) return null;
            return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
        }

        private boolean nextChunk() throws IOException {
            if (needCrlf) { line(in); needCrlf = false; }
            String size = line(in);
            if (size == null) { ended = true; return false; }
            int semi = size.indexOf(';');
            try {
                remaining = Long.parseLong((semi >= 0 ? size.substring(0, semi) : size).trim(), 16);
            } catch (NumberFormatException e) {
                throw new IOException("bad chunk size");
            }
            if (remaining == 0) { ended = true; return false; }
            return true;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (ended) return -1;
            if (remaining == 0 && !nextChunk()) return -1;
            int n = in.read(b, off, (int) Math.min(len, remaining));
            if (n < 0) { ended = true; return -1; }
            remaining -= n;
            if (remaining == 0) needCrlf = true;
            return n;
        }
    }

    /** A body of known length. */
    final class Limited extends InputStream {
        private final InputStream in;
        private long left;
        Limited(InputStream in, long length) { this.in = in; this.left = length; }
        @Override public int read() throws IOException {
            if (left <= 0) return -1;
            int c = in.read();
            if (c >= 0) left--;
            return c;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }
}
