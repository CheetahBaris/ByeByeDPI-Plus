# AI Lab Port Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Port the AI Lab (AI-assisted strategy tuning fallback screen) from ByeByeDPI-x-tg-ai into the fork, wired to the fork's full engine surface (ciadpi 17.3-max + M11/M4/M7/M10/M3/M2.5), with ADVICE counters sent to the LLM.

**Architecture:** Port 1:1 from source repo + integration deltas A–G per the spec (ADVICE pipeline, rich prober rename, UI restyle to fork patterns, seed wiring, runtime lifecycle on the fork's NativeEngine/TestService patterns, flag-vocabulary extension, probe-side network binding dropped). Lab keeps package `io.github.romanvht.byedpi.lab`; prober lives in `utility/` as `LabProber`.

**Tech Stack:** Kotlin (no new Gradle deps; gson 2.14.0, HttpURLConnection for LLM), C99 engine (NDK clang), JUnit 4 (already present), Material Components.

**Spec:** `docs/superpowers/specs/2026-12-19-ai-lab-port-design.md` (binding authority; this plan argues from it)

**Source repo (READ-ONLY):** `SRC = C:\Users\CheetahBaris\AndroidStudioProjects\ByeByeDPI-x-tg-ai`, branch `autopilot-b4-style` @ `b4e9aed`. Source Kotlin root: `$SRC\app\src\main\java\io\github\romanvht\byedpi\`. Source tests: `$SRC\app\src\test\java\io\github\romanvht\byedpi\`.

## Global Constraints

- Engine: NDK clang `-std=c99 -O2 -Wall -Wno-unused -Wextra -Wno-unused-parameter -pedantic -DANDROID_APP`, zero NEW warnings. Pre-existing baseline: error.h:66 `##__VA_ARGS__`, extend.c:1062 `%zd`, packets.c:48 nonstring attribute; 32-bit-only pre-existing: desync.c:112 sign-compare, desync.c:716 `%ld`.
- Engine defaults byte-identical to 17.3-max (ADVICE additions are additive).
- minSdk 21 / targetSdk 34 / compileSdk 36. No `java.time`/streams/Optional in ported code (source already minSdk-21-safe per recon §12; re-verify per file).
- No new Gradle dependencies. junit 4.13.2 testImplementation already present (`app/build.gradle.kts:145`); existing unit tests in `app/src/test/java/io/github/romanvht/byedpi/` must stay green.
- Fork's `SiteCheckUtils`, `SiteResult`/`TestResult`, `TestActivity` behavior, `SmartStrategySynthesizer`, hev-socks5-tunnel, tgws: UNTOUCHED.
- Commits: directly to local `main`, NO push. PowerShell: use `;` not `&&`.
- Test command: `$env:JAVA_HOME="$env:USERPROFILE\.jdks\corretto-21.0.13"; .\gradlew :app:testDebugUnitTest --tests "<pattern>"`
- Build command: `.\gradlew :app:assembleDebug` (device channel is the debug APK — release keystore mismatches the device's debug-signed install).
- Install: `adb -s b02d55cd install -r app\build\outputs\apk\debug\app-arm64-v8a-debug.apk`
- Clang: `$env:LOCALAPPDATA\Android\Sdk\ndk\27.3.13750724\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe`

**Pre-flight rulings (carried, see spec Builder-check rulings + recon):**
1. junit already in fork → ported tests need no new deps.
2. LabProber owns its own result data class (`LabSiteResult`); fork's prober untouched.
3. EngineProtocol SET_NETWORK collision moot — Part G strips probe-side binding; no engine-protocol changes.
4. Lab busy-guard replicates `TestService.isRunning || SmartStrategySynthesizer.isRunning` (ServiceManager.isBusyTesting is private).
5. Catalog templates for new families: file-free flags only (no `{blob:}`/`{listfile:}` — catalog has no Context); blob-based strategies enter via base-strategy seeds (expanded) + LLM.
6. StrategyMutations shares StrategyArgs tables (fixes source A/n/L gap) and `parseGroups` must TOLERATE long options (source returns null on any `--x`, killing mutations for every fork strategy).
7. **LabActivity goes in `activities/` package extending `BaseActivity`** (fork convention + `setupToolbar()` reuse), manifest `.activities.LabActivity` — deviation from spec line 120's `.lab.LabActivity` path only; exported=false + all other attrs per spec.
8. Execution: inline on local main (user pre-approved: «приступай» + phase-2 precedent).

## Review Focus

1. **Seed parsing:** any fork-flag strategy line `StrategyArgs` rejects is silently dropped from the candidate pool — the Lab would never test the fork's flagship flags. Pinned by Task 3 tests (representative fork-flag lines parse) + Task 9 SeedLoaderTest (24-line proxytest list + lab_strategies all survive).
2. **Advice leak across engine restarts:** the `:native` process survives engine restarts; if `advice_reset()` is missing or mispositioned, strategy N's prompt shows accumulated counts and the model misdiagnoses. Pinned by Task 1 call-site placement (after `parse_args`, before `init()`) + reviewer checks the C diff.
3. **Engine collision:** Lab starting its throwaway engine while the VPN/main engine or Synthesizer is running causes port/VPN conflicts. Pinned by Task 9 (waitStop + busy-guard, code review) + Task 12 device smoke.
4. **Apply path:** a confirmed strategy written to the wrong profile key, or args the engine can't parse, leaves the VPN starting broken after Lab apply. Pinned by Task 9 (profile-aware `saveActiveCmdArgs`) + Task 12 device smoke.
5. **LLM reachability:** LM Studio `http://127.0.0.1:1234/v1` + adb-reverse + LAN scan are all cleartext; targetSdk 34 blocks cleartext by default → the entire LLM half fails silently. Pinned by Task 10 manifest flag + Task 12 user smoke against real LM Studio.

---

### Task 1: Engine ADVICE export (C)

**Files:**
- Modify: `app/src/main/cpp/byedpi/extend.c` (counters ~:805–809, `advice_summary()` :814)
- Modify: `app/src/main/cpp/byedpi/extend.h` (declare near `advice_summary` :33)
- Modify: `app/src/main/cpp/byedpi/main.c` (`main()` :1781; parse_args success check :1828–1831; `init()`/`run()` :1835)
- Modify: `app/src/main/cpp/byedpi-jni.c` (`jniGetStats` :182; three JSON branches: `stopped_json` static :183–187, `starting_json` static :202–207, running `jb_appendf` :219–226)

**Interfaces:**
- Produces: C API `void advice_reset(void)` and `void advice_counts(int out[5])` (out order: torst, tls_err, redirect, connect, ret); JSON field `"advice":{"torst":N,"tls_err":N,"redirect":N,"connect":N,"ret":N}` present in ALL THREE jniGetStats branches (zeros in stopped/starting statics). Task 2 parses exactly this shape.

- [ ] **Step 1: extend.c — add `advice_reset()` + `advice_counts()`**

```c
void advice_reset(void) {
  __atomic_store_n(&advice_n_torst, 0, __ATOMIC_RELAXED);
  /* same for tls_err, redirect, connect, ret — match the existing counter declarations exactly */
}
void advice_counts(int out[5]) {
  out[0] = __atomic_load_n(&advice_n_torst, __ATOMIC_RELAXED);
  /* out[1..4] = tls_err, redirect, connect, ret in that order */
}
```
Match the atomic flavor/ordering already used at the counter use sites (read them first; copy their `__ATOMIC_*` choice).

- [ ] **Step 2: extend.h — declare both** next to `void advice_summary(void);` (:33).

- [ ] **Step 3: main.c — reset at startup**

Insert `advice_reset();` after the `parse_args()` success check and before `init()`/`run()`. Rationale: `:native` process persists across `jniStartProxy`/`jniStopProxy` cycles (jniStartProxy calls `main()` directly per start), so counters must be fresh per engine start.

- [ ] **Step 4: byedpi-jni.c — `"advice"` in all three branches**

- `stopped_json` static string: append `,"advice":{"torst":0,"tls_err":0,"redirect":0,"connect":0,"ret":0}` before the closing `}`.
- `starting_json` static: same zeros append.
- Running branch: `int adv[5]; advice_counts(adv);` then `jb_appendf` the advice object with the five values (same key order as the JSON contract above).

- [ ] **Step 5: Verify — strict clang pass + build**

Run (PowerShell, from repo root):
```
$clang = "$env:LOCALAPPDATA\Android\Sdk\ndk\27.3.13750724\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe"
Get-ChildItem app\src\main\cpp\byedpi\*.c | ForEach-Object { & $clang --target=aarch64-linux-android21 -std=c99 -O2 -Wall -Wno-unused -Wextra -Wno-unused-parameter -pedantic -DANDROID_APP -c $_.FullName -o "$env:TEMP\$($_.BaseName).o" }
```
Expected: exit 0; warnings only from the pre-existing baseline list (Global Constraints). Then `.\gradlew :app:assembleDebug` → BUILD SUCCESSFUL. Then verify the field shipped:
```
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip=[System.IO.Compression.ZipFile]::OpenRead("$PWD\app\build\outputs\apk\debug\app-arm64-v8a-debug.apk")
$e=$zip.GetEntry('lib/arm64-v8a/libbyedpi.so'); $s=$e.Open(); $ms=New-Object System.IO.MemoryStream; $s.CopyTo($ms); $zip.Dispose()
[Text.Encoding]::ASCII.GetString($ms.ToArray()).Contains('advice')
```
Expected: `True`.

- [ ] **Step 6: Commit**

```
git add -- app/src/main/cpp/byedpi/extend.c app/src/main/cpp/byedpi/extend.h app/src/main/cpp/byedpi/main.c app/src/main/cpp/byedpi-jni.c
git commit -m "engine: export ADVICE counters (advice_reset/advice_counts + jniGetStats advice field)"
```

---

### Task 2: EngineStats advice parse (Kotlin, TDD)

**Files:**
- Modify: `app/src/main/java/io/github/romanvht/byedpi/data/EngineStats.kt`
- Test: `app/src/test/java/io/github/romanvht/byedpi/data/EngineStatsAdviceTest.kt` (create; package `io.github.romanvht.byedpi.data`)

**Interfaces:**
- Consumes: Task 1 JSON contract `"advice":{"torst":N,"tls_err":N,"redirect":N,"connect":N,"ret":N}`.
- Produces: `data class AdviceStats(val torst: Int = 0, val tlsErr: Int = 0, val redirect: Int = 0, val connect: Int = 0, val ret: Int = 0)`; `EngineStats` gains `val advice: AdviceStats = AdviceStats()`, parsed leniently in `fromJson` (missing object or missing keys → zeros). Tasks 7/9 consume `EngineStats.advice`.

- [ ] **Step 1: Write the failing test**

```kotlin
package io.github.romanvht.byedpi.data

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineStatsAdviceTest {
    @Test fun `parses advice object`() {
        val s = EngineStats.fromJson("""{"running":true,"advice":{"torst":3,"tls_err":1,"redirect":2,"connect":0,"ret":5}}""")
        assertEquals(3, s.advice.torst); assertEquals(1, s.advice.tlsErr)
        assertEquals(2, s.advice.redirect); assertEquals(0, s.advice.connect); assertEquals(5, s.advice.ret)
    }
    @Test fun `missing advice object yields zeros`() {
        val s = EngineStats.fromJson("""{"running":true}""")
        assertEquals(AdviceStats(), s.advice)
    }
    @Test fun `partial advice object yields zeros for missing keys`() {
        val s = EngineStats.fromJson("""{"running":true,"advice":{"torst":7}}""")
        assertEquals(7, s.advice.torst); assertEquals(0, s.advice.tlsErr); assertEquals(0, s.advice.ret)
    }
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `.\gradlew :app:testDebugUnitTest --tests "io.github.romanvht.byedpi.data.EngineStatsAdviceTest"`
Expected: FAIL (compile error — `advice`/`AdviceStats` unresolved).

- [ ] **Step 3: Implement**

In `EngineStats.kt`: add `AdviceStats` (defaults all zero); add `advice: AdviceStats = AdviceStats()` to the `EngineStats` data class; in `fromJson`, parse via the file's existing lenient helpers (`optInt(vararg keys, default)` pattern — reuse `firstPresent` for `torst`/`tls_err`/`redirect`/`connect`/`ret` snake_case keys; missing `advice` object → default).

- [ ] **Step 4: Run to verify it passes**

Run: same `--tests` command. Expected: PASS (3 tests).

- [ ] **Step 5: Commit**

```
git add -- app/src/main/java/io/github/romanvht/byedpi/data/EngineStats.kt app/src/test/java/io/github/romanvht/byedpi/data/EngineStatsAdviceTest.kt
git commit -m "stats: parse engine ADVICE counters into EngineStats.advice"
```

---

### Task 3: `lab/StrategyArgs` + Part F flag vocabulary

**Files:**
- Create: `app/src/main/java/io/github/romanvht/byedpi/lab/StrategyArgs.kt` (port of `$SRC\...\lab\StrategyArgs.kt`, 149 lines)
- Test: `app/src/test/java/io/github/romanvht/byedpi/lab/StrategyArgsForkTest.kt` (create)

**Interfaces:**
- Consumes: fork getopt table = source of truth `app/src/main/cpp/byedpi/main.c` `options[]` + `help_text`/`help_text2`.
- Produces: `StrategyArgs.parse(raw: String, sni: String = "google.com"): ParsedStrategy?` (tokenize → validate → normalize; null on ANY violation), the validation tables (`WITH_ARG`, `FLAGS`, `LONG`, `FORBIDDEN`, ranges in `check()`), and the normalized-string form used as dedup key in Task 9. Tasks 4/7/9 consume these.

- [ ] **Step 1: Port the file**

Copy `$SRC\...\lab\StrategyArgs.kt` → fork `lab/StrategyArgs.kt`, keep package `io.github.romanvht.byedpi.lab`. Then apply Part F deltas:

- Add to `WITH_ARG`/`FLAGS`/`LONG` per the fork table (cross-check EVERY item against `options[]` in main.c — engine table wins over this list if they disagree): `-J/--hrr`; `ret=N` item inside `-A`; `--tamper-window`; `--seg-delay pos:ms` (repeatable, pos 1..64, ms 1..5000, max 8 entries — same parse shape as main.c's strtol-on-':' logic); `--fix-seg ms` (1..2000); `--autottl`; `--tls-pad`; `--drop-quic`; `--quic-rand`; `--quic-upgrade`; `--rst`; `--udp-ttl`; `--udp-pad`; `--fake-data2`; `--udp-fake2`; `--disorder-ttl`.
- Host-cache flags (`--host-cache-file` etc.): parser TOLERATES them (never rejected), but they are never seeded/generated — `NativeEngine.configuration` auto-appends `--host-cache-file`.
- `FORBIDDEN` recheck letter-by-letter against fork `options[]`: source set {i p D w E B C}; `-J` MUST be allowed; long-only OPT_* (≥256) don't collide with letters. Keep source FORBIDDEN unless the fork table shows a letter conflict.
- Ranges in `check()` mirror main.c's validated bounds (seg-delay pos/ms, fix-seg, await-int, etc.).

- [ ] **Step 2: Write the failing test** (RED)

`StrategyArgsForkTest.kt` cases (each a `parse()` assertion):
- Representative full fork-flag line parses non-null: `-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1 --tls-pad 1500 -J -A a1,ret=1 --seg-delay 1:30 --fix-seg 100 --tamper-window 200 --drop-quic --quic-rand 3 --autottl --rst --udp-ttl 64 --udp-pad 10 --disorder-ttl 2`
- LTE-winner baseline parses: `-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1`
- Each of the 24 REAL lines in `app/src/main/assets/proxytest_strategies.list` (after `{sni}` replacement with `"google.com"`) parses non-null — embed the file content check by reading the asset file from disk in the test (`File("app/src/main/assets/proxytest_strategies.list")` relative to module dir; unit tests run with module dir as CWD) OR, if path-fragile, embed the 24 lines as a constant list. Prefer disk-read with a graceful skip-if-missing ONLY if the embed is impractical; embed is preferred (deterministic).
- Rejects: `--seg-delay 65:30` (pos>64), `--seg-delay 1:5001` (ms>5000), `--fix-seg 2001`, `-i` (forbidden), unknown `--nope`.
- Tolerates: `--host-cache-file /data/x/hc.bin` present alongside valid flags → non-null.

- [ ] **Step 3: Run to verify it fails**

Run: `.\gradlew :app:testDebugUnitTest --tests "io.github.romanvht.byedpi.lab.StrategyArgsForkTest"`
Expected: FAIL (class not yet complete / rejects fork flags).

- [ ] **Step 4: Implement deltas until green**, then run again → PASS.

- [ ] **Step 5: Commit**

```
git add -- app/src/main/java/io/github/romanvht/byedpi/lab/StrategyArgs.kt app/src/test/java/io/github/romanvht/byedpi/lab/StrategyArgsForkTest.kt
git commit -m "lab: port StrategyArgs with fork flag vocabulary (Part F)"
```

---

### Task 4: Families, mutations, tuning + tests

**Files:**
- Create: `app/src/main/java/io/github/romanvht/byedpi/lab/StrategyFamilies.kt` (port, 264 lines)
- Create: `app/src/main/java/io/github/romanvht/byedpi/lab/StrategyMutations.kt` (port, 282 lines)
- Create: `app/src/main/java/io/github/romanvht/byedpi/lab/StrategyTuning.kt` (port, 137 lines)
- Test: `app/src/test/java/io/github/romanvht/byedpi/lab/StrategyFamiliesTest.kt` (port), `StrategyTuningTest.kt` (port), `StrategyMutationsLongOptTest.kt` (create)

**Interfaces:**
- Consumes: Task 3 `StrategyArgs` tables + `parse()`/normalized output; source `$SRC\...\lab\Strategy{Families,Mutations,Tuning}.kt`.
- Produces: family CATALOG (ordered by robustness), mutation generator, tuning helpers consumed by Task 9 LabRunner.

- [ ] **Step 1: Write the failing mutation test** (RED — ruling 6)

`StrategyMutationsLongOptTest.kt`: mutations of a strategy containing long options (e.g. `-X --tls-pad 1500 --drop-quic -J`) produce non-null mutated candidates (source `parseGroups` returns null on ANY `--x` → port must tolerate long options and return groups); mutated candidates re-parse via `StrategyArgs.parse` non-null; `StrategyMutations` uses the SHARED `StrategyArgs` `WITH_ARG` table (source's private copy misses `A`/`n`/`L` — verify a strategy with `-A`, `-n`, `-L`... actually `-n`/`-L` may not exist in fork: instead assert `-A ...,ret=N` survives mutation round-trip).

- [ ] **Step 2: Port StrategyFamilies.kt + StrategyMutations.kt + StrategyTuning.kt**, applying deltas:
  - Families (new, templates file-free per ruling 5): HRR (`-J` ad-hoc appended to SPLIT), RET-TRIGGER (`-A ...,ret=N` ad-hoc to AUTO), TAMPER-WINDOW (`--tamper-window N`), SEG-DELAY (`--seg-delay pos:ms`), FIX-SEG (`--fix-seg ms`, ad-hoc to SPLIT), QUIC (`--drop-quic` / `--quic-rand N` / `--quic-upgrade`), TLS-PAD (`--tls-pad N`, ad-hoc to SPLIT/TLSREC), AUTO-TTL (`--autottl`, ad-hoc to FAKE_TTL). Re-sort CATALOG by robustness (source order for existing families; new families placed per flag risk: conservative QUIC/TLS-PAD before pacing flags SEG-DELAY/FIX-SEG).
  - Mutations: add seg-delay jitter (`pos:ms` small variation), ret sweep (`ret=N` 1..3), `-J` toggle on SPLIT candidates.
  - StrategyMutations: delete its private `WITH_ARG` copy; use `StrategyArgs` tables; `parseGroups` tolerates long options.
  - No `{blob:}`/`{listfile:}` templates anywhere in the catalog.

- [ ] **Step 3: Port StrategyFamiliesTest.kt + StrategyTuningTest.kt** (adapt imports only; if a test asserts old CATALOG order/contents, update assertions to the new catalog — the new catalog is the spec'd behavior).

- [ ] **Step 4: Run**

Run: `.\gradlew :app:testDebugUnitTest --tests "io.github.romanvht.byedpi.lab.Strategy*"`
Expected: PASS (mut-test RED→GREEN through the port; ported tests green).

- [ ] **Step 5: Commit**

```
git add -- app/src/main/java/io/github/romanvht/byedpi/lab/StrategyFamilies.kt app/src/main/java/io/github/romanvht/byedpi/lab/StrategyMutations.kt app/src/main/java/io/github/romanvht/byedpi/lab/StrategyTuning.kt app/src/test/java/io/github/romanvht/byedpi/lab/
git commit -m "lab: port strategy families/mutations/tuning with fork-flag families (Part F)"
```

---

### Task 5: Rich prober — `utility/ProbeFailureKind` + `utility/LabProber`

**Files:**
- Create: `app/src/main/java/io/github/romanvht/byedpi/utility/ProbeFailureKind.kt` (from `$SRC\...\utility\ProbeOutcome.kt`, 195 lines — enum + pure-JVM outcome logic)
- Create: `app/src/main/java/io/github/romanvht/byedpi/utility/LabProber.kt` (from `$SRC\...\utility\SiteCheckUtils.kt` rich variant, 292 lines — rename class `LabProber`)
- Test: `app/src/test/java/io/github/romanvht/byedpi/utility/ProbeVerdictTest.kt` (port of `$SRC\...\utility\ProbeVerdictTest.kt`)

**Interfaces:**
- Consumes: source prober files; fork's `SiteCheckUtils`/`SiteResult`/`TestResult` UNTOUCHED (ruling 2).
- Produces: `enum class ProbeFailureKind { DNS_FAIL, CONNECT_TIMEOUT, STALLED, RST_IMMED, TLS_ERROR, BLOCK_PAGE, HTTP_ERROR, CORRUPTED, TRUNCATED, TOO_SMALL, UNKNOWN }`; `data class LabSiteResult` with source's rich fields (site, success/total counts, responseTimeMs/avgLatencyMs, bytes, kbps, failure: ProbeFailureKind?, stallMs, attemptPauseMs); `LabProber` check API consumed by Task 9 (signature: mirror source's check entry point, adapted to fork's plain-Socket style — NO Network binding per Part G).

- [ ] **Step 1: Port ProbeFailureKind.kt** (enum + pure outcome/verdict logic from ProbeOutcome.kt).

- [ ] **Step 2: Port LabProber.kt**

Copy rich SiteCheckUtils → `LabProber`; rename class; result type `LabSiteResult` (own data class — do NOT reuse fork's `data.TestResult.SiteResult`); strip ANY network-binding parameter (Part G: probes follow the phone default network); keep stall-detect, kbps accounting, attemptPause, confirm-pause behavior. Re-verify no API ≥22 unguarded (source is minSdk-21-safe per recon §12).

- [ ] **Step 3: Port ProbeVerdictTest.kt**, adapt imports (ProbeFailureKind/verdict names), run:

Run: `.\gradlew :app:testDebugUnitTest --tests "io.github.romanvht.byedpi.utility.ProbeVerdictTest"`
Expected: PASS. (Pure-JVM verdict logic — no sockets in tests.)

- [ ] **Step 4: Compile check** `.\gradlew :app:assembleDebug` → BUILD SUCCESSFUL.

- [ ] **Step 5: Commit**

```
git add -- app/src/main/java/io/github/romanvht/byedpi/utility/ProbeFailureKind.kt app/src/main/java/io/github/romanvht/byedpi/utility/LabProber.kt app/src/test/java/io/github/romanvht/byedpi/utility/ProbeVerdictTest.kt
git commit -m "lab: port rich prober as utility/LabProber + ProbeFailureKind (Part B)"
```

---

### Task 6: LLM stack + support classes

**Files:**
- Create (ports from `$SRC\...\lab\`): `LlmParams.kt` (48), `LlmClient.kt` (407), `SessionCompactor.kt` (143), `LlmDiscovery.kt` (190), `LabNetwork.kt` (253, WITH Part G strips), `LabNotifications.kt` (166), `LabStore.kt` (246), `LabConfig.kt` (55, minus test_net)
- Test: `app/src/test/java/io/github/romanvht/byedpi/lab/LlmUrlTest.kt` (create — URL normalization cases)

**Interfaces:**
- Consumes: OpenAI-compatible API contract from source `LlmClient` as authority (spec ruling 4: websearch down).
- Produces: `LlmClient.chat(...)` (retry ladder full→no-optional→minimal body, SSE streaming, circuit-breaker hooks, `openConnection(llmNetwork)` binding KEPT — LLM side lives in app process); `LlmDiscovery` (LAN scan + adb-reverse mode, LLM-side binding kept); `LabStore` (results + model-suggestions persistence); `LabConfig` (settings data, prefs file `"lab"`, ~30 fields, NO test_net); `LabNotifications` (API 26+ guarded).

- [ ] **Step 1: Write failing URL-normalization test** — `LlmUrlTest.kt`: base URL `http://127.0.0.1:1234/v1` → chat endpoint resolves per source behavior; missing `/v1` suffix and trailing-slash variants normalize identically to source (read source `LlmClient` URL-normalization code first; assert its exact behavior — 3+ cases).

- [ ] **Step 2: Port the 8 files**, deltas:
  - `LabNetwork.kt`: DROP probe-side binding — `bindAppProcess` and any probe `setNetwork` plumbing (Part G; call-site table: recon §11). KEEP LLM-side: `openConnection(llmNetwork)` support, LAN/USB discovery helpers, connectivity checks.
  - `LabConfig.kt`: remove `test_net` fields (Part G UI strip); keep port=1081 default, baseUrl LM Studio default, sni, maxMinutes, LLM fields.
  - All others: 1:1 ports; re-verify minSdk-21 guards (source has them per recon §12); package `io.github.romanvht.byedpi.lab`.

- [ ] **Step 3: Run** `.\gradlew :app:testDebugUnitTest --tests "io.github.romanvht.byedpi.lab.LlmUrlTest"` → PASS. Then `.\gradlew :app:assembleDebug` → SUCCESS (compiles into fork).

- [ ] **Step 4: Commit**

```
git add -- app/src/main/java/io/github/romanvht/byedpi/lab/ app/src/test/java/io/github/romanvht/byedpi/lab/LlmUrlTest.kt
git commit -m "lab: port LLM stack (client/discovery/compactor), notifications, store, config (Parts E/G)"
```

---

### Task 7: PromptBuilder + ADVICE in prompts

**Files:**
- Create: `app/src/main/java/io/github/romanvht/byedpi/lab/PromptBuilder.kt` (port, 403 lines)
- Test: `app/src/test/java/io/github/romanvht/byedpi/lab/PromptBuilderTest.kt` (create)

**Interfaces:**
- Consumes: Task 2 `EngineStats.advice`/`AdviceStats`; Task 3 flag vocabulary; source `$SRC\...\lab\PromptBuilder.kt` (CORE Allowed/Forbidden lines :357–358; OUTPUT JSON schema :385–413 — schema VERBATIM unchanged).
- Produces: `PromptBuilder.system()`, `.user(results)` (per-strategy rows + ADVICE block), `.summaryUser(...)` (baseline + best advice) — consumed by Task 9.

- [ ] **Step 1: Write the failing test**

`PromptBuilderTest.kt`: build prompts from fake strategy results carrying `AdviceStats(torst=3, tlsErr=1, redirect=2, connect=0, ret=5)`; assert `user()` output contains the ADVICE block with those numbers and each strategy's name; assert the Allowed-flags section contains `--seg-delay`, `--fix-seg`, `--tamper-window`, `-J`, `ret=`, `--tls-pad`, `--drop-quic`, `--autottl`; assert `summaryUser()` contains baseline+best advice. (Construct fake inputs with whatever minimal types PromptBuilder takes — read the source signature first; if it takes `lab.StrategyResult` from `LabTypes.kt` — likely — port `LabTypes.kt` in THIS task as well (pure data types, depends only on Task 2's `AdviceStats`); Task 8 then ports the remaining support files and its tests.)

- [ ] **Step 2: Run → FAIL** (RED).

- [ ] **Step 3: Port PromptBuilder.kt**, deltas:
  - Hardcoded "Allowed:" list (~:357) → fork's full flag surface (from `help_text`/`help_text2` in main.c): all flags Task 3 added, with exact syntax (`--seg-delay pos:ms` repeatable, `--fix-seg ms`, `-A ...,ret=N`, `-J`, `--tamper-window N`, `--tls-pad N`, QUIC trio, `--autottl`, `--rst`, `--udp-ttl`, `--udp-pad`, `--disorder-ttl`).
  - Forbidden list recheck vs source (no fork-legal flag may stay forbidden; `-J` legal).
  - `user()`: per-strategy ADVICE column/block (torst/tls_err/redirect/connect/ret) — engine evidence for the model (high redirect → DPI intercepting TLS; high torst without ret → connections killed pre-response).
  - `summaryUser()`: advice baseline + best.
  - OUTPUT JSON schema: VERBATIM from source.

- [ ] **Step 4: Run → PASS.**

- [ ] **Step 5: Commit**

```
git add -- app/src/main/java/io/github/romanvht/byedpi/lab/PromptBuilder.kt app/src/test/java/io/github/romanvht/byedpi/lab/PromptBuilderTest.kt
git commit -m "lab: port PromptBuilder with fork flag docs + ADVICE in prompts (Parts A/F)"
```

---

### Task 8: Lab support types + confirm/verdicts/winners + tests

**Files:**
- Create: `app/src/main/java/io/github/romanvht/byedpi/lab/LabTypes.kt` (port, 105), `ConfirmPolicy.kt` (63), `WinnersCache.kt` (167), `LabVerdicts.kt` (90)
- Test (ports): `app/src/test/java/io/github/romanvht/byedpi/lab/ConfirmPolicyTest.kt`, `WinnersCacheTest.kt`, `LabVerdictsTest.kt`

**Interfaces:**
- Consumes: source lab files; `LabSiteResult`/`ProbeFailureKind` (Task 5).
- Produces: `StrategyResult` (lab-side, incl. `advice: AdviceStats` field — Task 2 type), `ConfirmPolicy` (3/3 confirm, PAUSE 2000ms, MAX_DEMOTES 3), `WinnersCache`, verdict types — consumed by Tasks 9/10.

- [ ] **Step 1: Port the 3 test classes first** (imports only) → run → FAIL (classes missing). This is the RED baseline for the port.

- [ ] **Step 2: Port LabTypes.kt, ConfirmPolicy.kt, WinnersCache.kt, LabVerdicts.kt** 1:1; add `advice: AdviceStats = AdviceStats()` to lab `StrategyResult` (Part A carrier). Coexistence note: `lab.StrategyResult` vs fork's `data.StrategyResult` both exist — no imports collide (Lab files use lab-side).

- [ ] **Step 3: Run** `.\gradlew :app:testDebugUnitTest --tests "io.github.romanvht.byedpi.lab.*"` → all lab tests PASS (Confirm/Winners/Verdicts + earlier Strategy*/LlmUrl).

- [ ] **Step 4: Commit**

```
git add -- app/src/main/java/io/github/romanvht/byedpi/lab/ app/src/test/java/io/github/romanvht/byedpi/lab/
git commit -m "lab: port LabTypes/ConfirmPolicy/WinnersCache/LabVerdicts + tests"
```

---

### Task 9: LabRunner — lifecycle, ADVICE snapshot, seeds

**Files:**
- Create: `app/src/main/java/io/github/romanvht/byedpi/lab/LabRunner.kt` (port, 1059 lines)
- Test: port `app/src/test/java/io/github/romanvht/byedpi/lab/LabLogicTest.kt` (405), `LabPipelineSimTest.kt`; create `SeedLoaderTest.kt`

**Interfaces:**
- Consumes: Tasks 3–8 outputs; fork runtime: `NativeEngine` (ctor `(context, Mode.Proxy, initialPid=0, foreground=false)`, `connect()`, `start(configuration)`, `awaitExit()`, `stop()`, `queryStats(timeoutMs)`), `ServiceManager.waitStop()` (public, suspend), `TestService.isRunning`/`SmartStrategySynthesizer.isRunning` (public), `ByeDpiProxyPreferences.expandMacros(cmd, context)`, `NetworkProfileUtils.saveActiveCmdArgs(context, command)`, `HistoryUtils.addCommand(command)`, `EngineStats.fromJson`+`.advice`.
- Produces: `LabRunner` (round loop, probe/confirm/apply, circuit breaker) + seed loader consumed by Task 10 LabActivity.

- [ ] **Step 1: Write the failing seed test** (RED)

`SeedLoaderTest.kt` — pure function extracted for testability: `fun dedupeSeeds(raw: List<String>): List<String>` (dedup key = normalized parse output; unparseable lines dropped WITH log, valid lines kept in order). Cases: duplicate `-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1` vs itself with different whitespace → 1 entry; LTE-winner + `--tls-pad 1500` variant → 2 entries; garbage line → dropped; the 24 real proxytest lines (embedded constant) → ≥20 survive (fork flags parse per Task 3).

- [ ] **Step 2: Port LabRunner.kt**, deltas (each pinned):
  - **Part E lifecycle:** before the run — `ServiceManager.waitStop()` ONCE (TestService :193 pattern); busy-guard at start: refuse if `TestService.isRunning || SmartStrategySynthesizer.isRunning`; per-strategy engine = `NativeEngine(applicationContext, Mode.Proxy, foreground = false)` + `start(configuration)` on port **1081**; teardown NonCancellable finally + retry loop (TestService :320–336 pattern); engine seq per source minus setNetwork: connect → start → delay 150 → waitForPort(4s); finally stop + waitForPort(2.5s).
  - **Part G strips:** remove ALL probe-side network calls — source LabRunner :171–177, :693–696, :702 (`setNetwork`), :742 (unbind/bindAppProcess). Probes follow the phone default network.
  - **Part A advice snapshot:** after site checks complete, BEFORE engine stop — `queryStats()` → `EngineStats.fromJson` → `result.advice`; if engine already exited (select-race loss), snapshot stays zeros. Capture point mirrors TestService's `select { engineExit / check }` structure.
  - **Seeds:** `loadBaseStrategies(context)` reads assets `proxytest_strategies.list` (24) + `lab_strategies.txt` (20) → `{sni}` replacement EXACTLY as TestService :344 (`.replace("{sni}", "\"$sniValue\"")`, quoted) → `dedupeSeeds` → candidate pool. **Investigate first:** how `{blob:...}`/`{listfile:...}` placeholders resolve in the TestService flow (check `ByeDpiProxyPreferences.expandMacros` call sites — ServiceManager/NativeEngine.configuration) and replicate that same resolution for Lab seeds at probe time; do NOT invent a new mechanism.
  - **Apply:** confirmed-only (ConfirmPolicy 3/3) → `NetworkProfileUtils.saveActiveCmdArgs(context, command)` (profile-aware) + `HistoryUtils.addCommand(command)` + restart if running (source flow adapted to fork's restart: `ServiceManager.restart(context, mode)` — check its isBusyTesting skip semantics and guard Lab's own run state accordingly).
  - Circuit breaker (source :362–373), maxMinutes 240, PAUSE 2000, MAX_DEMOTES 3: as source.
  - All LLM calls go through Task 6 `LlmClient` (no direct HttpURLConnection in LabRunner).

- [ ] **Step 3: Port LabLogicTest.kt + LabPipelineSimTest.kt** (adapt imports; LabProber renames; if a test drives the engine directly, replace with the sim harness the source test already uses — these are pure-JVM pipeline sims).

- [ ] **Step 4: Run**

Run: `.\gradlew :app:testDebugUnitTest --tests "io.github.romanvht.byedpi.lab.*"`
Expected: PASS — ALL lab tests green (StrategyArgsFork, Strategy*, LlmUrl, Confirm, Winners, Verdicts, LabLogic, LabPipelineSim, SeedLoader).

- [ ] **Step 5: Commit**

```
git add -- app/src/main/java/io/github/romanvht/byedpi/lab/LabRunner.kt app/src/test/java/io/github/romanvht/byedpi/lab/
git commit -m "lab: port LabRunner with fork lifecycle, ADVICE snapshots, seed loading (Parts A/E/G)"
```

---

### Task 10: Resources — strings, colors, assets, menu, cleartext

**Files:**
- Modify: `app/src/main/res/values/strings.xml` (RU default — Lab block), `values-en/`, `values-tr/`, `values-vi/`, `values-kk/strings.xml`
- Modify: `app/src/main/res/values/colors.xml` (add 3 lab colors), CREATE `app/src/main/res/values-night/colors.xml`
- Modify: `app/src/main/res/menu/menu_main.xml` (add `action_ai_lab`)
- Modify: `app/src/main/AndroidManifest.xml` (`usesCleartextTraffic="true"`)
- Create: `app/src/main/assets/lab_sites.txt`, `app/src/main/assets/lab_strategies.txt` (verbatim copies from source assets)
- Check: `app/src/main/res/values/themes.xml` (port source `themes.xml:27` MaterialCardView strokeColor style IF `activity_lab.xml` references it — Task 11 will confirm)

**Interfaces:**
- Produces: string resources (`ai_lab` + Lab block), `@color/lab_card_stroke` (`#22000000` day / `#33FFFFFF` night), `lab_journal_bg` (`#FFFFFFFF` / `#FF242429`), `lab_hero_bg` (`#0D5976DF` / `#225976DF`), assets consumed by Task 9's seed loader (already wired) and Task 11 UI, menu id `action_ai_lab`.

- [ ] **Step 1: Assets** — copy `$SRC\app\src\main\assets\lab_sites.txt` (23 lines) + `lab_strategies.txt` (20 lines) verbatim to fork assets. Verify line counts.

- [ ] **Step 2: Strings** — port source Lab string block (`$SRC\app\src\main\res\values\strings.xml:330–430` + `ai_lab` :4; RU text) into fork `values/strings.xml` (fork default locale = RU — confirmed). Then check source `values-en/tr/vi/kk` for the same keys: port every existing translation; for keys missing in a locale, add the translation yourself (concise, technical terms kept; Russian source meaning preserved).

- [ ] **Step 3: Colors** — append the 3 lab colors to fork `values/colors.xml`; create `values-night/colors.xml` with night values (from source `values-night/colors.xml`).

- [ ] **Step 4: Menu** — add to `menu_main.xml` (source item verbatim shape):
```xml
<item android:id="@+id/action_ai_lab"
    android:orderInCategory="0"
    android:title="@string/ai_lab"
    app:showAsAction="never" />
```

- [ ] **Step 5: Cleartext** — add `android:usesCleartextTraffic="true"` to `<application>` (spec ruling 3; LM Studio/adb-reverse/LAN all plaintext, targetSdk 34 blocks by default).

- [ ] **Step 6: Verify** — `.\gradlew :app:assembleDebug` → BUILD SUCCESSFUL (resources merge; menu item inert until Task 11 branch).

- [ ] **Step 7: Commit**

```
git add -- app/src/main/res app/src/main/assets app/src/main/AndroidManifest.xml
git commit -m "lab: resources (strings 5 locales, colors+night, assets, menu item, cleartext)"
```

---

### Task 11: LabActivity + layout + journal + entry point

**Files:**
- Create: `app/src/main/java/io/github/romanvht/byedpi/activities/LabActivity.kt` (port of `$SRC\...\lab\LabActivity.kt`, 1641 lines → fork `activities/` package, ruling 7)
- Create: `app/src/main/java/io/github/romanvht/byedpi/lab/LabJournal.kt` (port, 347 lines — card log view)
- Create: `app/src/main/res/layout/activity_lab.xml` (port of `$SRC\...\res\layout\activity_lab.xml`, 1431 lines) + `lab_spinner_item.xml`/`lab_spinner_dropdown_item.xml` if referenced
- Modify: `app/src/main/AndroidManifest.xml` (activity entry), `app/src/main/java/io/github/romanvht/byedpi/activities/MainActivity.kt` (menu branch)

**Interfaces:**
- Consumes: Tasks 6/8/9 (LabRunner, LabConfig, LabStore), Task 10 (strings/colors/menu/assets).
- Produces: working Lab screen; MainActivity menu branch; manifest entry.

- [ ] **Step 1: Port LabJournal.kt** 1:1 (colors via `@color/lab_journal_bg` etc.).

- [ ] **Step 2: Port activity_lab.xml** — copy layout; keep ALL ~75 ids (Kotlin refs); restyle deltas per Part C: toolbar → fork pattern (`MaterialToolbar android:id="@+id/toolbar"` root-level, consumed by `setupToolbar()`); card backgrounds → fork attrs (`?attr/appCardBg` where source used hardcoded white/gray — map each source color to its fork equivalent; lab_* colors resolve day/night via Task 10 resources); TabLayout (Подбор/Настройки/Итоги) stays — material 1.13.0 provides it, works under fork's M2-components+M3-dynamic theme.

- [ ] **Step 3: Port LabActivity.kt** → `activities/LabActivity.kt`, deltas:
  - `class LabActivity : BaseActivity()` + `setupToolbar()` in onCreate (BaseActivity pattern, fork `activities/BaseActivity.kt:36`); package `io.github.romanvht.byedpi.activities`; update imports.
  - **Part G UI strips:** remove test-network spinners/checkbox + `bring-up` UI (LabNetwork call sites recon §11: LabActivity :925–932/:866/:974 probe-side; :197-type LLM-side stays); remove `LabConfig.test_net` references.
  - **Guard (ruling 4):** on start — if `TestService.isRunning || SmartStrategySynthesizer.isRunning` → toast/snackbar "busy" + return (no silent start).
  - `start()`: port as source (:647–755: maxMinutes=240, port=1081, notification-permission TIRAMISU guard kept as-is); scan/check flows kept; apply dialog only `Verdict.FOUND`; prefs load/save file `"lab"` kept.
  - `loadBaseStrategies` → Task 9's seed loader (dedup pipeline).
  - Re-verify minSdk-21 guards on every API touch (source guarded per recon §12).

- [ ] **Step 4: Manifest + MainActivity**

Manifest (inside `<application>`, next to other activities):
```xml
<activity android:name=".activities.LabActivity"
    android:label="@string/ai_lab"
    android:exported="false"
    android:launchMode="singleTop"
    android:configChanges="orientation|screenSize|keyboardHidden|screenLayout|smallestScreenSize"
    android:windowSoftInputMode="adjustResize" />
```
MainActivity `onOptionsItemSelected` (:332, pattern of `action_stats` :339–340):
```kotlin
R.id.action_ai_lab -> {
    startActivity(Intent(this, LabActivity::class.java))
    true
}
```

- [ ] **Step 5: Verify** — `.\gradlew :app:assembleDebug` → BUILD SUCCESSFUL; `.\gradlew :app:testDebugUnitTest` → full suite PASS (existing 6 fork test files included).

- [ ] **Step 6: Commit**

```
git add -- app/src/main/java/io/github/romanvht/byedpi/activities/ app/src/main/java/io/github/romanvht/byedpi/lab/LabJournal.kt app/src/main/res/layout/ app/src/main/AndroidManifest.xml
git commit -m "lab: LabActivity + layout + journal, fork UI patterns, menu entry (Parts C/D)"
```

---

### Task 12: TestActivity entry + full verification + device install

**Files:**
- Modify: `app/src/main/res/layout/activity_proxy_test.xml` (AI Lab button), `app/src/main/java/io/github/romanvht/byedpi/activities/TestActivity.kt` (click → LabActivity)

**Interfaces:**
- Consumes: everything above. Produces: second entry point (spec Goal 4: «встроенное не помогло» path), device-ready APK.

- [ ] **Step 1: Add "AI Lab" button** — always-visible (spec: no "bad results" gate; fallback framing is a recommendation, not a gate), placed next to Synth/Apply controls (placement choice at implementation — read the layout first; keep it out of the results list). Click → `startActivity(Intent(this, LabActivity::class.java))` with the SAME busy-guard behavior as the menu path (LabActivity self-guards; button just launches). String: `@string/ai_lab` (already ported).

- [ ] **Step 2: Full unit suite**

Run: `.\gradlew :app:testDebugUnitTest`
Expected: PASS — ALL tests (6 existing fork files + ported Lab suite + new tests). Any pre-existing failure NOT caused by this work → stop and investigate per systematic-debugging before proceeding.

- [ ] **Step 3: Engine strict compile re-check** (Task 1 files untouched since, but cheap insurance): run Task 1 Step 5 clang loop → zero new warnings.

- [ ] **Step 4: Build + install**

Run: `.\gradlew :app:assembleDebug` then `adb -s b02d55cd install -r app\build\outputs\apk\debug\app-arm64-v8a-debug.apk`
Expected: BUILD SUCCESSFUL; install `Success`.

- [ ] **Step 5: Smoke checklist for user** (report, don't run — user tests personally):
  1. MainActivity menu → «AI Lab» opens Lab screen (3 tabs render).
  2. TestActivity → AI Lab button opens same screen.
  3. Lab Settings tab: base URL reachable (LM Studio on desktop via `adb reverse tcp:1234 tcp:1234`, or LAN IP); check-connection works.
  4. Short run: start selection with 1–2 strategies; main engine stops, throwaway engine runs on 1081, site checks produce journal entries; ADVICE numbers visible per strategy; confirmed strategy → apply writes to current profile; VPN restarts with it.
  5. logcat tag `proxy`: no crashes; `ADVICE_SUMMARY` still logs.

- [ ] **Step 6: Commit**

```
git add -- app/src/main/res/layout/activity_proxy_test.xml app/src/main/java/io/github/romanvht/byedpi/activities/TestActivity.kt
git commit -m "lab: TestActivity entry point + full-suite verification"
```

---

## Post-plan (NOT this plan's tasks)

- Task #5 (AGENTS.md): hufrea/byedpi MIT attribution in THIRD_PARTY_NOTICES.md + `CIADPI_VERSION` 17.3-max → 17.6-max decision.
- Update AGENTS.md session brief + long-term memory (user's queued ask).
- Final whole-branch review (executing-plans): reviewer subagent on diff `8e058db..HEAD` + plan + spec; fix pass for Critical/Important.