package casthelper;

import java.util.Arrays;
import java.util.Iterator;
import casthelper.dial.Ssdp;

public final class SsdpTest {
    static final String DIAL_SEARCH = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nman: \"ssdp:discover\"\r\nmx: 1\r\nst: urn:dial-multiscreen-org:service:dial:1\r\n\r\n";

    public static void main(String[] args) {
        assert Ssdp.isDialSearch(DIAL_SEARCH);
        assert Ssdp.isDialSearch("M-SEARCH * HTTP/1.1\r\nST: ssdp:all\r\nMAN: \"ssdp:discover\"\r\n\r\n");
        assert !Ssdp.isDialSearch("NOTIFY * HTTP/1.1\r\nNT: urn:dial-multiscreen-org:service:dial:1\r\n\r\n");
        assert !Ssdp.isDialSearch("M-SEARCH * HTTP/1.1\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n");

        String r = Ssdp.response("10.0.0.5", 8008, "u1");
        assert r.startsWith("HTTP/1.1 200 OK\r\n") : r;
        assert r.contains("LOCATION: http://10.0.0.5:8008/dd.xml\r\n") : r;
        assert r.contains("ST: urn:dial-multiscreen-org:service:dial:1\r\n");
        assert r.contains("USN: uuid:u1::urn:dial-multiscreen-org:service:dial:1\r\n");
        assert r.contains("CACHE-CONTROL: max-age=1800\r\n");
        assert r.endsWith("\r\n\r\n");

        // The address can change (new DHCP lease): each reply uses the current one.
        final Iterator<String> ips = Arrays.asList("10.0.0.5", "10.0.0.9").iterator();
        Ssdp s = new Ssdp(ips::next, 8008, "u1");
        assert s.replyFor(DIAL_SEARCH).contains("LOCATION: http://10.0.0.5:8008/dd.xml");
        assert s.replyFor(DIAL_SEARCH).contains("LOCATION: http://10.0.0.9:8008/dd.xml");
        assert s.replyFor("NOTIFY * HTTP/1.1\r\n\r\n") == null;
        // Announcements: senders that listen find the kiosk even when a search reply goes missing.
        String alive = Ssdp.announcement("10.0.0.5", 8008, "u1", true);
        assert alive.startsWith("NOTIFY * HTTP/1.1\r\n") : alive;
        assert alive.contains("HOST: 239.255.255.250:1900\r\n");
        assert alive.contains("NT: urn:dial-multiscreen-org:service:dial:1\r\n");
        assert alive.contains("NTS: ssdp:alive\r\n");
        assert alive.contains("LOCATION: http://10.0.0.5:8008/dd.xml\r\n");
        assert alive.contains("USN: uuid:u1::urn:dial-multiscreen-org:service:dial:1\r\n");
        assert alive.contains("CACHE-CONTROL: max-age=1800\r\n");
        assert alive.endsWith("\r\n\r\n");
        String bye = Ssdp.announcement("10.0.0.5", 8008, "u1", false);
        assert bye.contains("NTS: ssdp:byebye\r\n") && !bye.contains("LOCATION") : bye;
        assert !Ssdp.isDialSearch(alive) : "our own announcement is not a search";
        // Membership renewal: routers stop forwarding searches to a device that stops confirming it
        // wants them, so the socket rejoins the group regularly while it runs.
        try {
            Ssdp live = new Ssdp(() -> "127.0.0.1", 8008, "u2", 150);
            live.start();
            Thread.sleep(700);
            int renewed = live.renewals();
            live.stop();
            assert renewed >= 3 : "rejoined the group only " + renewed + " times";
        } catch (java.io.IOException | InterruptedException e) {
            throw new AssertionError(e);
        }
        System.out.println("SsdpTest ok");
    }
}
