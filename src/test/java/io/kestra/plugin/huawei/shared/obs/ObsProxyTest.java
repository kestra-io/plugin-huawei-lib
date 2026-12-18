package io.kestra.plugin.huawei.shared.obs;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.kestra.plugin.huawei.shared.AbstractConnection.HuaweiClientConfig;
import io.kestra.plugin.huawei.shared.ConnectionUtils.HuaweiProxy;
import io.kestra.plugin.huawei.shared.TestProxy;
import io.kestra.plugin.huawei.shared.obs.models.ObsObject;
import com.obs.services.ObsClient;
import com.obs.services.exception.ObsException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** WireMock plays OBS, and the authenticated loopback proxy sits in front of it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ObsProxyTest {

    private static final String BUCKET = "proxy-bucket";

    private WireMockServer wireMock;

    @BeforeAll
    void startWireMock() {
        wireMock = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        wireMock.start();
    }

    @BeforeEach
    void resetStubs() {
        wireMock.resetAll();
        wireMock.stubFor(get(urlPathEqualTo("/" + BUCKET))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/xml")
                .withBody("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                      <Name>proxy-bucket</Name><Prefix></Prefix><Marker></Marker><MaxKeys>1000</MaxKeys>
                      <IsTruncated>false</IsTruncated>
                      <Contents><Key>a.csv</Key><LastModified>2024-01-01T00:00:00.000Z</LastModified>
                        <ETag>"abc"</ETag><Size>3</Size><StorageClass>STANDARD</StorageClass></Contents>
                    </ListBucketResult>
                    """)));
    }

    @AfterAll
    void stopWireMock() {
        wireMock.stop();
    }

    private HuaweiClientConfig config(HuaweiProxy proxy) {
        return new HuaweiClientConfig("FAKEACCESSKEY0001", "fakeSecretKey0001fakeSecretKey001", null, null, null, null, proxy);
    }

    private List<ObsObject> list(HuaweiProxy proxy) throws Exception {
        var objects = new ArrayList<ObsObject>();
        try (var obs = ObsService.buildClient(config(proxy), "http://localhost:" + wireMock.port(), true, AuthType.V2, null)) {
            ObsService.list(obs, BUCKET, null, null, null, null, null, objects::add);
        }
        return objects;
    }

    @Test
    void buildClientAndList_throughAuthenticatedProxy_succeed() throws Exception {
        try (var proxy = new TestProxy()) {
            var objects = list(new HuaweiProxy("localhost", proxy.port(), TestProxy.USERNAME, TestProxy.PASSWORD));

            assertThat(objects, hasSize(1));
            assertThat(objects.getFirst().getKey(), equalTo("a.csv"));
            assertThat(proxy.accepted(), hasItem(startsWith("GET http://localhost:" + wireMock.port() + "/" + BUCKET)));
        }
    }

    // Falsifiable on both sides: a client wired for a proxy would be the proxy-aware subclass, and would fail to
    // reach WireMock directly since no proxy runs here.
    @Test
    void list_withoutProxy_usesPlainClientAndReachesObsDirectly() throws Exception {
        try (var obs = ObsService.buildClient(config(null), "http://localhost:" + wireMock.port(), true, AuthType.V2, null)) {
            assertThat(obs.getClass(), equalTo(ObsClient.class));
        }

        assertThat(list(null), hasSize(1));
        assertThat(wireMock.getAllServeEvents(), hasSize(1));
        assertThat(wireMock.getAllServeEvents().getFirst().getRequest().containsHeader("Proxy-Authorization"), equalTo(false));
    }

    @Test
    void list_withWrongProxyCredentials_failsOnFirstRejectionNamingTheProxyCredentials() throws Exception {
        try (var proxy = new TestProxy()) {
            var wrong = new HuaweiProxy("localhost", proxy.port(), TestProxy.USERNAME, "wrong");

            var failure = assertThrows(ObsException.class, () -> list(wrong));

            assertThat(rootMessages(failure), hasItem(containsString(
                "HTTP proxy localhost:" + proxy.port() + " rejected the proxy credentials (HTTP 407)")));
            assertThat(rootMessages(failure), hasItem(containsString("proxy.username and proxy.password")));
            assertThat(String.valueOf(failure), not(containsString("wrong")));
            assertThat(proxy.rejections(), hasSize(2));
            assertThat(proxy.accepted(), empty());
            assertThat(wireMock.getAllServeEvents(), empty());
        }
    }

    @Test
    void list_withProxyRequiringAuthButNoUsername_failsNamingTheProxyCredentials() throws Exception {
        try (var proxy = new TestProxy()) {
            var failure = assertThrows(ObsException.class, () -> list(new HuaweiProxy("localhost", proxy.port(), null, null)));

            assertThat(rootMessages(failure), hasItem(containsString(
                "HTTP proxy localhost:" + proxy.port() + " requires authentication (HTTP 407)")));
            assertThat(proxy.accepted(), empty());
            assertThat(wireMock.getAllServeEvents(), empty());
        }
    }

    private static List<String> rootMessages(Throwable t) {
        var messages = new ArrayList<String>();
        for (var current = t; current != null; current = current.getCause()) {
            messages.add(String.valueOf(current.getMessage()));
        }
        return messages;
    }
}
