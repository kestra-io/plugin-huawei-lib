package io.kestra.plugin.huawei.shared.obs;

import com.obs.services.ObsClient;
import com.obs.services.ObsConfiguration;
import com.obs.services.internal.ObsConstraint;
import io.kestra.plugin.huawei.shared.ConnectionUtils.HuaweiProxy;
import io.kestra.plugin.huawei.shared.OkHttpProxy;
import io.kestra.plugin.huawei.shared.ProxyChallengeException;
import okhttp3.Dispatcher;
import okhttp3.Dns;
import okhttp3.EventListener;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;

/**
 * {@link ObsClient} whose OkHttp client gets the same proxy handling as every other OkHttp path of this library.
 *
 * <p>The SDK offers no way to supply its authenticator or interceptors, and its own proxy authenticator re-sends
 * rejected credentials until OkHttp gives up ("Too many follow-up requests: 21"), which risks locking the proxy
 * account and never names {@code proxy.username}/{@code proxy.password}. The SDK builds its client from within the
 * super constructor, through this protected hook, so the proxy is read back from the SDK's own properties and
 * {@link OkHttpProxy#configure} is applied on top of the client it built. A proxy challenge also cancels the
 * call, the only thing that stops the SDK's own retries.
 */
final class ProxyAwareObsClient extends ObsClient {

    ProxyAwareObsClient(String accessKey, String secretKey, String securityToken, ObsConfiguration config) {
        super(accessKey, secretKey, securityToken, config);
    }

    ProxyAwareObsClient(String accessKey, String secretKey, ObsConfiguration config) {
        super(accessKey, secretKey, config);
    }

    @Override
    protected void initHttpClient(
        Dispatcher dispatcher,
        Dns dns,
        HostnameVerifier hostnameVerifier,
        EventListener.Factory eventListenerFactory,
        SSLContext sslContext
    ) {
        super.initHttpClient(dispatcher, dns, hostnameVerifier, eventListenerFactory, sslContext);
        if (!obsProperties.getBoolProperty(ObsConstraint.PROXY_ISABLE, false)) {
            return;
        }
        var username = obsProperties.getStringProperty(ObsConstraint.PROXY_UNAME, null);
        var hasUsername = username != null && !username.isBlank();
        var proxy = new HuaweiProxy(
            obsProperties.getStringProperty(ObsConstraint.PROXY_HOST, null),
            obsProperties.getIntProperty(ObsConstraint.PROXY_PORT, -1),
            hasUsername ? username : null,
            hasUsername ? obsProperties.getStringProperty(ObsConstraint.PROXY_PAWD, "") : null
        );
        var builder = OkHttpProxy.configure(httpClient.newBuilder(), proxy);
        // The SDK retries failed calls unless the call is canceled; retrying a rejected credential only hammers the proxy.
        builder.interceptors().addFirst(chain -> {
            try {
                return chain.proceed(chain.request());
            } catch (ProxyChallengeException e) {
                chain.call().cancel();
                throw e;
            }
        });
        httpClient = builder.build();
    }
}
