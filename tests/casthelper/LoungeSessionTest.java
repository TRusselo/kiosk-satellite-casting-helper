package casthelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import casthelper.lounge.LoungeHttp;
import casthelper.lounge.LoungeMessage;
import casthelper.lounge.LoungeSession;

public final class LoungeSessionTest {
    static String fixture;

    /** Records calls; scripted answers for the long-poll. */
    static class FakeHttp implements LoungeHttp {
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        final List<Map<String, String>> forms = Collections.synchronizedList(new ArrayList<Map<String, String>>());
        final LinkedBlockingDeque<Object> polls = new LinkedBlockingDeque<>(); // String chunk, IOException, or Integer status
        final java.util.concurrent.atomic.AtomicInteger generated = new java.util.concurrent.atomic.AtomicInteger();
        boolean plainScreenId;
        String refuseBindSecret;
        int nextBindFailure;
        public Response get(String url) {
            calls.add("GET " + url);
            if (url.contains("generate_screen_id")) {
                int n = generated.incrementAndGet();
                String id = n == 1 ? "SCREEN1" : "SCREEN" + n;
                if (plainScreenId || !url.contains("enable_screen_id_secret_generation=true")) return new Response(200, id);
                return new Response(200, "{\"screenId\":\"" + id + "\",\"screenIdSecret\":\"SEC+" + n + "/=\"}");
            }
            return new Response(404, "");
        }
        public Response post(String url, Map<String, String> form) {
            calls.add("POST " + url);
            forms.add(form);
            if (url.contains("get_lounge_token_batch")) {
                String id = form.get("screen_ids");
                return new Response(200, "{\"screens\":[{\"screenId\":\"" + id + "\",\"loungeToken\":\"TOKEN\"}]}");
            }
            if (url.contains("bc/bind") && "0".equals(form.get("count"))) {
                if (nextBindFailure > 0) {
                    int code = nextBindFailure;
                    nextBindFailure = 0;
                    return new Response(code, "transient failure");
                }
                if (refuseBindSecret != null && url.contains("screenIdSecret=" + LoungeHttp.form(Collections.singletonMap("s", refuseBindSecret)).substring(2))) {
                    return new Response(403, "Invalid or missing screen id secret.");
                }
                if (!plainScreenId && !url.contains("screenIdSecret=")) {
                    return new Response(403, "Invalid or missing screen id secret.");
                }
                return new Response(200, fixture);
            }
            if (url.contains("register_pairing_code") && !plainScreenId && !form.containsKey("screenIdSecret")) {
                return new Response(403, "Invalid or missing screen id secret.");
            }
            return new Response(200, "");
        }
        public Stream open(String url) throws IOException {
            calls.add("OPEN " + url);
            final Object next;
            try { next = polls.pollFirst(5, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IOException("interrupted"); }
            if (next instanceof IOException) throw (IOException) next;
            if (next instanceof Integer) throw new HttpStatusException((Integer) next);
            final String chunk = (String) next;
            final CountDownLatch closed = new CountDownLatch(1);
            return new Stream() {
                boolean sent;
                public String nextChunk() throws IOException {
                    if (!sent && chunk != null) { sent = true; return chunk; }
                    try { closed.await(); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                    return null;
                }
                public void close() { closed.countDown(); }
            };
        }
        long count(String part) { synchronized (calls) { return calls.stream().filter(c -> c.contains(part)).count(); } }
    }

    static final class Rec implements LoungeSession.Listener {
        final LinkedBlockingDeque<String> events = new LinkedBlockingDeque<>();
        public void onMessage(LoungeMessage m) { events.add("msg " + m.name); }
        public void onConnectionLost() { events.add("lost"); }
        public void onConnected() { events.add("connected"); }
        String next() throws InterruptedException { return events.pollFirst(5, TimeUnit.SECONDS); }
        void waitFor(String e) throws InterruptedException {
            String got;
            while ((got = next()) != null) if (got.equals(e)) return;
            throw new AssertionError("never saw " + e);
        }
    }

    static final class MapStore implements LoungeSession.Store {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { m.put(k, v); }
    }

    static String chunk(String body) { return body.length() + "\n" + body; }

    public static void main(String[] args) throws Exception {
        fixture = new String(Files.readAllBytes(Paths.get("tests/casthelper/fixtures/bind-initial.txt")), StandardCharsets.UTF_8);
        freshStore();
        storedScreen();
        legacyScreenWithoutSecretIsReplaced();
        refusedStoredScreenIsReplacedOnce();
        transientBindErrorKeepsStoredScreen();
        plainTextScreenFallback();
        sending();
        pollFailureReconnects(new IOException("network down"));
        pollFailureReconnects(410);
        stopDoesNotWaitForAStuckClose();
        musicTheme();
        badDataReconnectsInsteadOfCrashing();
        System.out.println("LoungeSessionTest ok");
    }

    static LoungeSession session(FakeHttp http, MapStore store, Rec rec) {
        LoungeSession s = new LoungeSession(http, store, rec);
        s.setSleeper(ms -> {});
        return s;
    }

    static void freshStore() throws Exception {
        FakeHttp http = new FakeHttp();
        MapStore store = new MapStore();
        Rec rec = new Rec();
        LoungeSession s = session(http, store, rec);
        s.start("Kitchen", Collections.<String, String>emptyMap());
        assert http.calls.get(0).equals("GET " + LoungeSession.BASE + "/pairing/generate_screen_id?enable_screen_id_secret_generation=true") : http.calls;
        assert http.calls.get(1).startsWith("POST " + LoungeSession.BASE + "/pairing/get_lounge_token_batch") : http.calls;
        assert http.calls.get(2).startsWith("POST " + LoungeSession.BASE + "/bc/bind?") : http.calls;
        assert http.calls.get(2).contains("loungeIdToken=TOKEN") && http.calls.get(2).contains("name=Kitchen");
        assert http.calls.get(2).contains("screenIdSecret=SEC%2B1%2F%3D") && http.calls.get(2).contains("enforce_screen_id_secret_validation=true") : http.calls.get(2);
        assert "SCREEN1".equals(store.get("screenId"));
        assert "SEC+1/=".equals(store.get("screenIdSecret")) : store.m;
        assert store.get("deviceId") != null;
        rec.waitFor("msg loungeStatus");
        while (http.count("OPEN") == 0) Thread.sleep(20);
        int openIdx = indexOf(http, "OPEN ");
        assert http.calls.get(openIdx).contains("screenIdSecret=SEC%2B1%2F%3D") && http.calls.get(openIdx).contains("enforce_screen_id_secret_validation=true") : http.calls.get(openIdx);
        s.stop();
    }

    static void storedScreen() throws Exception {
        FakeHttp http = new FakeHttp();
        MapStore store = new MapStore();
        store.put("screenId", "SCREEN1");
        store.put("screenIdSecret", "SEC+1/=");
        store.put("deviceId", "dev-1");
        LoungeSession s = session(http, store, new Rec());
        Map<String, String> launch = new HashMap<>();
        launch.put("pairingCode", "PAIR9");
        s.start("Kitchen", launch);
        assert http.count("generate_screen_id") == 0 : http.calls;
        assert http.count("register_pairing_code") == 1 : http.calls;
        int i = indexOf(http, "register_pairing_code");
        Map<String, String> f = http.forms.get(i - (int) http.count("GET "));
        assert "PAIR9".equals(f.get("pairing_code")) && "SCREEN1".equals(f.get("screen_id")) && "dev-1".equals(f.get("device_id")) : f;
        assert "SEC+1/=".equals(f.get("screenIdSecret")) && "SCREEN1".equals(f.get("screenId")) && "true".equals(f.get("enforce_screen_id_secret_validation")) : f;
        s.stop();
    }

    static void legacyScreenWithoutSecretIsReplaced() throws Exception {
        FakeHttp http = new FakeHttp();
        MapStore store = new MapStore();
        store.put("screenId", "LEGACY26CHARSCREENID000001");
        store.put("deviceId", "dev-1");
        LoungeSession s = session(http, store, new Rec());
        s.start("Kitchen", Collections.<String, String>emptyMap());
        assert http.count("generate_screen_id") == 1 : http.calls;
        assert "SCREEN1".equals(store.get("screenId")) && "SEC+1/=".equals(store.get("screenIdSecret")) : store.m;
        assert "dev-1".equals(store.get("deviceId")) : store.m;
        s.stop();
    }

    static void refusedStoredScreenIsReplacedOnce() throws Exception {
        FakeHttp http = new FakeHttp();
        http.refuseBindSecret = "STALE_SECRET";
        MapStore store = new MapStore();
        store.put("screenId", "STALE_SCREEN");
        store.put("screenIdSecret", "STALE_SECRET");
        store.put("deviceId", "dev-1");
        LoungeSession s = session(http, store, new Rec());
        s.start("Kitchen", Collections.<String, String>emptyMap());
        assert http.count("generate_screen_id") == 1 : http.calls;
        assert "SCREEN1".equals(store.get("screenId")) && "SEC+1/=".equals(store.get("screenIdSecret")) : store.m;
        s.stop();
    }

    static void transientBindErrorKeepsStoredScreen() throws Exception {
        FakeHttp http = new FakeHttp();
        http.nextBindFailure = 503;
        MapStore store = new MapStore();
        store.put("screenId", "KEEP_SCREEN");
        store.put("screenIdSecret", "KEEP_SECRET");
        store.put("deviceId", "dev-1");
        LoungeSession s = session(http, store, new Rec());
        try {
            s.start("Kitchen", Collections.<String, String>emptyMap());
            throw new AssertionError("expected 503 to fail start");
        } catch (LoungeHttp.HttpStatusException expected) {
            assert expected.status == 503 : expected.status;
        } finally {
            s.stop();
        }
        assert http.count("generate_screen_id") == 0 : http.calls;
        assert "KEEP_SCREEN".equals(store.get("screenId")) && "KEEP_SECRET".equals(store.get("screenIdSecret")) : store.m;
    }

    static void plainTextScreenFallback() throws Exception {
        FakeHttp http = new FakeHttp();
        http.plainScreenId = true;
        MapStore store = new MapStore();
        LoungeSession s = session(http, store, new Rec());
        s.start("Kitchen", Collections.<String, String>emptyMap());
        assert "SCREEN1".equals(store.get("screenId")) && "".equals(store.get("screenIdSecret")) : store.m;
        assert !http.calls.get(2).contains("screenIdSecret=") : http.calls.get(2);
        s.stop();
    }

    static void sending() throws Exception {
        FakeHttp http = new FakeHttp();
        LoungeSession s = session(http, new MapStore(), new Rec());
        s.start("Kitchen", Collections.<String, String>emptyMap());
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("videoId", "x");
        a.put("currentTime", "0");
        a.put("state", "1");
        s.send("nowPlaying", a);
        s.send("onStateChange", Collections.<String, Object>singletonMap("state", "2"));
        s.flush(2000);
        List<Map<String, String>> sent = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        int posts = 0;
        synchronized (http.calls) {
            for (String c : http.calls) {
                if (!c.startsWith("POST ")) continue;
                if (c.contains("bc/bind") && http.forms.get(posts).containsKey("req0__sc")) { sent.add(http.forms.get(posts)); urls.add(c); }
                posts++;
            }
        }
        assert sent.size() == 2 : sent;
        assert "nowPlaying".equals(sent.get(0).get("req0__sc")) && "x".equals(sent.get(0).get("req0_videoId")) : sent.get(0);
        assert "0".equals(sent.get(0).get("ofs")) && "1".equals(sent.get(1).get("ofs")) : sent;
        assert "1".equals(sent.get(0).get("count"));
        assert urls.get(0).contains("SID=SID0000000000001") && urls.get(0).contains("gsessionid=GSESSION000000000000000000001") : urls.get(0);
        assert urls.get(0).contains("screenIdSecret=SEC%2B1%2F%3D") : urls.get(0);
        s.stop();
    }

    static void pollFailureReconnects(Object failure) throws Exception {
        FakeHttp http = new FakeHttp();
        Rec rec = new Rec();
        http.polls.add(failure instanceof Integer ? (Object) failure : failure);
        http.polls.add(chunk("[[9,[\"setPlaylist\",{\"videoId\":\"dQw4w9WgXcQ\"}]]\n]\n"));
        LoungeSession s = session(http, new MapStore(), rec);
        s.start("Kitchen", Collections.<String, String>emptyMap());
        rec.waitFor("lost");
        rec.waitFor("connected");
        rec.waitFor("msg setPlaylist");
        assert http.count("get_lounge_token_batch") >= 2 : "token not refreshed: " + http.calls;
        s.stop();
    }

    /** A long-poll whose close() hangs (as Android's did) must not hold up stop(). */
    static void stopDoesNotWaitForAStuckClose() throws Exception {
        FakeHttp http = new FakeHttp() {
            @Override public Stream open(String url) {
                calls.add("OPEN " + url);
                return new Stream() {
                    public String nextChunk() throws IOException {
                        try { Thread.sleep(60_000); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                        return null;
                    }
                    public void close() {
                        try { Thread.sleep(5_000); } catch (InterruptedException ignored) {}
                    }
                };
            }
        };
        LoungeSession s = session(http, new MapStore(), new Rec());
        s.start("Kitchen", Collections.<String, String>emptyMap());
        while (http.count("OPEN") == 0) Thread.sleep(20);
        long t0 = System.nanoTime();
        s.stop();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assert ms < 1000 : "stop() took " + ms + " ms";
    }

    /** Music-app senders bind to a screen with theme m, kept apart from the video one. */
    static void musicTheme() throws Exception {
        FakeHttp http = new FakeHttp();
        MapStore store = new MapStore();
        LoungeSession s = new LoungeSession(http, store, new Rec(), "m");
        s.setSleeper(ms -> {});
        s.start("Kitchen", Collections.<String, String>emptyMap());
        assert http.calls.get(2).contains("theme=m") : http.calls.get(2);
        assert "SCREEN1".equals(store.get("screenIdMusic")) && "SEC+1/=".equals(store.get("screenIdMusicSecret")) && store.get("screenId") == null : store.m;
        s.stop();
    }

    /** A RuntimeException on the poll thread would end Kiosk Satellite: it must reconnect instead. */
    static void badDataReconnectsInsteadOfCrashing() throws Exception {
        final List<Throwable> uncaught = Collections.synchronizedList(new ArrayList<Throwable>());
        Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> uncaught.add(e));
        try {
            FakeHttp http = new FakeHttp();
            Rec rec = new Rec();
            // sid is not a string, then a real message in the same read
            http.polls.add(chunk("[[3,[\"c\",123]]\n,[9,[\"setPlaylist\",{\"videoId\":\"dQw4w9WgXcQ\"}]]\n]\n"));
            LoungeSession s = session(http, new MapStore(), rec);
            s.start("Kitchen", Collections.<String, String>emptyMap());
            rec.waitFor("msg setPlaylist");
            s.stop();
            assert uncaught.isEmpty() : "poll thread died: " + uncaught;
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(old);
        }
    }

    static int indexOf(FakeHttp http, String part) {
        synchronized (http.calls) {
            for (int k = 0; k < http.calls.size(); k++) if (http.calls.get(k).contains(part)) return k;
        }
        return -1;
    }
}
