# Kestra Huawei Lib

## What

- Shared kernel of the Huawei Cloud connection code, consumed by both `plugin-huawei` (OSS) and
  `plugin-ee-huawei` (EE), so the two plugins no longer duplicate it. It is a **library**, not an installable
  plugin: no `@Plugin` classes, no shadow jar, no plugin doc/icons/metadata, and it is not indexed by the Kestra
  plugin registry (`generate-shadowjar: false`, `skip-indexing: true` in CI).
- Provides classes under `io.kestra.plugin.huawei.shared` and `io.kestra.plugin.huawei.shared.obs`.

## Why

- `plugin-ee-huawei` bundled the whole OSS plugin to reach a few connection
  classes, and the OkHttp proxy and AK/SK signing code existed in both plugins with diverging behavior (the same
  target-407 fix had to be made twice).
- It is not used directly in flows; it is a library dependency
  that Huawei task/trigger authors build on to get consistent, tested connection, proxy and signing behavior.
- A single place to fix Huawei connection, proxy and signing
  bugs that both the OSS and EE Huawei plugins pick up.

## How

### Architecture

Single-module library. Source packages under `io.kestra.plugin.huawei`:

- `shared`
- `shared.obs` (with `shared.obs.models`)

### Key Classes

- `shared.AbstractConnectionInterface` / `shared.AbstractConnection` — connection properties (AK/SK, security
  token, project, domain, region, `temporaryCredentials`, `proxy`) and the rendered `HuaweiClientConfig` record.
- `shared.TemporaryCredentialsConfig`, `shared.AuthMethod`, `shared.TokenScope` — inline IAM STS exchange config.
- `shared.ConnectionUtils` — proxy resolution (`resolveProxy`, `HuaweiProxy`), SDK `httpConfig`, and the STS
  credential exchange.
- `shared.OkHttpProxy`, `shared.ProxyChallengeException` — proxy, authenticator and surfacing of the proxy 407 as
  `ProxyChallengeException` on an existing `OkHttpClient.Builder`.
- `shared.AkSkSigningInterceptor` — AK/SK request signing over OkHttp, including `X-Security-Token`.
- `shared.obs.ObsService`, `ObsUtils`, `AuthType`, `models.ObsObject` — OBS client and operations.
- `shared.obs.ProxyAwareObsClient` — `ObsClient` subclass used when a proxy is set: re-applies `OkHttpProxy.configure` on
  the SDK's client from the protected `initHttpClient` hook (the SDK exposes no authenticator or interceptor setting)
  and cancels the call on a proxy challenge, which is what stops the SDK's own retries. Its constructor throws `IllegalStateException` when the proxy read back
  from the SDK properties is not the configured one (the SDK hook changed), so it never silently falls back.

### Project Structure

```
plugin-huawei-lib/
├── src/main/java/io/kestra/plugin/huawei/shared/
├── src/test/java/io/kestra/plugin/huawei/shared/
├── build.gradle
└── README.md
```

## Local rules

- Only code needed by **both** plugins belongs here: connection properties and client config, STS credentials,
  proxy handling (SDK, OBS and OkHttp), AK/SK signing and the OBS client and operations. No tasks, no triggers.
- OSS-only tasks and their service SDK modules (DMS, DIS, MRS, DataArts, CES, ...) stay in `plugin-huawei`;
  EE-only code (`LogExporter`, CCI runner, kotlp monitoring) stays in `plugin-ee-huawei`. Where both plugins
  have a copy, the lib starts from the `plugin-huawei` one.
- The only Huawei dependencies are `huaweicloud-sdk-core`, `huaweicloud-sdk-iam` and `esdk-obs-java`; do not add
  other service SDK modules.
- Proxy rules to preserve: the OkHttp proxy address stays **unresolved** (OkHttp falls back to the host's other
  addresses), so `OkHttpProxy.configure` installs an outermost interceptor that surfaces the proxy's 407 (via
  `findChallenge`, which also searches suppressed exceptions); without it the message naming `proxy.username`
  and `proxy.password` is lost. Redirects are not followed when a proxy is set. OBS goes through `ProxyAwareObsClient`, never the SDK's own proxy
  authenticator, which re-sends rejected credentials until OkHttp gives up.
  The authenticator never answers a target's 407 inside the HTTPS tunnel.
- Signing rules to preserve: the interceptor rewrites the outgoing URL with the signer's own percent-encoding, so
  what is signed is what is sent.
- Release this library **before** `plugin-huawei` and `plugin-ee-huawei` bump the version they pin; never depend
  on a `-SNAPSHOT` in a released plugin.

## References

- https://kestra.io/docs/plugin-developer-guide
- https://kestra.io/docs/plugin-developer-guide/contribution-guidelines
