package com.ihsanharh.gibot;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.nio.NioEventLoopGroup;
import lombok.extern.log4j.Log4j2;
import net.lenni0451.commons.httpclient.HttpClient;
import net.lenni0451.commons.httpclient.proxy.ProxyHandler;
import net.lenni0451.commons.httpclient.proxy.ProxyType;
import net.raphimc.minecraftauth.MinecraftAuth;
import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.netty.channel.nethernet.NetherNetChannelFactory;
import org.cloudburstmc.netty.channel.nethernet.config.NetherChannelOption;
import org.cloudburstmc.netty.channel.nethernet.signaling.ClientInfo;
import org.cloudburstmc.netty.channel.nethernet.signaling.HttpSignalingSettings;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetHTTPClientSignaling;
import org.cloudburstmc.netty.util.nethernet.NetherNetLogging;
import org.cloudburstmc.netty.util.nethernet.OperatorIdentity;
import org.cloudburstmc.protocol.bedrock.BedrockClientSession;
import org.cloudburstmc.protocol.bedrock.BedrockPeer;
import org.cloudburstmc.protocol.bedrock.codec.BedrockCodec;
import org.cloudburstmc.protocol.bedrock.codec.BedrockCodecHelper;
import org.cloudburstmc.protocol.bedrock.codec.BedrockPacketSerializer;
import org.cloudburstmc.protocol.bedrock.codec.v2225.Bedrock_v2225;
import org.cloudburstmc.protocol.bedrock.codec.v776.serializer.ItemComponentSerializer_v776;
import org.cloudburstmc.protocol.bedrock.data.definitions.BlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleItemDefinition;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemVersion;
import org.cloudburstmc.protocol.common.SimpleDefinitionRegistry;
import com.ihsanharh.gibot.nethernet.initializer.NetherNetBedrockChannelInitializer;
import org.cloudburstmc.protocol.bedrock.packet.ItemComponentPacket;
import org.cloudburstmc.protocol.bedrock.packet.RequestNetworkSettingsPacket;
import org.cloudburstmc.protocol.common.util.VarInts;
import tel.schich.libdatachannel.PeerConnectionConfiguration;

import com.ihsanharh.gibot.nethernet.proxy.NetherNetSocks5Relay;
import com.ihsanharh.gibot.nethernet.proxy.ProxiedNetherNetClientSignaling;
import com.ihsanharh.gibot.nethernet.proxy.Socks5HttpConnectBridge;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetClientSignaling;

import com.google.gson.JsonObject;
import java.net.Authenticator;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.security.KeyPair;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Log4j2
public class GiBot {
    /**
     * Custom serializer for ItemComponentPacket supporting up to 10,000 item definitions in Bedrock 1.26.
     */
    public static class FixedItemComponentSerializer implements BedrockPacketSerializer<ItemComponentPacket> {
        public static final FixedItemComponentSerializer INSTANCE = new FixedItemComponentSerializer();

        @Override
        public void serialize(ByteBuf buffer, BedrockCodecHelper helper, ItemComponentPacket packet) {
            ItemComponentSerializer_v776.INSTANCE.serialize(buffer, helper, packet);
        }

        @Override
        public void deserialize(ByteBuf buffer, BedrockCodecHelper helper, ItemComponentPacket packet) {
            helper.readArray(buffer, packet.getItems(), (buf, packetHelper) -> {
                String name = packetHelper.readString(buf);
                short itemId = buf.readShortLE();
                boolean componentBased = buf.readBoolean();
                int version = VarInts.readInt(buf);
                NbtMap data = packetHelper.readTag(buf, NbtMap.class);
                return new SimpleItemDefinition(name, itemId, ItemVersion.from(version), componentBased, data);
            }, 10000);
        }
    }

    public static final BedrockCodecHelper HELPER = Bedrock_v2225.CODEC.createHelper();
    public static final BedrockCodec CODEC = Bedrock_v2225.CODEC
            .toBuilder()
            .updateSerializer(ItemComponentPacket.class, FixedItemComponentSerializer.INSTANCE)
            .helper(() -> HELPER)
            .build();

    public enum BotMode {
        FETCH,
        TOKENS,
        GIFT,
        LOGIN
    }

    public static class CliOptions {
        public boolean verbose = false;
        public boolean jsonOutput = false;
        public String proxyArg = null;
        public String categoryArg = null;
        public Integer maxTokensArg = null;
        public String authPath = "auth.json";
        public String[] cleanArgs = new String[0];
    }

    public static CliOptions parseCliArgs(String[] args) {
        CliOptions opts = new CliOptions();
        java.util.List<String> cleanArgsList = new java.util.ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.equalsIgnoreCase("-v") || arg.equalsIgnoreCase("--verbose")) {
                opts.verbose = true;
            } else if (arg.equalsIgnoreCase("-j") || arg.equalsIgnoreCase("--json")) {
                opts.jsonOutput = true;
            } else if ((arg.equalsIgnoreCase("-p") || arg.equalsIgnoreCase("--proxy")) && i + 1 < args.length) {
                opts.proxyArg = args[++i];
            } else if (arg.toLowerCase().startsWith("--proxy=")) {
                opts.proxyArg = arg.substring("--proxy=".length());
            } else if ((arg.equalsIgnoreCase("-c") || arg.equalsIgnoreCase("--category")) && i + 1 < args.length) {
                opts.categoryArg = args[++i];
            } else if (arg.toLowerCase().startsWith("--category=")) {
                opts.categoryArg = arg.substring("--category=".length());
            } else if (arg.toLowerCase().startsWith("-c=")) {
                opts.categoryArg = arg.substring("-c=".length());
            } else if ((arg.equalsIgnoreCase("-m") || arg.equalsIgnoreCase("--max-tokens")) && i + 1 < args.length) {
                try {
                    opts.maxTokensArg = Integer.parseInt(args[++i]);
                } catch (NumberFormatException ignored) {}
            } else if (arg.toLowerCase().startsWith("--max-tokens=")) {
                try {
                    opts.maxTokensArg = Integer.parseInt(arg.substring("--max-tokens=".length()));
                } catch (NumberFormatException ignored) {}
            } else if (arg.toLowerCase().startsWith("-m=")) {
                try {
                    opts.maxTokensArg = Integer.parseInt(arg.substring("-m=".length()));
                } catch (NumberFormatException ignored) {}
            } else if ((arg.equalsIgnoreCase("-a") || arg.equalsIgnoreCase("--auth")) && i + 1 < args.length) {
                opts.authPath = args[++i];
            } else if (arg.toLowerCase().startsWith("--auth=")) {
                opts.authPath = arg.substring("--auth=".length());
            } else if (arg.toLowerCase().startsWith("-a=")) {
                opts.authPath = arg.substring("-a=".length());
            } else {
                cleanArgsList.add(arg);
            }
        }
        opts.cleanArgs = cleanArgsList.toArray(new String[0]);
        return opts;
    }

    public record ParsedProxy(
            ProxyType proxyType,
            String scheme,
            String host,
            int port,
            String username,
            String password,
            String normalizedUrl
    ) {
        public boolean isSocks() {
            return proxyType == ProxyType.SOCKS5 || proxyType == ProxyType.SOCKS4;
        }

        public String maskedSummary() {
            String auth = username != null ? (username + (password != null ? ":***@" : "@")) : "";
            return scheme + "://" + auth + host + ":" + port;
        }
    }

    public static ParsedProxy parseProxyUrl(String proxyUrl) {
        if (proxyUrl == null || proxyUrl.isBlank()) {
            return null;
        }
        try {
            String normalized = proxyUrl.trim();
            if (!normalized.contains("://")) {
                normalized = "socks5://" + normalized;
            }
            URI uri = URI.create(normalized);
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase() : "socks5";
            ProxyType proxyType;
            if (scheme.equals("http") || scheme.equals("https")) {
                proxyType = ProxyType.HTTP;
            } else if (scheme.equals("socks4")) {
                proxyType = ProxyType.SOCKS4;
            } else if (scheme.startsWith("socks")) {
                proxyType = ProxyType.SOCKS5;
            } else {
                throw new IllegalArgumentException("Unsupported proxy scheme: " + scheme);
            }

            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                throw new IllegalArgumentException("Proxy host cannot be empty in " + proxyUrl);
            }
            int port = uri.getPort();
            if (port == -1) {
                port = proxyType == ProxyType.HTTP ? 8080 : 1080;
            }

            String username = null;
            String password = null;
            String userInfo = uri.getRawUserInfo();
            if (userInfo != null && !userInfo.isEmpty()) {
                String[] parts = userInfo.split(":", 2);
                username = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
                if (parts.length > 1) {
                    password = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
                }
            }

            return new ParsedProxy(proxyType, scheme, host, port, username, password, normalized);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to parse proxy URL '{}': {}", proxyUrl, e.getMessage());
            throw new IllegalArgumentException("Invalid proxy URL: " + proxyUrl, e);
        }
    }

    public static void configureHttpProxy(HttpClient httpClient, String proxyUrl) {
        ParsedProxy parsed = parseProxyUrl(proxyUrl);
        if (parsed == null) {
            return;
        }
        configureHttpProxy(httpClient, parsed, null);
    }

    public static void configureHttpProxy(HttpClient httpClient, ParsedProxy parsed, Socks5HttpConnectBridge socks5Bridge) {
        if (parsed == null) {
            return;
        }
        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
        System.setProperty("jdk.http.auth.proxying.disabledSchemes", "");

        if (parsed.proxyType() == ProxyType.HTTP) {
            ProxyHandler proxyHandler = new ProxyHandler(
                    ProxyType.HTTP,
                    parsed.host(),
                    parsed.port(),
                    parsed.username(),
                    parsed.password()
            );
            httpClient.setProxyHandler(proxyHandler);
            log.info("Configured HTTP proxy for Microsoft Auth: {}", parsed.maskedSummary());
        } else if (socks5Bridge != null) {
            ProxyHandler proxyHandler = new ProxyHandler(
                    ProxyType.HTTP,
                    "127.0.0.1",
                    socks5Bridge.getLocalPort()
            );
            httpClient.setProxyHandler(proxyHandler);
            log.info("Configured HTTP->SOCKS5 bridge (127.0.0.1:{}) for Microsoft Auth via {}",
                    socks5Bridge.getLocalPort(), parsed.maskedSummary());
        } else {
            throw new IllegalStateException("SOCKS proxy requires an active Socks5HttpConnectBridge for Microsoft Auth");
        }
    }

    public static void main(String[] args) {
        CliOptions opts = parseCliArgs(args);
        boolean verbose = opts.verbose;
        boolean jsonOutput = opts.jsonOutput;
        String proxyArg = opts.proxyArg;
        String categoryArg = opts.categoryArg;
        Integer maxTokensArg = opts.maxTokensArg;
        String authPathArg = opts.authPath != null && !opts.authPath.isBlank() ? opts.authPath.trim() : "auth.json";
        String[] cleanArgs = opts.cleanArgs;

        if (verbose) {
            org.apache.logging.log4j.core.config.Configurator.setRootLevel(org.apache.logging.log4j.Level.INFO);
            org.apache.logging.log4j.core.config.Configurator.setAllLevels("com.ihsanharh.gibot", org.apache.logging.log4j.Level.DEBUG);
        } else {
            org.apache.logging.log4j.core.config.Configurator.setRootLevel(org.apache.logging.log4j.Level.WARN);
            org.apache.logging.log4j.core.config.Configurator.setAllLevels("com.ihsanharh.gibot", org.apache.logging.log4j.Level.INFO);
        }
        org.apache.logging.log4j.core.config.Configurator.setAllLevels("org.cloudburstmc", org.apache.logging.log4j.Level.ERROR);
        org.apache.logging.log4j.core.config.Configurator.setAllLevels("io.netty", org.apache.logging.log4j.Level.ERROR);
        org.apache.logging.log4j.core.config.Configurator.setAllLevels("tel.schich.libdatachannel", org.apache.logging.log4j.Level.ERROR);
        try {
            NetherNetLogging.setNativeLogLevel("ERROR");
        } catch (Throwable ignored) {}

        if (cleanArgs.length == 0 || cleanArgs[0].equals("--help") || cleanArgs[0].equals("-h")) {
            System.out.println("Usage:");
            System.out.println("  ./gibot login                                  -> Authenticate a Microsoft account via device code");
            System.out.println("  ./gibot tokens                                 -> Quick fetch token balances (general & costume)");
            System.out.println("  ./gibot fetch                                  -> Fetch store items & token balance");
            System.out.println("  ./gibot fetch [item]                           -> Fetch specific item token cost & image");
            System.out.println("  ./gibot gift [username] [item]                 -> Gift an item to a player");
            System.out.println("  ./gibot gift [username] [item] -c [category]   -> Gift an item directly inside a category");
            System.out.println("Options:");
            System.out.println("  -a, --auth <path>              -> Auth cache JSON path (default: auth.json)");
            System.out.println("  -c, --category <name>          -> Target subcategory (e.g. 'Regular Costume', 'Hats')");
            System.out.println("  -p, --proxy <url>              -> HTTP or SOCKS5 proxy URL");
            System.out.println("  -j, --json                     -> Output in machine-readable JSON format");
            System.out.println("  -v, --verbose                  -> Show full connection & debug logs");
            return;
        }

        BotMode mode;
        String recipient = null;
        String targetItem = null;

        if (cleanArgs[0].equalsIgnoreCase("login")) {
            mode = BotMode.LOGIN;
        } else if (cleanArgs[0].equalsIgnoreCase("gift")) {
            mode = BotMode.GIFT;
            if (cleanArgs.length < 3) {
                if (jsonOutput) {
                    System.out.println("{\"status\":\"error\",\"message\":\"Missing arguments for gift! Usage: gift [username] [item] [-c category]\"}");
                } else {
                    System.out.println("Failed: Missing arguments for gift! Usage: ./gibot gift [username] [item] [-c category]");
                }
                System.exit(1);
                return;
            }
            recipient = cleanArgs[1];
            StringBuilder sb = new StringBuilder();
            for (int i = 2; i < cleanArgs.length; i++) {
                if (i > 2) sb.append(" ");
                sb.append(cleanArgs[i]);
            }
            targetItem = sb.toString().trim();
        } else if (cleanArgs[0].equalsIgnoreCase("tokens") || cleanArgs[0].equalsIgnoreCase("balance")) {
            mode = BotMode.TOKENS;
        } else if (cleanArgs[0].equalsIgnoreCase("fetch")) {
            if (cleanArgs.length > 1 && (cleanArgs[1].equalsIgnoreCase("--tokens-only") || cleanArgs[1].equalsIgnoreCase("-t"))) {
                mode = BotMode.TOKENS;
            } else {
                mode = BotMode.FETCH;
                if (cleanArgs.length > 1) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 1; i < cleanArgs.length; i++) {
                        if (i > 1) sb.append(" ");
                        sb.append(cleanArgs[i]);
                    }
                    targetItem = sb.toString().trim();
                }
            }
        } else {
            if (jsonOutput) {
                System.out.println("{\"status\":\"error\",\"message\":\"Unknown command '" + cleanArgs[0] + "'. Usage: login, tokens, fetch, gift [username] [item] [-c category]\"}");
            } else {
                System.out.println("Failed: Unknown command '" + cleanArgs[0] + "'. Usage: login, tokens, fetch, gift [username] [item] [-c category]");
            }
            System.exit(1);
            return;
        }

        if (mode == BotMode.LOGIN) {
            Socks5HttpConnectBridge loginBridge = null;
            try {
                HttpClient httpClient = MinecraftAuth.createHttpClient();
                if (proxyArg != null && !proxyArg.isBlank()) {
                    ParsedProxy parsedProxy = parseProxyUrl(proxyArg);
                    if (parsedProxy.isSocks()) {
                        loginBridge = Socks5HttpConnectBridge.create(parsedProxy.normalizedUrl());
                    }
                    configureHttpProxy(httpClient, parsedProxy, loginBridge);
                }
                Account account = Account.getOrAuthenticate(httpClient, CODEC.getMinecraftVersion(), Paths.get(authPathArg), jsonOutput);
                if (jsonOutput) {
                    JsonObject doneObj = new JsonObject();
                    doneObj.addProperty("status", "ok");
                    doneObj.addProperty("event", "login_complete");
                    doneObj.addProperty("gamertag", account.getDisplayName());
                    doneObj.addProperty("authPath", authPathArg);
                    System.out.println(doneObj.toString());
                    System.out.flush();
                } else {
                    System.out.println("Login complete! Gamertag: " + account.getDisplayName() + " -> " + authPathArg);
                }
                return;
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : "Login error";
                if (jsonOutput) {
                    JsonObject errObj = new JsonObject();
                    errObj.addProperty("status", "error");
                    errObj.addProperty("message", msg);
                    System.out.println(errObj.toString());
                    System.out.flush();
                } else {
                    System.out.println("Failed: " + msg);
                }
                log.error("Fatal login error in GiBot", e);
                System.exit(1);
                return;
            } finally {
                if (loginBridge != null) {
                    loginBridge.close();
                }
            }
        }

        String host = "geo.hivebedrock.network";
        int port = 19132;

        CatalogManager catalogManager = new CatalogManager();
        catalogManager.setJsonOutput(jsonOutput);

        log.info("Connecting to {}:{} (Minecraft {})", host, port, CODEC.getMinecraftVersion());
        log.info("Mode: {}", mode);
        if (mode == BotMode.GIFT) {
            String catInfo = categoryArg != null && !categoryArg.isBlank() ? " (Category: \"" + categoryArg + "\")" : "";
            log.info("Action: Gift \"{}\"{} -> Player \"{}\"", targetItem, catInfo, recipient);
        } else if (targetItem != null && !targetItem.isBlank()) {
            log.info("Target Item: \"{}\"", targetItem);
        }

        final BotMode finalMode = mode;
        final String finalRecipient = recipient;
        final String finalTargetItem = targetItem;
        final String finalTargetCategory = categoryArg != null && !categoryArg.isBlank() ? categoryArg.trim() : null;
        final boolean finalJsonOutput = jsonOutput;
        final Integer finalMaxTokens = maxTokensArg;
        NetherNetSocks5Relay socks5Relay = null;
        Socks5HttpConnectBridge socks5Bridge = null;

        try {
            HttpClient httpClient = MinecraftAuth.createHttpClient();
            PeerConnectionConfiguration peerConfig = PeerConnectionConfiguration.DEFAULT;
            ParsedProxy parsedProxy = (proxyArg != null && !proxyArg.isBlank()) ? parseProxyUrl(proxyArg) : null;
            if (parsedProxy != null) {
                if (parsedProxy.isSocks()) {
                    try {
                        socks5Bridge = Socks5HttpConnectBridge.create(parsedProxy.normalizedUrl());
                        socks5Relay = NetherNetSocks5Relay.create(parsedProxy.normalizedUrl());
                        socks5Relay.setTargetServerAddress(InetSocketAddress.createUnresolved(host, port));
                        peerConfig = peerConfig
                                .withBindAddress(InetAddress.getLoopbackAddress())
                                .withIceServers(List.of());
                        log.info("Initialized NetherNet SOCKS5 UDP relay on 127.0.0.1:{} (WebRTC ICE bound to loopback)",
                                socks5Relay.getLocalPort());
                    } catch (Exception e) {
                        log.error("Failed to initialize SOCKS5 proxy bridges for '{}': {}", parsedProxy.maskedSummary(), e.getMessage());
                        throw new RuntimeException("SOCKS5 proxy initialization failed: " + e.getMessage(), e);
                    }
                    configureHttpProxy(httpClient, parsedProxy, socks5Bridge);
                } else {
                    configureHttpProxy(httpClient, parsedProxy, null);
                    try {
                        peerConfig = peerConfig.withProxyServer(URI.create(parsedProxy.normalizedUrl()));
                        log.info("Configured NetherNet native WebRTC proxy: {}", parsedProxy.maskedSummary());
                    } catch (Exception e) {
                        log.warn("Failed to set native proxy URI for NetherNet: {}", e.getMessage());
                    }
                }
            }
            Account account = Account.getOrAuthenticate(httpClient, CODEC.getMinecraftVersion(), Paths.get(authPathArg), jsonOutput);

            InetSocketAddress targetAddress = parsedProxy != null
                    ? InetSocketAddress.createUnresolved(host, port)
                    : new InetSocketAddress(host, port);
            NioEventLoopGroup eventLoopGroup = new NioEventLoopGroup();

            ClientInfo clientInfo = new ClientInfo(CODEC.getMinecraftVersion(), CODEC.getProtocolVersion(), 8);
            HttpSignalingSettings signalingSettings = HttpSignalingSettings.DEFAULT.withClientInfo(clientInfo);

            KeyPair sessionKeyPair = account.getAuthManager().getSessionKeyPair();
            String multiplayerToken = account.getAuthManager().getMinecraftMultiplayerToken().getCached().getToken();
            OperatorIdentity clientIdentity = OperatorIdentity.fromToken(
                    sessionKeyPair,
                    multiplayerToken,
                    "https://authorization.franchise.minecraft-services.net/"
            );

            final NetherNetSocks5Relay finalRelay = socks5Relay;
            final Socks5HttpConnectBridge finalBridge = socks5Bridge;
            final ParsedProxy finalParsedProxy = parsedProxy;
            Supplier<NetherNetClientSignaling> signalingSupplier = () -> {
                if (finalBridge != null) {
                    ProxySelector bridgeSelector = ProxySelector.of(new InetSocketAddress("127.0.0.1", finalBridge.getLocalPort()));
                    return new ProxiedNetherNetClientSignaling(signalingSettings, bridgeSelector, null, finalRelay);
                }
                if (finalParsedProxy != null) {
                    ProxySelector httpSelector = ProxySelector.of(new InetSocketAddress(finalParsedProxy.host(), finalParsedProxy.port()));
                    Authenticator auth = null;
                    if (finalParsedProxy.username() != null) {
                        String u = finalParsedProxy.username();
                        char[] p = (finalParsedProxy.password() != null ? finalParsedProxy.password() : "").toCharArray();
                        auth = new Authenticator() {
                            @Override
                            protected PasswordAuthentication getPasswordAuthentication() {
                                return new PasswordAuthentication(u, p);
                            }
                        };
                    }
                    return new ProxiedNetherNetClientSignaling(signalingSettings, httpSelector, auth, null);
                }
                return new NetherNetHTTPClientSignaling(signalingSettings);
            };

            Bootstrap bootstrap = new Bootstrap()
                    .group(eventLoopGroup)
                    .channelFactory(NetherNetChannelFactory.client(signalingSupplier))
                    .option(NetherChannelOption.NETHER_PEER_CONNECTION_CONFIG, peerConfig)
                    .option(NetherChannelOption.NETHER_CLIENT_IDENTITY, clientIdentity)
                    .option(NetherChannelOption.NETHER_CLIENT_HANDSHAKE_TIMEOUT_MS, 25000)
                    .option(NetherChannelOption.NETHER_CLIENT_MAX_HANDSHAKE_ATTEMPTS, 3)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 30000)
                    .handler(new NetherNetBedrockChannelInitializer<BedrockClientSession>() {
                        @Override
                        protected BedrockClientSession createSession0(BedrockPeer peer, int subClientId) {
                            return new BedrockClientSession(peer, subClientId);
                        }

                        @Override
                        protected void initSession(BedrockClientSession session) {
                            session.setCodec(CODEC);
                            session.getPeer().getCodecHelper().setBlockDefinitions(SimpleDefinitionRegistry.<BlockDefinition>builder().build());
                            BotPacketHandler handler = new BotPacketHandler(
                                    session, account, targetAddress, catalogManager,
                                    finalMode, finalRecipient, finalTargetItem, finalTargetCategory, finalJsonOutput,
                                    finalMaxTokens
                            );
                            session.setPacketHandler(handler);

                            // Catch and suppress non-fatal pipeline exceptions
                            session.getPeer().getChannel().pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    log.debug("Suppressed non-fatal pipeline exception: {}", cause.getMessage());
                                }
                            });

                            RequestNetworkSettingsPacket packet = new RequestNetworkSettingsPacket();
                            packet.setProtocolVersion(CODEC.getProtocolVersion());
                            session.sendPacketImmediately(packet);
                            log.info("Initiated NetherNet session. Sent RequestNetworkSettingsPacket (Protocol: {}).", CODEC.getProtocolVersion());
                        }
                    });

            log.info("Connecting via NetherNet (WebRTC)...");
            ChannelFuture future = bootstrap.connect(targetAddress).sync();
            Channel channel = future.channel();

            ScheduledExecutorService processWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "GiBot-ProcessWatchdog");
                t.setDaemon(true);
                return t;
            });
            processWatchdog.schedule(() -> {
                log.error("Process execution deadline reached (185s limit). Forcing shutdown.");
                if (finalJsonOutput) {
                    System.out.println("{\"status\":\"error\",\"message\":\"GiBot process reached maximum 3 minute execution limit\"}");
                } else {
                    System.out.println("Failed: GiBot process reached maximum 3 minute execution limit");
                }
                System.exit(1);
            }, 185, TimeUnit.SECONDS);

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    processWatchdog.shutdownNow();
                    if (finalRelay != null) {
                        finalRelay.close();
                    }
                    if (finalBridge != null) {
                        finalBridge.close();
                    }
                    channel.close().sync();
                    eventLoopGroup.shutdownGracefully().sync();
                } catch (Exception ignored) {
                }
            }));

            // Block and wait until the task is complete and session disconnects
            channel.closeFuture().sync();
            processWatchdog.shutdownNow();
            if (socks5Relay != null) {
                socks5Relay.close();
            }
            if (socks5Bridge != null) {
                socks5Bridge.close();
            }
            log.info("Session closed. GiBot job complete.");
            eventLoopGroup.shutdownGracefully().sync();
        } catch (Exception e) {
            if (finalJsonOutput) {
                System.out.println("{\"status\":\"error\",\"message\":\"" + (e.getMessage() != null ? e.getMessage() : "Fatal connection error") + "\"}");
            } else {
                System.out.println("Failed: " + (e.getMessage() != null ? e.getMessage() : "Fatal connection error"));
            }
            log.error("Fatal error in GiBot", e);
            if (socks5Relay != null) {
                socks5Relay.close();
            }
            if (socks5Bridge != null) {
                socks5Bridge.close();
            }
            System.exit(1);
        } finally {
            if (socks5Relay != null) {
                socks5Relay.close();
            }
            if (socks5Bridge != null) {
                socks5Bridge.close();
            }
        }
    }
}
