package casthelper;

import java.util.HashMap;
import java.util.Map;
import casthelper.dial.Dial;
import casthelper.net.MiniHttpServer.Request;
import casthelper.net.MiniHttpServer.Response;

public final class DialTest {
    static final class FakeLauncher implements Dial.Launcher {
        Map<String, String> launched;
        int stops;
        boolean running;
        public void launch(Map<String, String> params) { launched = params; running = true; }
        public void stop() { stops++; running = false; }
        public boolean running() { return running; }
    }

    static Request req(String method, String path, String body) {
        return new Request(method, path, new HashMap<String, String>(), new HashMap<String, String>(), body);
    }

    public static void main(String[] args) {
        String d = Dial.deviceDescription("Kitchen", "abc");
        assert d.contains("<friendlyName>Kitchen</friendlyName>") : d;
        assert d.contains("<UDN>uuid:abc</UDN>") : d;
        assert d.contains("urn:dial-multiscreen-org:device:dial:1") : d;
        assert Dial.deviceDescription("A<&>B", "u").contains("<friendlyName>A&lt;&amp;&gt;B</friendlyName>");

        FakeLauncher l = new FakeLauncher();
        Response r = Dial.route(req("GET", "/dd.xml", ""), "10.0.0.5", 8008, "Kitchen", "abc", l);
        assert r.status == 200 : r.status;
        assert "http://10.0.0.5:8008/apps/".equals(r.headers.get("Application-URL")) : r.headers;

        r = Dial.route(req("GET", Dial.APP_PATH, ""), "10.0.0.5", 8008, "Kitchen", "abc", l);
        assert r.status == 200 && r.body.contains("<state>stopped</state>") && r.body.contains("<name>" + Dial.APP + "</name>") : r.body;

        r = Dial.route(req("POST", Dial.APP_PATH, "pairingCode=p1&v=dQw4w9WgXcQ&t=12"), "10.0.0.5", 8008, "Kitchen", "abc", l);
        assert r.status == 201 : r.status;
        assert ("http://10.0.0.5:8008" + Dial.APP_PATH + "/run").equals(r.headers.get("Location")) : r.headers;
        assert "p1".equals(l.launched.get("pairingCode")) && "dQw4w9WgXcQ".equals(l.launched.get("v")) && "12".equals(l.launched.get("t"));

        r = Dial.route(req("GET", Dial.APP_PATH, ""), "10.0.0.5", 8008, "Kitchen", "abc", l);
        assert r.body.contains("<state>running</state>") && r.body.contains("<link rel=\"run\" href=\"run\"/>") : r.body;

        r = Dial.route(req("DELETE", Dial.APP_PATH + "/run", ""), "10.0.0.5", 8008, "Kitchen", "abc", l);
        assert r.status == 200 && l.stops == 1;

        r = Dial.route(req("GET", "/apps/Netflix", ""), "10.0.0.5", 8008, "Kitchen", "abc", l);
        assert r.status == 404;

        Map<String, String> p = Dial.parseLaunch("pairingCode=a%20b&v=x+y&theme=cl");
        assert "a b".equals(p.get("pairingCode")) && "x y".equals(p.get("v")) && "cl".equals(p.get("theme")) : p;
        System.out.println("DialTest ok");
    }
}
