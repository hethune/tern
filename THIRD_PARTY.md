# Upstream projects

The application integrates or references the following projects. No upstream APK, user
profile, credential, or certificate is included in this repository.

| Project | Use | License/source |
|---|---|---|
| sing-box | Native proxy engine and gomobile bindings | [Upstream source and license](https://github.com/SagerNet/sing-box/tree/v1.14.4) |
| sing-box-for-android | Android integration reference | [GPL-3.0-or-later and naming notice](https://github.com/SagerNet/sing-box-for-android/blob/dev/README.md) |
| sing-geoip | Optional packaged country rule sets | [Source and license](https://github.com/SagerNet/sing-geoip) |
| Kotlin / Coroutines | Language and asynchronous tasks | [JetBrains Kotlin](https://github.com/JetBrains/kotlin) |
| AndroidX / Compose / WorkManager | Android UI and lifecycle | [AndroidX](https://android.googlesource.com/platform/frameworks/support/) |
| Gson | JSON compilation and private storage | [Apache-2.0](https://github.com/google/gson) |
| Mozilla Public Suffix List | Boundaries for domain rules, including private suffixes. The bundled snapshot uses ASCII domain labels. | [Pinned source](https://github.com/publicsuffix/list/blob/823beb1425def931c8b0b170a6bc33b424c3f9b0/public_suffix_list.dat) · [MPL 2.0](https://mozilla.org/MPL/2.0/) |
| JUnit | JVM verification | [JUnit 4](https://github.com/junit-team/junit4) |

The managed native checkout retains upstream license files. Distributions must include
the applicable notices and corresponding source, including this project's native patch.
Tern is an independent Android client that supports Surge profiles and uses sing-box.
