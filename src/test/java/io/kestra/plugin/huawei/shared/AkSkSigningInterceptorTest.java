package io.kestra.plugin.huawei.shared;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.huaweicloud.sdk.core.auth.AKSKSigner;
import com.huaweicloud.sdk.core.auth.BasicCredentials;
import com.huaweicloud.sdk.core.http.HttpMethod;
import com.huaweicloud.sdk.core.http.HttpRequest;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.BufferedSink;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AkSkSigningInterceptorTest {

    private static final String AK = "FAKEACCESSKEY0001";
    private static final String SK = "fakeSecretKey0001fakeSecretKey001";
    private static final String TOKEN = "gAAAAABmocked-security-token";
    private static final String RESERVED = "*!'():@,;=$ ~";

    private WireMockServer wireMock;

    @BeforeAll
    void start() {
        wireMock = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        wireMock.start();
    }

    @BeforeEach
    void reset() {
        wireMock.resetAll();
        wireMock.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));
    }

    @AfterAll
    void stop() {
        wireMock.stop();
    }

    private LoggedRequest call(String securityToken, Request.Builder request) throws Exception {
        var client = new OkHttpClient.Builder().addInterceptor(new AkSkSigningInterceptor(AK, SK, securityToken)).build();
        try (var response = client.newCall(request.build()).execute()) {
            assertThat(response.code(), equalTo(200));
        } finally {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }
        return wireMock.getAllServeEvents().getFirst().getRequest();
    }

    private HttpUrl.Builder url(String path) {
        return HttpUrl.get("http://localhost:" + wireMock.port()).newBuilder().addPathSegments(path);
    }

    /**
     * Recomputes the signature from what the server received (path and query decoded from the wire URL, body bytes,
     * the sent {@code X-Sdk-Date}, which the signer reuses) and compares it to the received
     * {@code Authorization}. It only matches when what was signed is what was sent.
     */
    private void assertSignatureMatchesWhatWasReceived(LoggedRequest sent, String securityToken) {
        var wire = sent.getUrl();
        var queryIdx = wire.indexOf('?');
        var path = queryIdx < 0 ? wire : wire.substring(0, queryIdx);

        var builder = HttpRequest.newBuilder()
            .withEndpoint("http://localhost:" + wireMock.port())
            .withPath(decode(path))
            .withMethod(HttpMethod.valueOf(sent.getMethod().getName()));
        if (queryIdx >= 0) {
            var params = new LinkedHashMap<String, List<String>>();
            for (var pair : wire.substring(queryIdx + 1).split("&")) {
                var eq = pair.indexOf('=');
                params.computeIfAbsent(decode(pair.substring(0, eq)), k -> new ArrayList<>()).add(decode(pair.substring(eq + 1)));
            }
            params.forEach(builder::addQueryParam);
        }
        if (sent.getBody().length > 0) {
            builder.withBody(new ByteArrayInputStream(sent.getBody()));
        }
        builder.addHeader("X-Sdk-Date", sent.getHeader("X-Sdk-Date"));
        if (securityToken != null) {
            builder.addHeader("X-Security-Token", securityToken);
        }

        var expected = AKSKSigner.getInstance().sign(builder.build(), new BasicCredentials().withAk(AK).withSk(SK));

        assertThat(sent.getHeader("Authorization"), equalTo(expected.get("Authorization")));
    }

    private static String decode(String s) {
        return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    @Test
    void securityToken_isSignedAndSentOnTheWire() throws Exception {
        var sent = call(TOKEN, new Request.Builder().url(url("v1/things").build()));

        assertThat(sent.getHeader("X-Security-Token"), equalTo(TOKEN));
        var authorization = sent.getHeader("Authorization");
        assertThat(authorization, containsString("SDK-HMAC-SHA256 Access=" + AK));
        var signedHeaders = authorization.substring(authorization.indexOf("SignedHeaders=") + "SignedHeaders=".length()).split(",")[0].trim();
        assertThat(signedHeaders, containsString("x-security-token"));
        assertThat(sent.getHeader("X-Sdk-Date"), notNullValue());
        assertSignatureMatchesWhatWasReceived(sent, TOKEN);
    }

    @Test
    void withoutSecurityToken_noTokenHeaderIsSentOrSigned() throws Exception {
        var sent = call(null, new Request.Builder().url(url("v1/things").build()));

        assertThat(sent.containsHeader("X-Security-Token"), equalTo(false));
        assertThat(sent.getHeader("Authorization"), not(containsString("x-security-token")));
        assertSignatureMatchesWhatWasReceived(sent, null);
    }

    @Test
    void blankSecurityToken_isTreatedAsAbsent() throws Exception {
        var sent = call("  ", new Request.Builder().url(url("v1/things").build()));

        assertThat(sent.containsHeader("X-Security-Token"), equalTo(false));
        assertSignatureMatchesWhatWasReceived(sent, null);
    }

    @Test
    void getWithoutBody_isSignedOverWhatIsSent() throws Exception {
        var sent = call(TOKEN, new Request.Builder().url(url("v1/things").addQueryParameter("name", "run").build()));

        assertThat(sent.getUrl(), equalTo("/v1/things?name=run"));
        assertSignatureMatchesWhatWasReceived(sent, TOKEN);
    }

    // A value-less parameter goes out as "flag=", which is how it is signed.
    @Test
    void valuelessQueryParameter_isSentAsEmptyValueAndSigned() throws Exception {
        var sent = call(TOKEN, new Request.Builder().url(HttpUrl.get("http://localhost:" + wireMock.port() + "/v1/things?flag&x=1")));

        assertThat(sent.getUrl(), equalTo("/v1/things?flag=&x=1"));
        assertSignatureMatchesWhatWasReceived(sent, TOKEN);
    }

    @Test
    void postBody_isSentUntouchedAndSignedOverWhatIsSent() throws Exception {
        var sent = call(TOKEN, new Request.Builder().url(url("v1/things").build())
            .post(RequestBody.create("{\"a\":1}", MediaType.get("application/json"))));

        assertThat(sent.getBodyAsString(), equalTo("{\"a\":1}"));
        assertThat(sent.getHeader("Content-Type"), containsString("application/json"));
        assertSignatureMatchesWhatWasReceived(sent, TOKEN);
    }

    // OkHttp keeps several of these characters literal; the interceptor must rewrite them the way the signer
    // encodes them, otherwise the gateway answers APIGW.0301.
    @Test
    void reservedCharactersInPathAndQuery_areEncodedOnceAndAsTheSignerDoes() throws Exception {
        var sent = call(TOKEN, new Request.Builder().url(url("v1/a b*c")
            .addQueryParameter("name", "run " + RESERVED)
            .addQueryParameter("name", "again")
            .addQueryParameter("other", "é&")
            .build()));

        assertThat(sent.getUrl(), equalTo("/v1/a%20b%2Ac?name=run%20%2A%21%27%28%29%3A%40%2C%3B%3D%24%20~&name=again&other=%C3%A9%26"));
        assertSignatureMatchesWhatWasReceived(sent, TOKEN);
    }

    @Test
    void reservedCharactersInPost_areSignedOverWhatIsSent() throws Exception {
        var sent = call(TOKEN, new Request.Builder()
            .url(url("v1/things").addQueryParameter("q", RESERVED).build())
            .post(RequestBody.create("{}", MediaType.get("application/json"))));

        assertThat(sent.getUrl(), equalTo("/v1/things?q=%2A%21%27%28%29%3A%40%2C%3B%3D%24%20~"));
        assertSignatureMatchesWhatWasReceived(sent, TOKEN);
    }

    // Signing over decoded text would hash U+FFFD replacements instead of the bytes that are sent.
    @Test
    void nonUtf8Body_isSignedOverItsBytes() throws Exception {
        var bytes = new byte[] {(byte) 0x80, (byte) 0xFF, 0x00, (byte) 0xC3};
        var sent = call(TOKEN, new Request.Builder().url(url("v1/things").build())
            .post(RequestBody.create(bytes, MediaType.get("application/octet-stream"))));

        assertThat(sent.getBody(), equalTo(bytes));
        assertThat(sent.getHeader("Content-Type"), containsString("application/octet-stream"));
        assertSignatureMatchesWhatWasReceived(sent, TOKEN);
    }

    @Test
    void oneShotBody_isWrittenOnceAndSentWhole() throws Exception {
        var payload = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        var writes = new AtomicInteger();
        var oneShot = new RequestBody() {
            @Override
            public MediaType contentType() {
                return MediaType.get("application/json");
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                if (writes.incrementAndGet() > 1) {
                    throw new IOException("written twice");
                }
                sink.write(payload);
            }

            @Override
            public boolean isOneShot() {
                return true;
            }
        };

        var sent = call(TOKEN, new Request.Builder().url(url("v1/things").build()).post(oneShot));

        assertThat(writes.get(), equalTo(1));
        assertThat(sent.getBody(), equalTo(payload));
        assertSignatureMatchesWhatWasReceived(sent, TOKEN);
    }

    // The signer joins decoded segments with "/" and cannot carry "?" or "#" in a path: refuse rather than sign
    // a different resource than the one sent.
    @Test
    void pathSegmentWithASeparator_isRejected() {
        var client = new OkHttpClient.Builder().addInterceptor(new AkSkSigningInterceptor(AK, SK, TOKEN)).build();
        try {
            for (var segment : List.of("a/b", "a?b", "a#b")) {
                var request = new Request.Builder().url(url("v1").addPathSegment(segment).build()).build();

                var e = assertThrows(IllegalArgumentException.class, () -> client.newCall(request).execute());

                assertThat(e.getMessage(), containsString("path"));
            }
            assertThat(wireMock.getAllServeEvents().size(), equalTo(0));
        } finally {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }
    }

    @Test
    void blankKeys_areRejected() {
        assertThrows(IllegalArgumentException.class, () -> new AkSkSigningInterceptor(" ", SK, null));
        assertThrows(IllegalArgumentException.class, () -> new AkSkSigningInterceptor(AK, null, null));
    }
}
