// SPDX-License-Identifier: MIT
package casthelper.lounge;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import casthelper.json.Json;

/**
 * One screen's connection to the sender service: pairing, the long-poll that brings sender
 * commands, and the messages sent back. Request shapes follow the MIT-licensed receiver credited
 * in NOTICE.
 */
public final class LoungeSession {
    public interface Store { String get(String key); void put(String key, String value); }

    public interface Listener {
        void onMessage(LoungeMessage m);
        void onConnectionLost();
        void onConnected();
    }

    public interface Sleeper { void sleep(long ms) throws InterruptedException; }

    public static final String BASE = "https://www.youtube.com/api/lounge";
    static final String GENERATE_SCREEN_ID = BASE + "/pairing/generate_screen_id?enable_screen_id_secret_generation=true";
    static final String GET_LOUNGE_TOKEN_BATCH = BASE + "/pairing/get_lounge_token_batch";
    static final String REGISTER_PAIRING_CODE = BASE + "/pairing/register_pairing_code";
    static final String BIND = BASE + "/bc/bind";
    static final String APP = "castinghelper";
    private static final long MAX_BACKOFF_MS = 30_000;
    private static final long SCREEN_RESET_COOLDOWN_MS = 10 * 60_000L;

    private final LoungeHttp http;
    private final Store store;
    private final Listener listener;
    private final String theme;            // "cl" video app, "m" music app
    private final String screenKey;
    private final String secretKey;
    private final Random random = new Random();
    private volatile Sleeper sleeper = Thread::sleep;

    private String name, screenId, screenIdSecret, deviceId, token, sid, gsessionid;
    private long lastScreenResetMs = Long.MIN_VALUE / 2;
    private long rid, aid = 3, ofs;
    private volatile boolean stopped;
    private volatile LoungeHttp.Stream stream;
    private Thread poller;
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "casthelper-lounge-send");
        t.setDaemon(true);
        return t;
    });

    public LoungeSession(LoungeHttp http, Store store, Listener listener) { this(http, store, listener, "cl"); }

    /** theme: "cl" for the video app, "m" for the music app. Each gets its own screen. */
    public LoungeSession(LoungeHttp http, Store store, Listener listener, String theme) {
        this.http = http; this.store = store; this.listener = listener;
        this.theme = theme;
        this.screenKey = "m".equals(theme) ? "screenIdMusic" : "screenId";
        this.secretKey = "m".equals(theme) ? "screenIdMusicSecret" : "screenIdSecret";
    }

    public String theme() { return theme; }

    /** The name phones were given. */
    public synchronized String name() { return name; }

    public void setSleeper(Sleeper s) { sleeper = s; }

    /** Pairs and binds on the calling thread, then polls on its own. Not for a plugin callback. */
    public void start(String deviceName, Map<String, String> launch) throws IOException {
        boolean fromStore = false;
        synchronized (this) {
            name = deviceName;
            rid = 41000 + random.nextInt(9000);
            String savedId = store.get(screenKey);
            String savedSecret = store.get(secretKey);
            // A screen ID saved without its secret is refused at bind (HTTP 403): replace it.
            if (savedId != null && !savedId.isEmpty() && savedSecret != null && !savedSecret.isEmpty()) {
                screenId = savedId;
                screenIdSecret = savedSecret;
                fromStore = true;
            }
            deviceId = store.get("deviceId");
            if (deviceId == null || deviceId.isEmpty()) {
                deviceId = UUID.randomUUID().toString();
                store.put("deviceId", deviceId);
            }
        }
        if (!fromStore) generateScreen();
        connectSession(fromStore);
        String code = launch == null ? null : launch.get("pairingCode");
        if (code != null && !code.isEmpty()) registerPairingCode(code);
        poller = new Thread(this::pollLoop, "casthelper-lounge-poll");
        poller.setDaemon(true);
        poller.start();
    }

    /** Registers a phone's DIAL pairing code with this screen. Blocks on the network. */
    public void pair(String code) throws IOException {
        if (code == null || code.isEmpty() || stopped) return;
        registerPairingCode(code);
    }

    public void send(final String messageName, final Map<String, Object> args) {
        if (stopped) return;
        sender.execute(() -> {
            try {
                doSend(messageName, args);
            } catch (IOException | RuntimeException ignored) {
                // a lost message is answered by the next state change
            }
        });
    }

    /** Waits up to ms for the messages queued so far to go out. */
    public void flush(long ms) {
        try {
            Future<?> f = sender.submit(() -> {});
            f.get(ms, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // best effort
        }
    }

    /** Returns within about half a second, even if the connection is slow to let go. */
    public void stop() {
        stopped = true;
        final LoungeHttp.Stream s = stream;
        if (s != null) {
            Thread closer = new Thread(() -> {
                try { s.close(); } catch (IOException | RuntimeException ignored) {}
            }, "lounge-close");
            closer.setDaemon(true);
            closer.start();
        }
        Thread p = poller;
        if (p != null) {
            p.interrupt();
            try { p.join(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        sender.shutdownNow();
    }

    // --- protocol --------------------------------------------------------------------

    private void generateScreen() throws IOException {
        LoungeHttp.Response r = http.get(GENERATE_SCREEN_ID);
        String body = r.body == null ? "" : r.body.trim();
        if (r.status != 200 || body.isEmpty()) throw new IOException("no screen id (HTTP " + r.status + ")");
        String id;
        String secret = "";
        if (body.startsWith("{")) {
            try {
                Map<?, ?> m = (Map<?, ?>) Json.parse(body);
                Object rawId = m.get("screenId");
                Object rawSecret = m.get("screenIdSecret");
                id = rawId instanceof String ? ((String) rawId).trim() : "";
                secret = rawSecret instanceof String ? ((String) rawSecret).trim() : "";
            } catch (IllegalArgumentException | ClassCastException | NullPointerException e) {
                throw new IOException("bad screen id answer", e);
            }
            if (id.isEmpty()) throw new IOException("empty screen id");
        } else {
            id = body;
        }
        synchronized (this) {
            screenId = id;
            screenIdSecret = secret;
        }
        store.put(screenKey, id);
        store.put(secretKey, secret);
    }

    private void connectSession(boolean replaceable) throws IOException {
        try {
            fetchToken();
            initBind();
        } catch (LoungeHttp.HttpStatusException e) {
            if (!replaceable || !screenRefused(e.status)) throw e;
            lastScreenResetMs = System.currentTimeMillis();
            generateScreen();
            fetchToken();
            initBind();
        }
    }

    private static boolean screenRefused(int status) {
        return status == 400 || status == 401 || status == 403 || status == 404;
    }

    private void fetchToken() throws IOException {
        Map<String, String> f = new LinkedHashMap<>();
        synchronized (this) { f.put("screen_ids", screenId); }
        LoungeHttp.Response r = http.post(GET_LOUNGE_TOKEN_BATCH, f);
        if (r.status != 200) throw new LoungeHttp.HttpStatusException(r.status, r.body);
        try {
            Map<?, ?> m = (Map<?, ?>) Json.parse(r.body);
            Map<?, ?> screen = (Map<?, ?>) ((List<?>) m.get("screens")).get(0);
            String t = (String) screen.get("loungeToken");
            if (t == null || t.isEmpty()) throw new IOException("empty lounge token");
            synchronized (this) { token = t; }
        } catch (IllegalArgumentException | ClassCastException | NullPointerException | IndexOutOfBoundsException e) {
            throw new IOException("bad lounge token answer", e);
        }
    }

    private void initBind() throws IOException {
        String url;
        synchronized (this) {
            sid = null;
            gsessionid = null;
            ofs = 0;
            Map<String, String> p = common();
            p.put("deviceInfo", deviceInfo());
            p.put("RID", Long.toString(rid++));
            p.put("CVER", "1");
            url = BIND + "?" + LoungeHttp.form(p);
        }
        Map<String, String> f = new LinkedHashMap<>();
        f.put("count", "0");
        LoungeHttp.Response r = http.post(url, f);
        if (r.status != 200) throw new LoungeHttp.HttpStatusException(r.status, r.body);
        handle(new ChunkParser().feed(r.body));
        synchronized (this) {
            if (sid == null || gsessionid == null) throw new IOException("bind gave no session");
        }
    }

    private void registerPairingCode(String code) throws IOException {
        LoungeHttp.Response r = postPairingCode(code);
        if (r.status == 403 && System.currentTimeMillis() - lastScreenResetMs >= SCREEN_RESET_COOLDOWN_MS) {
            lastScreenResetMs = System.currentTimeMillis();
            generateScreen();
            fetchToken();
            initBind();
            final LoungeHttp.Stream s = stream;
            if (s != null) {
                Thread closer = new Thread(() -> {
                    try { s.close(); } catch (IOException | RuntimeException ignored) {}
                }, "lounge-rebind-close");
                closer.setDaemon(true);
                closer.start();
            }
            r = postPairingCode(code);
        }
        if (r.status != 200) throw new IOException("pairing code refused (HTTP " + r.status + ")");
    }

    private LoungeHttp.Response postPairingCode(String code) throws IOException {
        Map<String, String> f = new LinkedHashMap<>();
        synchronized (this) {
            f.put("access_type", "permanent");
            f.put("app", APP);
            f.put("pairing_code", code);
            f.put("screen_id", screenId);
            f.put("screen_name", name);
            f.put("device_id", deviceId);
            if (screenIdSecret != null && !screenIdSecret.isEmpty()) {
                f.put("screenId", screenId);
                f.put("screenIdSecret", screenIdSecret);
                f.put("enforce_screen_id_secret_validation", "true");
            }
        }
        return http.post(REGISTER_PAIRING_CODE, f);
    }

    private void doSend(String messageName, Map<String, Object> args) throws IOException {
        String url;
        Map<String, String> f = new LinkedHashMap<>();
        synchronized (this) {
            if (sid == null) return;
            Map<String, String> p = common();
            p.put("deviceInfo", deviceInfo());
            p.put("SID", sid);
            p.put("RID", Long.toString(rid++));
            p.put("AID", Long.toString(aid));
            p.put("gsessionid", gsessionid);
            url = BIND + "?" + LoungeHttp.form(p);
            f.put("count", "1");
            f.put("ofs", Long.toString(ofs++));
            f.put("req0__sc", messageName);
            if (args != null) {
                for (Map.Entry<String, Object> e : args.entrySet()) f.put("req0_" + e.getKey(), text(e.getValue()));
            }
        }
        http.post(url, f);
    }

    private void pollLoop() {
        while (!stopped) {
            long opened = System.currentTimeMillis();
            try {
                String url;
                synchronized (this) {
                    Map<String, String> p = common();
                    p.put("RID", "rpc");
                    p.put("SID", sid);
                    p.put("CI", "0");
                    p.put("AID", Long.toString(aid));
                    p.put("gsessionid", gsessionid);
                    p.put("TYPE", "xmlhttp");
                    url = BIND + "?" + LoungeHttp.form(p);
                }
                LoungeHttp.Stream s = http.open(url);
                stream = s;
                ChunkParser parser = new ChunkParser();
                try {
                    String chunk;
                    while (!stopped && (chunk = s.nextChunk()) != null) handle(parser.feed(chunk));
                } finally {
                    stream = null;
                    s.close();
                }
                // The server ends each long-poll after a while: open the next one, but not in a tight loop.
                if (!stopped && System.currentTimeMillis() - opened < 1000) sleeper.sleep(1000);
            } catch (IOException | RuntimeException e) {
                // Anything escaping this thread would end Kiosk Satellite: start over instead.
                if (stopped) return;
                if (!reconnect()) return;
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** New token and session, with backoff. False when stopped meanwhile. */
    private boolean reconnect() {
        listener.onConnectionLost();
        long backoff = 1000;
        while (!stopped) {
            try {
                sleeper.sleep(backoff);
                connectSession(System.currentTimeMillis() - lastScreenResetMs >= SCREEN_RESET_COOLDOWN_MS);
                listener.onConnected();
                return true;
            } catch (IOException | RuntimeException e) {
                backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
    }

    private void handle(List<LoungeMessage> messages) {
        for (LoungeMessage m : messages) {
            synchronized (this) {
                aid = Math.max(aid, m.id);
                if ("c".equals(m.name)) sid = text(m.args.get("sid"));
                if ("S".equals(m.name)) gsessionid = text(m.args.get("gsessionid"));
            }
            if ("c".equals(m.name) || "S".equals(m.name) || "noop".equals(m.name)) continue;
            if (!stopped) listener.onMessage(m);
        }
    }

    private Map<String, String> common() {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("device", "LOUNGE_SCREEN");
        p.put("id", deviceId);
        p.put("obfuscatedGaiaId", "");
        p.put("name", name);
        p.put("app", APP);
        p.put("theme", theme);
        p.put("capabilities", "dsp,mic,dpa,ntb");
        p.put("cst", "m");
        p.put("mdxVersion", "2");
        p.put("loungeIdToken", token);
        if (screenIdSecret != null && !screenIdSecret.isEmpty()) {
            p.put("screenIdSecret", screenIdSecret);
            p.put("enforce_screen_id_secret_validation", "true");
        }
        p.put("VER", "8");
        p.put("v", "2");
        p.put("zx", Long.toHexString(random.nextLong()).replace("-", ""));
        p.put("t", "1");
        return p;
    }

    private static String deviceInfo() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("brand", "Kiosk Satellite");
        d.put("model", "Casting Helper");
        d.put("year", 0L);
        d.put("os", "Android");
        d.put("osVersion", "8.1");
        d.put("chipset", "");
        d.put("clientName", "TVHTML5");
        d.put("dialAdditionalDataSupportLevel", "unsupported");
        d.put("mdxDialServerType", "MDX_DIAL_SERVER_TYPE_UNKNOWN");
        return Json.write(d).replace("\\/", "/");
    }

    private static String text(Object v) {
        if (v == null) return "";
        if (v instanceof Map || v instanceof Iterable) return Json.write(v).replace("\\/", "/");
        return String.valueOf(v);
    }

    static String encode(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (UnsupportedEncodingException e) { throw new IllegalStateException(e); }
    }
}
