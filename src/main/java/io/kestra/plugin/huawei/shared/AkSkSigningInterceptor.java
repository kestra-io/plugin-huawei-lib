package io.kestra.plugin.huawei.shared;

import com.huaweicloud.sdk.core.auth.AKSKSigner;
import com.huaweicloud.sdk.core.auth.BasicCredentials;
import com.huaweicloud.sdk.core.http.HttpMethod;
import com.huaweicloud.sdk.core.http.HttpRequest;
import jakarta.annotation.Nullable;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Response;
import okio.Buffer;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * OkHttp interceptor that signs each outgoing request with Huawei Cloud AK/SK ({@code SDK-HMAC-SHA256}).
 *
 * <p>The SDK request is rebuilt from the OkHttp request (method, path, query, body, content type), so what
 * is signed is what is sent. Path segments and query values are handed to the signer decoded: it
 * percent-encodes them itself, once, the same way OkHttp encodes the URL it puts on the wire.
 *
 * <p>When a security token is set (STS credentials), {@code X-Security-Token} is added to the request
 * <em>before</em> signing, so it is part of {@code SignedHeaders}, and it is added back to the wire request:
 * {@link AKSKSigner#sign} signs over that header but does not return it. Without a token, no such header is sent.
 */
public final class AkSkSigningInterceptor implements Interceptor {

    public static final String SECURITY_TOKEN_HEADER = "X-Security-Token";

    // Managed by the transport: the signer lists them only for the canonical request computation.
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
        "connection", "content-length", "expect", "host", "transfer-encoding", "upgrade", "via"
    );

    private final String accessKeyId;
    private final String secretAccessKey;
    @Nullable
    private final String securityToken;

    public AkSkSigningInterceptor(String accessKeyId, String secretAccessKey, @Nullable String securityToken) {
        if (accessKeyId == null || accessKeyId.isBlank() || secretAccessKey == null || secretAccessKey.isBlank()) {
            throw new IllegalArgumentException("AK/SK signing requires both accessKeyId and secretAccessKey");
        }
        this.accessKeyId = accessKeyId;
        this.secretAccessKey = secretAccessKey;
        this.securityToken = securityToken == null || securityToken.isBlank() ? null : securityToken;
    }

    public AkSkSigningInterceptor(AbstractConnection.HuaweiClientConfig config) {
        this(config.accessKeyId(), config.secretAccessKey(), config.securityToken());
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        var request = chain.request();
        var url = request.url();

        var sdk = HttpRequest.newBuilder()
            .withEndpoint(endpoint(url))
            .withPath(rawPath(url))
            .withMethod(HttpMethod.valueOf(request.method()));

        for (var name : url.queryParameterNames()) {
            sdk.addQueryParam(name, url.queryParameterValues(name).stream().map(v -> v == null ? "" : v).toList());
        }

        var body = request.body();
        if (body != null) {
            try (var buffer = new Buffer()) {
                body.writeTo(buffer);
                sdk.withBodyAsString(buffer.readUtf8());
            }
        }

        var contentType = request.header("Content-Type");
        if (contentType == null && body != null && body.contentType() != null) {
            contentType = body.contentType().toString();
        }
        if (contentType != null) {
            sdk.withContentType(contentType);
        }

        if (securityToken != null) {
            sdk.addHeader(SECURITY_TOKEN_HEADER, securityToken);
        }

        var signed = AKSKSigner.getInstance().sign(
            sdk.build(),
            new BasicCredentials().withAk(accessKeyId).withSk(secretAccessKey)
        );

        var signedRequest = request.newBuilder();
        signed.forEach((name, value) -> {
            if (!RESTRICTED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                signedRequest.header(name, value);
            }
        });
        if (securityToken != null) {
            signedRequest.header(SECURITY_TOKEN_HEADER, securityToken);
        }
        return chain.proceed(signedRequest.build());
    }

    private static String endpoint(HttpUrl url) {
        var port = url.port() == HttpUrl.defaultPort(url.scheme()) ? "" : ":" + url.port();
        return url.scheme() + "://" + url.host() + port;
    }

    private static String rawPath(HttpUrl url) {
        List<String> segments = url.pathSegments();
        return "/" + String.join("/", segments);
    }
}
