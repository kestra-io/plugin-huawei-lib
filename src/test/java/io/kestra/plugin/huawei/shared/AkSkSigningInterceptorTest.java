package io.kestra.plugin.huawei.shared;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AkSkSigningInterceptorTest {

    private static final String AK = "FAKEACCESSKEY0001";
    private static final String SK = "fakeSecretKey0001fakeSecretKey001";
    private static final String TOKEN = "gAAAAABmocked-security-token";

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

    private com.github.tomakehurst.wiremock.verification.LoggedRequest call(String securityToken, Request.Builder request) throws Exception {
        var client = new OkHttpClient.Builder().addInterceptor(new AkSkSigningInterceptor(AK, SK, securityToken)).build();
        try (var response = client.newCall(request.build()).execute()) {
            assertThat(response.code(), equalTo(200));
        } finally {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }
        return wireMock.getAllServeEvents().getFirst().getRequest();
    }

    private String url(String pathAndQuery) {
        return "http://localhost:" + wireMock.port() + pathAndQuery;
    }

    @Test
    void securityToken_isSignedAndSentOnTheWire() throws Exception {
        var sent = call(TOKEN, new Request.Builder().url(url("/v1/things")));

        assertThat(sent.getHeader("X-Security-Token"), equalTo(TOKEN));
        var authorization = sent.getHeader("Authorization");
        assertThat(authorization, containsString("SDK-HMAC-SHA256 Access=" + AK));
        assertThat(authorization, containsString("SignedHeaders="));
        var signedHeaders = authorization.substring(authorization.indexOf("SignedHeaders=") + "SignedHeaders=".length()).split(",")[0].trim();
        assertThat(signedHeaders, containsString("x-security-token"));
        assertThat(sent.getHeader("X-Sdk-Date"), org.hamcrest.Matchers.notNullValue());
    }

    @Test
    void withoutSecurityToken_noTokenHeaderIsSentOrSigned() throws Exception {
        var sent = call(null, new Request.Builder().url(url("/v1/things")));

        assertThat(sent.containsHeader("X-Security-Token"), equalTo(false));
        assertThat(sent.getHeader("Authorization"), not(containsString("x-security-token")));
    }

    @Test
    void blankSecurityToken_isTreatedAsAbsent() throws Exception {
        var sent = call("  ", new Request.Builder().url(url("/v1/things")));

        assertThat(sent.containsHeader("X-Security-Token"), equalTo(false));
    }

    @Test
    void requestWithoutBody_andWithReservedCharactersInQuery_isSignedAndSentOnce() throws Exception {
        // the caller encodes once (RFC 3986), the interceptor hands the decoded values to the signer
        var sent = call(TOKEN, new Request.Builder().url(url("/v1/a%20b/c?name=run%20*~%20%C3%A9%26%3D")));

        assertThat(sent.getHeader("Authorization"), containsString("Signature="));
        assertThat(sent.getUrl(), equalTo("/v1/a%20b/c?name=run%20*~%20%C3%A9%26%3D"));
    }

    @Test
    void postBody_isSentUntouchedAndSigned() throws Exception {
        var sent = call(TOKEN, new Request.Builder().url(url("/v1/things"))
            .post(RequestBody.create("{\"a\":1}", MediaType.get("application/json"))));

        assertThat(sent.getBodyAsString(), equalTo("{\"a\":1}"));
        assertThat(sent.getHeader("Content-Type"), containsString("application/json"));
        assertThat(sent.getHeader("Authorization"), containsString("Signature="));
    }

    @Test
    void blankKeys_areRejected() {
        assertThrows(IllegalArgumentException.class, () -> new AkSkSigningInterceptor(" ", SK, null));
        assertThrows(IllegalArgumentException.class, () -> new AkSkSigningInterceptor(AK, null, null));
    }
}
