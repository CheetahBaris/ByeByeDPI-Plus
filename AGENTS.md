# AGENTS.md — бриф сессии для форка ByeByeDPI-Plus

**Репозиторий:** `https://github.com/CheetahBaris/ByeByeDPI-Plus` (форк
`FershAni/ByeByeDPI-Plus`), локально `C:\Users\CheetahBaris\IdeaProjects\ByeByeDPI-Plus`,
ветка `main` (AI Lab порт + движок 17.6-max; main запушен на origin,
релиз v0.4.1: тег `v0.4.1` запушен, CI собирает подписанные APK; ремонт по
аудиту репозитория — фазы 1–6 готовы в `fix/*`-ветках, см. «Первые шаги»).

> **ПОВОРОТ ПРОЕКТА (решение пользователя, 2026-12-18, сессия 6):**
> прежнее направление (движок-форк `byedpi-chtb` + отдельный app-репозиторий
> `ByeByeDPI-x-tg-ai` с интеграцией через сабмодуль) **свёрнуто**. Новая база —
> форк ByeByeDPI-Plus: готовое приложение + встроенный движок `ciadpi`
> (racing стратегий, host-autolearn, auto-TTL, QUIC-набор, YouTube-фиксы,
> hardening TLS-парсера) — всё полевое и обкатанное. Обоснование и полный
> сравнительный анализ — `docs/ENGINE_173MAX_RESEARCH.md`.
> **PR апстриму (FershAni) НЕ планируются** — форк для собственного использования.

## Структура

- `app/src/main/cpp/byedpi/` — движок ciadpi **17.6-max** (наша версия: база 17.3-max
  + фаза 2 патчей; `CIADPI_VERSION` в `params.h`, используется `main.c` → лог движка).
  Отличия от upstream 17.3 — в `docs/ENGINE_173MAX_RESEARCH.md` §2.
- `app/src/main/cpp/byedpi-jni.c` — JNI (romanvht-сигнатуры
  `Java_io_github_romanvht_byedpi_core_ByeDpiProxy_*` + `jniGetStats`;
  `jniGetStats` экспортирует ADVICE-счётчики torst/tls_err/redirect/connect/ret).
- `app/src/main/java/io/github/romanvht/byedpi/` — приложение (Material 3, Settings-паттерн
  фрагментов, `SmartStrategySynthesizer.kt`, `ByeDpiCMDSettingsFragment.kt`, `StatsActivity.kt`,
  `TestActivity.kt`, `LocalDohServer.kt`, tgws/* — Telegram WS прокси).
- `app/src/main/java/io/github/romanvht/byedpi/lab/` — **AI Lab стек** (порт из
  ByeByeDPI-x-tg-ai): LabConfig, LabTypes, LabRunner, SeedLoader, LabProber, LlmClient,
  LlmDiscovery, LabNetwork, LabStore, LabJournal, LabNotifications, LabVerdicts,
  ConfirmPolicy, PromptBuilder, WinnersCache, StrategyArgs, StrategyFamilies,
  StrategyMutations, StrategyTuning, LlmParams.
- `app/src/main/java/io/github/romanvht/byedpi/activities/LabActivity.kt` — экран AI Lab
  (BaseActivity; 3 вкладки; busy-guard: не стартует при TestService/SmartStrategySynthesizer).
  Точки входа: меню MainActivity (`action_ai_lab`) + кнопка в TestActivity (`aiLabButton`).
- `app/src/main/jni/hev-socks5-tunnel/` — VPN-туннель (**не трогать**).
- `docs/` — research-материалы: ENGINE_173MAX_RESEARCH.md, ENGINE_UPGRADE_PLAN.md
  (дизайны M1–M11, §4), CIADPI_ENGINE_UPGRADE.md, STRATEGY_GUIDE_COMPACT.md,
  B4_DISCOVERY_RESEARCH.md; `docs/superpowers/` — spec + план AI Lab порта.
- Сборка: JDK 21 (`$env:JAVA_HOME="$env:USERPROFILE\.jdks\corretto-21.0.13"`),
  `.\gradlew :app:assembleDebug` (устройство — только debug-сборки); NDK 27.2.12479018
  (gradle скачает сам); compileSdk 36, minSdk 21, targetSdk 34;
  устройство: b02d55cd (Xiaomi 13), `adb install -r`.
  **Release-ключ несовместим с устройством** (установлен debug-ключ) — для теста всегда debug.

## Задачи — СТАТУС (все закрыты, 2026-12-19)

1. ✅ **Сборка + smoke** — форк собирается, baseline-стратегии и пресеты Synthesizer работают.
2. ✅ **Порт патчей движка** — M11 HRR re-desync портирован (`-J`); W1/M1/M2 не потребовались
   (наш JNI-стоп корректен; `-G` fake-mirror оставлен).
3. ✅ **Фаза 2 поверх 17.3-max** — реализованы и device-verified: M11, M4 ret-триггер
   (`-A ...,ret=N`), M7 tamper-window (`--tamper-window`), M10 ADVICE-диагностика,
   M3 seg-delay (`--seg-delay pos:ms`), M2.5 fix-seg (`--fix-seg`). Все opt-in,
   дефолты не тронуты.
   **Вердикт по device:** `--seg-delay`/`--fix-seg` вредят латентности Shorts — убраны из
   ежедневной стратегии, остаются opt-in инструментами Lab; `,ret=1` в `-A` возвращён.
4. ✅ **Порт AI Lab** — 12 задач плана (`docs/superpowers/plans/2026-12-19-ai-lab-port.md`,
   spec `docs/superpowers/specs/2026-12-19-ai-lab-port-design.md` Parts A–G). Fallback-режим:
   встроенные методы не помогли → Lab-экран → подробный первый прогон → лидеры → LLM →
   итерации. ADVICE-счётчики уходят модели в промпте. 165 unit-тестов зелёные.
5. ✅ **Атрибуция + versioning** — hufrea/byedpi (MIT) в THIRD_PARTY_NOTICES.md (таблица
   компонентов + Summary of modifications с фазой 2 и AI Lab); `CIADPI_VERSION "17.6-max"`
   (решение пользователя 2026-12-19), версия продублирована в UI-строках настроек,
   DiagnosticUtils, PromptBuilder, README/README-en/CHANGELOG.

## Жёсткие ограничения

1. Новые флаги движка — **opt-in**; дефолты НЕ менять без device-тестов
   (дефолты 17.3-max: await_int=2, backlog 128, pool ×3 — это их продукт, не трогать).
2. Только userspace; `hev-socks5-tunnel` не трогать; сабмодулей в форке нет (vendored).
3. Сборка движка без новых предупреждений: NDK r27 clang `-std=c99 -Wall -Wextra -pedantic`
   (быстрая верификация: `C:\Users\CheetahBaris\AppData\Local\Android\Sdk\ndk\27.3.13750724`,
   `--target=aarch64-linux-android21 --sysroot=<ndk>/toolchains/llvm/prebuilt/windows-x86_64/sysroot`;
   win_service.c под Android не компилируется — ожидаемо; каноническая — gradle-сборка).
4. **Ничего не пушить на GitHub без явной команды пользователя** (origin = наш форк).
5. Лицензии: приложение GPL-3.0, движок — производная MIT (hufrea ciadpi), zapret/tg-ws-proxy
   MIT (атрибуция в THIRD_PARTY_NOTICES). Наши правки — GPL-3.0-совместимы.
6. Полевые winners (Мегафон/LTE, из старого проекта): `-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1`;
   `-d 1` на мобильных сетях запрещён.
7. AI Lab: Part G (dual-network) портирована (A3, 2026-12-20) — probe-side сеть выбирается
   spinнером «Сеть тестов» (`LabConfig.testNetwork` + `bringUpNetwork`):
   `LabNetwork.bindAppProcess`/`acquire`/`release` + `NativeEngine.setNetwork` через
   `EngineProtocol.SET_NETWORK = 11` (`NativeSession.applyNetwork` → `bindProcessToNetwork`
   в процессе движка); CELLULAR не найдена — явная ошибка до старта, без тихого отката.
   LLM-сторона — `llmNetwork` (точечная привязка `openConnection`/`bindSocket`).
   Lab-движок на порту 1081, основной движок на время прогона останавливается.
8. Новые тесты не авторить без команды пользователя — подробные/UI тесты на пользователе;
   Unit-тесты портируются из источника 1:1.

## Справочники (старые репозитории — НЕ трогать, только читать)

- `C:\Users\CheetahBaris\source\repos\byedpi-chtb` — движок-исследования: ветка
  `engine-upgrade` @ `126b5f8` (M11), теги `baseline-engine-17.3`, `v17.5`;
  `docs/ENGINE_UPGRADE_PLAN.md` (§4 дизайны M1–M11, §7 журнал сессий 1–5).
- `C:\Users\CheetahBaris\AndroidStudioProjects\ByeByeDPI-x-tg-ai` — app-репо с AI Lab
  (источник порта), ветка `autopilot-b4-style`, локальный коммит `b4e9aed` (не push).
- Апстрим `FershAni/ByeByeDPI-Plus` — только как reference (PR не делаем).

## Первые шаги в новой сессии

1. `git status`, `git log --oneline -5` — main = `ccef491` (v0.4.1), чистое дерево.
2. Ремонт по аудиту (план `docs/superpowers/plans/2026-12-24-repo-audit-remediation.md`,
   одобрен 2026-12-24; состояние сессии — `docs/superpowers/AUDIT_SESSION_STATE_2026-12-24.md`):
   - Фазы 1–6 ГОТОВЫ в ветках `fix/backup-exclude-lab-api-key`, `fix/audit-phase-2-data-lifecycle`,
     `fix/audit-phase-3-ux`, `fix/audit-phase-4-ai-lab`, `fix/audit-phase-5-doh`,
     `fix/audit-phase-6-engine` (каждая: 166/166 unit-тестов + assembleDebug зелёные).
   - Осталось: device-смоук (подключить Xiaomi 13 b02d55cd, `adb install -r` debug-APK),
     мердж фаз в main по подтверждению пользователя, push — только по явной команде.
   - Порядок мерджа: P2 раньше P4 (обе трогают LabStore.kt, но разные регионы — конфликтов
     не ждут). Фаза 7.2 (MANAGE_EXTERNAL_STORAGE → SAF) — ждёт решения пользователя.
3. Плагин памяти opencode-mem ПОЧИНЕН (2026-12-28): причина — в кэше
   `~/.cache/opencode/npm/opencode-mem@latest/1797934872285` лежала неполная установка
   3.2.0 без optional-зависимости `@huggingface/transformers`, падали все эмбеддинги.
   Сломанный каталог удалён, перезапуск opencode → работает целая 3.3.0 (nomic-embed-
   text-v1 fp32 прогревается, search/profile зелёные). Носитель состояния сессии аудита
   на случай сбоя: `docs/superpowers/AUDIT_SESSION_STATE_2026-12-24.md`.
   Внимание: в `opencode-mem.jsonc` включён autoCleanup с retention 30 дней — воспоминания
   старше 30 дней удаляются автоматически (решение о retention — за пользователем).