package io.kestra.plugin.huawei.shared;

import com.huaweicloud.sdk.core.auth.AKSKSigner;
import com.huaweicloud.sdk.core.auth.BasicCredentials;
import com.huaweicloud.sdk.core.http.HttpMethod;
import com.huaweicloud.sdk.core.http.HttpRequest;
import jakarta.annotation.Nullable;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.Buffer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * OkHttp interceptor that signs each outgoing request with Huawei Cloud AK/SK ({@code SDK-HMAC-SHA256}).
 *
 * <p>The SDK request is rebuilt from the OkHttp request (method, path, query, body bytes), so what
 * is signed is what is sent. A path segment holding an encoded {@code /}, {@code ?} or {@code #} is rejected with an
 * {@link IllegalArgumentException}, since the signer cannot express it. Path segments and query values are
 * handed to the signer decoded, and it
 * percent-encodes them with {@code SignUtils#urlEncode} ({@code *} becomes {@code %2A}, {@code !'():@,;=$} are
 * escaped, {@code ~} is not). OkHttp would keep some of those characters literal on the wire, so the outgoing
 * URL is rewritten with the very same encoding ({@link #encodeUriComponent}): the canonical request the signer
 * computed and the URL the gateway receives then agree, instead of failing with an opaque {@code APIGW.0301}.
 *
 * <p>It signs only the headers the SDK signer signs (host, date and the security token; the signer leaves out
 * {@code Content-Type}): it adds no other header to the signature, such as DataArts' {@code workspace}, and it
 * adds no default {@code Content-Type}. The caller sets the content type (header or body media type); it is sent
 * as is and plays no part in the signature.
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
        var wireUrl = url.newBuilder()
            .encodedPath(encodedPath(url))
            .encodedQuery(url.querySize() == 0 ? null : encodedQuery(url))
            .build();

        // The body is read once as bytes: signing over a decoded string would corrupt a non-UTF-8 payload, and a
        // one-shot body cannot be written a second time. The wire request carries a replayable copy of those bytes.
        var body = request.body();
        byte[] bodyBytes = null;
        if (body != null) {
            try (var buffer = new Buffer()) {
                body.writeTo(buffer);
                bodyBytes = buffer.readByteArray();
            }
            sdk.withBody(new ByteArrayInputStream(bodyBytes));
        }

        if (securityToken != null) {
            sdk.addHeader(SECURITY_TOKEN_HEADER, securityToken);
        }

        var signed = AKSKSigner.getInstance().sign(
            sdk.build(),
            new BasicCredentials().withAk(accessKeyId).withSk(secretAccessKey)
        );

        var signedRequest = request.newBuilder().url(wireUrl);
        if (body != null) {
            signedRequest.method(request.method(), RequestBody.create(bodyBytes, body.contentType()));
        }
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

    // The signer joins the decoded segments with "/" and cannot tell a "/" inside a segment from a separator,
    // nor carry "?" or "#" in a path, so such a request would be signed as a different resource than the one sent.
    private static String rawPath(HttpUrl url) {
        for (var segment : url.pathSegments()) {
            if (segment.indexOf('/') >= 0 || segment.indexOf('?') >= 0 || segment.indexOf('#') >= 0) {
                throw new IllegalArgumentException(
                    "Cannot AK/SK-sign a request whose path has a segment containing '/', '?' or '#' " +
                        "(percent-encoded in the URL): the signer would sign a different path than the one sent");
            }
        }
        return "/" + String.join("/", url.pathSegments());
    }

    private static String encodedPath(HttpUrl url) {
        return "/" + url.pathSegments().stream().map(AkSkSigningInterceptor::encodeUriComponent).collect(Collectors.joining("/"));
    }

    // Same order and repetition as the original query; a value-less parameter is sent as "name=", as it is signed.
    private static String encodedQuery(HttpUrl url) {
        return IntStream.range(0, url.querySize())
            .mapToObj(i -> encodeUriComponent(url.queryParameterName(i)) + "=" +
                encodeUriComponent(url.queryParameterValue(i) == null ? "" : url.queryParameterValue(i)))
            .collect(Collectors.joining("&"));
    }

    /**
     * Percent-encodes a path segment or query value exactly the way {@code AKSKSigner} does internally
     * ({@code SignUtils#urlEncode}): UTF-8 form-encoding normalised to RFC 3986, so a space is {@code %20},
     * {@code *} is {@code %2A} and {@code ~} stays literal.
     */
    static String encodeUriComponent(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~");
    }
}
