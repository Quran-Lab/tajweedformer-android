# How the SDK talks to Quran Lab (2.0.3)

This page is the same in every TajweedFormer SDK (Android, iOS and macOS, web, Windows and Linux). It describes
what the SDK sends to Quran Lab, when, and what an app can change. Names of the API differ per platform; the
platform's own README gives them.

## Recitation sharing

### Every learner is asked, and the choice is theirs

Every learner is asked, under the same ask rules in every app (below), and the choice is the learner's: they can
say "Not now", stop, or delete what they shared at any time. No app can turn the ask off or be exempted from it;
the app's own sharing option is ignored since 2.0.1. The signed config the SDK downloads carries
`flags.contributions`, Quran Lab's incident switch for every app at once (not a per-app decision), and per platform
who may upload; without a signed config in force nothing is asked. Being asked is never consent: nothing is recorded
for sharing and nothing is sent before the learner answers "Share", and a learner who never answers never shares.

### Consent

- The SDK shows its sheet at most three times per install, ever. A learner who said "Share" is never asked
  again; "Not now" may lead to a later ask, a few sessions apart, until the sheet has been shown three times;
  a learner who turned sharing off after a yes is not asked again. After that, only the app's own settings
  entry point (the SDK's settings switch) turns sharing on or off. The count carries over from 2.0.0.
- The learner agrees to one wording, identified by a consent version, recorded when they agree. The SDK's
  own copy deck has version `share-2026-11-09` (deck `2026-11-19.1`, eight languages). Every shared session
  carries the version the learner actually agreed to (`consent_version`), for example `share-2026-11-07b`
  for a learner who agreed in a 2.0.0 app.
- A grant persists: a new copy deck, a new SDK version or new app wording neither pauses sharing nor asks
  again. A learner who agreed in a 2.0.0 install keeps sharing after the app moves to 2.0.1, with no sheet.
- The learner can stop at any time (uploads stop at once and the unsent queue is deleted) and delete
  everything they shared (signed with a key that never leaves the device; a one-time recovery code works
  at portal.quranlab.ai/delete). Both work whatever wording the learner agreed to.

### The default sheet, a themed sheet, or your own

1. **Default.** The SDK shows its own sheet at a good moment (SDK 4.0: never in the install's first 24 hours
   or before its third finished take; after a finished take once the app session holds a minute of recitation,
   3 seconds after it with no new take; a re-ask is a small card that opens the sheet, 14 days and 7 takes, then
   30 days and 10 takes, after the ask before), in the learner's language, right to left for Arabic and Urdu.
   Every app shows the same sheet (SDK 4.0 has no audience option).
2. **Themed.** Colours, corner radius and fonts of the SDK's sheets can be set; the words stay the SDK's.
   This does not change the consent version.
3. **Your own moment.** An app that knows a better moment than the SDK's calls `client.sharing.ask()`: the
   SDK shows its own ask then, if one is due by the same rules (the minute of recitation aside; never at
   launch or during a take), and that counts as one of the three; it returns whether it showed one. Drawing
   the ask itself is not available in this version: the sheet is always the SDK's, and no call hands the
   app the request to ask or takes the learner's answer from a screen of the app's. What an app changes is
   the look (item 2) and the words (item 4).

   `client.sharing.setOn` is the learner's own switch in the app's settings, and is called from that switch
   only. It must not be used to hold the SDK's sheet back or to record an answer given on another screen:
   the yes it records is to Quran Lab's text, which a learner who saw another screen has not read.
4. **Your own wording.** An app may replace any string of the deck with its own text. Then the learner
   agrees to that text, so the SDK records the grant under a version derived from it and sends its hash
   with every session, so that Quran Lab can review it:

   ```
   canonical  = "quranlab.consent-text/1\n" + "base " + <deck consent_version> + "\n"
                + for each replaced key, sorted by its UTF-8 bytes: key + "\t" + escaped text + "\n"
   escaped    = the text with \ -> \\, newline -> \n, carriage return -> \r, tab -> \t
   consent_text_sha256 = SHA-256 of the canonical UTF-8 bytes, lower-case hex
   consent_version     = "custom-" + its first 24 hex digits
   ```

   Keys are the deck's keys (a plural line by category: `impact.minutes.one`, `impact.minutes.other`, ...).
   An unknown key or an empty text is refused. The version is the one in force when the learner agrees,
   and stays theirs: if the app changes its wording later, learners who already agreed keep their version
   and are not asked again (show the new wording in your settings if you like); learners who agree after
   the change get the new version. Your text must stay honest: say that the audio of recitation sessions is sent to Quran
   Lab, what else is sent (below), that it is used to improve free recitation models, and how to stop and
   delete. Quran Lab can switch sharing off for an app whose wording is not.

### What a shared session sends

The audio of each recitation session while the SDK listens (Opus in one Ogg stream, cut into segments of
10, 20, 40, then 60 s, uploaded during and after the session), and one session description: the model
version and backend, the SDK version, the device family and system major version, the capture sample rate
and input kind (built in, wired, Bluetooth, ...), the UTC day, a random code for this install (with the
public half of its deletion key and the hash of its recovery code at the first session), the consent
version, and, for your own wording, `consent_text_sha256`. Not sent: which ayah was recited, names,
accounts, contacts, location, device identifiers.

### Takes in a row are one recording (2.0.3)

An app often stops and starts its takes while the learner keeps reciting. So when a take ends, the shared
recording stays open for a few seconds (3 s, or what Quran Lab's signed config sets): if the next take starts
in that time, its audio continues the same recording, one Ogg stream with no new headers, and the time between
the takes is simply left out (no audio is made up for it). The recording closes when no take follows in time,
when the app goes to the background, when sharing is turned off, after 20 minutes, or when the next take has
another sample rate. For a recording of several takes the SDK sends, after its last segment, where each take
starts in the stream and how long the pause before it was (in tenths of a second), so the takes can be told
apart. Audio from before or after a take is never recorded: the SDK only has the audio the app gives it during
takes.

### Bitrate on bad networks

Opus mono at 48 kHz starts at 192 kbit/s. When uploads fail for network reasons (no connection, a timeout,
HTTP 408 or 5xx) or the queue backs up, the SDK lowers the bitrate of the audio still to be encoded; when
uploads succeed again it steps back up. The ladder is 192, 96, 64, 32 kbit/s:

- an upload failure: one step down;
- a segment closes while 120 s or more of closed audio waits to be uploaded: one step down;
- three segment uploads in a row succeed while at most 30 s waits: one step up.

A change takes effect at the next segment (Opus allows a new bitrate on any packet, so the stream needs no
new headers and stays one valid Ogg Opus file). Each segment has one bitrate, kept in its record on the
device and shown in the outbox's items. The floor is 32 kbit/s because recitation keeps its detail there:
on real recitation the 80-band log-mel features the model reads differ from the original by 0.22 dB at 192,
0.46 at 96, 0.68 at 64 and 1.17 at 32 kbit/s, but 1.60 at 24 and 2.48 at 16 kbit/s, while each step below
32 saves only about 0.07 MB a minute. The rates are targets of variable-bitrate Opus: on recitation the
32 kbit/s rung codes at about 36 to 47 kbit/s (0.27 to 0.36 MB a minute) and the 192 kbit/s rung at about 210
(1.6 MB a minute). A new process starts again at 192 kbit/s.

## Telemetry

On by default, anonymous by construction: sums and histograms, no audio, text, identifiers or times finer than
the UTC day. Off only with the signed config's `flags.analytics: false`: SDK 4.0 has no app option that turns it
off.

### Deltas during the day (2.0.1)

The SDK sends a delta: what happened since the previous delta of the same UTC day, never spanning midnight,
with a fresh random `report_id` (32 lower-case hex, drawn per delta). It sends one every 15 minutes while
the app is in use and one when the app goes to the background; unsent deltas are kept up to 7 days. A retry
sends the same body with the same `report_id`, which the server counts once. 202 deletes the delta; 400 drops
it; 401 renews the token and retries; 429, 5xx, 503 and network errors keep it for a retry with backoff. From 4.0.2
a 429 holds the route for its `Retry-After` (300 seconds when it has none), doubling at each 429 in a row up to an
hour, and a 503's `Retry-After` is honoured; the issue and error reports and the shared recordings' uploads do the
same, every other route honours a `Retry-After` too, and the holds are kept across restarts. A
server that asks the SDK to wait for one model file (a 429, or a 503 with a `Retry-After`) is not asked for that file
again before then, and the other files go on.

The body is telemetry v2 (`"v": 2`, `day`, `product`, `platform`, `sdk_version`, `app_version`, `device`,
`cohorts` (may be `[]`), `coverage`, `downloads`) with these fields added, each left out when zero:

| Field | Meaning |
| --- | --- |
| `report_id` | random per delta, always sent |
| `launches` | app launches: cold starts and returns from the background |
| `ayahs` | ayahs the learner completed (scored) |
| `surah_ayahs` | per surah, `"1"` to `"114"`, the ayahs completed |
| `ayah_counts`, `ayah_counts_dropped` | SDK 4.1.0: per ayah, `"<surah>:<ayah>"`, how many takes the SDK placed itself held it (at most 2,000 ayahs a day's delta, the most recited kept), and how many ayahs were left out past that |
| `words` | words scored |
| `rule_checks`, `rule_flags` | per tajweed rule or class id (`vowel_sub` ... `insertion`, `madd`, `qalqalah`, `gemination`, `word`), how many were checked and how many of those were flagged |
| `share_asked`, `share_yes`, `share_no` | the sharing sheet was shown, the learner chose to share, the learner declined |
| `promotions` | iOS, macOS and Android only: per accelerator, model revision and context, the promotions that ended and the failovers (below) |
| `hosts` | SDK 4.0.2: per Quran Lab download server the install asked for model files that day, the download counts (below) |

Each `promotions` entry (at most 8; zero counts left out):

```json
{"backend": "ane", "revision": "v4.0+abc", "context": "c16_l64",
 "attempts": 1, "promoted": 1,
 "failed_at": {"download": 0, "compile": 0, "warmup": 0, "golden": 0},
 "reasons": {"network": 0, "storage": 0, "verify": 0, "compile_error": 0, "compile_timeout": 0, "load_error": 0,
             "crash": 0, "hang": 0, "non_finite": 0, "golden_mismatch": 0, "cpu_mismatch": 0, "failover": 0,
             "denylist": 0, "other": 0, "slower_than_cpu": 0, "firmware": 0, "dispatch": 0, "not_attested": 0},
 "compile_ms": {"le_1000": 0, "le_5000": 0, "le_15000": 0, "le_30000": 0, "le_60000": 0, "le_120000": 0, "gt_120000": 0},
 "speedup": {"lt_0_5": 0, "lt_1": 0, "le_1_5": 0, "le_2": 0, "le_3": 0, "le_5": 0, "gt_5": 0},
 "failovers": 0,
 "failover_causes": {"exception": 0, "non_finite": 0, "out_of_range": 0, "blank": 0, "deadline": 0},
 "failover_stall_ms": {"le_50": 0, "le_100": 0, "le_200": 0, "le_300": 0, "le_500": 0, "le_1000": 0, "gt_1000": 0},
 "demoted": 0, "blank_confirmed_ok": 0,
 "slower_than_cpu": [{"accelerator_ms": 61.0, "cpu_ms": 6.1}],
 "live": {"attempts": 3, "swapped": 2, "mismatch": 1, "held": {"thermal": 2, "stall": 1},
          "latency_ms": {"le_1000": 1, "le_2000": 1}, "seconds_after_swap": 412.5},
 "not_now": {"locked": 2, "background": 1}}
```

`backend` is `ane`, `gpu` or `npu:<soc>`. An attempt is counted once, when it ends. `speedup` is the CPU's
median chunk time over the accelerator's on the self-test clips (`lt_0_5` and `lt_1`: the accelerator was
slower). SDK 4.0: a build that passed the golden test but is slower than the CPU engine on the device is not
promoted; the attempt counts under `reasons.slower_than_cpu`, and `slower_than_cpu` lists each such attempt's two
medians in milliseconds (at most 8 a day), as the Apple SDK sends them. SDK 4.0.5: a lease that allows no
accelerator programs (an install that is not attested) counts once under `reasons.not_attested` while it holds
(4.0.2 to 4.0.4 counted it under `denylist`). `failover_stall_ms` runs from the failed chunk being detected to its CPU
result. `demoted` counts promoted builds taken back to the CPU after a failure in a session.
`blank_confirmed_ok` counts silent stretches the CPU confirmed (no switch).
SDK 4.0.5, `live` (left out when nothing of it happened on that key that day): takes that started on the CPU engine and
moved to the accelerator mid-take once its build was ready (live promotion). `attempts` counts the attempts; `swapped`,
`mismatch`, `mismatch_inexact`, `accel_failed`, `stalled` and `aborted` their outcomes; `held` the takes during which the
build was ready and no attempt started, by the reason (`config_off`, `failed_over`, `low_power`, `battery`, `thermal`,
`stall`, `near_limit`, `near_source_end`, `finishing`); `latency_ms` each swap's time from the attempt's start;
`seconds_after_swap` the take audio the accelerator served after its swaps. An SDK before 4.0.5 never sends it.
SDK 4.0.5, `not_now` (left out when 0, each key too): the preparations of the accelerator's program (a compile, or the
load of a promoted build) that the device's lock (`locked`) or the app's leaving the foreground (`background`) cut,
each counted once. They are never attempts, failures or reasons: `attempts`, `failed_at` and `reasons` are what they
would be without them, and the preparation runs again once the device is unlocked and the app in front (at most 3 times
in a run, so a run adds at most 4). An entry may carry `not_now` alone. An SDK before 4.0.5 never sends it.

Each `hosts` entry (at most 8 a day, each host once; every field always sent):

```json
{"role": "models", "host": "cdn.quranlab.ai", "files": 9, "bytes": 56544952, "requests": 11,
 "unreachable": 0, "hedged": 0, "slow_switches": 0,
 "ttfb_ms": [0, 3, 5, 2, 1, 0, 0, 0, 0], "kbps": [0, 0, 0, 1, 2, 3, 2, 1, 0, 0]}
```

`host` is one of Quran Lab's own host names, never a path or an address. `files` counts the files whose last byte
came from the host (the build's `manifest.json` is one), `bytes` the model bytes it sent, `requests` every request
to it (resumes included) and `unreachable` those of them that got no usable answer: no connection, a stall or a cut,
a 5xx, a redirect or a page that is not the host's own. `ttfb_ms` buckets each answered request's time from sent to
status: under 100, 250, 500, 1000, 1500, 3000, 6000 and 10000 ms, and over. `kbps` buckets each transfer of at least
256 KiB by its average rate over its body, in kB/s of 1000 bytes: under 32, 64, 128, 256, 512, 1024, 2048, 4096 and
8192, and over. `hedged` and `slow_switches` are 0 in 4.0.2. The counts are kept on the device with the day's other
totals (the background download's included) and sent with them.

Never included: audio, text, phonemes, verdict lists, timestamps, ids, locale, account, network type,
location, app user data.

### Register

`POST /v1/register` is called once per UTC day per install (the first launch or return to the foreground of
the day; a day stamp on the device), not at every launch, so the server counts daily active installs. It names the
model the install has (`model_revision`: the version of the Model that is open, else of the build on the device,
whatever the model's id; none when the device holds no model).

### Strict apps: attested installs only (SDK 4.0.5)

A strict app (every app registered from 2026-11-23 on) refuses unattested leases. Its signed config says
`attest: "required"`, and there an SDK of 4.0.5 attests before it
leases and never lets a moment without network turn into an unattested certificate: the attestation is tried up to 3
times within the call, then by a background schedule kept across restarts (`core/attest.json`), at app starts and
model opens, and when the platform's network callback says the network is back; the same key and chain are sent
again while their challenge is fresh. Without `attest` nothing waits: the lease is asked at once, the attestation is
tried once in the call (a certificate without attestation stands in when the platform's attestation fails for the
moment), and the background goes on with it; once attested, the install asks the full lease with the attested
certificate and its next install key, and switches key, certificate and Core only once the Core has accepted that
lease (40.2 item 10): until then, and after any try that does not end so, the capped lease keeps opening the model. The lease request carries the
SDK's version (`POST /v1/model-key?sdk=4.0.5`). Only a phone that cannot attest (40.3:
`unsupported`, no usable hardware chain and no Play Integrity; `play_unavailable`, Play not on the phone, over its
quota, or failing for a day while Quran Lab answers) or an attestation the server or Play refused goes on unattested; the first two say
so in the lease request's `unattested`. A strict app's production installs lease only when attested: hardware key attestation that names an app signing
certificate registered on the production key, or Play. Any other install gets `server_rejected` with the reason
`lease_attestation_required` (cause `lease`, `refused`, HTTP 403) and the catalogue's Android fix: register the SHA-256
fingerprints of the app signing key and upload key (Play Console, App integrity) on the production key at
https://sdk.quranlab.ai/keys; an emulator uses the development key. It is not a stop: nothing is removed and a lease
the install holds still opens the model until it ends. For 10 minutes after the answer an app's call gets the same
error without a request (kept across restarts, in `core/lease_refused.json`); background refreshes keep their usual
backoff, and a new version or build of the app asks at once. An install whose certificate says `att none` (with no
Play re-check owed) attests again before its next lease ask when the app's version or build changed, unless it holds
a lease that can still open the model. From 4.0.5 such an install, refused on a phone that can attest, attests at
once and asks again (40.2 item 8); an attested certificate refused, or a phone on a named path, attests nothing more
for it. An answer the SDK does not take names its check (40.5: reason `invalid_answer`, `error_code` the check, also
for the token's routes, which now go to the next host on such an answer), every error report carries the chain of
the operation's earlier failures (40.6: `error.chain`, hosts as `first` or `standby`), and `diagnose()` gains
`protected.attestation`, `protected.lastFailure` and `endpoints.lastFailover.check`.

## CPU first, then the accelerator (iOS, macOS, Android)

1. **First run.** The first install downloads only the CPU files of the default context, and the first session
   runs on the exact CPU engine. Nothing else is downloaded or compiled before it.
2. **In the background,** one step at a time, remembered across launches for each model revision, context,
   accelerator build, OS build and device: download the accelerator's program (on any network, from 4.0.2;
   resumable, verified against the signed manifest; usually as a small delta that the SDK applies to the CPU
   weights already on the device, checking the rebuilt program's SHA-256 before the runtime sees it); compile
   it for this device at low priority (the Neural Engine compiler on Apple, the NPU program on Android, kept and
   redone after an OS update); warm up; then decode every self-test clip, the Basmala and a clip with a planted
   mistake included, through the accelerator and through the CPU engine and compare the tokens, the flagged
   sites and the per-word verdicts in both directions. A build passes when it finds the planted mistake and
   differs from the CPU by no more than its tolerance, which the signed manifest gives per build (none means
   identical). SDK 4.0: a build that passes is promoted only when its median chunk time (the golden test's warm
   chunks) is not slower than the CPU engine's on the same device (the signed config's `flags.accel_min_speedup`
   may ask for more, never less than 1.0); otherwise the CPU engine stays (`slower_than_cpu`, the program released),
   tried again at once by another SDK version or OS build, else after 30 days. A program the runtime refuses on the OS
   build, or a prepare that does not answer in 20 s (`compile_timeout`), is held the same way. Android: firmware the
   Core knows cannot set a program up (the Pixel 10's launch firmware, reason `firmware`) is remembered until the OS
   updates; a vendor service that did not answer (reason `dispatch`) is asked again at the next start.
3. **The swap** happens only between sessions, to an accelerator that is already loaded and warm, so the next
   session starts without a pause and the app sees only faster chunks. A promoted device keeps its compiled
   program and verdict, loads it again at the next launch in the background, and usually starts its first
   session on the accelerator; a session never waits for it.
4. **If anything fails** before promotion (download, compile, a crash or hang, a different result), the CPU
   stays, the reason is recorded, and the step is retried later (after 1, 6 and 24 hours at most; never for a
   wrong result, a NaN, or a stop of the app at the golden test or the measurement, until a new model or OS
   version). A stop of the app at compile, load or warm-up is retried, and a second one there ends it; a stop
   during the download counts nothing: the attempt goes on at the next launch. A stop while the app was in the
   background counts nothing, until the third in a row. Only in good conditions: not in low power mode, battery
   at 20 % or charging, the device not hot.
5. **If the accelerator fails during a session** (an error, NaN or out-of-range output, or a chunk past its
   deadline), the session switches to the CPU at that chunk: the CPU engine rebuilds its state from the last
   few seconds of audio and redoes the chunk, so no audio is lost and the learner sees at most a short stall.
   On phones and Macs the CPU engine rewrites its weights into the processor's fast layout when it loads, which
   would hold about 64 MB for the whole session, so it is closed while the accelerator serves and opened again
   at the switch: a short cold start instead of that memory.
   - **Silence is not a fault.** The model writes nothing during a held vowel or a long madd. When an accelerator
     writes nothing for a stretch of audio with sound, the SDK checks the same audio on the CPU in the
     background while the accelerator keeps serving: if the CPU also writes nothing, nothing happens (counted as
     `blank_confirmed_ok`); only if the CPU writes something does the session switch.
   - **A cold start is not a fault.** The accelerator is warmed up when a take starts and when the app becomes
     active, the first chunk of a take has a generous limit (at least 1 s), and the limit of later chunks comes
     from warm chunks only. A single late chunk is served by the CPU and costs nothing more.
   - **What sets an accelerator aside.** Late chunks in three sessions within 24 hours, or one disagreement with
     the CPU: a few hours' pause, then it serves again (no new test). For good, for that model and OS version:
     NaN or out-of-range output, a second disagreement with the CPU, a self-test mismatch, or a stop of the app
     (in the background: from the third in a row). An error from the accelerator itself sets it aside for a day,
     then it is tested again (at most three times for that model and OS version). Each switch to the CPU is still
     reported to Quran Lab, also when it sets nothing aside. An install
     that 2.0.1 had set aside for silence or a late chunk is tested again and promoted again.
6. **Quran Lab can keep an accelerator off** on matching devices (by device, chip, OS build, delegate or model
   revision) through the signed config; a promoted device then goes back to the CPU at its next session.
7. **Quran Lab hears about every incident.** A failed promotion and an in-session switch are each also sent
   as an issue report (`promotion_failed`, `accelerator_failover`) with what is needed to investigate: the
   stage and cause, the error's domain, code and message (paths removed), the chunk and its deadline, the
   self-test clip that differed, the device model, OS build, chip, compute units, model revision and context,
   the thermal and low-power state, and the stall. Never audio, text or identifiers.
   Reports made offline, or before the app configured Quran Lab, are kept on the device for up to 7 days and sent
   once the app has configured Quran Lab with its key and the network is there; an app that never configures
   Quran Lab sends none.

## Tajweed settings

Unchanged: the app's settings win over the portal's tajweed block, which wins over the model's
calibration.json.
