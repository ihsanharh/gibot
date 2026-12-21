package com.ihsanharh.gibot.nethernet.proxy;

import lombok.extern.log4j.Log4j2;
import org.cloudburstmc.netty.channel.nethernet.NetherNetConstants;
import org.cloudburstmc.netty.channel.nethernet.signaling.ClientInfo;
import org.cloudburstmc.netty.channel.nethernet.signaling.HttpSignalingSettings;
import org.cloudburstmc.netty.channel.nethernet.signaling.HttpSignalingSettings.Scheme;
import org.cloudburstmc.netty.channel.nethernet.signaling.IceServerInfo;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetClientSignaling;
import org.cloudburstmc.netty.channel.nethernet.signaling.PongData;

import javax.net.ssl.SSLException;
import java.net.Authenticator;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

/**
 * Self-contained proxied implementation of {@link NetherNetClientSignaling} that executes all
 * HTTP signaling probes ({@code GET /v1/join}) and SDP offer exchanges ({@code POST /v1/join/{id}})
 * strictly through the configured HTTP proxy / SOCKS5-HTTP bridge, and rewrites SDP answers through
 * {@link NetherNetSocks5Relay} when SOCKS5 UDP relaying is enabled.
 */
@Log4j2
public class ProxiedNetherNetClientSignaling implements NetherNetClientSignaling {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(12);
    private static final int REASON_LIMIT = 200;

    private final HttpSignalingSettings settings;
    private final HttpClient httpClient;
    private final NetherNetSocks5Relay relay;
    private final boolean closeRelayOnClose;
    private final String localNetworkId;

    private volatile boolean secure;
    private volatile InetSocketAddress address;
    private volatile String connectionId;
    private volatile SignalHandler handler;
    private volatile FailureHandler failure;
    private volatile boolean closed;

    public ProxiedNetherNetClientSignaling(
            HttpSignalingSettings settings,
            ProxySelector proxySelector,
            Authenticator proxyAuthenticator,
            NetherNetSocks5Relay relay
    ) {
        this(settings, proxySelector, proxyAuthenticator, relay, false);
    }

    public ProxiedNetherNetClientSignaling(
            HttpSignalingSettings settings,
            ProxySelector proxySelector,
            Authenticator proxyAuthenticator,
            NetherNetSocks5Relay relay,
            boolean closeRelayOnClose
    ) {
        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
        System.setProperty("jdk.http.auth.proxying.disabledSchemes", "");

        this.settings = Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(proxySelector, "proxySelector");
        this.relay = relay;
        this.closeRelayOnClose = closeRelayOnClose;
        this.localNetworkId = Long.toUnsignedString(ThreadLocalRandom.current().nextLong());

        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(proxySelector);
        if (proxyAuthenticator != null) {
            builder.authenticator(proxyAuthenticator);
        }
        if (settings.sslContext() != null) {
            builder.sslContext(settings.sslContext());
        }
        this.httpClient = builder.build();
    }

    @Override
    public boolean usesTrickleIce() {
        return false;
    }

    @Override
    public CompletableFuture<List<IceServerInfo>> connect(SocketAddress remoteAddress) {
        if (this.closed) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "This signaling already served a connection, create one per connection"));
        }
        if (!(remoteAddress instanceof InetSocketAddress endpoint)) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("HTTP signaling needs an InetSocketAddress, not " + remoteAddress));
        }
        this.address = endpoint;
        if (this.settings.scheme() != Scheme.AUTO) {
            this.secure = this.settings.scheme() == Scheme.HTTPS;
            return CompletableFuture.completedFuture(this.settings.iceServers());
        }

        String query = buildQuery(this.settings.clientInfo(), this.localNetworkId);
        return get(endpoint, true, query).handle((resp, error) -> {
            if (error == null) {
                validateProbeResponse(endpoint, resp, Scheme.HTTPS, null);
                this.secure = true;
                return CompletableFuture.completedFuture(this.settings.iceServers());
            }
            Throwable cause = unwrap(error);
            if (!(cause instanceof SSLException)) {
                throw refused(endpoint + " could not be reached via proxy: " + describe(cause));
            }
            return get(endpoint, false, query).thenApply(fallback -> {
                validateProbeResponse(endpoint, fallback, Scheme.HTTP, cause);
                this.secure = false;
                return this.settings.iceServers();
            });
        }).thenCompose(Function.identity());
    }

    @Override
    public void sendSignal(String targetNetworkId, String data) {
        // HTTP signaling transmits the full SDP offer via sendDescription
    }

    @Override
    public void sendDescription(String targetNetworkId, String offer) {
        if (this.closed) {
            return;
        }
        URI join = URI.create(baseUrl(this.address, this.secure) + "/v1/join/" + this.localNetworkId);
        HttpRequest request = HttpRequest.newBuilder(join)
                .timeout(HTTP_TIMEOUT)
                .header("Content-Type", "application/sdp")
                .header("Accept", "application/sdp")
                .POST(HttpRequest.BodyPublishers.ofString(offer))
                .build();

        this.httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete(this::onAnswer);
    }

    private void onAnswer(HttpResponse<String> response, Throwable error) {
        if (this.closed) {
            return;
        }
        if (error != null) {
            fail("could not reach the signaling endpoint via proxy: " + describe(unwrap(error)));
            return;
        }
        if (response.statusCode() / 100 != 2) {
            fail(status(response) + reason(response.body()));
            return;
        }

        String answer = response.body();
        if (answer == null || !answer.startsWith("v=")) {
            fail(status(response) + " without an SDP answer" + reason(answer));
            return;
        }

        String finalAnswer = relay != null ? relay.rewriteSdpAnswer(answer) : answer;
        SignalHandler target = this.handler;
        if (target != null) {
            target.onSignal(NetherNetConstants.buildSignalConnectResponse(this.connectionId, finalAnswer));
        }
    }

    private CompletableFuture<HttpResponse<String>> get(InetSocketAddress address, boolean secure, String query) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl(address, secure) + "/v1/join" + query))
                .timeout(HTTP_TIMEOUT)
                .header("Accept", "application/json")
                .GET()
                .build();
        return this.httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void validateProbeResponse(
            InetSocketAddress address,
            HttpResponse<String> response,
            Scheme scheme,
            Throwable httpsFailure
    ) {
        int code = response.statusCode();
        if (code / 100 == 2) {
            String body = response.body();
            if (body == null || body.isBlank()) {
                return;
            }
            try {
                PongData.fromJson(body);
                return;
            } catch (IllegalArgumentException e) {
                throw refused(address + " answered the probe with something other than a NetherNet status");
            }
        }
        if (code == 404) {
            throw refused(address + " does not serve NetherNet (HTTP 404)");
        }
        if (code == 426) {
            throw refused(address + " requires TLS"
                    + (httpsFailure == null ? "" : ", and HTTPS failed: " + describe(httpsFailure)));
        }
        throw refused(address + " answered HTTP " + code + " to the probe" + reason(response.body()));
    }

    private static String buildQuery(ClientInfo info, String networkId) {
        StringJoiner query = new StringJoiner("&", "?", "").setEmptyValue("");
        if (info != null) {
            query.add("version=" + URLEncoder.encode(info.version(), StandardCharsets.UTF_8));
            query.add("protocol=" + info.protocol());
            query.add("platform=" + info.platform());
        }
        if (networkId != null) {
            query.add("id=" + URLEncoder.encode(networkId, StandardCharsets.UTF_8));
        }
        return query.toString();
    }

    private static String baseUrl(InetSocketAddress address, boolean secure) {
        String host = secure || address.isUnresolved()
                ? address.getHostString()
                : address.getAddress().getHostAddress();
        return (secure ? "https://" : "http://")
                + (host.indexOf(':') >= 0 ? "[" + host + "]" : host)
                + ":" + address.getPort();
    }

    private void fail(String reason) {
        log.debug("Proxied signaling to {} failed: {}", this.address, reason);
        FailureHandler target = this.failure;
        if (target != null) {
            target.onFailure(reason);
        }
    }

    private static CompletionException refused(String message) {
        return new CompletionException(new ConnectException(message));
    }

    private static Throwable unwrap(Throwable error) {
        return error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    }

    private static String describe(Throwable cause) {
        if (cause instanceof HttpConnectTimeoutException) {
            return "connect timed out";
        }
        if (cause instanceof HttpTimeoutException) {
            return "no response within " + HTTP_TIMEOUT.toSeconds() + " s";
        }
        if (cause instanceof ConnectException) {
            return "connection refused";
        }
        if (cause instanceof SSLException) {
            return "TLS failed, " + cause.getMessage();
        }
        return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    }

    private static String status(HttpResponse<?> response) {
        int code = response.statusCode();
        return "HTTP " + code + (code == 426 ? " (TLS required)" : "");
    }

    private static String reason(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder(": ");
        for (int i = 0; i < body.length() && out.length() < REASON_LIMIT; i++) {
            char c = body.charAt(i);
            out.append(c >= ' ' && c <= '~' ? c : ' ');
        }
        return out.toString().stripTrailing();
    }

    @Override
    public void setSignalHandler(String connectionId, SignalHandler handler) {
        this.connectionId = connectionId;
        this.handler = handler;
    }

    @Override
    public void removeSignalHandler(String connectionId) {
        if (connectionId.equals(this.connectionId)) {
            this.handler = null;
        }
    }

    @Override
    public void setFailureHandler(FailureHandler handler) {
        this.failure = handler;
    }

    @Override
    public String getLocalNetworkId() {
        return this.localNetworkId;
    }

    @Override
    public boolean isActive() {
        return !this.closed;
    }

    @Override
    public void close() {
        this.closed = true;
        if (this.closeRelayOnClose && this.relay != null) {
            this.relay.close();
        }
    }
}
