package com.ihsanharh.gibot.nethernet.proxy;

import lombok.Getter;
import lombok.extern.log4j.Log4j2;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local loopback HTTP/CONNECT proxy that tunnels all HTTP and HTTPS traffic over an
 * upstream SOCKS5 proxy using remote DNS resolution (ATYP 0x03).
 * <p>
 * This allows Java's {@link java.net.http.HttpClient} and MinecraftAuth (which only support
 * HTTP proxies natively) to route Microsoft OAuth, Xbox Live/XSTS, Minecraft services, and
 * NetherNet HTTP signaling cleanly through a SOCKS5 residential proxy without leaking DNS
 * or direct VPS IP traffic.
 */
@Log4j2
public class Socks5HttpConnectBridge implements Closeable {
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;

    @Getter
    private final String upstreamHost;
    @Getter
    private final int upstreamPort;
    private final String username;
    private final String password;
    private final ServerSocket serverSocket;
    @Getter
    private final int localPort;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();

    private Socks5HttpConnectBridge(
            String upstreamHost,
            int upstreamPort,
            String username,
            String password
    ) throws IOException {
        this.upstreamHost = upstreamHost;
        this.upstreamPort = upstreamPort;
        this.username = username;
        this.password = password;
        this.serverSocket = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
        this.localPort = this.serverSocket.getLocalPort();

        Thread acceptThread = new Thread(this::acceptLoop, "gibot-socks5-http-bridge");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public static Socks5HttpConnectBridge create(String socks5ProxyUrl) throws IOException {
        if (socks5ProxyUrl == null || socks5ProxyUrl.isBlank()) {
            throw new IllegalArgumentException("SOCKS5 proxy URL cannot be empty");
        }
        String normalized = socks5ProxyUrl.trim();
        if (!normalized.contains("://")) {
            normalized = "socks5://" + normalized;
        }
        URI uri = URI.create(normalized);
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase() : "socks5";
        if (!scheme.startsWith("socks5") && !scheme.equals("socks")) {
            throw new IllegalArgumentException("Unsupported scheme for SOCKS5 bridge: " + scheme);
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("SOCKS5 proxy host cannot be empty");
        }
        int port = uri.getPort() != -1 ? uri.getPort() : 1080;

        String user = null;
        String pass = null;
        String userInfo = uri.getRawUserInfo();
        if (userInfo != null && !userInfo.isEmpty()) {
            String[] parts = userInfo.split(":", 2);
            user = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            if (parts.length > 1) {
                pass = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }

        Socks5HttpConnectBridge bridge = new Socks5HttpConnectBridge(host, port, user, pass);
        log.info("Initialized local HTTP->SOCKS5 bridge on 127.0.0.1:{} -> socks5://{}:{}",
                bridge.localPort, host, port);
        return bridge;
    }

    public URI getLocalProxyUri() {
        return URI.create("http://127.0.0.1:" + localPort);
    }

    private void acceptLoop() {
        while (!closed.get()) {
            try {
                Socket client = serverSocket.accept();
                activeSockets.add(client);
                Thread handlerThread = new Thread(() -> handleClient(client), "gibot-bridge-conn");
                handlerThread.setDaemon(true);
                handlerThread.start();
            } catch (IOException e) {
                if (!closed.get()) {
                    log.debug("SOCKS5 HTTP bridge accept error: {}", e.getMessage());
                }
            }
        }
    }

    private void handleClient(Socket client) {
        Socket upstream = null;
        try {
            client.setSoTimeout(30_000);
            client.setTcpNoDelay(true);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            HeaderReadResult head = readHttpHeader(clientIn);
            if (head == null) {
                closeQuietly(client);
                return;
            }

            String[] lines = head.headerText.split("\r\n");
            if (lines.length == 0 || lines[0].isBlank()) {
                writeHttpError(clientOut, 400, "Bad Request");
                closeQuietly(client);
                return;
            }

            String[] reqParts = lines[0].split(" ", 3);
            if (reqParts.length < 3) {
                writeHttpError(clientOut, 400, "Bad Request");
                closeQuietly(client);
                return;
            }

            String method = reqParts[0].trim();
            String rawTarget = reqParts[1].trim();
            String version = reqParts[2].trim();

            if ("CONNECT".equalsIgnoreCase(method)) {
                HostPort target = parseAuthority(rawTarget, 443);
                if (target == null) {
                    writeHttpError(clientOut, 400, "Invalid CONNECT Target");
                    closeQuietly(client);
                    return;
                }

                upstream = openSocks5TcpTunnel(target.host, target.port);
                activeSockets.add(upstream);
                client.setSoTimeout(0);
                upstream.setSoTimeout(0);

                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                clientOut.flush();

                OutputStream upstreamOut = upstream.getOutputStream();
                if (head.trailingBytes.length > 0) {
                    upstreamOut.write(head.trailingBytes);
                    upstreamOut.flush();
                }

                relayBidirectional(client, clientIn, clientOut, upstream, upstream.getInputStream(), upstreamOut);
            } else {
                URI targetUri = URI.create(rawTarget);
                String targetHost = targetUri.getHost();
                if (targetHost == null || targetHost.isBlank()) {
                    writeHttpError(clientOut, 400, "Missing Absolute Target Host");
                    closeQuietly(client);
                    return;
                }
                int defaultPort = "https".equalsIgnoreCase(targetUri.getScheme()) ? 443 : 80;
                int targetPort = targetUri.getPort() != -1 ? targetUri.getPort() : defaultPort;

                StringBuilder originTarget = new StringBuilder();
                String rawPath = targetUri.getRawPath();
                originTarget.append(rawPath == null || rawPath.isEmpty() ? "/" : rawPath);
                if (targetUri.getRawQuery() != null) {
                    originTarget.append("?").append(targetUri.getRawQuery());
                }

                List<String> forwardedHeaders = new ArrayList<>();
                boolean hasHostHeader = false;
                for (int i = 1; i < lines.length; i++) {
                    String hdr = lines[i];
                    if (hdr.isEmpty()) continue;
                    String lower = hdr.toLowerCase();
                    if (lower.startsWith("proxy-connection:") || lower.startsWith("proxy-authorization:")) {
                        continue;
                    }
                    if (lower.startsWith("host:")) {
                        hasHostHeader = true;
                    }
                    forwardedHeaders.add(hdr);
                }
                if (!hasHostHeader) {
                    String hostHeader = targetPort == 80 || targetPort == 443
                            ? targetHost
                            : (targetHost + ":" + targetPort);
                    forwardedHeaders.add("Host: " + hostHeader);
                }

                StringBuilder reqBuilder = new StringBuilder();
                reqBuilder.append(method).append(" ").append(originTarget).append(" ").append(version).append("\r\n");
                for (String hdr : forwardedHeaders) {
                    reqBuilder.append(hdr).append("\r\n");
                }
                reqBuilder.append("\r\n");

                upstream = openSocks5TcpTunnel(targetHost, targetPort);
                activeSockets.add(upstream);
                client.setSoTimeout(0);
                upstream.setSoTimeout(0);

                OutputStream upstreamOut = upstream.getOutputStream();
                upstreamOut.write(reqBuilder.toString().getBytes(StandardCharsets.ISO_8859_1));
                if (head.trailingBytes.length > 0) {
                    upstreamOut.write(head.trailingBytes);
                }
                upstreamOut.flush();

                relayBidirectional(client, clientIn, clientOut, upstream, upstream.getInputStream(), upstreamOut);
            }
        } catch (Exception e) {
            log.debug("SOCKS5 HTTP bridge connection error: {}", e.getMessage());
            try {
                if (!client.isClosed() && upstream == null) {
                    writeHttpError(client.getOutputStream(), 502, "Bad Gateway");
                }
            } catch (IOException ignored) {
            }
            closeQuietly(upstream);
            closeQuietly(client);
        }
    }

    private Socket openSocks5TcpTunnel(String targetHost, int targetPort) throws IOException {
        Socket sock = new Socket();
        sock.setTcpNoDelay(true);
        sock.connect(new InetSocketAddress(upstreamHost, upstreamPort), CONNECT_TIMEOUT_MS);
        sock.setSoTimeout(CONNECT_TIMEOUT_MS);

        try {
            OutputStream out = sock.getOutputStream();
            InputStream in = sock.getInputStream();

            boolean hasAuth = username != null && !username.isEmpty();
            out.write(hasAuth ? new byte[]{0x05, 0x01, 0x02} : new byte[]{0x05, 0x01, 0x00});
            out.flush();

            byte[] greeting = in.readNBytes(2);
            if (greeting.length < 2 || greeting[0] != 0x05) {
                throw new IOException("Invalid SOCKS5 greeting response");
            }

            if (greeting[1] == 0x02) {
                if (!hasAuth) {
                    throw new IOException("SOCKS5 proxy requested authentication but none provided");
                }
                byte[] uBytes = username.getBytes(StandardCharsets.UTF_8);
                byte[] pBytes = (password != null ? password : "").getBytes(StandardCharsets.UTF_8);
                if (uBytes.length > 255 || pBytes.length > 255) {
                    throw new IOException("SOCKS5 credentials exceed 255 bytes");
                }
                ByteArrayOutputStream authBuf = new ByteArrayOutputStream();
                authBuf.write(0x01);
                authBuf.write(uBytes.length);
                authBuf.write(uBytes);
                authBuf.write(pBytes.length);
                authBuf.write(pBytes);
                out.write(authBuf.toByteArray());
                out.flush();

                byte[] authResp = in.readNBytes(2);
                if (authResp.length < 2 || authResp[1] != 0x00) {
                    throw new IOException("SOCKS5 authentication failed");
                }
            } else if (greeting[1] != 0x00) {
                throw new IOException("SOCKS5 rejected auth method: 0x" + Integer.toHexString(greeting[1] & 0xFF));
            }

            byte[] connectReq = buildSocks5ConnectPacket(targetHost, targetPort);
            out.write(connectReq);
            out.flush();

            byte[] replyHead = in.readNBytes(4);
            if (replyHead.length < 4 || replyHead[0] != 0x05) {
                throw new IOException("Invalid SOCKS5 CONNECT reply");
            }
            if (replyHead[1] != 0x00) {
                throw new IOException("SOCKS5 CONNECT failed with code 0x" + Integer.toHexString(replyHead[1] & 0xFF));
            }

            byte atyp = replyHead[3];
            if (atyp == 0x01) {
                if (in.readNBytes(4).length < 4) throw new IOException("Truncated SOCKS5 IPv4 bind address");
            } else if (atyp == 0x03) {
                int len = in.read();
                if (len < 0 || in.readNBytes(len).length < len) {
                    throw new IOException("Truncated SOCKS5 domain bind address");
                }
            } else if (atyp == 0x04) {
                if (in.readNBytes(16).length < 16) throw new IOException("Truncated SOCKS5 IPv6 bind address");
            } else {
                throw new IOException("Unsupported SOCKS5 bind ATYP: " + atyp);
            }
            if (in.readNBytes(2).length < 2) {
                throw new IOException("Truncated SOCKS5 bind port");
            }

            return sock;
        } catch (IOException | RuntimeException e) {
            closeQuietly(sock);
            throw e;
        }
    }

    /**
     * Encodes SOCKS5 CONNECT request without performing any local DNS lookup.
     * Uses ATYP=0x01 only for numeric IPv4 literals and ATYP=0x03 for hostnames so
     * DNS resolution always executes on the remote SOCKS5 proxy.
     */
    static byte[] buildSocks5ConnectPacket(String targetHost, int targetPort) throws IOException {
        byte[] ipv4 = parseIpv4Literal(targetHost);
        ByteArrayOutputStream req = new ByteArrayOutputStream();
        req.write(0x05); // VER
        req.write(0x01); // CMD = CONNECT
        req.write(0x00); // RSV
        if (ipv4 != null) {
            req.write(0x01); // ATYP IPv4
            req.write(ipv4);
        } else {
            byte[] hostBytes = targetHost.getBytes(StandardCharsets.UTF_8);
            if (hostBytes.length == 0 || hostBytes.length > 255) {
                throw new IOException("Target hostname too long for SOCKS5: " + targetHost);
            }
            req.write(0x03); // ATYP DOMAINNAME (remote DNS resolution on proxy)
            req.write(hostBytes.length);
            req.write(hostBytes);
        }
        req.write((targetPort >> 8) & 0xFF);
        req.write(targetPort & 0xFF);
        return req.toByteArray();
    }

    static byte[] parseIpv4Literal(String host) {
        if (host == null || host.isEmpty()) return null;
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) return null;
            for (int c = 0; c < p.length(); c++) {
                if (!Character.isDigit(p.charAt(c))) return null;
            }
            int val = Integer.parseInt(p);
            if (val < 0 || val > 255) return null;
            out[i] = (byte) val;
        }
        return out;
    }

    private static HostPort parseAuthority(String raw, int defaultPort) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        if (trimmed.startsWith("[")) {
            int closeIdx = trimmed.indexOf(']');
            if (closeIdx <= 1) return null;
            String host = trimmed.substring(1, closeIdx);
            int port = defaultPort;
            if (closeIdx + 1 < trimmed.length() && trimmed.charAt(closeIdx + 1) == ':') {
                port = Integer.parseInt(trimmed.substring(closeIdx + 2));
            }
            return new HostPort(host, port);
        }
        int colon = trimmed.lastIndexOf(':');
        if (colon > 0) {
            String host = trimmed.substring(0, colon);
            try {
                int port = Integer.parseInt(trimmed.substring(colon + 1));
                return new HostPort(host, port);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return new HostPort(trimmed, defaultPort);
    }

    private record HostPort(String host, int port) {}

    private record HeaderReadResult(String headerText, byte[] trailingBytes) {}

    private static HeaderReadResult readHttpHeader(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        byte[] chunk = new byte[1024];
        int endIndex = -1;
        while (buf.size() < MAX_HEADER_BYTES) {
            int read = in.read(chunk);
            if (read == -1) break;
            buf.write(chunk, 0, read);
            byte[] current = buf.toByteArray();
            endIndex = indexOfHeaderEnd(current);
            if (endIndex != -1) {
                String headerText = new String(current, 0, endIndex, StandardCharsets.ISO_8859_1);
                int bodyStart = endIndex + 4;
                byte[] trailing = new byte[current.length - bodyStart];
                System.arraycopy(current, bodyStart, trailing, 0, trailing.length);
                return new HeaderReadResult(headerText, trailing);
            }
        }
        return null;
    }

    private static int indexOfHeaderEnd(byte[] bytes) {
        for (int i = 0; i <= bytes.length - 4; i++) {
            if (bytes[i] == '\r' && bytes[i + 1] == '\n' && bytes[i + 2] == '\r' && bytes[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private void relayBidirectional(
            Socket client,
            InputStream clientIn,
            OutputStream clientOut,
            Socket upstream,
            InputStream upstreamIn,
            OutputStream upstreamOut
    ) {
        Thread upThread = new Thread(() -> {
            copyStream(clientIn, upstreamOut);
            closeQuietly(upstream);
            closeQuietly(client);
        }, "gibot-bridge-c2u");
        upThread.setDaemon(true);
        upThread.start();

        copyStream(upstreamIn, clientOut);
        closeQuietly(upstream);
        closeQuietly(client);
    }

    private static void copyStream(InputStream in, OutputStream out) {
        byte[] buf = new byte[16 * 1024];
        try {
            int read;
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private static void writeHttpError(OutputStream out, int code, String reason) throws IOException {
        String resp = "HTTP/1.1 " + code + " " + reason + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private void closeQuietly(Socket socket) {
        if (socket == null) return;
        activeSockets.remove(socket);
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            for (Socket s : activeSockets) {
                closeQuietly(s);
            }
        }
    }
}
