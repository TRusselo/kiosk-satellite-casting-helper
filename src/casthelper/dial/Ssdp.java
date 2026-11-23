// SPDX-License-Identifier: MIT
package casthelper.dial;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/** Answers DIAL discovery searches on 239.255.255.250:1900, so senders find the display. */
public final class Ssdp {
    public static final String ST = "urn:dial-multiscreen-org:service:dial:1";
    private static final String GROUP = "239.255.255.250";
    private static final int PORT = 1900;

    private final Supplier<String> currentIp;
    private final int httpPort;
    private final String uuid;
    private volatile MulticastSocket socket;
    private Thread thread;

    public Ssdp(Supplier<String> currentIp, int httpPort, String uuid) {
        this.currentIp = currentIp; this.httpPort = httpPort; this.uuid = uuid;
    }

    public static boolean isDialSearch(String datagram) {
        if (datagram == null || !datagram.startsWith("M-SEARCH")) return false;
        for (String line : datagram.split("\r?\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0 || !line.substring(0, colon).trim().equalsIgnoreCase("ST")) continue;
            String st = line.substring(colon + 1).trim();
            return st.equalsIgnoreCase(ST) || st.equalsIgnoreCase("ssdp:all");
        }
        return false;
    }

    public static String response(String ip, int port, String uuid) {
        return "HTTP/1.1 200 OK\r\n"
            + "LOCATION: http://" + ip + ":" + port + "/dd.xml\r\n"
            + "CACHE-CONTROL: max-age=1800\r\n"
            + "EXT:\r\n"
            + "BOOTID.UPNP.ORG: 1\r\n"
            + "SERVER: Linux/4.9 UPnP/1.1 CastingHelper/0.3\r\n"
            + "ST: " + ST + "\r\n"
            + "USN: uuid:" + uuid + "::" + ST + "\r\n"
            + "\r\n";
    }

    /** The reply to a datagram, or null when it isn't a DIAL search or there's no address. */
    public String replyFor(String datagram) {
        if (!isDialSearch(datagram)) return null;
        String ip = currentIp.get();
        return ip == null || ip.isEmpty() ? null : response(ip, httpPort, uuid);
    }

    public synchronized void start() throws IOException {
        MulticastSocket s = new MulticastSocket(null);
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(PORT));
        s.joinGroup(InetAddress.getByName(GROUP));
        s.setSoTimeout(1000);
        socket = s;
        thread = new Thread(this::loop, "casthelper-ssdp");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        MulticastSocket s = socket;
        socket = null;
        if (s != null) s.close();
        if (thread != null) {
            try { thread.join(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private void loop() {
        byte[] buf = new byte[2048];
        while (true) {
            MulticastSocket s = socket;
            if (s == null) return;
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                String reply = replyFor(new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8));
                if (reply == null) continue;
                byte[] out = reply.getBytes(StandardCharsets.UTF_8);
                try (DatagramSocket d = new DatagramSocket()) {
                    d.send(new DatagramPacket(out, out.length, p.getSocketAddress()));
                }
            } catch (SocketTimeoutException tick) {
                // check for stop
            } catch (IOException e) {
                if (socket == null) return;
            }
        }
    }
}
