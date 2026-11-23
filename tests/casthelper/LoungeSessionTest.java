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
        public Response get(String url) {
            calls.add("GET " + url);
            if (url.contains("generate_screen_id")) return new Response(200, "SCREEN1");
            return new Response(404, "");
        }
        public Response post(String url, Map<String, String> form) {
            calls.add("POST " + url);
            forms.add(form);
            if (url.contains("get_lounge_token_batch")) return new Response(200, "{\"screens\":[{\"screenId\":\"SCREEN1\",\"loungeToken\":\"TOKEN\"}]}");
            if (url.contains("bc/bind") && "0".equals(form.get("count"))) return new Response(200, fixture);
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
        assert http.calls.get(0).startsWith("GET https://www.youtube.com/api/lounge/pairing/generate_screen_id") : http.calls;
        assert http.calls.get(1).startsWith("POST https://www.youtube.com/api/lounge/pairing/get_lounge_token_batch") : http.calls;
        assert http.calls.get(2).startsWith("POST https://www.youtube.com/api/lounge/bc/bind?") : http.calls;
        assert http.calls.get(2).contains("loungeIdToken=TOKEN") && http.calls.get(2).contains("name=Kitchen");
        assert "SCREEN1".equals(store.get("screenId"));
        assert store.get("deviceId") != null;
        rec.waitFor("msg loungeStatus");
        s.stop();
    }

    static void storedScreen() throws Exception {
        FakeHttp http = new FakeHttp();
        MapStore store = new MapStore();
        store.put("screenId", "SCREEN1");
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
        assert "SCREEN1".equals(store.get("screenIdMusic")) && store.get("screenId") == null : store.m;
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
