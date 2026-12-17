# AGENTS.md

## What

This is a **library**, not an installable Kestra plugin. It produces no plugin jar (no shadow jar, no `@Plugin`
classes, no plugin doc/icons/metadata), and it is not indexed by the Kestra plugin registry
(`generate-shadowjar: false`, `skip-indexing: true` in CI).

- Provides the shared kernel under `io.kestra.plugin.huawei.shared`, consumed by `plugin-huawei` (OSS) and
  `plugin-ee-huawei` (EE).
- `shared`: `AbstractConnectionInterface`, `AbstractConnection` (with the nested `HuaweiClientConfig` record),
  `TemporaryCredentialsConfig`, `AuthMethod`, `TokenScope`, `ConnectionUtils` (proxy resolution, `HuaweiProxy`,
  SDK `HttpConfig`, STS exchange, credentials and IAM clients), `OkHttpProxy` and `ProxyChallengeException`
  (OkHttp proxy wiring), `AkSkSigningInterceptor` (AK/SK signing over OkHttp).
- `shared.obs`: `ObsService`, `ObsUtils`, `AuthType`, and `models.ObsObject`.

## Why

- `plugin-ee-huawei` bundled the whole OSS plugin to reach a few connection classes, and the OkHttp proxy and
  signing code existed in both plugins with diverging behaviour (the same target-407 fix had to be made twice).
- One published artifact means both plugins get the same connection, proxy and signing behaviour.

## How

### What belongs in the lib

Only code needed by **both** plugins: connection properties and client config, STS credentials, proxy handling
(SDK, OBS and OkHttp), AK/SK signing and the OBS client and operations. Keep it minimal: no tasks, no triggers.

### What does not belong here

- OSS-only tasks, triggers and their service SDK modules (DMS, DIS, MRS, DataArts, CES, ...): stay in `plugin-huawei`.
- EE-only code (`LogExporter`, CCI runner, kotlp monitoring): stays in `plugin-ee-huawei`. Where both plugins
  have a copy of something, the lib starts from the `plugin-huawei` one.
- Only Huawei dependencies `huaweicloud-sdk-core`, `huaweicloud-sdk-iam` and `esdk-obs-java` are allowed. Do not add
  other service SDK modules.

### Proxy rules to preserve

- The OkHttp proxy address is **unresolved** on purpose, so OkHttp falls back to the other addresses of the proxy
  host. Callers must therefore go through `OkHttpProxy.findChallenge` on the `IOException` of a failed call, or the
  message naming `proxy.username` and `proxy.password` is lost.
- Redirects are not followed when a proxy is set (OkHttp would copy `Proxy-Authorization` to the redirect target).
- The authenticator answers only the proxy's own challenges, never a target's 407 inside the HTTPS tunnel.

### Release order

This library must be released **before** `plugin-huawei` and `plugin-ee-huawei` bump the version they pin. Never
depend on a `-SNAPSHOT` in a released plugin.

### Project Structure

```
plugin-huawei-lib/
├── src/main/java/io/kestra/plugin/huawei/shared/
│   ├── AbstractConnection.java, AbstractConnectionInterface.java
│   ├── TemporaryCredentialsConfig.java, AuthMethod.java, TokenScope.java
│   ├── ConnectionUtils.java
│   ├── OkHttpProxy.java, ProxyChallengeException.java, AkSkSigningInterceptor.java
│   └── obs/ (ObsService, ObsUtils, AuthType, models/ObsObject)
├── src/test/java/io/kestra/plugin/huawei/shared/
├── build.gradle
└── README.md
```

## References

- https://kestra.io/docs/plugin-developer-guide
