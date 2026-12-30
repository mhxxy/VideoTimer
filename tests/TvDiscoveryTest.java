package cn.orca.vtimer;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Pure JVM fixtures. No DNS, multicast, HTTP, device enumeration or real TV. */
public final class TvDiscoveryTest {
    private static final URI LOCATION = URI.create("http://192.168.8.20:8192/upnp/description.xml");
    private static final String ID = "uuid:abc-def-9012";
    private static final String DEVICE = "<device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:2</deviceType>"
            + "<friendlyName>客厅 &amp; 小米</friendlyName><UDN>" + ID + "</UDN>"
            + "<serviceList><service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>"
            + "<controlURL>player/control</controlURL></service></serviceList></device>";
    private static final String XML = "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">" + DEVICE + "</root>";
    private static int passed;

    private static Inet4Address ip(int a, int b, int c, int d) throws IOException {
        return (Inet4Address) InetAddress.getByAddress(new byte[]{(byte)a, (byte)b, (byte)c, (byte)d});
    }

    private static List<TvDiscovery.Device> parse(String xml, int tv) throws IOException {
        return TvDiscovery.parse(xml.getBytes(StandardCharsets.UTF_8),
                URI.create("http://192.168.8." + tv + ":8192/upnp/description.xml"),
                ip(192,168,8,9), 24, ip(192,168,8,tv));
    }

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        passed++;
    }

    private interface Task { void run() throws IOException; }
    private static void reject(Task task, String name) {
        try { task.run(); }
        catch (IOException expected) { passed++; return; }
        throw new AssertionError(name);
    }

    public static void main(String[] args) throws IOException {
        Inet4Address phone = ip(192,168,8,9), tv = ip(192,168,8,20);
        String prefix = "HTTP/1.1 200 OK\r\nST: urn:schemas-upnp-org:service:AVTransport:1\r\nLoCaTiOn: ";
        check(LOCATION.equals(TvDiscovery.response(prefix + LOCATION + "\r\n\r\n", phone, 24, tv)), "location");
        check(TvDiscovery.response(prefix.replace("200", "302") + LOCATION, phone, 24, tv) == null, "redirect");
        check(!TvDiscovery.localPeer(phone, 24, phone), "self");
        check(!TvDiscovery.localPeer(phone, 24, ip(192,168,8,255)), "broadcast");
        check(!TvDiscovery.localPeer(phone, 24, ip(192,168,8,0)), "network");
        check(!TvDiscovery.localPeer(phone, 24, ip(192,168,9,20)), "other subnet");
        check(!TvDiscovery.localPeer(phone, 25, ip(192,168,8,160)), "non-octet prefix");
        check(!TvDiscovery.localPeer(ip(8,8,8,2), 24, ip(8,8,8,3)), "not private");
        for (String denied : new String[]{"http://192.168.8.99/desc", "http://192.168.8.020/desc",
                "http://127.0.0.1/", "http://example.invalid/", "http://8.8.8.8/", "http://192.168.8.20:99999/",
                "file:///tmp/x", "http://someone@192.168.8.20/desc", "http://192.168.8.20:0/desc"}) {
            check(TvDiscovery.response(prefix + denied, phone, 24, tv) == null, denied);
            check(parse(XML.replace("player/control", denied), 20).isEmpty(), "control " + denied);
        }
        List<TvDiscovery.Device> devices = parse(XML, 20);
        check(devices.size() == 1, "one renderer");
        TvDiscovery.Device first = devices.get(0);
        check(first.id.equals(ID) && first.name.equals("客厅 & 小米"), "label and UDN");
        check(first.localIp.equals(phone) && first.tvIp.equals(tv), "bound IPs");
        check(first.location.equals(LOCATION.toString()), "validated location");
        check(first.control.equals("http://192.168.8.20:8192/upnp/player/control"), "relative path");
        check(first.service.equals("urn:schemas-upnp-org:service:AVTransport:1"), "version");
        String nested = "<root><URLBase>http://192.168.8.20:1100/a/</URLBase><device><deviceList>"
                + DEVICE + "</deviceList></device></root>";
        check(parse(nested, 20).get(0).control.equals("http://192.168.8.20:1100/a/player/control"), "URLBase");
        check(parse(XML.replace("player/control","/upnp2"),20).get(0).control.endsWith(":8192/upnp2"), "absolute path");
        check(parse(XML.replace("AVTransport:1", "RenderingControl:1"), 20).isEmpty(), "no transport");
        check(parse(XML.replace("MediaRenderer:2", "MediaServer:1"), 20).isEmpty(), "no renderer");
        check(parse(XML.replace(ID, ""), 20).isEmpty(), "no stable ID");
        check(TvDiscovery.matching(parse(XML.replace(ID, "uuid:secondary"), 20), ID) == null, "reassigned IP");
        check(TvDiscovery.matching(parse(XML, 21), ID).tvIp.equals(ip(192,168,8,21)), "moved TV");
        reject(() -> parse(nested.replace("192.168.8.20", "192.168.8.30"),20), "foreign URLBase");
        reject(() -> parse("<!DOCTYPE root [<!ENTITY x SYSTEM 'file:///ignored'>]>" + XML,20), "DTD");
        reject(() -> parse("<root>",20), "malformed document");
        reject(() -> TvDiscovery.parse(new byte[262145], LOCATION, phone, 24, tv), "oversized");
        reject(() -> TvDiscovery.parse(XML.getBytes(StandardCharsets.UTF_8), LOCATION, phone, 24,
                ip(192,168,8,21)), "description peer mismatch");
        Thread.currentThread().interrupt();
        try {
            parse(XML,20);
            throw new AssertionError("interrupted");
        } catch (InterruptedIOException expected) {
            check(Thread.currentThread().isInterrupted(), "preserve interrupt");
        } finally { Thread.interrupted(); }
        System.out.println("TvDiscovery: " + passed + " checks passed");
    }
}
