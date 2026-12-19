# Changelog

All notable changes to **ByeByeDPI+** are documented in this file.  
Format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.2.0] — 2026-12-19

### Added
- **Engine phase 2 (`ciadpi 17.6-max`)** — all opt-in, engine defaults unchanged:
  - HRR re-desync (`-J`): re-send ClientHello after HelloRetryRequest.
  - Retransmit-triggered group failover (`-A ...,ret=N`) with optional improvement threshold (`p=X`).
  - TLS tamper window cap (`--tamper-window N`).
  - ADVICE diagnostics: per-connection engine counters (torst / tls_err / redirect / connect / ret) exported via JNI stats and rendered in the UI and Lab prompts.
  - Split-part delay (`--seg-delay pos:ms`) and SNDBUF drain wait (`--fix-seg N`) — experimental, kept opt-in.
- **AI Lab** — LLM-assisted strategy-tuning fallback screen (main menu + Test Activity):
  - Iterative candidate selection: probe → leaders → OpenAI-compatible model → apply.
  - ADVICE counters and per-strategy stats sent to the model in the prompt.
  - Local model support (LM Studio / LAN), knowledge-base editor, winners cache.

## [0.1.0] — Initial Public Release

Первый публичный релиз форка **ByeByeDPI+** (`io.github.fershani.byebyedpi.plus`), основанного на `ByeDPIAndroid` / `ByeByeDPI` с интеграцией локального Telegram WS прокси (`ByeByeDPI-x-tg` / `tg-ws-proxy-android`) и доработками стабильности, движка и интерфейса.

### Added
- **Enhanced C Engine (`ciadpi 0.17.3-max`)**
  - Parallel strategy racing (Happy Eyeballs) with persistent *Host Autolearn*.
  - Handshake-scoped timers (`-T1.5:16384 -W0.8:2:16384`) and no forced `wscale=0` throttling for full-speed YouTube playback without seek/pause stalls.
  - Complete QUIC UDP:443 blocking (`-Kq --drop-quic` + `-Ku -V443 --rst`) and 0-byte `FIN` failover.
  - Live per-group engine statistics bridge and Stats screen.
- **Built-in Telegram Proxy (MTProto WS / `tg-ws-proxy-android`)**
  - Local `127.0.0.1:1443` proxy with automatic free-port fallback (`1443 → 1082 → 1444 → 1445 → 1083 → 1084`).
  - 1-tap connect in Telegram (`tg://proxy`), dedicated settings screen, and live log viewer.
  - Automatic recovery on Wi-Fi ↔ 4G/5G network changes (`ConnectivityManager.NetworkCallback`), Cloudflare wedge-storm watchdog, local port health checks, and adaptive background polling.
- **Resilient Local DoH & Smart AI Split-DNS**
  - Encrypted DNS-over-HTTPS through local proxy with `AAAA` / `HTTPS` / `SVCB` filtering.
  - Automatic multi-provider DoH failover (`Cloudflare`, `Google`, `Quad9`, `AdGuard`) with primary circuit breaker and sticky fallback keep-alive pool.
  - Selective Smart-DNS for AI domains (ChatGPT web, Gemini app, Google AI Studio, Claude) plus custom DoH/DoT server input.
- **Smart Strategy Synthesizer & Network Profiles**
  - 3-phase Smart Picker (~30 s) checking YouTube (with 16 KB throttle detection), Discord/general TCP, and QUIC/STUN.
  - Separate Wi-Fi and Mobile network profiles with one-tap per-network apply and automatic switching.
  - Automatic exclusion of Russian banking, marketplace, and public-service apps from local VPN.
  - On-demand Flowseal domain list and `.bin` blob updater.
- **Material 3 UI & Appearance Customization**
  - Dedicated **Appearance** screen with live mini-preview, accessible from Settings and directly from the main screen toolbar without stopping VPN.
  - Light / Dark / System theme modes + **AMOLED Pure Black** (`#000000`) dark mode.
  - **Material You** (Android 12+) + **7 static palettes** (`Indigo`, `Emerald`, `Azure`, `Amber`, `Ruby`, `Violet`, `Graphite`).
  - **3 power button shapes** (`Circle`, `Squircle`, `Capsule`), **3 card styles** (`Outlined`, `Tonal`, `Elevated`), status chips toggle, and halo pulse toggle.
- **Release & Compliance Infrastructure**
  - Dedicated RSA-4096 release signing key (v1+v2+v3), `SHA256SUMS.txt` verification, `THIRD_PARTY_NOTICES.md`, `SECURITY.md`, bilingual `README.md` / `README-en.md`, and GitHub issue templates.
