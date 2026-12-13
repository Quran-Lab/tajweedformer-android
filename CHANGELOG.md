# Changelog

## 4.1.2

The engine keeps pace on a busy phone, phones whose key store cannot attest get the model, each developer key opens
only its own builds, and the sharing settings fit an app's own settings screen. No change is needed in an app:
`SharingSettings` and `SharingSettingsView` look and work as before, and everything new is an addition.

- **The engine no longer stalls on a busy phone.** The SDK ships the Quran Lab Core 4.1.1-c4. Up to 4.1.1 every
  step of a chunk waited for the slowest of the engine's threads to get a CPU core, and a chunk has hundreds of
  steps, so on a busy phone (another app at work, the system's own jobs) a chunk could take seconds where it needs
  milliseconds: one take on a Galaxy S22 stalled for 22.7 seconds. Now a step ends as soon as its work is done, and
  when threads keep coming late the engine first lets them leave a busy core, then works with fewer of them until
  the phone is calm again. The output is the same bit for bit; only the waiting is gone.
- **Phones whose key store cannot attest get the model.** Some phones make keys in their secure hardware but cannot
  sign a Key Attestation chain for them (a Redmi Note 9 on Android 10 fails with "Failed to generate attestation
  certificate chain" whatever the challenge). Up to 4.1.1 the install key was never made there, so the model never
  came, with a `storage_failed` that pointed the learner at storage. Now, when the key with the attestation challenge
  cannot be made for any reason, the SDK makes the same key without the challenge and sends no chain: the phone is
  treated as one without usable hardware attestation, and Quran Lab's server decides as for any such phone (Play
  Integrity where it is on, else unattested). Nothing is hidden or faked. A StrongBox that fails in any way now falls
  back to the TEE too (before, only a StrongBox the system called unavailable did).
- **Each developer key opens only its own builds.** An app's debug build with its development key and its release
  build with its production key share the SDK's storage on a device. Up to 4.1.1 they also shared the app token, the
  signed config and the build in use, so the release build could send the development key's token and open the build
  only the development key's config named (a beta build, on a key that follows stable). Now each key keeps its own
  token, config and remembered refusal, and its own build in use: a Client sends, uses and opens only its own key's.
  A key with no build of its own installs the build its config names; files another key already downloaded are
  verified, not downloaded again. The build folders stay shared, and no key's build in use is removed while another
  key uses it. A Client whose key is not the install certificate's attests before its first lease. What 4.1.1 or
  earlier stored goes, at the first start, to the key its stored token names, so a learner keeps the build they have.
  Nothing changes for an app with one key.
- **Your own switch in `SharingSettings`.** The Compose settings rows take the app's switch for "Share my
  recitations": `SharingSettings(client, switch = { checked, onCheckedChange -> Switch(checked, onCheckedChange) })`
  draws your Material `Switch` (or any other) there, so it looks and moves like the other switches of your settings
  screen and follows your `MaterialTheme`. Only the drawing is yours: the row's words, its place, what on and off do,
  and the whole row as one switch for TalkBack and for a tap stay the SDK's. Without `switch` the rows draw the
  sheet design's switch, as before.
- **The design's switch moves.** The SDK's own switch (Compose and Views) now slides between on and off as a
  platform switch does: the thumb moves and the track's colour passes from grey to the accent in 200 ms. It changes
  at once when the system turns animations off, and it looks exactly as before at rest.
- **`client.sharing.isOnFlow`.** `isOn` as a `StateFlow<Boolean>`, for an app that draws its own settings row: it
  changes whenever sharing goes on or off, by `setOn`, by the learner's "Share" on the SDK's sheet, and by a
  deletion once Quran Lab's server took it. In Compose: `val on by client.sharing.isOnFlow.collectAsState()`.
  `isOn` is unchanged.
- **The SDK's dialogs for your own rows.** `client.sharing.showWhatIsShared(activity)`,
  `client.sharing.confirmDelete(activity)` and `client.sharing.showRecoveryCode(activity)` open the same dialogs as
  the rows of `SharingSettings`: the SDK's words, its confirmation, the signed deletion and the recovery code's
  protected window. `confirmDelete` takes an optional callback that runs once the outcome is on screen (not when the
  learner cancels). Each takes the `SharingTheme` too (`SharingTheme.current` by default). From Java they are static
  methods of `TajweedSharingAndroid`.
- **The settings rows follow the state.** While `SharingSettings` or `SharingSettingsView` is on screen, its switch
  follows every change of the state (a deletion from your own row included), so `refresh()` is no longer needed for
  that. Taps on the switch run in the order they were made, off the main thread, and the switch shows the last tap
  until they have run.
- **`SharingSettings` finds its activity behind a wrapped context.** The three dialog rows did nothing when the
  composition's context was a `ContextWrapper` around the activity (some dependency injection libraries and themed
  contexts do this); they now open their dialogs there too.
- **The example app against the AAR as a file.** `examples/quickstart` built with `-PsdkAar=<file>` names all four
  of the AAR's dependencies: Play Integrity was missing from its list, so the shrunk release build failed there. A
  test keeps the list equal to the library's own dependencies.

## 4.1.1

The microphone no longer loses audio while the engine is slow. No change is needed in an app.

- **No audio lost while the engine is slow.** A `listen` take now reads the microphone on its own, and the engine takes
  the audio from there as fast as it can. Up to 4.1.0 the take waited for the engine before it read more audio, so
  when a chunk took longer than about 80 ms (a busy phone, a slow one), the audio that arrived meanwhile was lost and
  the take's timeline stayed behind the learner for good. Now every captured sample is kept until the engine takes it,
  and the engine catches up. At most 60 seconds of audio wait; a take that ends on silence, or is cancelled, drops
  what still waits.
- **`finish()` returns everything captured before it was called.** The audio still waiting for the engine when the
  app calls `finish()` is run before the take ends, so the take's heads and its last chunk cover the learner's
  recitation up to that moment.
- **The recorder holds a second of audio.** The SDK opens Android's recorder with one second of buffer (it was about
  80 ms). Reads still come every 20 ms, so nothing waits longer; the buffer only keeps audio when a read is late.

## 4.1.0

An update never stops a working install, and the whole reference data. No change is needed in an app; the reference
data's new calls are additions.

- **An update never stops a working install.** A new build of the model downloads beside the one in use while the app
  goes on reciting on it, with no lease asked for the download. It becomes the build in use only after a trial at a
  later `model()`: its lease, its install, its open and one warm chunk, with no request on the learner's path. Only two
  things fail a new build: the Core refusing the files this trial installed, or the process ending twice in its trial.
  One `update_failed` issue is sent then (`trial:<stage>:<code>`, for example `trial:open:file:15`) and the build is
  not tried again until the config names another. Everything else (no network, a refused or unavailable lease, memory,
  storage, a take, a kill) is "not now": the build in use stays, and the new one is tried again later, held six hours
  when its lease had been taken. The build in use's lease goes back into the Core with no network after the new
  build's, so its next open is never refused for another build's lease, as it could be in 4.0.5.
- **A take or an open comes first.** A take that starts while the new build is being prepared ends that work between
  two files, and starts once the build in use's lease is back; it waits off the caller's thread. An open during that
  work ends it the same way; `close()`, and a new client that replaces the background work's, end it without waiting.
  The work starts only while the build in use's lease runs an hour more, or when that build cannot be leased any more
  (its lease ended and the server refuses it, as for a build no longer served): then the new build is prepared and
  tried at once with no model open, and becomes the build in use when its trial passes; a `model()` that meets such a
  build does this itself within 10 seconds, else in the background. A `model()` during a trial ends it while it is
  still installing. The switch happens at a `model()` only while the new build's lease is usable on the phone;
  otherwise the build in use opens, with no request for the new build.
- **An install while a model is open waits.** A file the Core cannot install while a model reads the same file is
  installed once the model closes; 4.0.5 failed the call with `engine_failed`.
- **The lease.** `model()` asks for the lease of the build it opens. No lease is asked within 30 minutes of a good one
  for the same build, and a lease the Core calls due at once waits its normal schedule, so a phone whose Core clock
  runs ahead no longer asks again every minute. With the Core 4.1.0-c4, every lease answer's signed server time goes to
  the Core before the lease, so a Core whose clock ran ahead takes a fresh lease again, and the phone no longer asks
  for leases in a loop. A Core that does not take the time is handed none, and the time never becomes an app's error.
- **The whole reference data.** `model.reference.words(surah, ayah)` gives each word's units, what the reference
  expects at each unit (shadda, qalqalah, ghunna, tafkheem), its madd entries with the counts allowed and accepted, and
  every legal form at waqf and wasl; `crossAyah(surah, ayah)` the forms read across the ayah's boundaries; `names()`
  the khilaf names. They come from Quran Lab's public reference pack, which `fetch()` downloads once per install and
  keeps beside the model folders (`removeModels()` leaves it). A failure is `reference_missing`, its
  `errorCause.errorCode` `pack_download` or `pack_mismatch` (a full disk is `pack_download` with `errorCause.reason`
  `storage`, an answer of the wrong length `pack_download` with `http`). `fetch()` ends with its coroutine's
  cancellation, and a client closed during it ends it with `cancelled`. `units()` is unchanged where the build's own
  reference file is on the phone; where it is not, `units()` reads the pack. While a new build is pending and the
  config names its pack, the build in use keeps its own stored pack: it is `isDownloaded`, its `fetch()` asks for
  nothing, and the new pack's fetch keeps it.
- **Analytics.** The day's report counts the takes per ayah (`ayah_counts`), and a take searches its ayah once, at its
  end. A take moved to the accelerator while it runs is searched whole; 4.0.5 left out its units after the move.
- **Fixes.** A crash at start on some phones, when a connection to Quran Lab began before the client had finished
  setting up. Two downloads of one build at once (the app's and the background work's) no longer write the same record
  together, and a download owed in the background is no longer forgotten when the desktop JVM on Windows rewrites its
  record.

## 4.0.5

For learners on slow mobile networks. No change is needed in an app.

- **Slow networks get their model.** On a mobile network where a connection takes more than a few seconds to open,
  4.0.3 gave up on each of Quran Lab's servers in turn, and `model()` failed with `needs_connection` while the
  internet worked. A server that is slow to connect is now never given up for being slow: the SDK tries another server
  beside it and goes on with whichever connects first, and a request has 30 seconds before it fails. This holds for
  every call to Quran Lab (the config, the attestation, the lease) and for every model file. Offline, a call still
  fails at once. A model file that brings no new byte for 60 seconds, across its retries, ends the download, so a
  network that takes the connection and never answers fails in about a minute; a slow download that keeps bringing
  bytes goes on. `errorCause.reason` is `connect_timeout` when no server connected in time, apart from `network`, and
  the error report of a failed request says which kind of network the phone had (Wi-Fi, mobile, other or none).
- **A slow download server is passed by.** A request for a model file that a server is slow to answer also goes to
  another server; the first answer decides and the other request is cancelled.
- **Faster first calls.** Calls to Quran Lab's API keep their connection, so the launch's later calls (the
  attestation, the lease) need no new DNS lookup, TCP connection or TLS handshake, and the Client opens that
  connection while it starts. 4.0.3 could close the connection after every call.
- **A download goes on at the next start.** A Client made while a download is owed goes on with it at once, on a
  thread of its own, without waiting for `model()` or `prefetch()` and without asking for the config first; a
  `prefetch()` made meanwhile reports that download's progress. Every download is owed this way until it is complete:
  the model's files, another context's files, the reference data and an accelerator program; a failure, no network, a
  cancelled call or the Client's close keep it. When no lease in force names the model's folder, the lease is asked
  beside the first request, not before it. The bytes already on the phone are checked beside the transfer, not read
  whole before it. A background run that the system stops keeps every byte and is tried again.
- **Attestation that survives a flaky network.** Nothing waits for the attestation where the app does not need it:
  the model is asked for at once and the attestation follows in the background, as soon as the phone's network comes
  back too; once it succeeds the install takes the full lease. In a strict app the SDK attests an install before it
  asks for its lease, and a network moment no longer leaves an install unattested: the attestation is tried again
  within the call, then in the background, with the same key, and no unattested certificate is made meanwhile. A
  lease the install holds keeps opening the model while it retries. An install refused with
  `lease_attestation_required` that can attest now attests and asks again at once. Where a phone cannot attest (no
  hardware attestation and no Play Integrity, or Play not on the phone), the lease request says why.
- **Strict apps say what to do.** Every app registered from 23 November 2026 on is strict: its production installs
  get the model only once they are attested. An install that is not gets `server_rejected` with the reason
  `lease_attestation_required`, and the error's fix says what to do: register the SHA-256 fingerprints of your app
  signing key and upload key (Play Console, App integrity) on the app's production key at
  https://sdk.quranlab.ai/keys, and on an emulator use the development key. It is not a stop: nothing is removed, and
  a lease the install holds keeps opening the model until it ends. For 10 minutes after that answer the SDK gives the
  same error without asking again, unless the app's version or build changed.
- **Errors that say why.** An answer the SDK does not take names the check it failed (`errorCause.errorCode`, reason
  `invalid_answer`), the error reports carry the chain of what failed before it, and `diagnose()` gains
  `protected.attestation` and `protected.lastFailure`. Nothing changes for an app.
- **A model build this SDK cannot run ends the call at the first server.** When the build Quran Lab's config names
  is one this SDK cannot run (a newer minimum SDK, another engine format), `model()` still fails with
  `model_incompatible`, but no longer asks every other server for the same signed file first, and the error's cause
  says `fallback` false. Nothing changes for an app.
- **A lease no longer ends early when the clock changes.** On a phone whose system gives no boot count
  (`Settings.Global.BOOT_COUNT`), the SDK told the Core about restarts by the time of the boot, which a change of the
  clock moves: the Core took each change for a restart, so a lease the app held could end early and a fresh one could
  be refused as expired. The SDK now keeps that boot's id from launch to launch while the phone's uptime has not gone
  back, so only a real restart counts as one. Phones that give a boot count, nearly all, were never affected.
- **Live promotion, for when an NPU build is served.** Quran Lab serves no NPU program on Android today and its
  signed config keeps the NPU off, so every take runs on the CPU engine and nothing changes yet. Once an NPU build is
  served, a take that started on the CPU engine while the build was still loading moves to the NPU during the take,
  at a chunk boundary, after both engines agree on a window of chunks within the build's signed tolerance;
  `BackendChanged(backend, fromChunk)` says where, and no chunk is handed out twice. It never happens in battery
  saver, on a low battery, on a hot phone, in a stall or near a take's end, and a phone that cannot give the memory
  for a take's audio never ends the take for it. Quran Lab's signed config can turn it off. An install whose lease
  allows no accelerator program downloads none, and `model.backend` gives the reason `not_attested`.
- **An NPU build's preparation that the lock or the app's leaving cuts is no longer held against it.** Also for when
  an NPU build is served. Android stops an app's work soon after the app leaves the screen, and a preparation under way
  then ran out of time and kept the phone off the NPU for 30 days. A preparation that fails while the phone locked or
  the app left is now not counted at all: the SDK prepares again once the phone is unlocked and the app is in front,
  at most 3 times a run. The daily statistics count such cuts apart (`not_now`).
- **More in the daily statistics, counts only.** With no identifier, address or path: per Quran Lab API route, how
  its calls went (requests, failures by class, time buckets, new or reused connections); the time from the first ask
  to a ready model; per download server, the failures by class, the protocol, where requests moved and how downloads
  ended; and how downloads went on after a cut. An install that is idle sends nothing. Nothing changes for an app.
- **Licence:** the SDK and the model are now under the Quran-Lab No-Profit License 1.3 (NPL-1.3), which replaces
  NPL-1.2. NPL-1.3 forbids using the model or its outputs to train other models without Quran Lab's written
  permission, and TajweedFormer V4 and later models are used only through the SDK. The licence's Changes paragraph
  lists the rest.

## 4.0.3

- A client closed while its `model()` call was still opening the model no longer leaves that model open: that call
  now fails, and the next client on the same storage opens the model (4.0.2 could fail it with `engine_failed`,
  `busy`). While another client's model is still closing, `model()` waits for it up to 3 seconds, never on the main
  thread, and fails with `session_open` if it is still open then.

## 4.0.2

Two changes an app may need to make: delete `unmeteredOnly` where you pass it, and read the new `errorCause` if you
want to say more than the error code does.

- Nothing waits for Wi-Fi. `TajweedClientOptions.unmeteredOnly` and `prefetch(unmeteredOnly)` are gone, with no
  replacement: delete the argument (`prefetch(onProgress)` stays). Every download and upload of the SDK uses whatever
  network the phone has, mobile data too. The system may still pause a download by its own settings.
  `diagnose().connection` stays and only reports. A download an earlier SDK left waiting for Wi-Fi goes on after the
  update.
- `TajweedError.errorCause` (a `TajweedErrorCause`: `stage`, `reason`, `httpStatus`, `errorName`, `errorCode`,
  `needs`) says where a failure's cause is, in the same short tokens as the SDK's error report, never a message, a
  path or a host. On `needs_connection`, `needs` is `model` when the model's files are not on the phone yet and
  `lease` when the model is on the phone and needs Quran Lab's answer to open. Kotlin's `cause` stays the underlying
  exception.
- A session on another context whose files are not on the phone, with no connection, now fails with
  `needs_connection`, like a first install (it said `download_failed`).
- When the phone's lease does not allow accelerator programs, the SDK no longer tries the accelerator or reports each
  refusal as a failed attempt, and an accelerator that had already passed its checks is used again, with no new
  check, once a lease allows it.
- Gentler on Quran Lab's servers under load. When a server asks the SDK to slow down, the SDK waits at least as long
  as it asks, also after the app is restarted; the statistics, error reports and shared recordings wait longer after
  each such answer in a row, and nothing is lost. The SDK no longer checks Quran Lab's settings every minute while the
  app is in use: it checks when the app starts, comes back to the foreground or starts a session, and only when its
  copy is a few minutes old.
- Each model file downloads in one request, read as a stream, and a download that was cut goes on from where it
  stopped: a fresh install makes fewer requests. A partly downloaded model an earlier SDK left on the phone is
  completed, not downloaded again.
- The daily statistics count, per Quran Lab download server, how the model downloads went (files, bytes, requests, the
  ones that failed, how long the first answer took and how fast the larger transfers ran), to keep model downloads
  fast. Counts only, with no identifier, address or path.
- `close()` just as Quran Lab's answer arrives no longer loses that answer: `close()` waits a few seconds for it, and
  it is kept even when a new client starts on the same storage right after. A request that ends because the client
  closed never counts as a failure.
- A stopped key stays stopped: if Quran Lab stops an app's key while a request is still on its way, the late answer is
  ignored, also after a restart with no network.
- When the phone's storage filled up during a shared recording, the finished part now goes up in the same session once
  there is room (it waited until the app was started again).

## 4.0.1

No change is needed in an app.

- If Quran Lab's main servers can't be reached, the SDK uses backup servers automatically. There is nothing to set.
- A faster first launch and model open: the model's files download four at a time and are checked as they arrive, and
  opening a model already on the phone skips a signature check that was already done. What is downloaded, checked or
  refused is unchanged.
- `TajweedClientOptions.appBuild`: the app's build number (the app's own when not set). The app's version and build go
  with the config request, so Quran Lab can give each release of an app the model it was built for.
- When the model fails to open, the error report says why (memory or the engine), and the error keeps the Core's
  failure as its `cause`.
- A `client.model()` call cancelled while the model was opening no longer leaves the model open (every later
  `client.model()` of that Client failed with `engine_failed`).
- `diagnose()` gains `endpoints`, and an error report says whether its request needed a backup server. In
  `diagnose()`, `protected.leaseClass` is `attested` or `standard`.
- The error catalogue's advice for `reference_missing` is updated; codes and messages are unchanged.

## 4.0.0

The model is protected. It is encrypted from Quran Lab's server to the phone and runs only inside the Quran Lab Core,
a closed native library in the AAR, under a lease for each install. The calls of a take stay as they were. Moving from
3.x: [docs/migrating-to-4.md](docs/migrating-to-4.md).

- **Removed: the `analytics` option.** The anonymous analytics (daily counts and durations, never audio, text, names
  or device identifiers) are always on. Code that sets `analytics` no longer compiles: delete the argument.
- **Removed: the `audience` argument of `TajweedClientOptions` and the `Audience` type, and the guardian sheet;** code
  that sets them no longer compiles. Every app shows the same sharing sheet. Complying with children's privacy law is
  the app's and the app store's. A learner who said yes before keeps that yes and is never asked again.
- **Add your app's signing certificates** on your Android key's page at sdk.quranlab.ai. Until you do, your installs
  are not hardware-verified for your app.
- **Offline.** The first `client.model()` or `client.prefetch()` needs a connection; after that the model works
  offline. When the phone is online, the SDK keeps itself up to date in the background. `needs_connection` means the
  SDK needs Quran Lab to continue. A Model that is open keeps running.
- **The first start after the upgrade downloads the model once more**, encrypted, so it needs a connection once.
- **The CPU engine on every phone.** At launch Quran Lab serves no NPU program; NPU support returns when a build
  faster than the CPU engine ships.
- **Error reports.** Every error your app gets (except misuse of the API) and every failure the SDK goes on from
  reaches Quran Lab as a small anonymous report. You see them on your app's Problems page at sdk.quranlab.ai.
- **More exact error codes.** `needs_connection` only when no request got an answer; an answer from a server that
  failed is `download_failed`, with what answered in the message.
- **Recited ayahs.** The SDK counts the ayahs of each take itself; `reportRecited` is the fallback, and its new
  `outcome` and `perAyah` carry your app's own judgement.
- **Sharing.** Asked later and less often (never in the first 24 hours, at most three times), and a recording stays
  open up to 60 seconds between takes. There is still no developer switch.
- **Every learner is asked** and the choice is theirs: Not now, stop, or delete at any time. No app is exempt.
- **Model versions.** From V4.1 on, new model versions are published only encrypted, for SDK 4.0. SDK 3.x stops
  receiving the V4 model on 15 January 2027, 00:00 UTC.

## 3.1.6

Every analytics report reaches Quran Lab again, and every failure a learner meets now reaches Quran Lab as a small
error report, so a problem in your app can be found without the learner's help. A few error codes are more exact. No
call changes.

- **Error reports.** When a call of the SDK fails for your app (any `TajweedError` except your own misuse:
  `invalid_argument`, `client_exists`, `session_open`, `session_closed`, `cancelled`), or when the SDK goes on from a
  failure without telling you (Quran Lab's server refused or failed the launch's config, a statistics report was
  refused, a shared recording will not be uploaded), the SDK sends one short report: where the failure started, why,
  the HTTP status, the exception's class, how many times it happened that day, and the device's model code, memory
  tier, free space and ABI. Never audio, text, a name, an identifier, a path, a URL or an error message. At most one
  report a day for each failure, with its count. Quran Lab can turn them off in the signed config; `Analytics.OFF`
  keeps covering the analytics only.
- **More exact error codes.** `needs_connection` now always means that no request got an answer and the model is
  not on the device. When Quran Lab's server answered instead (a 5xx, a 429 or a redirect to the config or to
  the app token asked for before it, or a config that does not verify or has expired), the call fails with
  `download_failed`, and its message says what answered ("the server answered 503"); 3.1.5 said
  `needs_connection`. A download that timed out is `download_failed` too. A model file
  whose bytes do not match after its download is `checksum_mismatch` (it was `download_failed`), and a file that
  cannot be written on the device fails at once with `storage_full` or `storage_failed` instead of being tried again
  as a network failure. The advice for `download_failed` stands: call again later, the download resumes.
- **Failed downloads count in your statistics**, by reason (network, server, hash, signature, storage).
- **Fixed: Quran Lab refused some analytics reports whole, and the SDK deleted them.** Seen from 3.0.0 to 3.1.5: the
  sample clips fetched beside a model at its first open were counted as a download of no model version, and an
  accelerator fallback outside a take was counted under the backend `npu` without its chip. A refused report lost
  the day's takes, minutes and launches with it. Both values are now put right.

## 3.1.5

A stop of the app while the accelerator's build is prepared no longer turns the accelerator off for good, and the
sharing sheet keeps to its timing: never on the install's first launch, and not again at the next take after a sheet
left without an answer. No call changes.

- **Fixed: one stop of the app during the accelerator's preparation turned the accelerator off for good.** Found by
  reading the code of 3.1.4 and shown by tests; not observed on a device. In 3.1.3 and 3.1.4, when the app's process
  ended while the build was being loaded for the NPU, loaded again at a later start, or warmed up, the SDK recorded
  at the next start a crash of the build, and a crash was never tried again for that model build, OS build and
  device: the install stayed on the CPU until an OS update or a new model. The preparation runs in the app's own
  process at low priority, and Android ends background processes to free memory, so an app that was only left
  during its first preparation could lose the accelerator that way, as could one the learner closed.
  Now the SDK records with each step of the preparation whether the app is in the foreground (an activity of the
  app is started), and records it again when the app goes to the background or comes back while the step runs.
  At the next start:
  - a stop in the foreground during the load, the load at a later start or the warm-up, before the build has run
    on the NPU in that attempt, is a failure of the attempt like any other: the preparation is tried again after
    1 hour, then 6 and 24 hours, and a second stop at the same step turns the accelerator off for good for that
    build;
  - a stop during the golden test, or during a take's first call on the accelerator, turns it off for good at
    once, as before;
  - a stop while the app was in the background counts nothing, at every step and at a take's first call: no
    failure and no wait; the preparation goes on at the next start from the step it had reached. The third such
    stop in a row at the same step counts as a stop in the foreground, so a build that ends the process in the
    background cannot do so at every start; a step that completes, or a first call that comes back, ends the row;
  - on the desktop JVM the SDK cannot tell whether the app is in the foreground, and a stop takes the rule of a
    stop in the foreground.
  A stop during the download leaves nothing to count, as before: the download goes on at the next start.
- **The report of such a stop says whether the app was in the foreground.** The issue report `promotion_failed`
  with cause `crash_on_last_run` carries `foreground`: true, false, or absent when it is not known (a step that
  3.1.4 or earlier recorded, or the desktop JVM). A stop in the background during the preparation is reported
  too, with `foreground` false, and is not counted in the accelerator statistics. A stop during the load at a later
  start is reported with the stage `compile`; 3.1.4 reported it as `session`.
- **At the first start of 3.1.5, an accelerator that one such stop turned off gets its retry back.** Once per
  install: a build that 3.1.3 or 3.1.4 turned off for good for a single stop during the load, the load at a later
  start or the warm-up, with no other failure on its record, is prepared again from that start on, in the same
  conditions as any preparation; that stop counts as the first at its step. Every other build that was turned off
  stays off.
- **Fixed: a sharing sheet left without an answer came back at the next take.** Found by reading the code of 3.1.4.
  When the SDK's sheet ended without a button and without being closed (its window went with the activity, as on a
  rotation or when the activity finished; the Compose host left the composition; the process ended while it was
  shown), nothing was recorded, and the next finished take showed the first sheet again, counted as another of the
  three asks. Closing the sheet (back, a tap beside it, a drag down) was already "Not now". Now a sheet that ended
  without an answer counts as "Not now" for the next ask: it comes at least 7 finished takes later, with the re-ask
  line, and there are three asks at most, as before. The app's `client.sharing.ask()` after such a sheet shows the
  re-ask line too.
- **Fixed: the SDK's sheet could appear on the install's first launch.** Found by reading the code of 3.1.4: the
  sheet was asked for after the first finished take with feedback, also in the first process of a new install. Now
  the SDK does not ask on the install's first launch, the first process of the install, which the Client's start
  tells by the absence of a small file it writes in the SDK's folder (an install from before 3.1.5 counts as started
  before). The takes of the first launch count as finished takes, so the first ask comes after the first finished
  take of a later launch. The app's `client.sharing.ask()` may still show the sheet on the first launch.
- Tests, on the JVM (run by CI): `PreparationStopTest`, with a stand-in for the accelerator and for the app's
  foreground, the end of a process as the file the SDK leaves for it, and a records file as 3.1.4 wrote it. It ran
  first on the code of 3.1.4: 9 of its 11 tests failed; the two controls (a stop during the golden test, a stop
  during a take's first call) passed. `PromotionReportsTest` checks the report's new field against the closed
  schema. `AskScheduleTest`, against a local stand-in of the API, ran first on the sharing code of 3.1.4: 3 of its
  6 tests failed; the three controls ("Not now" and a closed sheet asked again 7 finished takes later, the app's
  `ask()` on the first launch, an install from before 3.1.5) passed. The shared vector of the model gate has two more cases, a 429 and a 404 that carry a stop reason: neither
  is a stop, and the SDK passes both unchanged. No phone with an NPU of the build list ran 3.1.5: the rule is shown
  on the JVM only, and the foreground hook has run on no device.

## 3.1.4

The learner's contributor id, device key and recovery code are never replaced when the device cannot read them. No
call changes.

- **Fixed: a contributor id, device key or recovery code that cannot be read is no longer replaced.** Found by
  reading the code of 3.1.3 and shown by tests; not observed on a device. In 3.1.3, when the Keystore failed for the
  device key at the start of a shared take (on Android 12 and later every failure of the Keystore was read as "no
  key"), the SDK made a new device key under the same contributor id: the server refuses a start with another key
  for that contributor, and "delete what I shared" signed with the new key was answered as accepted and deleted
  nothing, while the settings sheet said it was done. A key the Keystore called permanently invalidated, corrupted
  or unrecoverable was replaced the same way. An id file whose text was not an id was replaced by a new id, and what
  had been shared before could no longer be deleted from the device. A sealed recovery code that could not be read
  made a new device key under the same id; one that did not open made `client.sharing.recoveryCode` throw an
  exception that was not a `TajweedError`; and when the code's own sealing key was gone, reading the code made a new
  one.
  Now each of the three is read once, with three results: not there (for a file the system's "no such file", for
  the device key the Keystore's answer that the alias has no entry), read, or cannot be read. A value that was read
  and is not what the SDK writes there (an id that is not one, a sealed code that does not open) cannot be read
  either, and every other answer of the Keystore, "gone for good" included, is "cannot be read" at every start.
  While one of the three cannot be read, nothing of them is made, replaced or deleted; no take is recorded for
  sharing (the session itself runs); the upload pass sends nothing; no summary is asked; and
  `client.sharing.delete()` asks the server nothing and fails with `storage_failed`, with nothing changed (the
  SDK's settings sheet then shows "Could not delete" and "Try again"). They are read again at the next need. The
  device key and the recovery code are made together, and only when neither is there; the id only when it is not
  there and the code is not either. A device key or a recovery code missing beside the other counts as one that
  cannot be read, and a code that is there is still shown. Reading the sealed code never makes a sealing key.
- **What it leaves: an install that neither shares nor deletes from the device.** While the id or the device key
  cannot be read (a damaged id file, a key the Keystore has lost for good), the install cannot share and cannot
  delete from the device; the recovery code on the portal's delete page still deletes, and the settings sheet still
  shows the code while it reads.
- The id and the sealed code are written through a temporary file and a rename. A first share stopped between
  making the device key and the code makes the pair again at the next take: nothing was sent with it.
- Tests, on the JVM (run by CI): whole sessions against a local stand-in of the API that binds a contributor's key
  once, with the answers of the Android Keystore on Android 12 and later, as AOSP's sources give them, standing in
  for the Keystore (`ContributorReadTest`, `KeystoreKeysTest`). `ContributorReadTest` ran first on the code of 3.1.3:
  11 of its 14 tests failed, the controls passed. No test shows a real Keystore failing on a device. On Android 8
  to 11 the platform may answer "no entry" for some failures of the Keystore too; there the SDK cannot tell the two
  apart.

## 3.1.3

The model download holds up on a poor connection, loses nothing to a wrong answer, and goes on when the app is left.
No call changes. `ai.quranlab:tajweedformer-compose` is published with the core from this release on.

- **Changed: a download that breaks or stalls goes on by itself.** When the transfer of a file stops (no answer, a
  connection that ends, a server error, or no byte for 30 seconds), `client.model()` and `client.prefetch()` wait
  and go on from the bytes already on the device: up to five times per file, after 1, 2, 4, 8 and 16 seconds, and
  only then fail with `download_failed` (`needs_connection` when nothing came at all). Before, the first such
  failure ended the call. The partial file stays after a failure, so the next call goes on from it, as before. A
  cancelled call ends a wait at once. A refusal is asked once and never again in the call: a revoked key, a blocked
  or paused app, a daily limit, any 401, 403 or 429 beyond the one renewal of the token, a network Quran Lab does
  not serve. The manifest is asked once. The 30 seconds are a limit on silence, as before, not on the time of a
  download: a link that keeps delivering is never cut.
- **Changed: the large file comes in ranges, with a map of what is complete.** A model file above 8 MiB (in a CPU
  install the weights, 53.7 MB of 55.5 MB) is fetched in 8 MiB ranges, four at a time, each on a connection of its
  own. A file beside the partial one (`<file>.part.ranges`) lists the ranges that are complete, and a range is
  entered there only when its bytes are on the storage. After a cut, a crash or a restart only the missing ranges
  are asked for, with `If-Range` and the validator of the first answer; inside a call, a range that was cut goes on
  from the byte where it stopped, and ranges that one failure of the link cut together count as one of the five.
  This is for what an interruption costs, not for speed: on an Alcatel 1 over Wi-Fi the weights took 15.5, 21.2 and
  17.4 seconds in one stream and 16.5, 17.2 and 17.5 seconds in ranges (three runs each, one phone, one access
  point). A server that does not answer ranges is used as before, in one stream. Every file's SHA-256 is still
  checked against the signed manifest before the file is put in place.
- **Changed: only the answer that was asked for is taken, and a wrong one costs no byte.** A request for a file
  takes a 200 whose length is the file's, or a 206 whose `Content-Range` is exactly the range asked for, of a file
  of the manifest's size. Anything else that says success (a 204, a 200 of another length or with an error page, an
  empty 206, a 206 of another start or total) is a failed attempt: it counts against the five, and the bytes
  already on the device stay as they were, the complete ranges and their map included. A whole file sent in answer
  to a range request is written beside the partial file and takes its place only when all of it has arrived.
  What removes stored bytes, and nothing else does: for a file in one stream, a 416 to a resume (the stored bytes
  run past the server's file), a partial file longer than the file, and a complete file whose SHA-256 is wrong;
  for a file in ranges, only a complete set of ranges that fails its size or its SHA-256. A partial file whose
  first answer gave no strong ETag is resumed with the range alone, at a later call too and whatever the file's
  size; before, it was started again.
  **Fixed with it:** a released build never opened wrong bytes (every file is hashed against the signed manifest
  before it is used) and never looped, but a 200 that was shorter or longer than the file, or an error page sent
  with 200, in answer to a resume replaced or deleted what was already stored, so the download began again from
  less or from nothing; and a 206 was added to the stored bytes without a look at its total. A released build
  also kept a partial file only together with its validator, so a part whose server gave no strong ETag was
  started again from its first byte at the next call; 3.1.3 goes on from it with the range alone, also for the
  large file. (Against Quran Lab's CDN this never happened: it gives a strong ETag.)
- **Changed: the download goes on when the app is left.** Shown on a phone (an Alcatel 1 with Android 11): a
  download that was cut went on at the app's next start from the ranges that were complete, and a download went on
  to its end after the app was left (Home), in the app's own process, with the job described here. What the SDK
  does: when `client.model()` or `client.prefetch()` starts a download, it enqueues one WorkManager job (no new
  permission: WorkManager is a dependency of the SDK since 2.0.0; no foreground service, no notification, no entry
  in the app's manifest). While the app's process lives, the job is meant to keep it from being frozen with the
  download half done; after the process has ended, the job is meant to go on in a new one, from the ranges that
  are complete, with the client's options as they were saved. It keeps the call's network rule (`unmeteredOnly`
  waits for Wi-Fi or Ethernet) and the rules of every model request. A refusal, the daily limit or a storage error
  end it; `client.removeModels()` calls it off. The SDK lets it try eight times and then waits for the app's next
  call.
  Going on after the app's process has ended depends on the phone maker's system letting a scheduled job start
  the app. The one phone tried refused it; the download then continues at the app's next start, from the same
  ranges. This path is exercised only on the JVM, with a stand-in for WorkManager.
- **Changed: closing the Client ends its download, and a cancelled call ends as cancelled.** `client.close()` ends a
  `model()` or `prefetch()` call that is downloading at that moment: the call fails with `download_failed`, and what
  it had downloaded stays on the device for the next Client. Before, such a call went on to its end on a closed
  Client. A call whose coroutine is cancelled now ends as a cancelled coroutine (`CancellationException`) and leaves
  `diagnose().lastError` alone; before, it failed with `download_failed`. When two callers wait for the same model,
  cancelling the one that waits ends its wait and nothing else; cancelling the one that downloads ends its requests,
  and the other caller goes on from what is stored.
- **Changed: an app's HTTP response cache never sees a model request.** An app that installs
  `HttpResponseCache` (or any `java.net.ResponseCache`) had the model's requests pass through it. They no longer
  do: no byte of a model is kept in a second place.
- **New: `ai.quranlab:tajweedformer-compose` on Maven Central.** The sharing sheet and settings in Jetpack Compose
  (`SharingSheetHost`, `SharingSettings`) were named in the docs and never published. From 3.1.3 the artifact is
  published together with the core, in one deployment, so both artifacts of a version are there or neither. It
  works only with `ai.quranlab:tajweedformer` of exactly the same version (it is compiled against the core's
  internals); its POM names that version, so one line is enough:
  `implementation("ai.quranlab:tajweedformer-compose:3.1.3")`.
- **Fixed: the daily registration names the model the install has.** `POST /v1/register` carried no
  `model_revision`. It now carries the version of the Model that is open, else of the build the device holds,
  whatever the model's id; an install that holds no model sends none.
- **Fixed: a Keystore that fails does not keep a device from the model for good.** When the Android Keystore says
  the install record's key is gone for good (permanently invalidated, unrecoverable; from Android 13 also its own
  codes for a key that does not exist or is corrupted), that is "no key": a new key is made and the model is
  downloaded once. Any other Keystore error is still `storage_failed` for that start, with nothing opened, deleted
  or downloaded. When the same error has been met at three starts of the app in a row, the SDK makes a new key,
  downloads the model once, and reports one issue (`other`, `install_key_replaced:<the exception's class>`,
  nothing more). Before, such a device stayed without the model at every start.
- **Fixed, desktop JVM: on Windows and macOS a slow start could cost a download.** The machine id is read there by
  a command of the system (`reg`, `ioreg`); when the read failed, the key changed and the model was downloaded
  again. The SDK now keeps the id it read in its folder (`cloud/install.machine`, with a MAC made with the folder's
  key file, so that it counts only in the folder that kept it): a read that works is used and kept, and the kept
  answer is used when a read fails. A folder carried to another machine has another machine's
  answer in it: the model is downloaded once there, and nothing is reported. An install on a machine whose id can
  be read keeps its model through this update.
- **Fixed: a take without audio is not a session.** A take that ends, cancelled or finished, before one sample of
  audio was pushed or captured counts nothing in the statistics (no `sessions`, no `aborted`, no `minutes`, no
  `chunks`, no latency or cold start figure) and never leads to the sharing ask. An app that opens a session only
  to have the engine ready, and cancels it at once, had added an aborted session to its statistics at every launch.
- **New: `diagnose()` says which protocol the last model request ran on.** `downloadProtocol`, in the report's
  JSON and on `TajweedDiagnosis`: null while this Client has made no model request in this process, else
  `http/1.1`. The SDK's HTTP stack on Android and on the desktop JVM speaks HTTP/1.1 only, so no other value
  appears here; the shared schema of the report also names `h2` and `h3`. It is kept in memory: it is in no
  statistics and is not written to the device.
- No request of the SDK follows a redirect (the model's since 3.1.0, every other call since 2.0.1): a 3xx is a
  failed request, asked once. New tests pin it for the calls that carry the key or the token, for a sharing start
  and for a segment's upload, on the SDK's real HTTP code.
- **Fixed: a redirect is a failed request whatever its body says.** A released build did not follow a redirect,
  but by its code it would have read a stop reason in a redirect's body as a refusal: remembered, and the model
  removed. Quran Lab's servers never answer a redirect.
- **Fixed: a refusal that stops the model is read only from a 401 or a 403.** By its code a released build would
  have read a stop reason under another status (a 404, a 429, a server failure) as a refusal too. Now such an
  answer is what its status says: a server failure is asked again by the retry rule, a 429 is the limit, anything
  else a failed request, asked once; nothing is remembered and nothing is removed, and the call's error is the
  failed request, not the refusal. This holds for a model request and for a call of the API. Quran Lab's servers
  send a stop reason only with 401 or 403.
- **Documented: use sharing in one process.** Read from the code: each process keeps the learner's sharing answer
  in memory and writes it as a whole. `AGENTS.md` says so beside the `storage` option (section "The Client and the
  model"): make the Client in one process of the app, and give a second process that needs the model its own
  `storage` folder.
- Tests, on the JVM (run by CI), on the SDK's real HTTP code against a local server that plays the link and the
  answers: the retry rule (`RetryRuleTest`: a stall, a connection that ends, a server error, a slow link that
  keeps delivering, the five resumes, ranges cut together, a cancel in a pause, the refusals and the manifest asked
  once, the app's response cache); the answer rule (`AnswerRuleTest`: the wrong answers in one stream and in ranges
  with what is stored before and after, 416, a part without a validator for a small and for a large file, a part
  longer than the file); a stop reason in the body of a redirect, a 404, a 429, a 500 and a 503, to the manifest,
  a file, a range, a request of an open Model and the API's calls with the key and with the token, with the same
  body under 401 and 403 as the control (`ModelFromServerOnlyTest`, `RangedClientTest`); the ranges and their map
  (`RangedDownloadTest`, `RangedClientTest`: a cut, a restart, a file that changed, a server without ranges, a
  redirect on a range, two ranges refused at once, a refusal while other ranges are under way, closing the
  Client, cancelling one of two callers, `downloadProtocol`); the job's
  rules with a stand-in for WorkManager (`BackgroundDownloadTest`); `NoRedirectTest`, `RegisterRevisionTest`,
  `TakeWithoutAudioTest`; the key store rules with stand-ins for the Keystore and for the machine id
  (`KeyStoreRuleTest`, `InstallKeyStoresTest`). The wrong answers were also given to 3.1.2; "Fixed with it" above
  says what it did with them.
- On a phone, an Alcatel 1 with Android 11 on Wi-Fi, from a debug screen of the example app (started from a PC
  with adb; not run by CI): a download whose process was ended at 31.3 of 55.5 MB went on at the next start from
  the three complete ranges and fetched the other 28.6 MB; a download went on to its end after the app was left
  (Home), in the app's process, with the job. When the process was ended with the job owed, that phone refused
  every start of the job (nine in seven minutes), so no new process came; at the app's next start the model was
  complete from the stored ranges without a byte fetched again. The continuation in a new process therefore ran
  on no device, only on the JVM with the stand-in. Also not run on a device: a mobile or a metered link, a
  Keystore that fails, the Keystore codes of Android 13. The bundle of both artifacts was built and signed with a
  test key, and an app that names only `tajweedformer-compose` was built from it out of a folder; nothing of
  3.1.3 was resolved from Maven Central before the release.

## 3.1.2

- **Changed: the sharing sheet and "What is shared" have the text of copy deck `2026-11-09.1` again.** Copy deck
  `2026-11-13.1` (consent `share-2026-11-09`), in eight languages. A learner who already agreed is not asked again,
  and their recordings keep the version they agreed to.

## 3.1.1

The sharing sheet has a new design: the one Quran Lab wrote for all of its SDKs, so that the sheet looks the same in
an Android, an Apple and a web app. No word, no copy deck and no consent rule changed.

- **What a learner sees.** On a phone the consent sheet is a bottom sheet that opens tall, with a grabber; on a wide
  screen it is a centred card at most 480 dp wide. At its top is the name "Quran Lab" beside a small waveform
  emblem, then the title and the text. What is shared, who receives it and how to stop are the three rows of one
  card, each with its icon, placed before the hadith so that they come first. The hadith follows in a card of its
  own, then the line about mistakes; the guardian variant ends with the parent's or guardian's switch. "Share my
  recitations" and "Not now" are always in view, in a bar that does not scroll, one above the other and the same
  size and shape: "Share" filled with the accent, "Not now" filled with a tint of it. The text scrolls under the
  bar and fades out above it, and never shows behind the grabber. Light or dark follows the system's night mode.
  The text follows the system's font size: at the largest sizes the text scrolls, and the buttons grow and keep
  their labels whole, in two lines at most (a label that would need a third line makes both labels a little
  smaller). Arabic and Urdu sheets are laid out right to left, because the deck says so, whatever the device's own
  direction and whether or not the app declares right to left support. The sheet is drawn behind the system bars:
  its top is just below the status bar and its buttons end above the navigation bar. The thank-you, "What is
  shared", the deletion's dialogs and the settings rows take the same colours, corners and type.
- **What a developer sees.** No call changes: the SDK shows its sheet as before, and `SharingSheetHost(client)` in
  Compose. The sheet sets its own type (sizes in sp, which follow the font scale, and its own weights) and no longer
  takes a size, a weight or a colour from the app's theme or typography, except the accent. Running text never
  uses the accent and keeps 4.5 to 1. The accent carries the two button labels, the icons and the emblem's glyph,
  which need 3 to 1 against what is behind them, or 4.5 to 1 when the device asks for more contrast (high contrast
  text, and from Android 14 a contrast level above standard): the "Share" label is white when white has that
  against the accent, else near-black; "Not now" and the emblem's glyph stay in the accent when it has that against
  their tint, the icons when it has it against the card, else they take the text colour. So an app whose accent is
  a blue like `#007AFF` gets a white label and blue marks, and the stricter result when the learner turns on high
  contrast text. The tint behind "Not now" and the emblem comes from the accent. In Compose the sheet opens in the
  same kind of window as the Views dialog, a platform dialog drawn behind the system bars, and is still composed as
  part of the app's composition, so the app's `MaterialTheme` and other composition locals reach it.
- **Changed, for an app that themes the sheet or relies on its defaults.** The accent is still the app's:
  `SharingTheme.accent`, else the app theme's `android:colorAccent` when the app's theme or a library theme it uses
  sets it; in Compose `SharingStyle.accent`, else the app's `MaterialTheme` primary colour. What changed is the case
  without one: the framework's own `colorAccent` (an app theme that sets none) and Material's baseline purple (an
  app without a colour scheme) are no longer taken for the app's, and the sheet uses Quran Lab's green, `#0E6B58`
  (`#62D2B6` in the dark), where 3.1.0 used those or `#1B6E4F`. The defaults of `SharingTheme` are the design's:
  `cornerRadiusDp` 28 (was 20), `titleSizeSp` 26 (was 20), `bodySizeSp` 15.5 (was 15); an app that passes its own
  values keeps them, and the cards and buttons scale their corners by the same factor. The sheet's background,
  text and secondary text default to the design's colours, light or dark, where 3.1.0 took the activity theme's
  (Compose: the `MaterialTheme` colour scheme's).
- **What a theme still changes.** `SharingTheme` and `SharingStyle` keep every field and every field still works:
  background, text, secondary text, accent, corner radius and fonts; `SharingTheme`'s title and body sizes scale the
  title and the rest of the text. New in both, with a default: `dark` (null follows the system's night mode, or a
  dark background that the theme gives; true or false fixes it). A theme cannot change the order of the sheet, hide
  one of its lines or remove the name "Quran Lab".
- **What did not change.** The sheet shows the same copy deck, `2026-11-12.1`, every line of it whole, in the same
  eight languages. The consent version and when the sheet is shown are as in 3.1.0, and so is what each way of
  ending it records, in the Views dialog and in Compose: an ask is counted when the sheet is shown; "Share" records
  a yes; "Not now" records a no; closing the sheet without a button, by the back gesture or a tap beside it as in
  3.1.0 or by a drag down from its top, which is new, records a no, as closing 3.1.0's sheet did; a sheet that
  disappears with its screen (a configuration change that recreates the activity, the app's process ending, the
  Compose host leaving the screen) records nothing, and the next completed session asks again, within the same three
  showings; a sheet left while the app is in the background is still there when the learner comes back. The name at
  the top is a constant of the SDK, written in Latin letters in every language, not a string of the deck.
- **Tests.** The Compose module's unit tests, which CI runs, draw both of the SDK's drawings of the sheet, the Views
  dialog and the Compose sheet, with Android's own renderer on the JVM (Paparazzi, a test dependency of that module
  only: it is in neither AAR nor POM), and check that every line of the deck is drawn whole and nothing else, that
  the name is in every language's sheet whatever the theme, that both buttons have the same size in every language
  at 100 % and 200 % text on a 320 dp wide phone, that the guardian's share button is disabled until the switch is
  on, that the direction comes from the deck on a left to right and on a right to left device, the accent's
  contrast rule, that nothing of the text shows behind the grabber, and that the two drawings put every line in the
  same place within 3 pixels. `SheetDesignTest` checks the colours, the contrast rule and the type scale against
  the design's tables, and `SheetExitTest` what each way of ending the sheet records, against the sharing state and
  its stored file. Both sheets also ran on a phone, an Alcatel 1 with Android 11, from the Compose module's device
  test APK (`SheetHostActivity`, started from a PC with adb; not run by CI), with its three-button navigation,
  light and dark, in English and Arabic: each way of ending them, with the system's own key and touch events,
  reached the ending that 3.1.0 recorded for it. Gesture navigation did not run on a phone: this one, an Android Go
  phone, does not switch to it.

## 3.1.0

A model comes from Quran Lab's server, through the Client, and from nowhere else. The same change in the Android,
Apple, web and C SDKs.

- **Removed: opening a model folder the app supplies.** A model comes from Quran Lab's server through the Client.
  `TajweedModel.open(folder)` is gone, and an app that calls it does not compile. Why: the model is Quran Lab's to
  deliver, verify and update, and an app that carries its own copy cannot be told of a newer or a withdrawn build.
  What replaces it: `client.model()`, and `client.prefetch()` to download ahead. **Migration:** replace
  `TajweedModel.open(folder)` with `TajweedClient(context, key).model()` (on the desktop JVM
  `TajweedClient(key, storage).model()`) and take the model folder out of the app.
- **The Client opens only a model it downloaded itself.** It keeps a record of each download, bound to this device
  (Android: an HMAC key in the Android Keystore, which never leaves it; desktop JVM: a key derived from the machine's
  id and the user name, or a key file in the storage folder on a machine without an id). A model folder in the SDK's
  storage without that record, shipped in the app and copied into place or copied from another device, is deleted
  and the model is downloaded. **An app that updates from an earlier SDK downloads the model once more**, because
  the model it holds has no record; without a connection at that first start `client.model()` fails with
  `needs_connection`. After that a model runs without a network, as before. When the key store fails (locked,
  unavailable), nothing is opened, deleted or downloaded, and the call fails with `storage_failed`.
- **Changed: a refused Client stops running the model and removes it.** When Quran Lab refuses the key or the app (a
  revoked key, a paused or blocked app), the SDK stops running the model and removes the downloaded model from the
  device. Once the key is accepted again the model is downloaded again. The refusals that do it: a key that was
  revoked or that Quran Lab never issued; `app_not_allowed`, `origin_not_allowed`, `key_type_mismatch`;
  `app_blocked`, which is an app blocked by Quran Lab or paused by its developer; `developer_not_approved`.
  `client.model()` and `prefetch` fail with that refusal (`invalid_key`, or `server_rejected` with the refusal's
  message and fix), also at the next start without a network, until a later answer accepts the key. The SDK removes
  every model build it holds, what `removeModels()` removes, in the call that received the refusal; a file the system
  does not let go of then is removed when the open Model is closed or at the next start. Before, a model on the
  device kept running. A missing connection, a timeout, a server error, a network Quran Lab does not serve and any
  answer that names no such reason never stop or remove a model, and a Model that is already open keeps running until
  the app closes it. `sdk_too_old` does what it did. `diagnose()` names the refusal. What the SDK cannot remove: a
  cache that a phone maker's accelerator runtime keeps by itself of a program the SDK loaded into it.
- **Changed: model files are requested with the install's token.** Every request for the model (its manifest, each
  file, each resumed range) carries the app token the SDK already uses for its other calls, next to the key, and
  never follows a redirect. Two refusals of such a request have their own message and fix under `server_rejected`:
  `model_attestation_required` and `model_not_allowed`; Quran Lab's daily limit for model downloads is
  `download_failed` and is not retried in a loop. A refusal of the key while `model.reference.fetch()` downloads is
  that refusal, not `reference_missing`.
- **Changed: the SDK depends on Google's Play Integrity library**, `com.google.android.play:integrity:1.4.0` (an
  `implementation` dependency of the AAR, so an app gets it through the SDK; with the ten libraries it brings it adds
  33,594 bytes to the example app's release APK shrunk with R8, and 34,420 bytes to its debug APK). Quran Lab can
  ask, before it sends the model or takes a shared recording, for proof that the request comes from the app as Google
  Play delivered it, on a real device. The SDK asks Play for an integrity token only when Quran Lab's signed config
  gives it Quran Lab's Cloud project number; without it the SDK asks Play for nothing and nothing changes for an
  install. Where Play services are missing or Play cannot answer, it continues with an unattested token. **Removed:
  the manifest entry `ai.quranlab.tajweedformer.PLAY_INTEGRITY_PROJECT`**: the project number comes from Quran Lab's
  signed config, and an app that set the entry can delete it (it is not read).
- **Changed: the sharing sheet and "What is shared" now say that no human ever listens to your recordings: only
  software learns from them.** A learner who already agreed is not asked again, and their recordings keep the
  consent version they agreed to; a learner asked from now on agrees to `share-2026-11-12` (copy deck
  `2026-11-12.1`, the same in every Quran Lab SDK). The sentence is part of a line every sheet already shows, the
  guardian variant included.
- **Changed: the error catalogue** (the shared `errors.json`): the fix sentence of `model_missing`, the two reasons
  above, and the words of `app_blocked`.
- Tests: the shared vector `model_gate.json` (32 answers of the API and of the model host: which stop and remove a
  model, remembered across a start and cleared by an accepting answer, and the error the app gets), each with a model
  from a real download on the device and without one: a stop leaves no model file and no record and the next accepted
  call downloads every file again, an answer that is not a stop removes nothing; a stop keeps the remembered refusal,
  the device key, the sharing state and an unsent recording; a removal that fails is done at the next start; files
  put back by hand are removed at a start that holds a refusal; a refusal of a model request that an answer of the
  API does not clear; a storage folder filled in advance is not opened and is replaced by a download; a record made
  with another device's key and a record of another build are not valid; a download, then a start with no request for
  a file; an interrupted download resumes; the record is written before the first request; the two ways the key store
  can fail; the headers of a manifest, a file and a range request; the token's renewal; no redirect; Play Integrity
  with and without the project number and where Play fails. These run against the stub servers. The Android
  Keystore's key of the install record ran on a phone, an Alcatel 1 with Android 11, in `InstallKeyDeviceTest` (key
  made, records written and read back after a relaunch, a record of another key refused, a deleted key read as no
  key), which CI does not run; the call to Play ran on no device.

## 3.0.1

One fix: sharing turned off, or what was shared deleted, while a recording is being uploaded, or just before the
app's process ends.

When a learner turns sharing off, or deletes what they shared, the SDK ends the upload in progress and deletes
the recordings it has not sent yet. Since 2.0.0 that did not hold for what was in flight at that moment. A test
written after 3.0.0 was released showed it, in every one of 20 runs of each situation:

- A segment that was being sent when the learner said no was sent to its end. The SDK could not end a request
  that was in flight: not a segment, not the start of an upload, not a request for upload addresses, not a take
  list.
- With a recording still open (a recording stays open between takes since 2.0.3), the uploader went on to the
  recording's next segment after the call had returned, and the open recording's folder was still on the device
  when the call returned.
- "Delete what I shared" asked the server before it stopped the uploads: an upload that began in between sent
  recordings under the contributor that was being deleted.
- A take list that had not been sent stayed on the device. On a desktop JVM on Windows the segment that was being
  sent stayed too, until the next upload.
- When the app's process ended between the write of the learner's no and the delete of the queue (a kill, a crash,
  a battery that ran out), nothing on the device said which recordings were from before the no. They stayed on the
  device while sharing was off, and when the learner turned sharing on again they were uploaded: nine of nine in
  the test, in every one of 20 runs. "Delete what I shared" wrote its no last, after the device's deletes, so the
  same end of the process left sharing on.

In production the sharing sheet has been on for iOS and macOS only.

Fixed, by the five rules every Quran Lab SDK holds from 3.0.1, and tested with the situations the SDKs share
(`vectors30/sharing_off.json`, 20 runs of each, in `SharingOffTest`):

- From the moment `client.sharing.setOn(false)` or `client.sharing.delete()` returns, the SDK hands nothing more
  to the system and has ended the request that was in flight, whichever it is. What the system had already taken
  into its send buffer may still go out. Measured on a phone (Android 11): when sharing is turned off while a
  segment is being sent, the SDK ends the request within about 100 ms and hands over nothing more; what the
  system had already taken into its send buffer still goes out, up to 2,220,032 bytes in the test, which is more
  than one segment. So the segment being sent at that moment can still arrive whole; nothing after it is sent.
  (The same measure on a desktop JVM, over a loopback connection: up to 245,760 bytes on Windows and 4,268,032
  bytes on Linux.)
- The call returns within 3 seconds, also when a request hangs. It never waits for the network.
- Nothing unsent is left on the device: no recording, no segment, no state of the queue, no unsent take list;
  also after the request that was in flight has come back.
- Turning sharing on again works at once: the next recording is uploaded, and the one that was in flight is gone.
- "Delete what I shared" stops the uploads before it asks the server. Accepted, it turns sharing off, as before.
  A deletion the server did not take changes nothing: sharing stays on, nothing on the device is deleted, and the
  uploads go on.
- A recording made under an earlier consent is never uploaded, whatever happened in between: off and on again, the
  process ending between the no and the delete of the queue, any number of recordings (`SharingRestartTest`, the
  shared restart situations, nine recordings, 20 runs of each). The device keeps a count of the learner's changes
  of mind, written in the same write as the answer, and every recording carries the count it was begun under, on
  the device only and never in what is uploaded. A recording with another count, and every unsent recording while
  the learner's yes is not in force, is deleted at the next launch and before every upload pass. The signed
  config's pause is not the learner's no: it keeps the queue, as before.
- "Delete what I shared" writes the no to the device before it asks the server and writes the earlier state back
  when the server does not take the deletion; while the server is asked nothing changes for the learner or the
  app. A process that ends during the ask finds sharing off at its next launch and deletes the queue. A launch
  after a process that ended in the middle of an accepted deletion finishes it before anything else: the queue,
  the status of what was shared, the contributor. When the device cannot store the no (a full disk), the server
  is asked all the same; an accepted deletion then turns sharing off in the running app, deletes the queue, and
  the no is stored as soon as the device can.
- One case stays as it is and is said here: when the process ends after the server took the deletion and before
  the device heard its answer, the device cannot know. Sharing is off at the next launch and no earlier recording
  is uploaded; the status of what was shared stays listed, and when sharing comes on again the first new
  recording is refused by the server once, after which the SDK takes a new contributor and the next recording is
  uploaded.
- A second case stays as it is: the no was stored, the server refuses the deletion, the write that puts the
  earlier state back fails, and the process ends before a retry succeeds. Sharing is off at the next launch and
  nothing is ever uploaded from the queue; the learner turns sharing on again with the switch and is not asked
  again.

## 3.0.0

A breaking release. The SDK is inference only: it downloads and verifies the model, runs it on the device and gives
the app the model's output. The scorer, the tajweed settings and the verdict types are gone, and every entry point
has a new name. [docs/migrating-to-3.md](docs/migrating-to-3.md) maps each 2.x call to its 3.0 name and says what
an app that used the verdicts builds itself. The public API is in [docs/api.md](docs/api.md).

### Breaking changes

- No scoring. `finishAndScore`, `TajweedResult` and its verdicts, `TajweedSettings`, presets, word levels and the
  portal's tajweed block are removed. What the scorer read ships as data: `model.calibration` (the calibration as
  shipped, read-only, never applied by the SDK) and `model.reference` (the expected units of every ayah, a separate
  download through `reference.fetch()`).
- Five things to know, with the same names in every Quran Lab SDK: `TajweedClient` (the key, one per process; a
  second is `client_exists`), `TajweedModel`, `TajweedSession` (one take; a Model has one open Session,
  `session_open`), `TajweedHeads`, `TajweedBackend`. `QuranLabAndroid`, `TajweedFormerAndroid`, `TajweedRecognizer`,
  `CloudOptions` and `SdkObserver` are no longer public. One package, `ai.quranlab.tajweedformer`; 23 public types
  where 2.0.3 had 186; the library is in explicit API mode.
- One error type, `TajweedError`, with `code`, `message`, `fix` and `docs`, from the catalogue of 26 codes the SDKs
  share. `runtime_unsupported` is the error on a device the SDK has no native library for; its fix names where the
  SDK runs.
- `server_rejected` says which refusal it was and what to do about that one: for the refusals Quran Lab's server
  names (an account without access yet, a key of the wrong type, a key that is not for this app, a blocked app and
  the others) the message and the fix are that refusal's own, with the server's code in brackets.
- 3.0.0 includes the fix of 2.0.3: a class Android's verifier refused, which crashed every app that did not shrink
  its code at the moment the Client was made. It also has 2.0.3's consumer rules, so an app that shrinks with R8
  builds with no rule of its own (the example app's release build shrinks that way, and CI assembles it). And an app
  whose manifest lost the INTERNET permission no longer crashes in the SDK's background work: the calls that need
  the network say `network_not_permitted`, the 26th code, and the background work waits as it does without a
  connection.
- Models by version and build. The signed manifest carries the model's version; `model.version` is what an app asks
  for (`client.model("4.0.0")`), `model.build` names the exact files. A 2.x build does not open in 3.0
  (`model_incompatible`). The engine is 3.0 (API 4, no scorer).
- `samples/quickstart` is `examples/quickstart`.

### Added

- `model.listen()`: the SDK asks for the microphone, captures at the device's rate and feeds the take. An
  interruption pauses it (`Interrupted`, `Resumed`), a route change opens the capture again, the background ends it
  (`Ended(BACKGROUND)`). `model.listen(clip)` and `model.listen(samples, sampleRate)` run audio the app has through
  the same path, at the speed it was recorded or as fast as the engine takes it; `model.sampleClips` are the
  model's own short recitations, so an example or an emulator shows real output with no microphone.
- `TajweedSessionOptions(endOnSilenceMs = ...)`, 500 to 60000 ms: the take finishes by itself after that much
  silence following speech. `chunk.speech`, and the events `SpeechStarted` and `SpeechEnded`, come from the model's
  own output: a 40 ms frame is speech when `log_probs` or the timing head has a token on it. A held sound is
  therefore speech, however long, and does not end a take.
- The decoded layer on every chunk (`chunk.decoded`: tokens, words, text, frames) for the whole take so far, with
  `settled` (tokens that will not change any more) and `isFinal`.
- `client.prefetch`, `client.storage`, `client.removeModels()`, and `client.diagnose()`: why it does not work, in
  one object that is safe to paste into an issue. `prefetch(unmeteredOnly = true)` waits while the connection is
  metered or absent; `diagnose().connection` says what it is.
- An `x86_64` library in the AAR, for the Android emulator on an Intel or AMD PC and for x86 Chromebooks. There the
  SDK runs its CPU engine only, never an accelerator. The 35 conformance clips are bit-exact on it through the
  library. An app that does not ship to Chromebooks keeps it out of its release build with one `abiFilters` line
  (README).
- `session.reportRecited(surah, ayahFrom, ayahTo)` and `client.analytics.reportChecks(rule, checked, flagged)`:
  the app's own counts for its statistics at sdk.quranlab.ai. Nothing is sent when they are not called.
- The accelerator's golden test compares raw outputs against the build's signed tolerance (`golden_raw`), not
  verdicts.
- The context of a take: the app's (`TajweedSessionOptions(context = ...)`), else the one set for the app at
  sdk.quranlab.ai (`inference.context` of the signed config), else the model's default.

### Bounds

- A take holds at most 20 minutes of audio. At the limit it ends by itself (`Ended(LIMIT)`) with its Heads kept for
  `finish()`; a `push` after it is `session_closed`.
- `chunks` and `events` keep at most 256 chunks and 64 events for a collector that is late, and drop the oldest.
  The last chunk and `Ended` are never the ones dropped; `client.diagnose()` counts dropped chunks.
- A shared recording never holds more than 20 minutes; at most ten seconds of audio wait in memory for its encoder,
  one second of fed audio for a pre-roll, and a take that starts with 30 s or less of room under the cap.

### Recitation sharing

Reached through `client.sharing`. What a learner is asked, and what a recording carries, do not change.

- Takes in a row share one recording (this was 2.0.3, which is released as part of 3.0.0). Shared recordings of a
  real app began or ended in the middle of speech, because the app stops and starts its takes while the learner is
  still reciting. When a take ends, its recording stays open for the join window (`flags.share_join_ms` of the
  signed config, 0 to 10000 ms, 3000 when absent, 0 never joins). A take that starts within it at the same input
  rate, in the foreground, with sharing on and the same contributor, consent version and model, continues the same
  Ogg stream: no new headers, the encoder and the resampler keep their state, segments are cut by the same plan
  counted across the takes. The pause between the takes gets no audio. A recording of two or more takes sends where
  each take starts and the pause before it once, after its last segment (`POST /v1/uploads/{id}/takes`).
- `client.sharing.feed(samples, sampleRate)`: audio the app already captures outside takes. The last second before
  a take goes in front of it (the pre-roll) and up to half a second after it follows it (the tail), so speech is
  not cut at the edges. A fed buffer continues the audio before it when it comes within its own length plus
  500 ms; otherwise what was kept is dropped. Only with sharing on and the learner's yes; the background and
  sharing going off keep nothing. An app that uses `model.listen()` gets no pre-roll and no tail.
- The session JSON gains `take_seq` (this install's count of shared recordings), `gap_ms_prev` (the time since its
  previous recording, rounded to 100 ms, up to an hour) and `decode.model_build`. "Delete what I shared" starts
  the count again.
- The 20 minute cap is exact, in samples. A recording closes on the sample that fills it, as a whole recording, and
  the take's next sample opens a new one (the next `take_seq`, `gap_ms_prev` 0). A take that starts with 30 s or
  less of room is held in memory until it ends: it joins when it fits, else the recording closes without it and
  the take starts a new one with all its audio. (2.0.3's code let a take that joined with more room run past 20
  minutes.)
- With join window 0 a recording still waits for its tail, at most 1.5 s.
- A take list the server refuses with 400 is no longer dropped: it stays pending and is tried again on the
  outbox's backoff until it is accepted, sharing goes off or the recording is seven days old. The issue is
  reported once for the list.

### Telemetry

- Counted per model version, build, context and backend: takes, seconds of audio, of speech and of silence, tokens
  per head, compute seconds. The fields derived from scoring are gone. `reported` lists exactly the app-reported
  fields a day's body carries.
- Accelerator incidents carry the model version, the build and the raw divergence against the tolerance.

## 2.0.3

Two fixes, so that an app on 2.0.x hits neither. Update to 2.0.3: 2.0.0, 2.0.1 and 2.0.2 crash an app at launch
when the app does not shrink its code, and stop its build when it does.

- The SDK crashed the app at its first call (`QuranLabAndroid.configure`) with
  `java.lang.VerifyError: Verifier rejected class ai.quranlab.tajweedformer.cloud.Telemetry ... expected to be within
  a catch-all for an instruction where a monitor is held`. Every Android version is affected (the verifier has had
  this rule in every release), in every debug build and in a release build that does not shrink its code. A release
  build that shrinks with R8 drops the method, because nothing calls it, and starts: that is how the fault stayed
  unseen. No call has to change.
- The cause was one private `inline` function with `synchronized` inside `try/catch`. The copy Kotlin keeps of such
  a function is bytecode the JVM accepts and Android refuses, so no unit test on the JVM could see it. It is a plain
  function now.
- `scripts/check_monitor_handlers.py` applies Android's rule to every class of the AAR and fails the build on a
  method Android would refuse. It runs in CI and before every upload to Maven Central, and CI first proves that it
  still rejects the class 2.0.2 shipped (`scripts/testdata/Telemetry-2.0.2.class`).
- An app that shrinks its code with R8 no longer needs rules of its own. Before, R8 stopped the build with
  "Missing classes detected while running R8" for ten classes of optional libraries the SDK refers to (Play
  Integrity and the Google Play services tasks API) until the app added `-dontwarn` lines itself. The AAR's
  consumer rules now carry exactly those ten lines, and no keep rule:
  `com.google.android.gms.tasks.Task`, `com.google.android.gms.tasks.Tasks`,
  `com.google.android.play.core.integrity.IntegrityManagerFactory`,
  `com.google.android.play.core.integrity.StandardIntegrityManager` and its nested classes
  `PrepareIntegrityTokenRequest`, `PrepareIntegrityTokenRequest$Builder`, `StandardIntegrityToken`,
  `StandardIntegrityTokenProvider`, `StandardIntegrityTokenRequest`, `StandardIntegrityTokenRequest$Builder`.
  CI builds the sample app as a release build with R8 and no rule of its own, so the rules cannot go stale.
- Nothing else changed in 2.0.3.

## 2.0.2

The in-session failover no longer punishes a healthy accelerator (a developer measured two 2.0.1 rules firing on
normal recitation: blank output during held vowels and madd, and a deadline missed by the first chunk after the
accelerator sat idle).

- Blank output is a suspicion: when the NPU writes nothing over audio with sound (4 s of blank output), the same audio is
  checked on the CPU engine in the background while the NPU keeps serving. The CPU blank too: nothing happens
  (`promotions[].blank_confirmed_ok`). The CPU writing tokens: the take switches to the CPU from the first silent
  chunk, with nothing lost, and the incident carries the divergence.
- Behaviour change for apps that read chunks: after a confirmed disagreement, the chunks from the first silent one
  are delivered again with the SAME `index` and `TajweedChunk.replaces = true` (they replace what the NPU wrote
  there). An app that keeps or draws chunks must replace the entries of that index and drop what it drew from that
  index on, not append them. Takes without a disagreement are unchanged.
- A cold start is not a failure: a warm-up when a take starts and on `TajweedFormerClient.appActivated()` for hosts without activities; the first chunk of a take gets
  at least 1 s (max(1000 ms, 10 x p90)); later limits come from warm chunks only.
- A late chunk is served by the CPU and demotes nothing; late chunks in 3 sessions within 24 h, or one confirmed
  disagreement with the CPU, pause the build for 6 h (no new golden test). Off for good only for NaN or out-of-range
  output, a second confirmed disagreement, a golden or CPU mismatch, or a crash. An exception from the NPU keeps the
  2.0.1 rule (tested again a day later, at most three times).
- On the first launch of 2.0.2, builds that 2.0.1 set aside for silence or a late chunk are tested again and
  promoted again.
- Incident reports are kept on the device (7 days) even before `QuranLabAndroid.configure` is called, and sent once Quran Lab is
  configured and online. An app that never configures Quran Lab sends none.
- Staying on 2.0.1: no option keeps the NPU without the automatic rules (`client.accelerator(model)?.forced = Backend.NPU` still applies every failover rule);
  after a demotion for silence or a late chunk, `AcceleratorStore(client.store.root).forget()` before any recognizer is made, at the next launch makes the device test and promote again. Upgrading to
  2.0.2 is the fix.

## 2.0.1

### CPU first, then the NPU

- The first install downloads only the CPU files of the default context, and the first session runs on the
  exact CPU engine; no NPU file is fetched or compiled before it.
- NPU promotion is a persisted, durable pipeline (WorkManager) per model revision, context, SoC, OS build and
  device: download on an unmetered network (preferably a QLPD1 delta rebuilt on the device from the CPU
  weights, SHA-256 checked before LiteRT sees it), load, warm-up, then a golden test of all five self-test clips
  through the NPU and the CPU engine in both directions (tokens, flagged sites, per-word verdicts; the planted
  mistake must be found), within the build's tolerance from the signed manifest. A passing build is always
  promoted; its speed is reported only. Retries after 1, 6 and 24 hours; never for a wrong result, NaN or crash.
- The swap happens only between sessions, to a warm NPU; a promoted device reloads it at the next launch and
  usually starts its first session on it, never waiting.
- In-session failover: an exception, NaN or out-of-range output, blank output over speech or a missed deadline
  switches the session to the CPU at that chunk, rebuilt from the last 5.12 s of audio; the NPU is set aside
  for that revision and OS. The CPU weights are released while the NPU serves (the engine would otherwise hold
  a private copy in its dot-product layout).
- `accel_deny` rules in the signed config keep the NPU off on matching devices; every incident is reported
  (`promotion_failed`, `accelerator_failover`), and the telemetry gains a `promotions` entry.

### Recitation sharing

- The sharing sheet is offered where Quran Lab decides, per app, in the signed config;
  `CloudOptions.contributions` is ignored, and without a signed config nothing is offered. Nothing is recorded
  or sent before the learner answers "Share".
- Asking: the sheet is shown at most three times per install, ever (the count carries over from 2.0.0);
  "Not now" may lead to a later ask within those three, a yes ends asking forever, and so does turning
  sharing off after a yes (the app's settings can still turn it on). A yes persists across copy decks, app
  wording and the upgrade from 2.0.0 (no sheet, no pause), and each session carries the version the learner
  agreed to. Stopping and deleting work whatever the learner agreed to.
- The consent sheet, default or yours: `SharingTheme` (Views) and `SharingStyle` (Compose) theme the SDK's
  sheets; your own UI through `Sharing.prompts` with the SDK's localized strings and `accept` / `decline`; your
  own wording with `Sharing.setWording`, recorded as consent version `custom-<24 hex>` with its SHA-256 sent with
  each session for Quran Lab to review.
- Copy deck 2026-11-09.1 (consent `share-2026-11-09`) in eight languages: no longer says the recited ayah is
  sent (it is not), deletion from Quran Lab's servers is immediate, and the recovery and deletion-failure lines
  are translated.
- Adaptive Opus bitrate on bad networks: 192, 96, 64 or 32 kbit/s, lowered when uploads fail or back up and
  raised again when they succeed, changed between segments of the same Ogg stream
  (`Contribution.segmentBitrates`). A 408 on an upload is now retried.

### Telemetry and the platform client

- Deltas during the day (at launch, every 15 minutes in use, at background), each with a random `report_id`;
  new aggregate counters (launches, ayahs, ayahs per surah, words, tajweed rule checks and flags, sharing
  sheet outcomes, accelerator promotions). Register once per UTC day per install.
- In a debuggable app, one log line when Quran Lab's signed config names a newer SDK.
- `docs/platform-client.md`: what the SDK sends to Quran Lab, when, and what an app can change.

## 2.0.0 (first public release)

- TajweedFormer V4: `TajweedModel` opens a signed `sdk/v4.0` folder (signature, `min_sdk_version`,
  every file's size and SHA-256); `TajweedRecognizer` streams audio through the exact engine and
  keeps every head of the network; `finishAndScore` returns per-site tajweed verdicts with their
  evidence.
- Tajweed settings in three layers (app code, the portal's block, `calibration.json`), identical in
  every TajweedFormer SDK.
- Bit-exact: the 35 conformance clips give the engine's expected outputs, every output of every
  chunk, through this SDK's own API.
- Maven `ai.quranlab:tajweedformer`, package `ai.quranlab.tajweedformer`.
