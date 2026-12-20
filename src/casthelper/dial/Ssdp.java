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

    /** A NOTIFY announcement: alive with the description's address, or byebye when stopping. */
    public static String announcement(String ip, int port, String uuid, boolean alive) {
        StringBuilder b = new StringBuilder("NOTIFY * HTTP/1.1\r\n")
            .append("HOST: ").append(GROUP).append(':').append(PORT).append("\r\n")
            .append("NT: ").append(ST).append("\r\n")
            .append("NTS: ").append(alive ? "ssdp:alive" : "ssdp:byebye").append("\r\n")
            .append("USN: uuid:").append(uuid).append("::").append(ST).append("\r\n");
        if (alive) {
            b.append("LOCATION: http://").append(ip).append(':').append(port).append("/dd.xml\r\n")
             .append("CACHE-CONTROL: max-age=1800\r\n")
             .append("SERVER: Linux/4.9 UPnP/1.1 CastingHelper/0.3\r\n")
             .append("BOOTID.UPNP.ORG: 1\r\n");
        }
        return b.append("\r\n").toString();
    }

    /** The reply to a datagram, or null when it isn't a DIAL search or there's no address. */
    public String replyFor(String datagram) {
        if (!isDialSearch(datagram)) return null;
        String ip = currentIp.get();
        return ip == null || ip.isEmpty() ? null : response(ip, httpPort, uuid);
    }

    /**
     * Listens on the group address itself, not the wildcard: Kiosk Satellite's own DLNA renderer
     * also listens on port 1900, and on a Lenovo display the kernel split the searches between
     * the two sockets, so every other one went unanswered. Falls back to the wildcard.
     */
    public synchronized void start() throws IOException {
        InetAddress group = InetAddress.getByName(GROUP);
        MulticastSocket s;
        try {
            s = new MulticastSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(group, PORT));
        } catch (IOException | RuntimeException onGroup) {
            s = new MulticastSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(PORT));
        }
        s.joinGroup(group);
        s.setSoTimeout(1000);
        socket = s;
        thread = new Thread(this::loop, "casthelper-ssdp");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        announce(false);
        MulticastSocket s = socket;
        socket = null;
        if (s != null) s.close();
        if (thread != null) {
            try { thread.join(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static final long ANNOUNCE_MS = 30_000;

    /** Sends an alive or byebye announcement to the group, twice in case one is lost. */
    private void announce(boolean alive) {
        String ip = currentIp.get();
        if (ip == null || ip.isEmpty()) return;
        byte[] out = announcement(ip, httpPort, uuid, alive).getBytes(StandardCharsets.UTF_8);
        try (DatagramSocket d = new DatagramSocket()) {
            DatagramPacket p = new DatagramPacket(out, out.length, InetAddress.getByName(GROUP), PORT);
            d.send(p);
            d.send(p);
        } catch (IOException | RuntimeException ignored) {
            // the next announcement or search reply will do
        }
    }

    private void loop() {
        byte[] buf = new byte[2048];
        long lastAnnounce = 0;
        while (true) {
            MulticastSocket s = socket;
            if (s == null) return;
            long now = System.currentTimeMillis();
            if (now - lastAnnounce >= ANNOUNCE_MS) {
                lastAnnounce = now;
                announce(true);
            }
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
