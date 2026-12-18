# AGENTS.md — бриф сессии для форка ByeByeDPI-Plus (новая база проекта)

**Репозиторий:** `https://github.com/CheetahBaris/ByeByeDPI-Plus` (форк
`FershAni/ByeByeDPI-Plus`), локально `C:\Users\CheetahBaris\IdeaProjects\ByeByeDPI-Plus`,
ветка `main` @ `538453d` (Release v0.1.0 апстрима).

> **ПОВОРОТ ПРОЕКТА (решение пользователя, 2026-12-18, сессия 6):**
> прежнее направление (движок-форк `byedpi-chtb` + отдельный app-репозиторий
> `ByeByeDPI-x-tg-ai` с интеграцией через сабмодуль) **свёрнуто**. Новая база —
> форк ByeByeDPI-Plus: готовое приложение + встроенный движок `ciadpi 17.3-max`
> (racing стратегий, host-autolearn, auto-TTL, QUIC-набор, YouTube-фиксы,
> hardening TLS-парсера) — всё полевое и обкатанное. Обоснование и полный
> сравнительный анализ — `docs/ENGINE_173MAX_RESEARCH.md`.
> **PR апстриму (FershAni) НЕ планируются** — форк для собственного использования.

## Структура

- `app/src/main/cpp/byedpi/` — движок ciadpi **17.3-max** (наша рабочая база движка;
  `CIADPI_VERSION` в `params.h`). Отличия от upstream 17.3 — в
  `docs/ENGINE_173MAX_RESEARCH.md` §2 (racer, host-cache, autottl.c, QUIC, tls-pad,
  dupsid/hostfake, hardening change_tls_sni, timeout-фиксы).
- `app/src/main/cpp/byedpi-jni.c` — JNI (romanvht-сигнатуры `Java_io_github_romanvht_byedpi_core_ByeDpiProxy_*` + `jniGetStats`).
- `app/src/main/java/io/github/romanvht/byedpi/` — приложение (Material 3, Settings-паттерн
  фрагментов, `SmartStrategySynthesizer.kt`, `ByeDpiCMDSettingsFragment.kt`, `StatsActivity.kt`,
  `TestActivity.kt`, `LocalDohServer.kt`, tgws/* — Telegram WS прокси).
- `app/src/main/jni/hev-socks5-tunnel/` — VPN-туннель (**не трогать**).
- `docs/` — research-материалы (скопированы из byedpi-chtb): ENGINE_173MAX_RESEARCH.md,
  ENGINE_UPGRADE_PLAN.md (дизайны M1–M11, §4), CIADPI_ENGINE_UPGRADE.md,
  STRATEGY_GUIDE_COMPACT.md (гайд 4B, EN), B4_DISCOVERY_RESEARCH.md.
- Сборка: JDK 21 (`$env:JAVA_HOME="$env:USERPROFILE\.jdks\corretto-21.0.13"`),
  `.\gradlew :app:assembleRelease`; NDK 27.2.12479018 (gradle скачает сам);
  compileSdk 36, minSdk 21, targetSdk 34; APK: `app/build/outputs/apk/release/`;
  устройство: b02d55cd (Redmi/MIUI V816), `adb install -r`.

## Задачи (порядок)

1. **Сборка + smoke:** gradle-сборка форка, установка на Redmi, проверка baseline-стратегий
   и пресетов Synthesizer (их команды: `-Kq --drop-quic ...`, `-Qr,d --tls-pad 1500 ...` —
   docs/ENGINE_173MAX_RESEARCH.md §4).
2. **Порт наших патчей движка** из `byedpi-chtb` (ветка `engine-upgrade` @ `126b5f8`,
   каталог `C:\Users\CheetahBaris\source\repos\byedpi-chtb` — СПРАВОЧНИК/архив):
   - **M11 HRR re-desync** (коммит `126b5f8`): `is_tls_hrr` (packets.c), `hrr_seen` (conev.h),
     детект в tcp_recv_hook + расходование в tcp_send_hook (extend.c), флаг `-J/--hrr` (main.c),
     help. У 17.3-max этого НЕТ — портировать обязательно.
   - **W1 wake-pipe**: проверить, нужен ли их JNI-стопу (их `jniStopProxy` + `params.ready`
     + `clear_params` — другой механизм; если их стоп корректен без wake-pipe — не портить).
   - **M1/M2**: device A/B — их `-Qr,d + --tls-pad + -l blob` vs наш `-G` fake-mirror;
     наш `-G` оставить как opt-in, если равенство не подтвердится.
3. **Фаза 2 поверх 17.3-max** (дизайны — ENGINE_UPGRADE_PLAN.md §4, у них НЕТ ни одной):
   M4 ret-триггер (`-A e=N`, tcpi_retransmits) → M3 seg-delay (`-k`) → M2.5 fix-seg
   (`--fix-seg`) → M7 tamper-window (`--tamper-window`) → M10 ADVICE-диагностика.
   Свободные буквы getopt в 17.3-max: проверить заново (у них добавлены long-only OPT_* ≥256,
   буквы J/k не заняты — verify).
4. **Порт AI Lab** из `ByeByeDPI-x-tg-ai` (StrategyArgs.kt, StrategyFamilies.kt,
   PromptBuilder.kt, lab_strategies.txt, Lab-экраны) — **стилізувать под стиль форка**
   (Material 3, их Settings-фрагменты, их пресеты как дефолты), чтобы выглядело нативно.
   Опора: их `SmartStrategySynthesizer.kt` + engine host-autolearn/racer как backend-идеи;
   AI Lab — для экспериментов/подбора, не дублировать Synthesizer.
5. **Атрибуция:** добавить hufrea/byedpi (MIT) в THIRD_PARTY_NOTICES.md (база движка);
   versioning: `CIADPI_VERSION "17.3-max"` → после наших патчей `17.6-max` (решить).

## Жёсткие ограничения

1. Новые флаги движка — **opt-in**; дефолты 17.3-max НЕ менять без device-тестов
   (у них уже свои дефолты: await_int=2, backlog 128, pool ×3 — это их продукт, не трогать).
2. Только userspace; `hev-socks5-tunnel` не трогать; сабмодулей в форке нет (vendored).
3. Сборка движка без новых предупреждений: NDK r27 clang `-std=c99 -Wall -Wextra -pedantic`
   (быстрая верификация: `C:\Users\CheetahBaris\AppData\Local\Android\Sdk\ndk\27.0.12077973`,
   флаги — как в byedpi-chtb; каноническая — gradle-сборка форка с их NDK 27.2).
4. **Ничего не пушить на GitHub без явной команды пользователя** (origin = наш форк).
5. Лицензии: приложение GPL-3.0, движок — производная MIT (hufrea ciadpi), zapret/tg-ws-proxy
   MIT (атрибуция уже в THIRD_PARTY_NOTICES). Наши правки — GPL-3.0-совместимы.
6. Полевые winners (Мегафон/LTE, из старого проекта): `-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1`;
   `-d 1` на мобильных сетях запрещён.

## Справочники (старые репозитории — НЕ трогать, только читать)

- `C:\Users\CheetahBaris\source\repos\byedpi-chtb` — движок-исследования: ветка
  `engine-upgrade` @ `126b5f8` (M11), теги `baseline-engine-17.3`, `v17.5`;
  `docs/ENGINE_UPGRADE_PLAN.md` (§4 дизайны M1–M11, §7 журнал сессий 1–5),
  `docs/ENGINE_173MAX_RESEARCH.md` (сравнение 17.3-max — копия здесь в docs/).
- `C:\Users\CheetahBaris\AndroidStudioProjects\ByeByeDPI-x-tg-ai` — app-репо с AI Lab
  (источник для порта AI Lab), ветка `autopilot-b4-style`, локальный коммит `b4e9aed` (не push).
- Апстрим `FershAni/ByeByeDPI-Plus` — только как reference (PR не делаем).

## Первые шаги в новой сессии

1. `git status`, `git log --oneline -3` в этом репозитории — main @ 538453d, дерево чистое.
2. Прочитать `docs/ENGINE_173MAX_RESEARCH.md` (что за движок, что портировать, план).
3. Сборка форка (JDK 21 + gradlew) → установка на устройство → smoke.
4. Затем — по задачам 2–5 выше (M11 порт первым).