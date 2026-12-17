package io.kestra.plugin.huawei.shared;

import io.kestra.plugin.huawei.shared.ConnectionUtils.HuaweiProxy;
import jakarta.annotation.Nullable;
import okhttp3.Authenticator;
import okhttp3.Credentials;
import okhttp3.OkHttpClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;

/**
 * HTTP proxy wiring for OkHttp clients that talk to Huawei Cloud outside the SDK (hand-signed calls, the
 * Kubernetes client used for CCI, ...).
 *
 * <p>It configures an <em>existing</em> {@link OkHttpClient.Builder}, so a caller that starts from another
 * client's builder (for instance {@code apiClient.getHttpClient().newBuilder()}) keeps its own settings.
 *
 * <p>On a proxy host with several addresses OkHttp throws the first route's failure and only suppresses the
 * others, which would hide the message that names {@code proxy.username} and {@code proxy.password}.
 * {@link #configure} therefore installs an interceptor that surfaces it as a {@link ProxyChallengeException},
 * so callers need no extra handling; {@link #findChallenge} stays available for code that catches a failure
 * from a client it did not configure through this class.
 */
public final class OkHttpProxy {

    /** What OkHttp puts in the fake 407 it hands the authenticator before a CONNECT. */
    private static final String PREEMPTIVE_CHALLENGE = "OkHttp-Preemptive";

    private OkHttpProxy() {
    }

    /**
     * Applies the proxy to {@code builder}; does nothing when {@code proxy} is {@code null}. It sets:
     * <ul>
     *   <li>the proxy with an <em>unresolved</em> address: OkHttp then resolves the host itself and falls back
     *       to its other addresses when one is down. A credential rejected on one route ends up as a suppressed
     *       exception of the first route's failure, which {@link #findChallenge} digs out;</li>
     *   <li>no redirect following: OkHttp copies {@code Proxy-Authorization} onto the follow-up request, so an
     *       {@code http://} target redirecting to {@code https://} would receive the proxy password;</li>
     *   <li>the {@link #proxyAuthenticator proxy authenticator}, installed even without credentials so a proxy
     *       that demands a login is reported as such instead of as OkHttp's generic
     *       "Failed to authenticate with proxy";</li>
     *   <li>an outermost application interceptor (index 0) that rethrows the {@link ProxyChallengeException}
     *       found by {@link #findChallenge} when a call fails, so every call made through the client reports the
     *       proxy error without a single send point in the caller.</li>
     * </ul>
     */
    public static OkHttpClient.Builder configure(OkHttpClient.Builder builder, @Nullable HuaweiProxy proxy) {
        if (proxy == null) {
            return builder;
        }
        builder.interceptors().add(0, chain -> {
            try {
                return chain.proceed(chain.request());
            } catch (IOException e) {
                var challenge = findChallenge(e);
                throw challenge != null ? challenge : e;
            }
        });
        return builder
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(proxy.host(), proxy.port())))
            .proxyAuthenticator(proxyAuthenticator(proxy));
    }

    /**
     * Answers proxy challenges only. On an HTTPS target, OkHttp also routes a 407 sent by the <em>target</em>
     * inside the established TLS tunnel here; answering it would hand the proxy credentials to the target.
     * A second challenge on the same request means the credentials were rejected: failing from the
     * authenticator is what surfaces on a CONNECT, where returning {@code null} would only produce
     * OkHttp's generic "Failed to authenticate with proxy" and no 407 response ever reaches the caller.
     * Without a username there is nothing to answer with: OkHttp's preemptive call is ignored, and a real
     * challenge fails with a "requires authentication" hint.
     */
    public static Authenticator proxyAuthenticator(HuaweiProxy proxy) {
        var credentials = proxy.username() == null ? null
            : Credentials.basic(proxy.username(), proxy.password(), StandardCharsets.UTF_8);
        return (route, response) -> {
            var request = response.request();
            if (request.isHttps() && !"CONNECT".equals(request.method())) {
                return null;
            }
            if (credentials == null) {
                if (PREEMPTIVE_CHALLENGE.equals(response.header("Proxy-Authenticate"))) {
                    return null;
                }
                throw new ProxyChallengeException(challengeMessage(proxy));
            }
            if (request.header("Proxy-Authorization") != null) {
                throw new ProxyChallengeException(challengeMessage(proxy));
            }
            return request.newBuilder().header("Proxy-Authorization", credentials).build();
        };
    }

    /**
     * Finds the proxy's 407 among the causes and suppressed exceptions of {@code t}, or {@code null} when the
     * failure is something else.
     */
    @Nullable
    public static ProxyChallengeException findChallenge(@Nullable Throwable t) {
        for (var current = t; current != null; current = current.getCause()) {
            if (current instanceof ProxyChallengeException r) {
                return r;
            }
            for (var suppressed : current.getSuppressed()) {
                var found = findChallenge(suppressed);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** Single source for the 407 wording; never carries the password. */
    public static String challengeMessage(HuaweiProxy proxy) {
        return proxy.username() == null
            ? "HTTP proxy " + proxy.address() + " requires authentication (HTTP 407) — " +
                "set proxy.username and proxy.password"
            : "HTTP proxy " + proxy.address() + " rejected the proxy credentials (HTTP 407) — " +
                "check proxy.username and proxy.password";
    }
}
