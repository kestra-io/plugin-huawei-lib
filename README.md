<p align="center">
  <a href="https://www.kestra.io">
    <img src="https://kestra.io/banner.png"  alt="Kestra workflow orchestrator" />
  </a>
</p>

<h1 align="center" style="border-bottom: none">
    Event-Driven Declarative Orchestrator
</h1>

<div align="center">
 <a href="https://github.com/kestra-io/kestra/releases"><img src="https://img.shields.io/github/tag-pre/kestra-io/kestra.svg?color=blueviolet" alt="Last Version" /></a>
  <a href="https://github.com/kestra-io/kestra/blob/develop/LICENSE"><img src="https://img.shields.io/github/license/kestra-io/kestra?color=blueviolet" alt="License" /></a>
  <a href="https://github.com/kestra-io/kestra/stargazers"><img src="https://img.shields.io/github/stars/kestra-io/kestra?color=blueviolet&logo=github" alt="Github star" /></a> <br>
<a href="https://kestra.io"><img src="https://img.shields.io/badge/Website-kestra.io-192A4E?color=blueviolet" alt="Kestra infinitely scalable orchestration and scheduling platform"></a>
<a href="https://kestra.io/slack"><img src="https://img.shields.io/badge/Slack-Join%20Community-blueviolet?logo=slack" alt="Slack"></a>
</div>

<br />

<p align="center">
  <a href="https://twitter.com/kestra_io" style="margin: 0 10px;">
        <img src="https://kestra.io/twitter.svg" alt="twitter" width="35" height="25" /></a>
  <a href="https://www.linkedin.com/company/kestra/" style="margin: 0 10px;">
        <img src="https://kestra.io/linkedin.svg" alt="linkedin" width="35" height="25" /></a>
  <a href="https://www.youtube.com/@kestra-io" style="margin: 0 10px;">
        <img src="https://kestra.io/youtube.svg" alt="youtube" width="35" height="25" /></a>
</p>

<br />
<p align="center">
    <a href="https://go.kestra.io/video/product-overview" target="_blank">
        <img src="https://kestra.io/startvideo.png" alt="Get started in 3 minutes with Kestra" width="640px" />
    </a>
</p>
<p align="center" style="color:grey;"><i>Get started with Kestra in 3 minutes.</i></p>

# Kestra Huawei Lib

## Why

- `plugin-huawei` (OSS) and `plugin-ee-huawei` (EE) both need the Huawei Cloud connection layer, and the EE plugin used to depend on the whole OSS plugin to get it. The OkHttp proxy and AK/SK signing code was also copied in both plugins and had started to drift.
- This is not used directly in flows: it is a library dependency that Huawei task and trigger authors build on, so connection, proxy and signing fixes are made once.

## What

- Shared kernel of the Huawei Cloud connection code, consumed by `plugin-huawei` and `plugin-ee-huawei`. It has no task and no trigger.
- `io.kestra.plugin.huawei.shared`: connection properties (`AbstractConnectionInterface`, `AbstractConnection`, `TemporaryCredentialsConfig`, `AuthMethod`, `TokenScope`), the STS exchange and the HTTP proxy settings (`ConnectionUtils`), plus the OkHttp helpers `OkHttpProxy` (proxy, authenticator and surfacing of the proxy's 407 as a `ProxyChallengeException` on an `OkHttpClient.Builder`) and `AkSkSigningInterceptor` (AK/SK request signing, including `X-Security-Token`).
- `io.kestra.plugin.huawei.shared.obs`: OBS client and operations (`ObsService`, `ObsUtils`, `AuthType`) and the `models.ObsObject` listing model.
- The Huawei SDK (`huaweicloud-sdk-core`, `huaweicloud-sdk-iam`) and the OBS SDK (`esdk-obs-java`) are exposed as `api` dependencies, so consumers inherit them.

## Building and consuming

This is a library, not a runnable plugin, so there is no shadow jar and it is not dropped into a Kestra `plugins/` folder on its own. Build and publish it locally with:

```bash
./gradlew build                 # compile + test
./gradlew publishToMavenLocal   # make it available to plugin-huawei / plugin-ee-huawei
```

Consumers depend on `io.kestra.plugin:plugin-huawei-lib` through their own build and import the classes from `io.kestra.plugin.huawei.shared` directly. A proxy 407 reaches the caller as a `ProxyChallengeException` (an `IOException`) from every call on a client configured through `OkHttpProxy.configure`; catch that type directly. `ObsService.buildClient` applies the same handling to the OBS SDK's own client when a proxy is set, so an OBS call fails after the first rejected proxy login with an `ObsException` whose `getMessage()` carries the proxy message (the SDK appends the cause's `toString()`, so any client call reports it; the cause chain also holds the `ProxyChallengeException`), instead of the SDK's "Too many follow-up requests". `buildClient` throws an `IllegalStateException` if the SDK did not apply the configured proxy, rather than silently falling back to the SDK's looping proxy authenticator.

## Using the lib

- Depend on it as `implementation 'io.kestra.plugin:plugin-huawei-lib:<version>'`. Its `api` dependencies bring `huaweicloud-sdk-core`, `huaweicloud-sdk-iam` and `esdk-obs-java` (OBS SDK) with them.
- Do **not** declare the Huawei SDK BOM as `enforcedPlatform(...)` in the consumer: enforcing it pins Jackson to an old version and breaks tests with `NoClassDefFoundError`. If the consumer needs other Huawei SDK modules, use `platform("com.huaweicloud.sdk:huaweicloud-sdk-bom:<version>")`, or rely on the lib's core, IAM and OBS.

## Documentation
* Full documentation can be found under: [kestra.io/docs](https://kestra.io/docs)
* Documentation for developing a plugin is included in the [Plugin Developer Guide](https://kestra.io/docs/plugin-developer-guide/)


## License
Apache 2.0 © [Kestra Technologies](https://kestra.io)


## Stay up to date

We release new versions every month. Give the [main repository](https://github.com/kestra-io/kestra) a star to stay up to date with the latest releases and get notified about future updates.

![Star the repo](https://kestra.io/star.gif)
