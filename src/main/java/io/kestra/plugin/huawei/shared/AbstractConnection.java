package io.kestra.plugin.huawei.shared;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.plugin.huawei.shared.ConnectionUtils.HuaweiProxy;
import jakarta.annotation.Nullable;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString(exclude = {"accessKeyId", "secretAccessKey", "securityToken", "temporaryCredentials", "proxy"})
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractConnection extends Task implements AbstractConnectionInterface {

    protected Property<String> accessKeyId;
    protected Property<String> secretAccessKey;
    protected Property<String> securityToken;

    protected Property<String> projectId;
    protected Property<String> domainId;

    protected Property<String> region;

    protected Property<TemporaryCredentialsConfig> temporaryCredentials;

    protected ProxyConfiguration proxy;

    /**
     * Snapshot of all connection-level Huawei properties after templating has been rendered.
     *
     * <p>This record carries <em>rendered</em> credentials in plaintext (AK/SK/security token). Its
     * {@link #toString()} is overridden to redact those fields so the config can never leak secrets if
     * it is accidentally logged or surfaced in an exception message.
     */
    public record HuaweiClientConfig(
        @Nullable String accessKeyId,
        @Nullable String secretAccessKey,
        @Nullable String securityToken,
        @Nullable String projectId,
        @Nullable String domainId,
        @Nullable String region,
        @Nullable HuaweiProxy proxy
    ) {
        @Override
        public String toString() {
            return "HuaweiClientConfig[" +
                "accessKeyId=" + redact(accessKeyId) +
                ", secretAccessKey=" + redact(secretAccessKey) +
                ", securityToken=" + redact(securityToken) +
                ", projectId=" + projectId +
                ", domainId=" + domainId +
                ", region=" + region +
                ", proxy=" + proxy +
                ']';
        }

        private static String redact(@Nullable String value) {
            return value == null ? "null" : "****";
        }
    }
}
