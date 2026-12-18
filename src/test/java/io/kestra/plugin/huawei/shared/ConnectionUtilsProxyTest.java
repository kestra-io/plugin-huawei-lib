package io.kestra.plugin.huawei.shared;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.net.Proxy;
import java.util.Collections;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class ConnectionUtilsProxyTest {

    @Inject
    RunContextFactory runContextFactory;

    private static ProxyConfiguration.ProxyConfigurationBuilder http() {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("proxy.internal"))
            .port(Property.ofValue(3128));
    }

    private ConnectionUtils.HuaweiProxy resolve(ProxyConfiguration proxy) throws Exception {
        return ConnectionUtils.resolveProxy(runContextFactory.of(Collections.emptyMap()), proxy);
    }

    @Test
    void unsetProxy_meansNoProxy() throws Exception {
        assertThat(resolve(null), nullValue());
    }

    @Test
    void blankAddress_meansNoProxy() throws Exception {
        assertThat(resolve(http().address(Property.ofValue("  ")).build()), nullValue());
        assertThat(resolve(ProxyConfiguration.builder().build()), nullValue());
    }

    @Test
    void httpProxyWithCredentials_isResolved() throws Exception {
        var proxy = resolve(http()
            .username(Property.ofValue("user"))
            .password(Property.ofValue("pass"))
            .build());

        assertThat(proxy.host(), equalTo("proxy.internal"));
        assertThat(proxy.port(), equalTo(3128));
        assertThat(proxy.username(), equalTo("user"));
        assertThat(proxy.password(), equalTo("pass"));
    }

    @Test
    void httpProxyWithoutCredentials_isResolvedWithoutAuth() throws Exception {
        var proxy = resolve(http().build());

        assertThat(proxy.username(), nullValue());
        assertThat(proxy.password(), nullValue());
    }

    @Test
    void defaultDirectType_withAddress_isRejected() {
        var proxy = ProxyConfiguration.builder()
            .address(Property.ofValue("proxy.internal"))
            .port(Property.ofValue(3128))
            .build();

        var ex = assertThrows(IllegalArgumentException.class, () -> resolve(proxy));
        assertThat(ex.getMessage(), containsString("proxy.type to HTTP"));
        assertThat(ex.getMessage(), containsString("DIRECT"));
    }

    @Test
    void socksType_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class,
            () -> resolve(http().type(Property.ofValue(Proxy.Type.SOCKS)).build()));
        assertThat(ex.getMessage(), containsString("SOCKS"));
    }

    @Test
    void missingPort_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class,
            () -> resolve(http().port(null).build()));
        assertThat(ex.getMessage(), containsString("proxy.port"));
    }

    @Test
    void urlAsAddress_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class,
            () -> resolve(http().address(Property.ofValue("http://proxy.internal:3128")).build()));
        assertThat(ex.getMessage(), containsString("bare host"));
    }

    @Test
    void addressWithEmbeddedCredentials_isRejectedWithoutEchoingThePassword() {
        for (var address : new String[] {"http://user:leaky-pass-42@proxy.internal:3128", "user:leaky-pass-42@proxy.internal"}) {
            var ex = assertThrows(IllegalArgumentException.class,
                () -> resolve(http().address(Property.ofValue(address)).build()));
            assertThat(ex.getMessage(), containsString("bare host"));
            assertThat(ex.getMessage(), not(containsString("leaky-pass-42")));
            assertThat(ex.getMessage(), not(containsString("proxy.internal")));
        }
    }

    @Test
    void halfSetCredentials_areRejected() {
        var onlyUser = assertThrows(IllegalArgumentException.class,
            () -> resolve(http().username(Property.ofValue("user")).build()));
        assertThat(onlyUser.getMessage(), containsString("together"));

        var onlyPassword = assertThrows(IllegalArgumentException.class,
            () -> resolve(http().password(Property.ofValue("pass")).build()));
        assertThat(onlyPassword.getMessage(), containsString("together"));
    }

    @Test
    void toString_neverContainsThePassword() throws Exception {
        var proxy = resolve(http()
            .username(Property.ofValue("user"))
            .password(Property.ofValue("s3cr3t-pass"))
            .build());
        var config = new AbstractConnection.HuaweiClientConfig("ak", "sk", null, null, null, "eu-west-101", proxy);

        assertThat(proxy.toString(), not(containsString("s3cr3t-pass")));
        assertThat(config.toString(), not(containsString("s3cr3t-pass")));
        assertThat(config.toString(), containsString("proxy.internal"));
    }

    @Test
    void httpConfig_carriesProxyAndCredentials() throws Exception {
        var httpConfig = ConnectionUtils.httpConfig(resolve(http()
            .username(Property.ofValue("user"))
            .password(Property.ofValue("pass"))
            .build()));

        assertThat(httpConfig.getProxyHost(), equalTo("proxy.internal"));
        assertThat(httpConfig.getProxyPort(), equalTo(3128));
        assertThat(httpConfig.getProxyUsername(), equalTo("user"));
        assertThat(ConnectionUtils.httpConfig(null).getProxyHost(), nullValue());
    }

    @Test
    void huaweiProxy_rejectsAUsernameWithoutAPasswordAndViceVersa() {
        var noPassword = assertThrows(IllegalArgumentException.class,
            () -> new ConnectionUtils.HuaweiProxy("proxy.internal", 3128, "user", null));
        assertThat(noPassword.getMessage(), containsString("username and password"));
        assertThrows(IllegalArgumentException.class,
            () -> new ConnectionUtils.HuaweiProxy("proxy.internal", 3128, null, "s3cr3t-pass"));
        assertThat(new ConnectionUtils.HuaweiProxy("proxy.internal", 3128, null, null).username(), nullValue());
    }
}
