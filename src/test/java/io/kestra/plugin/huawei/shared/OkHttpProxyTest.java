package io.kestra.plugin.huawei.shared;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import io.kestra.plugin.huawei.shared.ConnectionUtils.HuaweiProxy;
import okhttp3.Credentials;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Proxy wiring on a plain {@link OkHttpClient.Builder}. Mirrors the cases the DataArts transport covers in
 * plugin-huawei, but against the lib's builder configuration and error extraction directly.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class OkHttpProxyTest {

    private static final String PATH = "/v2/test/resource";
    private static final String MULTI_ADDRESS_HOST = "multi-address-proxy.test";

    private WireMockServer wireMock;

    @BeforeAll
    void startWireMock() {
        wireMock = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort().dynamicHttpsPort());
        wireMock.start();
    }

    @BeforeEach
    void resetStubs() {
        wireMock.resetAll();
        wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @AfterAll
    void stopWireMock() {
        wireMock.stop();
    }

    /** What a caller does: configure its builder, run the call, then turn a proxy 407 into its own error. */
    private static Response send(HuaweiProxy proxy, Consumer<OkHttpClient.Builder> customizer, String url) throws IOException {
        var builder = new OkHttpClient.Builder().callTimeout(Duration.ofSeconds(30));
        OkHttpProxy.configure(builder, proxy);
        customizer.accept(builder);
        var client = builder.build();
        try {
            return client.newCall(new Request.Builder().url(url).build()).execute();
        } catch (IOException e) {
            var challenge = OkHttpProxy.findChallenge(e);
            if (challenge != null) {
                throw new IllegalStateException(challenge.getMessage());
            }
            throw e;
        } finally {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }
    }

    @Test
    void noProxy_leavesTheBuilderAlone() {
        var builder = new OkHttpClient.Builder();
        OkHttpProxy.configure(builder, null);
        var client = builder.build();

        assertThat(client.proxy(), nullValue());
        assertThat(client.followRedirects(), equalTo(true));
    }

    @Test
    void configure_onAnExistingBuilder_keepsItsOtherSettings() {
        var base = new OkHttpClient.Builder().readTimeout(Duration.ofSeconds(77)).build();

        var client = OkHttpProxy.configure(base.newBuilder(), new HuaweiProxy("proxy.local", 3128, "u", "p")).build();

        assertThat(client.readTimeoutMillis(), equalTo(77_000));
        assertThat(client.proxy().address().toString(), containsString("proxy.local"));
        assertThat(((InetSocketAddress) client.proxy().address()).isUnresolved(), equalTo(true));
        assertThat(client.followRedirects(), equalTo(false));
        assertThat(client.followSslRedirects(), equalTo(false));
    }

    @Test
    void authenticator_neverAnswersATargetChallengeInsideTheTlsTunnel() throws Exception {
        var authenticator = OkHttpProxy.proxyAuthenticator(new HuaweiProxy("proxy.local", 3128, "user", "secret"));
        var inner = new Request.Builder().url("https://example.com/x").build();

        assertThat(authenticator.authenticate(null, challenge(inner)), nullValue());
    }

    @Test
    void authenticator_answersConnectOnceThenFailsWithoutThePassword() throws Exception {
        var authenticator = OkHttpProxy.proxyAuthenticator(new HuaweiProxy("proxy.local", 3128, "user", "secret"));
        var connect = new Request.Builder().url("https://example.com/x").method("CONNECT", null).build();

        var retry = authenticator.authenticate(null, challenge(connect));
        assertThat(retry.header("Proxy-Authorization"), equalTo(Credentials.basic("user", "secret", StandardCharsets.UTF_8)));

        var ex = assertThrows(IOException.class, () -> authenticator.authenticate(null, challenge(retry)));
        assertThat(ex.getMessage(), containsString("proxy.local:3128"));
        assertThat(ex.getMessage(), not(containsString("secret")));
    }

    // A proxy host with several addresses, the first one down: the auth failure on the second route must not be
    // buried under the first route's connect error.
    @Test
    void multiAddressProxyHost_wrongCredentials_onHttps_reportTheProxyCredentialsHint() throws Exception {
        try (var proxy = new TestProxy()) {
            var huaweiProxy = new HuaweiProxy(MULTI_ADDRESS_HOST, proxy.port(), TestProxy.USERNAME, "wrong-pass-9999");

            var ex = assertThrows(IllegalStateException.class,
                () -> send(huaweiProxy, b -> b.dns(firstAddressDown()), "https://localhost:" + wireMock.httpsPort() + PATH));

            assertThat(ex.getMessage(), containsString(MULTI_ADDRESS_HOST + ":" + proxy.port()));
            assertThat(ex.getMessage(), containsString("proxy.username and proxy.password"));
            assertThat(ex.getMessage(), not(containsString("wrong-pass-9999")));
            assertThat(proxy.accepted(), empty());
        }
    }

    // Through configure() alone: the interceptor it installs surfaces the 407, the caller never calls findChallenge.
    @Test
    void multiAddressProxyHost_wrongCredentials_onHttps_configureAloneSurfacesTheHint() throws Exception {
        try (var proxy = new TestProxy()) {
            var builder = new OkHttpClient.Builder().dns(firstAddressDown());
            OkHttpProxy.configure(builder, new HuaweiProxy(MULTI_ADDRESS_HOST, proxy.port(), TestProxy.USERNAME, "wrong-pass-9999"));
            var client = builder.build();
            try {
                var call = client.newCall(new Request.Builder().url("https://localhost:" + wireMock.httpsPort() + PATH).build());

                var ex = assertThrows(ProxyChallengeException.class, call::execute);

                assertThat(ex.getMessage(), containsString(MULTI_ADDRESS_HOST + ":" + proxy.port()));
                assertThat(ex.getMessage(), containsString("proxy.username and proxy.password"));
                assertThat(ex.getMessage(), not(containsString("wrong-pass-9999")));
                assertThat(proxy.accepted(), empty());
            } finally {
                client.dispatcher().executorService().shutdown();
                client.connectionPool().evictAll();
            }
        }
    }

    @Test
    void multiAddressProxyHost_firstAddressDown_fallsBackToTheNextOne() throws Exception {
        try (var proxy = new TestProxy()) {
            var huaweiProxy = new HuaweiProxy(MULTI_ADDRESS_HOST, proxy.port(), TestProxy.USERNAME, TestProxy.PASSWORD);

            try (var response = send(huaweiProxy, b -> b.dns(firstAddressDown()), "http://localhost:" + wireMock.port() + PATH)) {
                assertThat(response.code(), equalTo(200));
            }
            assertThat(proxy.accepted(), hasItem(startsWith("GET http://localhost:" + wireMock.port() + PATH)));
        }
    }

    // A 3xx is returned as-is: OkHttp would otherwise copy Proxy-Authorization onto the redirected request.
    @Test
    void redirectToHttps_isNotFollowed_andNeverLeaksTheProxyPassword() throws Exception {
        wireMock.stubFor(get(urlPathEqualTo("/redirect")).willReturn(aResponse()
            .withStatus(302)
            .withHeader("Location", "https://localhost:" + wireMock.httpsPort() + "/leak")));
        try (var proxy = new TestProxy()) {
            var huaweiProxy = new HuaweiProxy("localhost", proxy.port(), TestProxy.USERNAME, TestProxy.PASSWORD);

            try (var response = send(huaweiProxy, OkHttpProxyTest::trustEverything, "http://localhost:" + wireMock.port() + "/redirect")) {
                assertThat(response.code(), equalTo(302));
            }
            assertThat(wireMock.findAll(RequestPatternBuilder.allRequests().withHeader("Proxy-Authorization", WireMock.matching(".+"))), empty());
            assertThat(wireMock.findAll(WireMock.getRequestedFor(urlPathEqualTo("/leak"))), empty());
        }
    }

    // The target's own 407 inside the TLS tunnel is not a proxy failure, and gets no proxy credentials.
    @Test
    void httpsTarget407_isReturnedAsAnOrdinaryResponse() throws Exception {
        wireMock.stubFor(get(urlPathEqualTo("/target-407")).willReturn(aResponse().withStatus(407)));
        try (var proxy = new TestProxy()) {
            var huaweiProxy = new HuaweiProxy("localhost", proxy.port(), TestProxy.USERNAME, TestProxy.PASSWORD);

            try (var response = send(huaweiProxy, OkHttpProxyTest::trustEverything, "https://localhost:" + wireMock.httpsPort() + "/target-407")) {
                assertThat(response.code(), equalTo(407));
            }
            assertThat(proxy.accepted(), hasItem("CONNECT localhost:" + wireMock.httpsPort()));
            assertThat(wireMock.findAll(RequestPatternBuilder.allRequests().withHeader("Proxy-Authorization", WireMock.matching(".+"))), empty());
        }
    }

    @Test
    void proxyRequiringAuth_withoutUsername_onHttp_saysAuthenticationIsRequired() throws Exception {
        try (var proxy = new TestProxy()) {
            var huaweiProxy = new HuaweiProxy("localhost", proxy.port(), null, null);

            var ex = assertThrows(IllegalStateException.class,
                () -> send(huaweiProxy, b -> { }, "http://localhost:" + wireMock.port() + PATH));

            assertThat(ex.getMessage(), containsString("localhost:" + proxy.port()));
            assertThat(ex.getMessage(), containsString("requires authentication"));
            assertThat(ex.getMessage(), containsString("proxy.username and proxy.password"));
            assertThat(proxy.accepted(), empty());
        }
    }

    @Test
    void proxyRequiringAuth_withoutUsername_onHttps_saysAuthenticationIsRequired() throws Exception {
        try (var proxy = new TestProxy()) {
            var huaweiProxy = new HuaweiProxy("localhost", proxy.port(), null, null);

            var ex = assertThrows(IllegalStateException.class,
                () -> send(huaweiProxy, b -> { }, "https://localhost:" + wireMock.httpsPort() + PATH));

            assertThat(ex.getMessage(), containsString("localhost:" + proxy.port()));
            assertThat(ex.getMessage(), containsString("requires authentication"));
            assertThat(proxy.accepted(), empty());
        }
    }

    @Test
    void findChallenge_ignoresUnrelatedFailures() {
        assertThat(OkHttpProxy.findChallenge(new IOException("boom", new IllegalStateException("nope"))), nullValue());
        assertThat(OkHttpProxy.findChallenge(null), nullValue());

        var outer = new IOException("outer");
        outer.addSuppressed(new IOException("inner", new ProxyChallengeException("407 here")));
        assertThat(OkHttpProxy.findChallenge(outer), notNullValue());
    }

    private static void trustEverything(OkHttpClient.Builder builder) {
        try {
            var trustManager = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            var context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{trustManager}, null);
            builder.sslSocketFactory(context.getSocketFactory(), trustManager).hostnameVerifier((host, session) -> true);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** ::1 refuses, or is unreachable without IPv6, quickly on Linux and macOS (TestProxy binds 127.0.0.1 only); 127.0.0.1 is the proxy. */
    private static Dns firstAddressDown() {
        return hostname -> {
            if (!MULTI_ADDRESS_HOST.equals(hostname)) {
                return Dns.SYSTEM.lookup(hostname);
            }
            try {
                return List.of(
                    InetAddress.getByAddress(hostname, new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}),
                    InetAddress.getByAddress(hostname, new byte[]{127, 0, 0, 1}));
            } catch (UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private static Response challenge(Request request) {
        return new Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(407)
            .message("Proxy Authentication Required")
            .build();
    }
}
