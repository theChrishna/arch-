# Third-Party Licenses (Checked Before Integration)

> **RELEASE BLOCKER:** `com.github.Flyfish233:spake2-java:1.1.1` is licensed under **GPL-3.0**. It is approved for **private testing only** and **must be resolved before any public release** (either by replacing the pairing/SPAKE2 implementation inside `:adb-engine` with a permissively licensed alternative, or by releasing the app under a GPL-3.0-compatible license).

| Dependency | Version | Source | License | Notes |
|---|---|---|---|---|
| `com.flyfishxu:kadb` | `2.1.5` | Maven Central | Apache-2.0 | Direct ADB client library |
| `com.flyfishxu:kadb-android` | `2.1.5` | Maven Central | Apache-2.0 | Android target artifact of Kadb |
| **`com.github.Flyfish233:spake2-java`** | **`1.1.1`** | **JitPack** | **GPL-3.0** | **Transitive dependency of `kadb-android` for Wireless Debugging SPAKE2 pairing. Copyleft: fine for personal use or a GPL-3.0 open-source app, NOT compatible with distributing a closed-source/proprietary app.** |
| `com.squareup.okio:okio` / `okio-jvm` | `3.18.2` | Maven Central | Apache-2.0 | I/O streams |
| `org.lsposed.hiddenapibypass:hiddenapibypass` | `6.1` | Maven Central | Apache-2.0 | Transitive of `kadb-android` |
| `org.bouncycastle:bcprov-jdk18on` | `1.86` | Maven Central | Bouncy Castle Licence (MIT-style) | X.509 / RSA crypto |
| `org.bouncycastle:bcpkix-jdk18on` | `1.86` | Maven Central | Bouncy Castle Licence (MIT-style) | X.509 / RSA crypto |
| `org.bouncycastle:bcutil-jdk18on` | `1.86` | Maven Central | Bouncy Castle Licence (MIT-style) | X.509 / RSA crypto |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | `1.11.0` | Maven Central | Apache-2.0 | Coroutines |
| `org.jetbrains:annotations` | `23.0.0` | Maven Central | Apache-2.0 | Annotations |
| `androidx.documentfile:documentfile` | `1.1.0` | Google Maven | Apache-2.0 | Transitive of `kadb-android` |
| `androidx.compose.*` / `androidx.core` / `androidx.activity` / `androidx.lifecycle` | Compose BOM `2026.12.00` | Google Maven | Apache-2.0 | AndroidX / Jetpack Compose UI |

### Note on Swapping Later
Because ADB pairing and transport live strictly inside the `:adb-engine` module, you can later replace `kadb` / `spake2-java` with another implementation (for example, a permissive SPAKE2 implementation or LGPL-3.0 `MuntashirAkon/spake2-java`) without touching `:core-protocol`, `:hotspot-helper`, or `:app`.
