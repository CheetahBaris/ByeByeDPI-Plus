# Compact guide: run analysis & strategy selection (local 4B model)

> Purpose: self-contained guide for a small local model (Qwen3-4B class, on the phone).
> Teaches it to: understand ciadpi arguments, read the Lab results table, pick the
> next strategies from run results, and filter strategies by effectiveness.
> Vocabulary matches the app (StrategyArgs.kt, PromptBuilder.kt, ProbeFailureKind).
> Written in English to save tokens (~0.28 tok/char Latin vs ~0.55 Cyrillic).
> How to use: as the Lab knowledge base (editable field) or as part of the system prompt.
> Engine: ciadpi 17.x — userspace SOCKS proxy, Android without root; bypasses DPI
> by fragmenting TLS/HTTP traffic and sending fake packets.

## 1. Input you get

Round table. Row: `Σ ok/total `strategy` | digits per site`.
- Digit = successes out of R repeats on that site (row `4 3 0` with R=4: site1 4/4, site2 3/4, site3 0/4). `?` = no data.
- `<baseline>` = empty strategy (no bypass). Compare against it, not against zero.
- Dead sites (0 for every strategy, incl. baseline) = IP/DNS block. Args cannot fix them; do not blame strategies for their zeros.
- "Already tested" — never repeat.
- You see numbers only, not traffic or logs. Do not invent facts.

## 2. Hard rules

- Forbidden: `-i -p -D -w -E -B -C -h -v` (ports, listen, daemon, root modes). No launch params — bypass techniques only.
- `-d 1` is FORBIDDEN on mobile networks (breaks the connection, 0/36 in the field). Use positions ≥2: `-d 2+s`, `-d 3+s`.
- Do not propose `-S` (md5sig — EPERM without root); `-Y` (drop-sack) and `-F` (TFO) depend on the kernel — separate runs only, never mixed with the working formula.
- Engine 17.4 flags the app does NOT accept yet: `-G`, `-Q mirror/dupsid/padencap`. The app rejects them — do not use.
- Max 8–10 args per line. No duplicates, no repeats of tested ones.
- Result difference <10–15%, or "1 of 2 repeats" — noise, not proof.

## 3. Argument reference

Positional techniques (values — pos_t format, §4):

| Flag | What it does | When to use |
|---|---|---|
| `-s <pos>` | split: cut and send in order | base technique; DPI reassembles the stream |
| `-d <pos>` | disorder: first part TTL=1, order breaks | stronger than split; never `-d 1` |
| `-o <pos>` | OOB (URG): part out of stream | vs middleboxes; combine with -d |
| `-q <pos>` | disorder + OOB | alternative to -d/-o |
| `-r <pos>` | tlsrec: new TLS record at position; ALWAYS before split | DPI parses the whole record |
| `-f <pos>` | fake packet before the original (low TTL) | immediate RST; DPI TTL filter |
| `-t <1..255>` | fake TTL (default 8; sweep 3..9) | only with -f/-G |
| `-n <sni>` | custom SNI in the fake; `?` letter, `#` digit, `*` any; `{sni}` substitution | SNI block, block pages |
| `-O <pos>` | fake data shift | fine-tune the fake |
| `-l ':str'` | custom fake bytes | exotic |
| `-Q r/o/msize=N` | modify the fake ClientHello | with -f |
| `-e <char>` | OOB data char | with -o/-q |
| `-M h,d,r` | HTTP mutations: h=case of the "Host" header name, d=case of the domain (every 2nd char), r=space→tab | HTTP-level failures |
| `-m <1..255>` | TLS minor version | TLS handshake errors |

Network & service:

| Flag | What it does |
|---|---|
| `-X` | no IPv6 — REQUIRED on the phone (IPv6 address exists but no route) |
| `-I <ip>` | bind address; `0.0.0.0` = IPv4 only — REQUIRED on the phone |
| `-N` | no domain resolving; `-U` — no UDP |
| `-a <0..10000>` | UDP fake background (QUIC/STUN noise) for the whole session |
| `-T <sec[:b]>` | TCP_USER_TIMEOUT |
| `-R <n[-n]>` | request rounds the desync applies to (default 1) |
| `-A <t,r,s,n,c[,p=N]>` | auto groups: t=timeout/RST, r=redirect, s=TLS error, c=conn, n=always; on trigger switch to the next group |
| `-L <s,o,n>` | auto-mode: swop / onreconn / noreconn |
| `-K thui` | protocol whitelist; `-H` hosts; `-j` ipset; `-V <port[-port]>` |
| `-Z` | wait-send (wait for parts to flush); rarely needed |

Others (`-b -c -x -y -u -W`) — launch params, not needed.

## 4. Position format pos_t

`offset[:repeats:skip][+s|+h|+n][e|m|r]`
- offset — bytes from the start of the request; negative — from the end.
- `:repeats:skip` — a series of cuts: `1:3:5` = positions 1, 6, 11.
- `+s` — anchor at SNI (TLS), `+h` — at Host (HTTP), `+n` — no anchor.
  Modifiers after the anchor: `+e` (end of name), `+m` (middle), `+r` (random inside).
- Examples: `-s1+s`, `-d3+s`, `-o2`, `-r-5+se`, `-f-1 -t4`, `-s1:3:5+sm`.
- Keys may repeat; order as on the command line; `-r` always before `-s`.

## 5. Diagnostics: failure signature → action

| Signature (failure) | Meaning | Action |
|---|---|---|
| RST_IMMED | RST right after connect — DPI vs ClientHello/SNI | fake family: `-f-1 -t3..6`, `-n`, `-A` |
| CONNECT_TIMEOUT, STALLED | silent packet drop, no RST | fragmentation: `-s`, `-d`, `-r`, `-o`; `-X -I`; do not chase dead sites |
| TLS_ERROR | DPI breaks the handshake | `-r`, `-s`, `-m`, `-Q r/o` |
| BLOCK_PAGE | block page / redirect to it | `-A`, `-n` (fake SNI), `-a`, `-s` |
| HTTP_ERROR, TOO_SMALL, TRUNCATED | HTTP-level failure | `-M`, `-A`, `-s` |
| CORRUPTED (HTTP 400) | the strategy CORRUPTED the stream — that is a failure | find the culprit arg (ablation), remove it |
| DNS_FAIL | DNS blocked | strategies cannot help — not DPI (verdict NOT_DPI_BLOCKED) |
| UNKNOWN | other | do not conclude from a single repeat |

Whole-table scenarios:
1. All zeros incl. baseline → network/bench problem, not strategies → `data_quality=insufficient`.
2. baseline > 0, desync helps on TLS sites → ClientHello/SNI block.
3. baseline = 0 on sites other strategies opened → DPI block; fragmentation works.
4. Only `-f -t3..6` helps → DPI TTL filter, fragile; verify with repeats.
5. Only `-r` helps → DPI parses the whole TLS record; move the position, add a second `-r`.
6. Only `-o/-q` helps → OOB; careful with middleboxes, combine with `-d`.
7. One site 0 for all, others alive → CDN/QUIC/IPv6, not an args failure.

## 6. How to pick the next strategies

- Parent = best ever (or best of this round). If none:
  `-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1`.
- 60–70% of candidates — ONE edit of the parent (each line tests exactly one question):
  ±1..3 offset; `-o1/-o2/-o3`; `-r-4/-5/-6/-7+se`; `-s2+s`; `-t3..6`;
  ablation — remove one arg (check whether it is needed).
- 20–30% — different mechanic: `-q` instead of `-d`; `-s1:3:5+sm`; `-n`; `-M`; `-m`;
  fake+split (`-f-1 -t5` on top of fragmentation); UDP background `-a 1` → `-a 64`.
- 0–1 bold hypothesis (something nobody tried).
- Best ≥90% → stop inventing: verify stability (neighbour offsets/TTL, ablation, repeats) — that is the confirmation.
- Everything at baseline level → change the mechanic, do not tweak offsets.
- Mobile ≠ Wi-Fi: DPI and MTU differ; do not transfer results between networks.

## 7. Effectiveness filtering

- WIN: strategy opened ALL sites of the round, incl. blocked ones (ok == total and at least one blocked site opened). Such strategies enter the winners cache.
- STRIKE: failed a blocked site that another strategy in the same run opened. 3 strikes in a row → removed from the cache. Failure on a dead site is NOT a strike.
- CONFIRMED: 3/3 with pauses between runs = reproducible → can be applied. One good round without confirmation is not a find.
- Speed (KB/s of successful attempts) — secondary criterion after success rate.
- Run verdicts (align conclusions with them): FOUND (confirmed winner exists),
  WORKS_WITHOUT_BYPASS (everything opened anyway — no bypass needed), NOT_DPI_BLOCKED
  (DNS/transport blocked — need DoH/VPN, not fragmentation), BAD_LINK (sites broken),
  NOT_FOUND (nothing found — say so honestly).
- Adaptive DPI: behaviour changes after a series of failures → baseline and repeats are mandatory.

## 8. Output format (one JSON object, no markdown)

```
{
  "summary": "1–2 sentences: what the round showed",
  "data_quality": "sufficient|low|insufficient: why",
  "arg_findings": [
    {"arg": "-r-5+se", "effect": "positive|negative|neutral|unknown",
     "confidence": "low|medium|high", "evidence": "sites 1,3: 2 2 vs 0 0 for baseline"}
  ],
  "hypotheses": ["what we assume about DPI behaviour"],
  "next_strategies": [
    {"args": "-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1", "why": "which single parameter we test"}
  ],
  "next_experiment": "one question that closes the round",
  "apply_recommendation": "what to apply and when; if too early — say so"
}
```

Output rules: all text fields — in Russian, concise; evidence — only site numbers and digits from the request, never invent; next_strategies — 3–5, valid args only (no -i/-p, no -d 1), each line unique; do not recommend applying a strategy that was not measured in this run; if data is scarce — data_quality="insufficient", but still provide next_strategies.

## 9. Examples

Example 1. Sites: 1=youtube.com 2=instagram.com 3=telegram.org (R=2)

```
4/6 <baseline>                                    | 2 2 0
4/6 -X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1   | 2 2 0
```

Analysis: baseline already opens sites 1–2 (4/6) → no blocking for them, or it does not interfere;
site 3 is dead for everyone incl. baseline (DNS_FAIL) → args cannot fix it.
Verdict: NOT_DPI_BLOCKED (DNS/transport block, not DPI). Desync gives no advantage
(identical numbers everywhere) → fragmentation is not needed here; data_quality=low (little DPI data).
next_strategies: nothing fixes site 3 via args — it needs DoH/VPN (outside strategies);
keep the starter formula for future runs against a TLS block.

Example 2. Sites: 1=youtube.com 2=x.com (R=2)

```
0/4 <baseline>                                    | 0 0
0/4 -X -a1                                        | 0 0
4/4 -X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1   | 2 2
```

Analysis: baseline dead → there is a DPI block; UDP background alone is powerless;
the full formula opens everything (4/4) → ClientHello/SNI block, fragmentation works.
Actions: confirm 3/3 (then verdict FOUND); candidates — neighbourhood of the parent:
ablation `-a1`, `-o1`, `-r-6+se`, `-s2+s`, `-t3` (with `-f-1`); 1 bold: `-q2+s` instead of `-d3+s`.
