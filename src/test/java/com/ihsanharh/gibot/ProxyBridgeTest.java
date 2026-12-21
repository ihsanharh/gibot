package com.ihsanharh.gibot;

import com.ihsanharh.gibot.nethernet.proxy.NetherNetSocks5Relay;
import com.ihsanharh.gibot.nethernet.proxy.ProxiedNetherNetClientSignaling;
import com.ihsanharh.gibot.nethernet.proxy.Socks5HttpConnectBridge;
import com.sun.net.httpserver.HttpServer;
import net.lenni0451.commons.httpclient.HttpClient;
import net.lenni0451.commons.httpclient.HttpResponse;
import net.lenni0451.commons.httpclient.proxy.ProxyType;
import net.raphimc.minecraftauth.MinecraftAuth;
import org.cloudburstmc.netty.channel.nethernet.NetherNetConstants;
import org.cloudburstmc.netty.channel.nethernet.signaling.ClientInfo;
import org.cloudburstmc.netty.channel.nethernet.signaling.HttpSignalingSettings;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetSignaling;
import org.junit.jupiter.api.Test;
import tel.schich.libdatachannel.PeerConnection;
import tel.schich.libdatachannel.PeerConnectionConfiguration;
import tel.schich.libdatachannel.GatheringState;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

public class ProxyBridgeTest {

    static class MockSocks5Server implements AutoCloseable {
        final ServerSocket serverSocket;
        final int port;
        final String expectedUser;
        final String expectedPass;
        final int rewriteTargetPort;
        final List<String> requestedHosts = Collections.synchronizedList(new ArrayList<>());
        final List<Integer> requestedAtyps = Collections.synchronizedList(new ArrayList<>());
        final List<String> verifiedUsers = Collections.synchronizedList(new ArrayList<>());
        private final AtomicBoolean closed = new AtomicBoolean(false);

        MockSocks5Server(String expectedUser, String expectedPass, int rewriteTargetPort) throws IOException {
            this.expectedUser = expectedUser;
            this.expectedPass = expectedPass;
            this.rewriteTargetPort = rewriteTargetPort;
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            this.port = this.serverSocket.getLocalPort();

            Thread t = new Thread(() -> {
                while (!closed.get()) {
                    try {
                        Socket s = serverSocket.accept();
                        Thread conn = new Thread(() -> handle(s));
                        conn.setDaemon(true);
                        conn.start();
                    } catch (IOException ignored) {
                    }
                }
            }, "mock-socks5-accept");
            t.setDaemon(true);
            t.start();
        }

        private void handle(Socket client) {
            Socket target = null;
            try {
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();

                byte[] greetHead = in.readNBytes(2);
                if (greetHead.length < 2 || greetHead[0] != 0x05) return;
                int nMethods = greetHead[1] & 0xFF;
                in.readNBytes(nMethods);

                if (expectedUser != null) {
                    out.write(new byte[]{0x05, 0x02});
                    out.flush();

                    byte[] authHead = in.readNBytes(2);
                    int uLen = authHead[1] & 0xFF;
                    String user = new String(in.readNBytes(uLen), StandardCharsets.UTF_8);
                    int pLen = in.read();
                    String pass = new String(in.readNBytes(pLen), StandardCharsets.UTF_8);
                    verifiedUsers.add(user);

                    if (!expectedUser.equals(user) || !expectedPass.equals(pass)) {
                        out.write(new byte[]{0x01, 0x01});
                        out.flush();
                        return;
                    }
                    out.write(new byte[]{0x01, 0x00});
                    out.flush();
                } else {
                    out.write(new byte[]{0x05, 0x00});
                    out.flush();
                }

                byte[] reqHead = in.readNBytes(4);
                int atyp = reqHead[3] & 0xFF;
                requestedAtyps.add(atyp);
                String targetHost;
                if (atyp == 0x01) {
                    byte[] ip = in.readNBytes(4);
                    targetHost = InetAddress.getByAddress(ip).getHostAddress();
                } else if (atyp == 0x03) {
                    int len = in.read();
                    targetHost = new String(in.readNBytes(len), StandardCharsets.UTF_8);
                } else {
                    return;
                }
                byte[] portBytes = in.readNBytes(2);
                int targetPort = ((portBytes[0] & 0xFF) << 8) | (portBytes[1] & 0xFF);
                requestedHosts.add(targetHost + ":" + targetPort);

                // Route mock test hostnames to local HTTP test target on 127.0.0.1
                int destPort = rewriteTargetPort > 0 ? rewriteTargetPort : targetPort;
                target = new Socket(InetAddress.getLoopbackAddress(), destPort);

                out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0});
                out.flush();

                Socket finalTarget = target;
                Thread c2t = new Thread(() -> pipe(in, getOutQuiet(finalTarget)));
                c2t.setDaemon(true);
                c2t.start();
                pipe(target.getInputStream(), out);
            } catch (Exception ignored) {
            } finally {
                closeQuiet(target);
                closeQuiet(client);
            }
        }

        private static OutputStream getOutQuiet(Socket s) {
            try {
                return s.getOutputStream();
            } catch (IOException e) {
                return OutputStream.nullOutputStream();
            }
        }

        private static void pipe(InputStream in, OutputStream out) {
            byte[] buf = new byte[8192];
            try {
                int r;
                while ((r = in.read(buf)) != -1) {
                    out.write(buf, 0, r);
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        }

        private static void closeQuiet(Socket s) {
            if (s != null) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        }

        @Override
        public void close() throws IOException {
            closed.set(true);
            serverSocket.close();
        }
    }

    @Test
    void parseProxyUrlHandlesSchemesCredentialsAndBareHost() {
        GiBot.ParsedProxy socks = GiBot.parseProxyUrl("socks5://user%40a:p%3Ass@proxy.example.com:1080");
        assertNotNull(socks);
        assertEquals(ProxyType.SOCKS5, socks.proxyType());
        assertTrue(socks.isSocks());
        assertEquals("user@a", socks.username());
        assertEquals("p:ss", socks.password());
        assertEquals("proxy.example.com", socks.host());
        assertEquals(1080, socks.port());
        assertFalse(socks.maskedSummary().contains("p:ss"));

        GiBot.ParsedProxy http = GiBot.parseProxyUrl("http://admin:secret@10.0.0.2:8080");
        assertNotNull(http);
        assertEquals(ProxyType.HTTP, http.proxyType());
        assertFalse(http.isSocks());
        assertEquals(8080, http.port());

        GiBot.ParsedProxy bare = GiBot.parseProxyUrl("127.0.0.1:9050");
        assertNotNull(bare);
        assertEquals(ProxyType.SOCKS5, bare.proxyType());
        assertEquals(9050, bare.port());

        assertNull(GiBot.parseProxyUrl("   "));
        assertThrows(IllegalArgumentException.class, () -> GiBot.parseProxyUrl("ftp://proxy.example.com:21"));
    }

    @Test
    void routesMinecraftAuthHttpClientThroughSocks5HttpConnectBridgeWithRemoteDns() throws Exception {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int httpPort = httpServer.getAddress().getPort();
        httpServer.createContext("/oauth20_token", exchange -> {
            byte[] body = "{\"proxied\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        httpServer.start();

        try (MockSocks5Server mockSocks = new MockSocks5Server("zwushuser", "zwushpass", httpPort)) {
            String socksUrl = "socks5://zwushuser:zwushpass@127.0.0.1:" + mockSocks.port;
            GiBot.ParsedProxy parsed = GiBot.parseProxyUrl(socksUrl);

            try (Socks5HttpConnectBridge bridge = Socks5HttpConnectBridge.create(parsed.normalizedUrl())) {
                HttpClient authClient = MinecraftAuth.createHttpClient();
                GiBot.configureHttpProxy(authClient, parsed, bridge);

                // Unresolvable hostname proves DNS is NOT resolved locally and goes via ATYP=0x03 to SOCKS5
                HttpResponse resp = authClient.get("http://remote-msa.invalid:" + httpPort + "/oauth20_token").execute();
                assertEquals(200, resp.getStatusCode());
                assertTrue(resp.getContent().getAsString().contains("\"proxied\":true"));

                assertTrue(mockSocks.verifiedUsers.contains("zwushuser"));
                assertTrue(mockSocks.requestedAtyps.contains(0x03), "Expected ATYP=0x03 remote DNS");
                assertTrue(mockSocks.requestedHosts.contains("remote-msa.invalid:" + httpPort));
            }
        } finally {
            httpServer.stop(0);
        }
    }

    @Test
    void routesProxiedNetherNetClientSignalingAndSdpRewriteThroughSocks5Bridge() throws Exception {
        String fakeSdpAnswer = String.join("\r\n",
                "v=0",
                "o=- 1 1 IN IP4 198.51.100.42",
                "s=-",
                "c=IN IP4 198.51.100.42",
                "a=candidate:1 1 UDP 2130706431 198.51.100.42 19132 typ host",
                ""
        );

        HttpServer signalingServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int sigPort = signalingServer.getAddress().getPort();
        signalingServer.createContext("/v1/join", exchange -> {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                byte[] pong = "{\"dataVersion\":1,\"name\":\"Hive\",\"protocol\":800,\"version\":\"1.26.60\",\"players\":100,\"maxPlayers\":1000}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, pong.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(pong);
                }
            } else {
                exchange.getRequestBody().readAllBytes();
                byte[] ans = fakeSdpAnswer.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/sdp");
                exchange.sendResponseHeaders(200, ans.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(ans);
                }
            }
        });
        signalingServer.start();

        // Create a real local SOCKS5 UDP relay against our mock SOCKS5 TCP socket won't do UDP ASSOCIATE,
        // so test signaling with relay = null AND verify HTTP probe + SDP exchange go through SOCKS5 bridge.
        try (MockSocks5Server mockSocks = new MockSocks5Server("siguser", "sigpass", sigPort);
             Socks5HttpConnectBridge bridge = Socks5HttpConnectBridge.create(
                     "socks5://siguser:sigpass@127.0.0.1:" + mockSocks.port
             )) {
            HttpSignalingSettings settings = HttpSignalingSettings.DEFAULT
                    .withScheme(HttpSignalingSettings.Scheme.HTTP)
                    .withClientInfo(new ClientInfo("1.26.60", 800, 8));
            ProxySelector selector = ProxySelector.of(new InetSocketAddress("127.0.0.1", bridge.getLocalPort()));

            ProxiedNetherNetClientSignaling signaling = new ProxiedNetherNetClientSignaling(
                    settings,
                    selector,
                    null,
                    null
            );

            CompletableFuture<String> signalFuture = new CompletableFuture<>();
            signaling.setFailureHandler(reason -> signalFuture.completeExceptionally(new AssertionError(reason)));
            signaling.setSignalHandler("conn-1", signalFuture::complete);

            signaling.connect(InetSocketAddress.createUnresolved("geo.hivebedrock.invalid", sigPort))
                    .get(5, TimeUnit.SECONDS);
            signaling.sendDescription("discover", "v=0\r\ns=-\r\n");

            String deliveredSignal = signalFuture.get(5, TimeUnit.SECONDS);
            NetherNetConstants.Signal parsedSignal = NetherNetConstants.parseSignal(deliveredSignal);
            assertNotNull(parsedSignal);
            assertEquals(NetherNetConstants.RTC_NEGOTIATION_CONNECT_RESPONSE, parsedSignal.type());
            assertTrue(parsedSignal.payload().contains("198.51.100.42"));
            assertTrue(mockSocks.requestedHosts.contains("geo.hivebedrock.invalid:" + sigPort));
            assertTrue(mockSocks.requestedAtyps.contains(0x03));
            signaling.close();
        } finally {
            signalingServer.stop(0);
        }
    }

    @Test
    void libdatachannelLoopbackBindCheck() throws Exception {
        // Empirical check: see if PeerConnection gathers candidates when bound to 127.0.0.1
        org.cloudburstmc.netty.channel.nethernet.NetherNetNative.initialize();
        PeerConnectionConfiguration cfg = PeerConnectionConfiguration.DEFAULT
                .withBindAddress(InetAddress.getLoopbackAddress())
                .withIceServers(List.of());
        CompletableFuture<Boolean> gathered = new CompletableFuture<>();
        try (PeerConnection pc = PeerConnection.createPeer(cfg)) {
            pc.onGatheringStateChange.register((peer, state) -> {
                if (state == GatheringState.RTC_GATHERING_COMPLETE) {
                    gathered.complete(true);
                }
            });
            pc.createDataChannel("test");
            pc.setLocalDescription("offer");
            assertTrue(gathered.get(5, TimeUnit.SECONDS));
            String sdp = pc.localDescription();
            assertNotNull(sdp);
            assertTrue(sdp.contains("127.0.0.1"), "Expected loopback candidate only, got:\n" + sdp);
        }
    }
}
