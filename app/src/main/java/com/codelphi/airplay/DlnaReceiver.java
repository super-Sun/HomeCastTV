package com.codelphi.airplay;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;
import android.util.Xml;
import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** SSDP discovery, UPnP HTTP/SOAP and GENA eventing for the TV's media renderer. */
final class DlnaReceiver {
    private static final String TAG = "DlnaReceiver";
    private static final String GROUP = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final int MAX_BODY = 256 * 1024;
    private static final int MAX_SUBSCRIPTIONS = 32;
    private static final String SERVER = "Android/" + Build.VERSION.RELEASE + " UPnP/1.0 HomeCast/1.5.0";
    private final Context context;
    private final String name, udn;
    private final DlnaControl control = new DlnaControl();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final ExecutorService httpWorkers = pool("DlnaHttp", 4, 32);
    private final ExecutorService eventWorkers = pool("DlnaEvent", 2, 32);
    private volatile boolean running, ready;
    private volatile ServerSocket server;
    private volatile String location;
    private WifiManager.MulticastLock multicastLock;

    DlnaReceiver(Context context, String name) {
        this.context = context.getApplicationContext();
        this.name = name;
        android.content.SharedPreferences preferences = context.getSharedPreferences("receiver", Context.MODE_PRIVATE);
        String saved = preferences.getString("dlna_uuid", "");
        if (saved.isEmpty()) {
            saved = UUID.randomUUID().toString();
            preferences.edit().putString("dlna_uuid", saved).apply();
        }
        udn = "uuid:" + saved;
    }

    boolean isReady() { return ready; }
    String getName() { return name; }

    private static ExecutorService pool(String name, int size, int queue) {
        return new ThreadPoolExecutor(size, size, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(queue),
                runnable -> new Thread(runnable, name), new ThreadPoolExecutor.AbortPolicy());
    }

    void start() {
        if (running) return;
        running = true;
        new Thread(this::run, "DlnaDiscovery").start();
    }

    void stop() {
        running = false;
        ready = false;
        close(server);
        for (Socket client : clients) close(client);
        httpWorkers.shutdownNow();
        eventWorkers.shutdownNow();
        subscriptions.clear();
    }

    private static void close(java.io.Closeable socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }

    private void run() {
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                try {
                    multicastLock = wifi.createMulticastLock("HomeCast-SSDP");
                    multicastLock.setReferenceCounted(false);
                    multicastLock.acquire();
                } catch (RuntimeException e) {
                    Log.w(TAG, "无法获取组播锁");
                }
            }
            ServerSocket listener = new ServerSocket();
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(0));
            server = listener;
            if (!running) return;
            new Thread(() -> accept(listener), "DlnaAccept").start();
            while (running) {
                Link link = activeLink();
                if (link == null) { sleep(1000); continue; }
                try { discover(link, listener.getLocalPort()); }
                catch (IOException | RuntimeException e) {
                    if (running) {
                        Log.w(TAG, "DLNA 发现服务暂不可用（" + e.getClass().getSimpleName() + "）");
                        sleep(1000);
                    }
                }
            }
        } catch (IOException e) {
            if (running) Log.w(TAG, "DLNA HTTP 服务启动失败（" + e.getClass().getSimpleName() + "）");
        } finally {
            ready = false;
            close(server);
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        }
    }

    private static void sleep(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static final class Link {
        final Inet4Address address;
        final NetworkInterface network;
        Link(Inet4Address address, NetworkInterface network) { this.address = address; this.network = network; }
        boolean same(Link other) { return other != null && address.equals(other.address) && network.getName().equals(other.network.getName()); }
    }

    private Link activeLink() {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network current = cm == null ? null : cm.getActiveNetwork();
            LinkProperties properties = current == null ? null : cm.getLinkProperties(current);
            if (properties != null && properties.getInterfaceName() != null) {
                NetworkInterface iface = NetworkInterface.getByName(properties.getInterfaceName());
                if (iface != null) {
                    for (LinkAddress link : properties.getLinkAddresses()) {
                        if (link.getAddress() instanceof Inet4Address && !link.getAddress().isLoopbackAddress())
                            return new Link((Inet4Address) link.getAddress(), iface);
                    }
                }
            }
            for (NetworkInterface iface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!iface.isUp() || iface.isLoopback() || !iface.supportsMulticast()) continue;
                for (InetAddress address : Collections.list(iface.getInetAddresses())) {
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) return new Link((Inet4Address) address, iface);
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private void discover(Link link, int port) throws IOException {
        InetAddress group = InetAddress.getByName(GROUP);
        InetSocketAddress target = new InetSocketAddress(group, SSDP_PORT);
        location = "http://" + link.address.getHostAddress() + ":" + port + "/description.xml";
        try (MulticastSocket socket = new MulticastSocket(null)) {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(SSDP_PORT));
            socket.setNetworkInterface(link.network);
            socket.setTimeToLive(2);
            socket.setSoTimeout(700);
            socket.joinGroup(target, link.network);
            ready = true;
            Log.i(TAG, "DLNA 接收服务已就绪，HTTP 端口 " + port);
            notifyAllTargets(socket, target, true);
            long nextAdvertise = android.os.SystemClock.elapsedRealtime() + 120_000;
            long nextCheck = 0, nextEvents = 0;
            byte[] buffer = new byte[8192];
            try {
                while (running) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try { socket.receive(packet); answerSearch(socket, packet); }
                    catch (SocketTimeoutException ignored) { }
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now >= nextCheck) {
                        nextCheck = now + 3000;
                        if (!link.same(activeLink())) break;
                    }
                    if (now >= nextAdvertise) {
                        notifyAllTargets(socket, target, true);
                        nextAdvertise = now + 120_000;
                    }
                    if (now >= nextEvents) {
                        nextEvents = now + 1000;
                        sendEvents();
                    }
                }
            } finally {
                ready = false;
                try { notifyAllTargets(socket, target, false); } catch (IOException ignored) { }
                try { socket.leaveGroup(target, link.network); } catch (IOException ignored) { }
            }
        }
    }

    private List<String> targets() {
        List<String> result = new ArrayList<>();
        result.add("upnp:rootdevice");
        result.add(udn);
        result.add(DlnaXml.DEVICE);
        for (DlnaXml.Service s : DlnaXml.Service.values()) result.add(s.type);
        return result;
    }

    private String usn(String target) { return udn.equals(target) ? udn : udn + "::" + target; }

    private void notifyAllTargets(MulticastSocket socket, InetSocketAddress destination, boolean alive) throws IOException {
        for (String target : targets()) {
            String message = "NOTIFY * HTTP/1.1\r\nHOST: " + GROUP + ":" + SSDP_PORT + "\r\n"
                    + "NT: " + target + "\r\nNTS: ssdp:" + (alive ? "alive" : "byebye") + "\r\nUSN: " + usn(target) + "\r\n"
                    + (alive ? "CACHE-CONTROL: max-age=1800\r\nLOCATION: " + location + "\r\nSERVER: " + SERVER + "\r\n" : "")
                    + "\r\n";
            sendDatagram(socket, destination, message);
        }
    }

    private void answerSearch(MulticastSocket socket, DatagramPacket packet) throws IOException {
        String message = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.US_ASCII);
        String[] lines = message.split("\\r?\\n");
        if (lines.length == 0 || !lines[0].trim().equalsIgnoreCase("M-SEARCH * HTTP/1.1")) return;
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) putHeader(headers, lines[i]);
        String st = headers.getOrDefault("st", "");
        if (!headers.getOrDefault("man", "").toLowerCase(Locale.ROOT).contains("ssdp:discover")) return;
        for (String target : targets()) {
            if (!"ssdp:all".equalsIgnoreCase(st) && !target.equalsIgnoreCase(st)) continue;
            String reply = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\nLOCATION: " + location
                    + "\r\nSERVER: " + SERVER + "\r\nST: " + target + "\r\nUSN: " + usn(target) + "\r\n\r\n";
            sendDatagram(socket, new InetSocketAddress(packet.getAddress(), packet.getPort()), reply);
        }
    }

    private static void sendDatagram(MulticastSocket socket, InetSocketAddress destination, String message) throws IOException {
        byte[] bytes = message.getBytes(StandardCharsets.US_ASCII);
        socket.send(new DatagramPacket(bytes, bytes.length, destination));
    }

    private void accept(ServerSocket listener) {
        while (running) {
            try {
                Socket client = listener.accept();
                clients.add(client);
                try { httpWorkers.execute(() -> handle(client)); }
                catch (java.util.concurrent.RejectedExecutionException e) { clients.remove(client); close(client); }
            } catch (IOException e) { if (running) Log.w(TAG, "DLNA HTTP 接收停止"); break; }
        }
    }

    private static final class Request {
        String method, path;
        final Map<String, String> headers = new HashMap<>();
        byte[] body;
    }

    private void handle(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(5000);
            BufferedInputStream in = new BufferedInputStream(client.getInputStream());
            BufferedOutputStream out = new BufferedOutputStream(client.getOutputStream());
            Request request = readRequest(in, out);
            if (request == null) return;
            if ("GET".equals(request.method) || "HEAD".equals(request.method)) {
                String content = null;
                if ("/description.xml".equals(request.path)) content = DlnaXml.description(name, udn);
                else for (DlnaXml.Service service : DlnaXml.Service.values()) {
                    if (service.scpd().equals(request.path)) { content = DlnaXml.scpd(service); break; }
                }
                if (content == null) respond(out, 404, "Not Found", "", null, false);
                else respond(out, 200, "OK", content, null, "HEAD".equals(request.method));
                return;
            }
            for (DlnaXml.Service service : DlnaXml.Service.values()) {
                if ("POST".equals(request.method) && service.control().equals(request.path)) {
                    soap(out, service, request);
                    return;
                }
                if (service.event().equals(request.path)) {
                    subscription(out, service, request, client.getInetAddress());
                    return;
                }
            }
            respond(out, 404, "Not Found", "", null, false);
        } catch (IOException ignored) {
        } catch (Exception e) {
            Log.w(TAG, "DLNA 请求失败（" + e.getClass().getSimpleName() + "）");
        } finally {
            clients.remove(socket);
        }
    }

    private static Request readRequest(InputStream in, OutputStream out) throws IOException {
        String first = line(in);
        if (first == null || first.isEmpty()) return null;
        String[] parts = first.split(" ", 3);
        if (parts.length != 3) throw new IOException("Invalid HTTP request");
        Request request = new Request();
        request.method = parts[0];
        request.path = parts[1].split("\\?", 2)[0];
        for (int i = 0; i < 64; i++) {
            String header = line(in);
            if (header == null) throw new EOFException();
            if (header.isEmpty()) break;
            putHeader(request.headers, header);
            if (i == 63) throw new IOException("Too many headers");
        }
        if ("100-continue".equalsIgnoreCase(request.headers.get("expect"))) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII)); out.flush();
        }
        if ("chunked".equalsIgnoreCase(request.headers.get("transfer-encoding"))) request.body = readChunked(in);
        else {
            int length;
            try { length = Integer.parseInt(request.headers.getOrDefault("content-length", "0")); }
            catch (NumberFormatException e) { throw new IOException("Invalid length"); }
            if (length < 0 || length > MAX_BODY) throw new IOException("Body too large");
            request.body = readExactly(in, length);
        }
        return request;
    }

    private static void putHeader(Map<String, String> headers, String line) {
        int colon = line.indexOf(':');
        if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < 8192; i++) {
            int next = in.read();
            if (next < 0) return bytes.size() == 0 ? null : bytes.toString("US-ASCII");
            if (next == '\n') return bytes.toString("US-ASCII");
            if (next != '\r') bytes.write(next);
        }
        throw new IOException("Line too long");
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] bytes = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = in.read(bytes, offset, length - offset);
            if (count < 0) throw new EOFException();
            offset += count;
        }
        return bytes;
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (;;) {
            String header = line(in);
            if (header == null) throw new EOFException();
            int count;
            try { count = Integer.parseInt(header.split(";", 2)[0].trim(), 16); }
            catch (NumberFormatException e) { throw new IOException("Invalid chunk size"); }
            if (count < 0 || count > MAX_BODY - out.size()) throw new IOException("Body too large");
            if (count == 0) return out.toByteArray();
            out.write(readExactly(in, count));
            if (!"".equals(line(in))) throw new IOException("Invalid chunk");
        }
    }

    private static void respond(OutputStream out, int code, String reason, String content,
                                Map<String, String> headers, boolean head) throws IOException {
        byte[] body = content.getBytes(StandardCharsets.UTF_8);
        StringBuilder response = new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                .append("SERVER: ").append(SERVER).append("\r\nCONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nCONTENT-LENGTH: ")
                .append(body.length).append("\r\nEXT:\r\nCONNECTION: close\r\n");
        if (headers != null) for (Map.Entry<String, String> entry : headers.entrySet())
            response.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        response.append("\r\n");
        out.write(response.toString().getBytes(StandardCharsets.US_ASCII));
        if (!head) out.write(body);
        out.flush();
    }

    private void soap(OutputStream out, DlnaXml.Service service, Request request) throws IOException {
        try {
            Map<String, String> args = new HashMap<>();
            String action = parseSoap(request.body, service, args);
            String header = request.headers.get("soapaction");
            if (header != null && !header.replace("\"", "").trim().equals(service.type + "#" + action))
                throw new DlnaControl.Fault(401, "Invalid Action");
            String result = control.handle(service, action, args);
            respond(out, 200, "OK", envelope("<u:" + action + "Response xmlns:u=\"" + service.type + "\">"
                    + result + "</u:" + action + "Response>"), null, false);
        } catch (Exception e) {
            int code = e instanceof DlnaControl.Fault ? ((DlnaControl.Fault) e).code : 402;
            String description = e instanceof DlnaControl.Fault ? e.getMessage() : "Invalid Args";
            String fault = "<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>"
                    + "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">" + DlnaXml.tag("errorCode", Integer.toString(code))
                    + DlnaXml.tag("errorDescription", description) + "</UPnPError></detail></s:Fault>";
            respond(out, 500, "Internal Server Error", envelope(fault), null, false);
        }
    }

    private static String parseSoap(byte[] bytes, DlnaXml.Service service, Map<String, String> args) throws Exception {
        String xml = new String(bytes, StandardCharsets.UTF_8);
        if (xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY")) throw new IOException("XML declarations forbidden");
        XmlPullParser parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
        parser.setInput(new StringReader(xml));
        boolean body = false;
        String action = null;
        int actionDepth = -1;
        for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
            if (event != XmlPullParser.START_TAG) continue;
            if ("Body".equals(parser.getName()) && "http://schemas.xmlsoap.org/soap/envelope/".equals(parser.getNamespace())) {
                body = true;
            } else if (body && action == null) {
                action = parser.getName();
                actionDepth = parser.getDepth();
                if (!service.type.equals(parser.getNamespace()) || !action.matches("[A-Za-z][A-Za-z0-9]*"))
                    throw new DlnaControl.Fault(401, "Invalid Action");
            } else if (action != null && parser.getDepth() == actionDepth + 1) {
                String key = parser.getName(), value = parser.nextText();
                if (args.put(key, value) != null) throw new DlnaControl.Fault(402, "Invalid Args");
            }
        }
        if (action == null) throw new DlnaControl.Fault(401, "Invalid Action");
        return action;
    }

    private static String envelope(String body) {
        return DlnaXml.HEADER + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" + body + "</s:Body></s:Envelope>";
    }

    private static final class Subscription {
        final String sid = "uuid:" + UUID.randomUUID();
        final DlnaXml.Service service;
        final URI callback;
        final InetAddress peer;
        volatile long expires;
        volatile String last;
        long sequence;
        Subscription(DlnaXml.Service service, URI callback, InetAddress peer, long expires) {
            this.service = service; this.callback = callback; this.peer = peer; this.expires = expires;
        }
    }

    private void subscription(OutputStream out, DlnaXml.Service service, Request request, InetAddress peer) throws IOException {
        String sid = request.headers.get("sid");
        if ("UNSUBSCRIBE".equals(request.method)) {
            Subscription old = subscriptions.get(sid == null ? "" : sid);
            boolean ok = old != null && old.service == service && old.peer.equals(peer);
            if (ok) subscriptions.remove(old.sid);
            respond(out, ok ? 200 : 412, ok ? "OK" : "Precondition Failed", "", null, false);
            return;
        }
        if (!"SUBSCRIBE".equals(request.method)) { respond(out, 405, "Method Not Allowed", "", null, false); return; }
        int timeout = 1800;
        String timeoutHeader = request.headers.getOrDefault("timeout", "Second-1800");
        if (timeoutHeader.toLowerCase(Locale.ROOT).startsWith("second-")) {
            try { timeout = Math.max(30, Math.min(1800, Integer.parseInt(timeoutHeader.substring(7)))); }
            catch (NumberFormatException ignored) { }
        }
        long expires = android.os.SystemClock.elapsedRealtime() + timeout * 1000L;
        Subscription sub = sid == null ? null : subscriptions.get(sid);
        if (sid == null) {
            URI callback = callback(request.headers.get("callback"), peer);
            if (callback != null && "upnp:event".equalsIgnoreCase(request.headers.get("nt")) && subscriptions.size() < MAX_SUBSCRIPTIONS) {
                sub = new Subscription(service, callback, peer, expires);
                subscriptions.put(sub.sid, sub);
            }
        }
        if (sub == null || sub.service != service || !sub.peer.equals(peer)) {
            respond(out, 412, "Precondition Failed", "", null, false); return;
        }
        sub.expires = expires;
        Map<String, String> headers = new HashMap<>();
        headers.put("SID", sub.sid);
        headers.put("TIMEOUT", "Second-" + timeout);
        respond(out, 200, "OK", "", headers, false);
    }

    /** GENA callbacks are accepted only for the subscribing device's literal LAN IP. */
    private static URI callback(String header, InetAddress peer) {
        if (header == null || !header.startsWith("<")) return null;
        int end = header.indexOf('>');
        if (end < 0) return null;
        try {
            URI uri = URI.create(header.substring(1, end));
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null || uri.getHost() == null
                    || !uri.getHost().equals(peer.getHostAddress()) || uri.getPort() > 65535 || uri.getFragment() != null) return null;
            return uri;
        } catch (IllegalArgumentException e) { return null; }
    }

    private void sendEvents() {
        if (subscriptions.isEmpty()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        Map<DlnaXml.Service, String> states = new HashMap<>();
        for (Subscription sub : subscriptions.values()) {
            if (sub.expires < now) { subscriptions.remove(sub.sid); continue; }
            try {
                String state = states.get(sub.service);
                if (state == null) { state = control.eventState(sub.service); states.put(sub.service, state); }
                if (state.equals(sub.last)) continue;
                final String body = DlnaXml.HEADER + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" + state + "</e:propertyset>";
                sub.last = state;
                eventWorkers.execute(() -> notifySubscriber(sub, body));
            } catch (Exception ignored) { }
        }
    }

    private void notifySubscriber(Subscription sub, String content) {
        // Keep a subscription's event sequence ordered.
        synchronized (sub) {
            if (!running || subscriptions.get(sub.sid) != sub) return;
            int port = sub.callback.getPort() < 0 ? 80 : sub.callback.getPort();
            String path = sub.callback.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            if (sub.callback.getRawQuery() != null) path += "?" + sub.callback.getRawQuery();
            byte[] body = content.getBytes(StandardCharsets.UTF_8);
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(sub.peer, port), 1500);
                socket.setSoTimeout(1500);
                String headers = "NOTIFY " + path + " HTTP/1.1\r\nHOST: " + sub.peer.getHostAddress() + ":" + port
                        + "\r\nCONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nNT: upnp:event\r\nNTS: upnp:propchange\r\nSID: "
                        + sub.sid + "\r\nSEQ: " + sub.sequence + "\r\nCONTENT-LENGTH: " + body.length + "\r\nCONNECTION: close\r\n\r\n";
                OutputStream out = socket.getOutputStream();
                out.write(headers.getBytes(StandardCharsets.US_ASCII)); out.write(body); out.flush();
                String response = line(socket.getInputStream());
                if (response == null || !response.contains(" 200 ")) throw new IOException("Event not accepted");
                sub.sequence = sub.sequence == 0xffffffffL ? 1 : sub.sequence + 1;
            } catch (IOException e) { subscriptions.remove(sub.sid, sub); }
        }
    }
}
