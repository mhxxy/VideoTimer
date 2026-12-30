package cn.orca.vtimer;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.StringReader;
import java.net.DatagramPacket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

/** SSDP discovery on the current Wi-Fi only. Call from an interruptible worker. */
final class TvDiscovery {
    private static final String RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:";
    private static final String TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:";
    private static final String RENDERING = "urn:schemas-upnp-org:service:RenderingControl:";
    private static final int MAX_XML = 256 * 1024;

    /** Local explanation only. Do not log the raw XML, pairing link or device identifiers. */
    static final class Report {
        private final Set<String> kinds=new java.util.LinkedHashSet<>();
        private final Set<String> services=new java.util.LinkedHashSet<>();
        private final Set<String> signals=new java.util.LinkedHashSet<>();
        private boolean missingId, noControl, invalidControl, av, unexpectedFormat;
        private int parsed, failed, replies;
        private String correction="";
        synchronized void correction(String why){correction=why;}
        private static void remember(Set<String> types,String urn){
            if(types.size()>=10 || urn==null)return;
            String[] parts=urn.trim().split(":");
            if(parts.length>=5 && "urn".equalsIgnoreCase(parts[0])
                    && ("service".equalsIgnoreCase(parts[2])||"device".equalsIgnoreCase(parts[2]))
                    && parts[3].matches("[A-Za-z][A-Za-z0-9_.-]{0,38}"))types.add(parts[3]);
        }
        synchronized void response(String headers){
            replies++;
            for(String header:headers.split("\\r?\\n"))
                if(header.regionMatches(true,0,"ST:",0,3))remember(signals,header.substring(3));
        }
        synchronized void read(){parsed++;}
        synchronized void failed(){failed++;}
        synchronized void kind(String urn){remember(kinds,urn);}
        synchronized void service(String urn){remember(services,urn);}
        synchronized void note(String why){
            av=true;
            if("id".equals(why))missingId=true;
            else if("missing".equals(why))noControl=true;
            else if("url".equals(why))invalidControl=true;
            else if("type".equals(why))unexpectedFormat=true;
        }
        synchronized boolean responded(){return replies!=0 || parsed!=0;}
        synchronized String details(){
            return "已读取 "+parsed+" 份设备说明"+(failed==0?"":"，另有 "+failed+" 份未能读取")+
                "\n设备类型  "+(kinds.isEmpty()?"未标明":String.join("、",kinds))+
                "\n服务  "+(services.isEmpty()?"未列出":String.join("、",services))+
                (signals.isEmpty()?"":"\n发现响应  "+String.join("、",signals))+
                (correction.isEmpty()?"":"\n地址处理  "+correction);
        }
        synchronized String explain(){
            String reason;
            if(!responded())reason="没有收到此地址的设备响应，请核对电视当前 IP。";
            else if(parsed==0)reason="电视已回应，但未读到可解析的设备说明。";
            else if(missingId)reason="检测到播放接口，但缺少有效的设备标识，无法确保下一次投到同一台电视。";
            else if(invalidControl)reason="已发现 AVTransport，但无法从电视的描述中取得可用的控制路径。";
            else if(noControl)reason="检测到播放接口，但没有提供控制地址。";
            else if(unexpectedFormat)reason="电视公布了非标准的 AVTransport 服务名称，无法确认控制方式。";
            else if(av)reason="检测到了播放接口，尚未确认控制能力。";
            else reason="这次读取的设备说明里没有 AVTransport 播放控制接口。";
            return reason+"\n\n"+details();
        }
    }
    static final class Diagnostic extends IOException {
        final boolean replied;
        Diagnostic(boolean replied,String message){super(message);this.replied=replied;}
    }

    static final class Device {
        final String id, name, location, control, service;
        final Inet4Address localIp, tvIp;
        final TvVolume volume;

        Device(String id, String name, String location, String control, String service,
               Inet4Address localIp, Inet4Address tvIp) {
            this(id, name, location, control, service, localIp, tvIp, null);
        }

        Device(String id, String name, String location, String control, String service,
               Inet4Address localIp, Inet4Address tvIp, TvVolume volume) {
            this.id = id;
            this.name = name;
            this.location = location;
            this.control = control;
            this.service = service;
            this.localIp = localIp;
            this.tvIp = tvIp;
            this.volume = volume;
        }
    }

    private static final class Lan {
        final Network network;
        final Inet4Address ip;
        final int prefix;
        final WifiManager wifi;

        Lan(Context context) throws IOException {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            network = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                throw new IOException("请连接电视所在的 Wi-Fi，并确认默认网络未使用 VPN");
            }
            wifi = context.getApplicationContext().getSystemService(WifiManager.class);
            LinkProperties link = cm.getLinkProperties(network);
            if (link != null) {
                for (LinkAddress address : link.getLinkAddresses()) {
                    if (address.getAddress() instanceof Inet4Address && privateIp(address.getAddress())
                            && address.getPrefixLength() > 0 && address.getPrefixLength() <= 30) {
                        ip = (Inet4Address) address.getAddress();
                        prefix = address.getPrefixLength();
                        return;
                    }
                }
            }
            throw new IOException("当前 Wi-Fi 没有可用的局域网 IPv4 地址");
        }
    }

    static List<Device> find(Context context) throws IOException {
        checkInterrupted();
        try {
            return scan(new Lan(context), null, null, null);
        } catch (SecurityException e) {
            throw new IOException("请检查应用的 Wi-Fi 和局域网访问权限", e);
        }
    }

    static Device reconnect(Context context, String id, String location) throws IOException {
        checkInterrupted();
        if (id == null || !validId(id)) throw new IOException("请重新选择电视");
        try {
            Lan lan = new Lan(context);
            // A cached IP may now belong to a different TV. Never reuse a cached
            // control endpoint, or substitute another renderer with the same name.
            if (location != null && !location.isEmpty()) {
                ExecutorService cache = Executors.newSingleThreadExecutor();
                try {
                    Future<List<Device>> task = cache.submit(() -> {
                        URI uri = http(location, null);
                        Inet4Address ip = literal(uri.getHost());
                        return describe(lan, ip, uri, null, true);
                    });
                    List<Device> matches=new ArrayList<>();
                    for(Device d:task.get(2500, TimeUnit.MILLISECONDS))if(d.id.equalsIgnoreCase(id))matches.add(d);
                    Device found = matches.isEmpty()?null:verify(matches,null);
                    if (found != null) return found;
                } catch (ExecutionException | TimeoutException | Diagnostic stale) {
                    // Invalid or expired cache entry: discover the original UDN again.
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("已取消电视连接");
                } finally {
                    cache.shutdownNow();
                }
            }
            checkInterrupted();
            List<Device> matches=scan(lan,id,null,null);
            if(matches.isEmpty())throw new IOException("找不到所选电视，请检查电视是否开机、开启 DLNA 并连接同一 Wi-Fi");
            return verify(matches,null);
        } catch (SecurityException e) {
            throw new IOException("请检查应用的 Wi-Fi 和局域网访问权限", e);
        }
    }

    static Device matching(List<Device> devices, String id) {
        for (Device d : devices) if (d.id.equalsIgnoreCase(id)) return d;
        return null;
    }
    // Only run after an explicit IP selection or while restoring that same saved TV.
    // A status query never starts, pauses or changes the programme on the TV.
    static Device verify(List<Device> candidates,Report report)throws IOException{
        String reason="没有可读取的播放状态";
        int count=0;
        for(Device d:candidates){
            checkInterrupted();
            if(count>=4)break;
            count++;
            try{
                String status=new TvTransport(d.control,d.service).state();
                if(status.matches("PLAYING|STOPPED|TRANSITIONING|PAUSED_PLAYBACK|NO_MEDIA_PRESENT"))return d;
                reason="电视返回了不支持的播放状态";
            }catch(IOException err){reason=err.getMessage();}
        }
        throw new Diagnostic(true,"找到了 AVTransport 播放接口，但没有通过播放状态检查。\n已检查 "+count+" 个接口。"+reason+
            (report==null?"":"\n\n"+report.details()));
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消电视搜索");
    }

    static List<Device> directed(Context c,String address,Report report)throws IOException{
        try{
            Inet4Address tv=literal(address);
            Lan lan=new Lan(c);
            if(!localPeer(lan.ip,lan.prefix,tv))throw new IOException("手机 Wi-Fi 地址是 "+lan.ip.getHostAddress()+
                "/"+lan.prefix+"，电视地址是 "+address+"。请核对电视 IP，并将两台设备连到同一局域网。");
            return scan(lan,null,tv,report);
        }catch(SecurityException denied){throw new IOException("请在系统设置中允许本应用访问局域网。");}
    }
    static String request(Inet4Address peer,String target){
        return "M-SEARCH * HTTP/1.1\r\nHOST: "+(peer==null?"239.255.255.250":peer.getHostAddress())+
               ":1900\r\nMAN: \"ssdp:discover\"\r\n"+(peer==null?"MX: 2\r\n":"")+"ST: "+target+"\r\n\r\n";
    }
    private static void send(MulticastSocket socket, Inet4Address peer) throws IOException {
        InetAddress group = peer!=null?peer:InetAddress.getByAddress(new byte[]{(byte)239, (byte)255, (byte)255, (byte)250});
        for (String target : new String[]{RENDERER + "1", TRANSPORT + "1","ssdp:all","upnp:rootdevice"}) {
            byte[] bytes = request(peer,target).getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(bytes, bytes.length, group, 1900));
        }
    }
    private static void discover(MulticastSocket socket,Inet4Address only)throws IOException{
        if(only!=null){
            try{send(socket,only);}catch(IOException ignored){send(socket,null);return;}
            // Legacy TVs sometimes only answer multicast. Filter replies by the chosen IP.
            try{send(socket,null);}catch(IOException ignored){}
        }else send(socket,null);
    }

    private static List<Device> scan(Lan lan, String wanted, Inet4Address only,Report report) throws IOException {
        NetworkInterface nic = NetworkInterface.getByInetAddress(lan.ip);
        if (nic == null) throw new IOException("Wi-Fi 网络已变化，请重试");
        WifiManager.MulticastLock lock = lan.wifi == null ? null : lan.wifi.createMulticastLock("VideoTimer:SSDP");
        LinkedHashMap<String, Device> devices = new LinkedHashMap<>();
        Set<URI> visited = new HashSet<>();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CompletionService<List<Device>> results = new ExecutorCompletionService<>(pool);
        try (MulticastSocket socket = new MulticastSocket(new InetSocketAddress(lan.ip, 0))) {
            if (lock != null)try{lock.acquire();}catch(RuntimeException ignored){}
            lan.network.bindSocket(socket);
            socket.setNetworkInterface(nic);
            socket.setTimeToLive(2);
            socket.setSoTimeout(160);
            byte[] bytes = new byte[8192];
            long start = System.nanoTime();
            int retries = 0, pending = 0;
            discover(socket,only);
            while (true) {
                checkInterrupted();
                long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (ms >= 6900) break;
                if (ms >= 1500 && retries++ == 0) discover(socket,only);
                if (ms < 4200) {
                    DatagramPacket packet = new DatagramPacket(bytes, bytes.length);
                    try {
                        socket.receive(packet);
                        if(only!=null && !only.equals(packet.getAddress()))continue;
                        if (packet.getLength() < bytes.length && packet.getAddress() instanceof Inet4Address
                                && visited.size() < 24) {
                            Inet4Address peer = (Inet4Address) packet.getAddress();
                            String headers = new String(bytes, 0, packet.getLength(), StandardCharsets.ISO_8859_1);
                            if(report!=null && headers.matches("(?is)HTTP/1\\.[01]\\s+200\\b.*"))report.response(headers);
                            URI uri = response(headers, lan.ip, lan.prefix, peer);
                            if (uri != null && visited.add(uri)) {
                                results.submit(() -> describe(lan, peer, uri, report, only!=null || wanted!=null));
                                pending++;
                            }
                        }
                    } catch (SocketTimeoutException tick) { /* Recheck cancellation and deadline. */ }
                } else if (pending == 0) break;
                Future<List<Device>> task = ms < 4200 ? results.poll() : results.poll(100, TimeUnit.MILLISECONDS);
                if (task == null) continue;
                pending--;
                try {
                    List<Device> list=task.get();
                    for (Device d : list) {
                        if (wanted != null && !wanted.equalsIgnoreCase(d.id)) continue;
                        String key=d.id.toLowerCase(Locale.ROOT);
                        devices.putIfAbsent(only==null && wanted==null?key:key+"\n"+d.control+"\n"+d.service, d);
                    }
                } catch (ExecutionException badReply) {
                    if(report!=null)report.failed();
                    // A slow or malformed responder must not prevent other TVs from appearing.
                }
            }
            if(only!=null && devices.isEmpty()){
                throw new Diagnostic(report.responded(),report.explain()+
                    "\n电视地址  "+only.getHostAddress()+
                    "\n\n若电视有独立的「无线投屏」或「媒体投屏」入口，请打开并重试。扫码绑定页不一定开启播放器。");
            }
            return new ArrayList<>(devices.values());
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消电视搜索");
        } finally {
            pool.shutdownNow();
            if (lock != null && lock.isHeld()) lock.release();
        }
    }

    private static boolean privateIp(InetAddress address) {
        return address.isSiteLocalAddress() || address.isLinkLocalAddress();
    }

    private static int number(Inet4Address address) {
        return ByteBuffer.wrap(address.getAddress()).getInt();
    }

    static boolean localPeer(Inet4Address local, int prefix, Inet4Address remote) {
        if (prefix < 1 || prefix > 30 || !privateIp(local) || !privateIp(remote) || local.equals(remote)) return false;
        int mask = -1 << (32 - prefix);
        int host = number(remote) & ~mask;
        return host != 0 && host != ~mask && (number(local) & mask) == (number(remote) & mask);
    }

    // Parse dotted IPv4 strictly, never resolving an arbitrary host through DNS.
    static Inet4Address literal(String value) throws IOException {
        if (value == null || !value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw new IOException("非 IPv4 地址");
        String[] parts = value.split("\\.");
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            int n = Integer.parseInt(parts[i]);
            if (n > 255 || !Integer.toString(n).equals(parts[i])) throw new IOException("无效 IP 地址");
            bytes[i] = (byte)n;
        }
        Inet4Address ip = (Inet4Address) InetAddress.getByAddress(bytes);
        if (!privateIp(ip)) throw new IOException("非局域网地址");
        return ip;
    }

    private static URI http(String value, Inet4Address expected) throws IOException {
        if (value == null || value.isEmpty() || value.length() > 2048 || value.indexOf('\\') >= 0)
            throw new IOException("无效电视地址");
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException malformed) { throw new IOException("无效电视地址", malformed); }
        if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null || uri.getFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535) throw new IOException("无效电视地址");
        Inet4Address ip = literal(uri.getHost());
        if (expected != null && !expected.equals(ip)) throw new IOException("电视地址与发现结果不符");
        return uri;
    }

    static URI response(String headers, Inet4Address local, int prefix, Inet4Address peer) {
        if (!localPeer(local, prefix, peer)) return null;
        String[] lines = headers.split("\\r?\\n");
        if (lines.length == 0 || !lines[0].matches("(?i)HTTP/1\\.[01]\\s+200(?:\\s+.*)?")) return null;
        for (int i = 1; i < lines.length && !lines[i].isEmpty(); i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0 && lines[i].substring(0, colon).trim().equalsIgnoreCase("location")) {
                try { return http(lines[i].substring(colon + 1).trim(), peer); }
                catch (IOException rejected) { return null; }
            }
        }
        return null;
    }

    private static List<Device> describe(Lan lan, Inet4Address peer, URI uri,Report report,boolean selected) throws IOException {
        checkInterrupted();
        if (!localPeer(lan.ip, lan.prefix, peer)) throw new IOException("不在同一局域网");
        HttpURLConnection connection = (HttpURLConnection) lan.network.openConnection(uri.toURL(), Proxy.NO_PROXY);
        try {
            connection.setConnectTimeout(1250);
            connection.setReadTimeout(1350);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > MAX_XML)
                throw new IOException("无法获取电视描述");
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    checkInterrupted();
                    if (bytes.size() + read > MAX_XML) throw new IOException("电视描述过大");
                    bytes.write(buffer, 0, read);
                }
                return parseForPlayback(bytes.toByteArray(), uri, lan.ip, lan.prefix, peer, report, selected);
            }
        } finally { connection.disconnect(); }
    }

    static List<Device> parse(byte[] bytes, URI location, Inet4Address local, int prefix,
                              Inet4Address peer) throws IOException {
        return parse(bytes,location,local,prefix,peer,null,false);
    }
    static List<Device> parse(byte[] bytes,URI location,Inet4Address local,int prefix,
                              Inet4Address peer,Report report,boolean selected)throws IOException{
        return parseXml(bytes,location,local,prefix,peer,report,selected,false);
    }
    // Compatibility candidates are never used to play media without a read-only state check.
    static List<Device> parseForPlayback(byte[] bytes,URI location,Inet4Address local,int prefix,
                              Inet4Address peer,Report report,boolean selected)throws IOException{
        return parseXml(bytes,location,local,prefix,peer,report,selected,true);
    }
    private static List<Device> parseXml(byte[] bytes,URI location,Inet4Address local,int prefix,
                              Inet4Address peer,Report report,boolean selected,boolean repair)throws IOException{
        checkInterrupted();
        if (!localPeer(local, prefix, peer)) throw new IOException("无效电视描述");
        URI base = http(location.toASCIIString(), peer);
        Element root = document(bytes);
        String custom = text(root, "URLBase");
        if (!custom.isEmpty()){
            try{base=resolve(base,custom,peer);}
            catch(IOException invalid){
                if(!repair)throw invalid;
                base=location;
                if(report!=null)report.correction("改用已验证的电视设备说明地址");
            }
        }
        List<Device> devices = new ArrayList<>();
        collect(tag(root,"device")?root:child(root,"device"), devices, location, base, local, peer, 0, report, selected,repair);
        if(report!=null)report.read();
        return devices;
    }

    /** Shared XML limits for the renderer description and its optional service descriptions. */
    static Element document(byte[] bytes) throws IOException {
        if (bytes.length > MAX_XML) throw new IOException("无效电视描述");
        // Only UTF-8 as defined by UPnP. Parse the same validated characters,
        // not an XML-declared byte encoding that could bypass the DTD guard.
        String xml = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        if (xml.startsWith("\ufeff")) xml = xml.substring(1);
        if (xml.indexOf('\0') >= 0 || xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY"))
            throw new IOException("拒绝外部实体或 DTD");
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setExpandEntityReferences(false);
            DocumentBuilder parser = factory.newDocumentBuilder();
            parser.setEntityResolver((publicId, systemId) -> { throw new SAXException("External entities disabled"); });
            parser.setErrorHandler(new DefaultHandler() {
                @Override public void error(SAXParseException ex) throws SAXException { throw ex; }
                @Override public void fatalError(SAXParseException ex) throws SAXException { throw ex; }
            });
            return parser.parse(new InputSource(new StringReader(xml))).getDocumentElement();
        } catch (SAXException | ParserConfigurationException invalid) {
            throw new IOException("无法解析电视描述", invalid);
        }
    }

    private static URI resolve(URI base, String path, Inet4Address peer) throws IOException {
        try { return http(base.resolve(path).toASCIIString(), peer); }
        catch (IllegalArgumentException malformed) { throw new IOException("无效电视控制地址", malformed); }
    }

    static boolean tag(Node node,String name){
        return node instanceof Element && name.equalsIgnoreCase(node.getLocalName()==null?node.getNodeName():node.getLocalName());
    }
    static Element child(Element parent, String tag) {
        if (parent != null) for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (tag(n,tag)) return (Element)n;
        }
        return null;
    }

    static String text(Element parent, String tag) {
        Element el = child(parent, tag);
        if (el == null) return "";
        StringBuilder value = new StringBuilder();
        for (Node n = el.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() == Node.TEXT_NODE || n.getNodeType() == Node.CDATA_SECTION_NODE)
                value.append(n.getNodeValue());
        }
        return value.toString().trim();
    }

    private static boolean validId(String id) {
        return id.matches("(?i)uuid:[a-z0-9][a-z0-9_.:-]{0,191}");
    }

    private static boolean versioned(String type, String prefix) {
        return type.regionMatches(true,0,prefix,0,prefix.length()) && type.substring(prefix.length()).matches("[1-9][0-9]{0,2}");
    }

    private static String[] volumeUrls(URI base, URI location, Inet4Address peer, String path, boolean repair) {
        if (!path.isEmpty()) {
            try {
                return new String[]{resolve(base, path, peer).toASCIIString()};
            } catch (IOException invalid) {
                if (repair) try {
                    return TvControlAddress.fix(base, location, peer, path).urls.toArray(new String[0]);
                } catch (IOException ignored) { /* Optional, never invalidate AVTransport. */ }
            }
        }
        return new String[0];
    }

    // Look only inside this device's own serviceList. A parent or sibling on
    // the same IP may have a different UDN and control an unrelated speaker.
    private static TvVolume volume(Element services, URI base, URI location, Inet4Address peer, boolean repair) {
        for (Node n = services.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!tag(n, "service")) continue;
            Element service = (Element)n;
            String type = text(service, "serviceType");
            if (!versioned(type, RENDERING)) continue;
            String[] controls = volumeUrls(base, location, peer, text(service, "controlURL"), repair);
            if (controls.length > 0) {
                String[] descriptions = volumeUrls(base, location, peer, text(service, "SCPDURL"), repair);
                return new TvVolume(controls, type, descriptions);
            }
        }
        return null;
    }

    private static void collect(Element device, List<Device> out, URI location, URI base,
                                Inet4Address local, Inet4Address peer, int depth,Report report,boolean selected,boolean repair) {
        if (device == null || depth > 8 || out.size() >= 16) return;
        String id = text(device, "UDN");
        if(id.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))id="uuid:"+id;
        Element services = child(device, "serviceList");
        String kind=text(device,"deviceType");
        if(report!=null)report.kind(kind);
        if ((selected || versioned(kind, RENDERER)) && services != null) {
            TvVolume volume = volume(services, base, location, peer, repair);
            String name = text(device, "friendlyName").replaceAll("[\\p{Cntrl}\\u202a-\\u202e\\u2066-\\u2069]", " ");
            if (name.isEmpty()) name = "电视 " + peer.getHostAddress();
            if (name.length() > 80) name = name.substring(0, 80);
            for (Node n = services.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (!tag(n,"service")) continue;
                String type = text((Element)n, "serviceType");
                String path = text((Element)n, "controlURL");
                if(report!=null)report.service(type);
                if (!versioned(type, TRANSPORT)){
                    if(report!=null && type.toLowerCase(Locale.ROOT).contains(":avtransport:"))report.note("type");
                    continue;
                }
                if(!validId(id)){if(report!=null)report.note("id");continue;}
                if(path.isEmpty()){if(report!=null)report.note("missing");continue;}
                try {
                    URI control = resolve(base, path, peer);
                    out.add(new Device(id, name, location.toASCIIString(), control.toASCIIString(), type, local, peer, volume));
                    if(report!=null)report.note("candidate");
                    if(!selected || out.size()>=16)break;
                } catch (IOException invalid) {
                    if(!repair){if(report!=null)report.note("url");continue;}
                    try{
                        TvControlAddress.Choice corrected=TvControlAddress.fix(base,location,peer,path);
                        for(String url:corrected.urls)
                            out.add(new Device(id,name,location.toASCIIString(),url,type,local,peer,volume));
                        if(report!=null){report.correction(corrected.note);report.note("candidate");}
                        if(!selected || out.size()>=16)break;
                    }catch(IOException badPath){
                        if(report!=null){report.note("url");report.correction(badPath.getMessage());}
                    }
                }
            }
        }
        Element children = child(device, "deviceList");
        if (children != null) for (Node n = children.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (tag(n,"device"))
                collect((Element)n, out, location, base, local, peer, depth + 1,report,selected,repair);
        }
    }
}
