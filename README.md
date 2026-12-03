# Noodle Magazine for PipePipe

An installable service plugin for PipePipe 5.6.0 and later. The package is marked 18+ in the plugin repository.

Add [repo/index.json](https://raw.githubusercontent.com/lyashkotop/cloudextensions/pipepipe/repo/index.json) as a plugin repository in PipePipe and install Noodle Magazine.

The service provides eight catalogue tabs, paginated search with Russian and English variants, video metadata, related cards and the source's video streams. The content-filter preference starts enabled. For known topics the bilingual variants are built in. For other short searches the service requests a translation from Google Translate.

The catalogue and filter rules were ported from the repository's Noodle Magazine CloudStream provider. The service uses the PipePipe plugin API 1.0 and is built against the extractor shipped with PipePipe 5.6.2. The package contains the plugin code, not the host's extractor or HTTP libraries.

## Build

Use JDK 25 and Android SDK platform 36 with build-tools 37.0.0. Add the SDK path to `local.properties`. To compile against local checkouts, set `extractorDir` and `nanojsonDir` there as well.

```sh
./gradlew :tools:index -PpluginSigningKey=/path/to/private/signing.key
```

This produces a signed `.ppp` and an installation index under `build/repo`. Release indexes mark the entry `nsfw: true`. Keep using the same signing key for updates.

Based on the [official PipePipe plugin template](https://github.com/InfinityLoop1308/PipePipePluginTemplate). Licensed under GPL-3.0.
