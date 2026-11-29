// SPDX-License-Identifier: MIT
package casthelper.dial;

import java.util.HashMap;
import java.util.Map;
import casthelper.net.MiniHttpServer;
import casthelper.net.MiniHttpServer.Request;
import casthelper.net.MiniHttpServer.Response;

/** The DIAL 2.x endpoints for the one application senders launch, as pure functions. The app name and paths are what senders look for. */
public final class Dial {
    public interface Launcher {
        void launch(Map<String, String> params);
        void stop();
        boolean running();
    }

    private Dial() {}

    public static String deviceDescription(String name, String uuid) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">\n"
            + "  <specVersion><major>1</major><minor>0</minor></specVersion>\n"
            + "  <device>\n"
            + "    <deviceType>urn:dial-multiscreen-org:device:dial:1</deviceType>\n"
            + "    <friendlyName>" + xml(name) + "</friendlyName>\n"
            + "    <manufacturer>Kiosk Satellite</manufacturer>\n"
            + "    <modelName>Casting Helper</modelName>\n"
            + "    <UDN>uuid:" + xml(uuid) + "</UDN>\n"
            + "    <serviceList><service>\n"
            + "      <serviceType>urn:dial-multiscreen-org:service:dial:1</serviceType>\n"
            + "      <serviceId>urn:dial-multiscreen-org:serviceId:dial</serviceId>\n"
            + "      <controlURL>/ssdp/notfound</controlURL>\n"
            + "      <eventSubURL>/ssdp/notfound</eventSubURL>\n"
            + "      <SCPDURL>/ssdp/notfound</SCPDURL>\n"
            + "    </service></serviceList>\n"
            + "  </device>\n"
            + "</root>\n";
    }

    /** The app name phones launch. Senders look for this exact name, so it cannot change. */
    public static final String APP = "YouTube";
    public static final String APP_PATH = "/apps/" + APP;

    public static String appStatus(boolean running) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<service xmlns=\"urn:dial-multiscreen-org:schemas:dial\" dialVer=\"2.1\">\n"
            + "  <name>" + APP + "</name>\n"
            + "  <options allowStop=\"true\"/>\n"
            + "  <state>" + (running ? "running" : "stopped") + "</state>\n"
            + (running ? "  <link rel=\"run\" href=\"run\"/>\n" : "")
            + "</service>\n";
    }

    public static Map<String, String> parseLaunch(String body) {
        return MiniHttpServer.formDecode(body == null ? "" : body.trim());
    }

    public static Response route(Request r, String host, int port, String name, String uuid, Launcher l) {
        String base = "http://" + host + ":" + port;
        Map<String, String> h = new HashMap<>();
        if ("GET".equals(r.method) && "/dd.xml".equals(r.path)) {
            h.put("Application-URL", base + "/apps/");
            return new Response(200, h, deviceDescription(name, uuid));
        }
        if (APP_PATH.equals(r.path)) {
            if ("GET".equals(r.method)) return new Response(200, h, appStatus(l.running()));
            if ("POST".equals(r.method)) {
                l.launch(parseLaunch(r.body));
                h.put("Location", base + APP_PATH + "/run");
                return new Response(201, h, "");
            }
            return new Response(405, h, "");
        }
        if ((APP_PATH + "/run").equals(r.path) && "DELETE".equals(r.method)) {
            l.stop();
            return new Response(200, h, "");
        }
        return new Response(404, h, "");
    }

    static String xml(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '&': b.append("&amp;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&apos;"); break;
                default: b.append(c);
            }
        }
        return b.toString();
    }
}
