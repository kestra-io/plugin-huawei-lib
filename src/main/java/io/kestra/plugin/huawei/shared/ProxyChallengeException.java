package io.kestra.plugin.huawei.shared;

import java.io.IOException;

/**
 * Raised from the OkHttp proxy authenticator, which may only throw {@link IOException}, when the proxy
 * demands credentials or rejected the ones it was sent. Never carries the proxy password.
 *
 * <p>OkHttp wraps or suppresses it; {@link OkHttpProxy#configure} surfaces it from every call. For a client not
 * configured through it, look it up with {@link OkHttpProxy#findChallenge}.
 */
public final class ProxyChallengeException extends IOException {
    ProxyChallengeException(String message) {
        super(message);
    }
}
