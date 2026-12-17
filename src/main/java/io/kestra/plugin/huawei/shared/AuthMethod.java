package io.kestra.plugin.huawei.shared;

/**
 * Discriminates which credential set drives the initial authentication step of the IAM credential
 * exchange. PASSWORD is the durable-credential entry point; TOKEN is for callers who already hold an IAM token.
 */
public enum AuthMethod {
    /**
     * Authenticate with IAM username + password. A session token is obtained via
     * {@code POST /v3/auth/tokens} and immediately exchanged for STS credentials.
     */
    PASSWORD,
    /**
     * Use a pre-existing {@code X-Auth-Token} and exchange it directly for STS credentials.
     */
    TOKEN
}
