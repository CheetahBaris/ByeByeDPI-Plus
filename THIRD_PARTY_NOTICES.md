# Third-Party Notices & Modification History

## Notice of Modifications (GNU GPL v3, Section 5(a))

**ByeByeDPI+** (`io.github.fershani.byebyedpi.plus`) is a modified derivative work based on **ByeDPIAndroid** / **ByeByeDPI**, licensed as a whole under the **[GNU General Public License v3.0](LICENSE)** (GPL-3.0).

- **Maintainer of this fork:** `FershAni` (`https://github.com/FershAni/ByeByeDPI-Plus`)
- **Date of modifications:** 2026
- **Summary of modifications:**
  - Extended embedded `ciadpi` C engine (`0.17.3-max` base, now maintained as fork version `0.17.6-max`) with handshake-scoped timers, QUIC UDP:443 drop/RST handling, 0-byte `FIN` failover, and live per-group statistics bridge.
  - Engine phase 2 (all opt-in, engine defaults unchanged): HRR re-desync (`-J`), retransmit-triggered group failover (`-A ...,ret=N`), TLS tamper window cap (`--tamper-window`), ADVICE per-connection diagnostics (torst / tls_err / redirect / connect / ret counters exported via JNI stats), split-part delay (`--seg-delay`) and SNDBUF drain wait (`--fix-seg`).
  - Added **AI Lab** — an LLM-assisted strategy-tuning fallback screen (main menu and Test Activity entry points): iterative candidate probing with OpenAI-compatible local/remote models, ADVICE counters and per-strategy statistics sent to the model, knowledge-base editor, and winners cache.
  - Integrated local Telegram MTProto-to-WebSocket proxy (`libtgwsproxy` from `amurcanov/tg-ws-proxy-android`) with automatic port fallback, network-change recovery, wedge watchdog, settings UI, and live log viewer.
  - Added local DoH server with multi-provider automatic failover, `AAAA`/`HTTPS`/`SVCB` filtering, and selective AI Split-DNS support.
  - Added 3-phase Smart Strategy Synthesizer, Wi-Fi / Mobile per-network profiles, Russian banking/marketplace auto-bypass list, and Flowseal domain/blob updater.
  - Redesigned UI in Material 3 and added the Appearance customization screen (AMOLED dark mode, 7 color palettes + Material You, 3 power button shapes, 3 card styles).

---

## Corresponding Source (GNU GPL v3, Section 6)

Prebuilt Android shared libraries for the Rust Telegram proxy (`app/src/main/tglibs/arm64-v8a/libtgwsproxy.so` and `app/src/main/tglibs/armeabi-v7a/libtgwsproxy.so`) are accompanied by their complete corresponding Rust source code, `Cargo.toml`, `Cargo.lock`, and build script in [`third-party/tg-ws-proxy-android/`](third-party/tg-ws-proxy-android/).

---

## Upstream & Bundled Open-Source Components

| Component | Upstream Source | Copyright / Authors | License | Local License File |
| --- | --- | --- | --- | --- |
| **ByeDPIAndroid** | https://github.com/dovecoteescapee/ByeDPIAndroid | `dovecoteescapee` and contributors | GNU GPL v3.0 | [`LICENSE`](LICENSE) |
| **ByeByeDPI** | https://github.com/romanvht/ByeByeDPI | `romanvht` and contributors | GNU GPL v3.0 | [`LICENSE`](LICENSE) |
| **ByeByeDPI-x-tg** | https://github.com/EwenLoy/ByeByeDPI-x-tg | `EwenLoy` and contributors | GNU GPL v3.0 | [`LICENSE`](LICENSE) |
| **tg-ws-proxy-android (`libtgwsproxy`)** | https://github.com/amurcanov/tg-ws-proxy-android | `amurcanov` and contributors | GNU GPL v3.0 | [`third-party/tg-ws-proxy-android/LICENSE`](third-party/tg-ws-proxy-android/LICENSE) |
| **tg-ws-proxy** | https://github.com/Flowseal/tg-ws-proxy | Copyright (c) 2026 `Flowseal` | MIT License | [`third-party/licenses/Flowseal-tg-ws-proxy-MIT.txt`](third-party/licenses/Flowseal-tg-ws-proxy-MIT.txt) |
| **zapret-discord-youtube** & **zapret** *(domain lists & `.bin` payload blobs; WinDivert is not used)* | https://github.com/Flowseal/zapret-discord-youtube, https://github.com/bol-van/zapret | Copyright (c) 2016-2026 `bol-van`; Copyright (c) 2024-2026 `Flowseal` | MIT License | [`third-party/licenses/zapret-discord-youtube-MIT.txt`](third-party/licenses/zapret-discord-youtube-MIT.txt) |
| **byedpi (`ciadpi`)** *(includes `kavl.h`)* | https://github.com/hufrea/byedpi | Copyright (c) 2024 `hufrea`; `kavl.h` Copyright (c) 2018 `Attractive Chaos` | MIT License | [`app/src/main/cpp/byedpi/LICENSE`](app/src/main/cpp/byedpi/LICENSE) |
| **hev-socks5-tunnel**, **hev-task-system** & **hev-yaml** | https://github.com/heiher/hev-socks5-tunnel | Copyright (c) 2022 `hev` | MIT License | [`app/src/main/jni/hev-socks5-tunnel/LICENSE`](app/src/main/jni/hev-socks5-tunnel/LICENSE) |
| **lwIP** | https://savannah.nongnu.org/projects/lwip/ | Copyright (c) 2001, 2002 Swedish Institute of Computer Science | BSD-3-Clause | [`app/src/main/jni/hev-socks5-tunnel/third-part/lwip/LICENSE`](app/src/main/jni/hev-socks5-tunnel/third-part/lwip/LICENSE) |

---

## Build-Time Library Dependencies

### Android / JVM (`app/build.gradle.kts`)
- **AndroidX (`core-ktx`, `fragment-ktx`, `appcompat`, `lifecycle-runtime-ktx`, `preference-ktx`)** — Apache License 2.0
- **Material Components for Android (`com.google.android.material`)** — Apache License 2.0
- **Google Gson (`com.google.code.gson:gson`)** — Apache License 2.0
- **Java Native Access (`net.java.dev.jna:jna`)** — Dual-licensed under Apache License 2.0 / LGPL-2.1-or-later

### Rust Crates (`third-party/tg-ws-proxy-android/Cargo.lock`)
- `tokio`, `tokio-util`, `tokio-rustls`, `rustls`, `rustls-pki-types`, `reqwest`, `once_cell`, `parking_lot`, `aes`, `ctr`, `cipher`, `sha2`, `hmac`, `base64`, `hex`, `rand`, `byteorder`, `socket2`, `ring`, and transitive dependencies — licensed under permissive open-source licenses (MIT, Apache-2.0, ISC, BSD-3-Clause) compatible with GNU GPL v3.0.
