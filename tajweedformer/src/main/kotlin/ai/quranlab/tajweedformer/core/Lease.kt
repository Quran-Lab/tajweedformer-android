package ai.quranlab.tajweedformer.core

import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.RecognizerException
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.at
import ai.quranlab.tajweedformer.via
import ai.quranlab.tajweedformer.cloud.AppIdentity
import ai.quranlab.tajweedformer.cloud.AppToken
import ai.quranlab.tajweedformer.cloud.CloudException
import ai.quranlab.tajweedformer.cloud.HttpResponse
import ai.quranlab.tajweedformer.cloud.IntegrityFailure
import ai.quranlab.tajweedformer.cloud.IntegrityProvider
import ai.quranlab.tajweedformer.cloud.HostNames
import ai.quranlab.tajweedformer.cloud.ModelGate
import ai.quranlab.tajweedformer.cloud.NotTaken
import ai.quranlab.tajweedformer.cloud.QuranLabApi
import ai.quranlab.tajweedformer.cloud.QuranLabKey
import ai.quranlab.tajweedformer.cloud.b64url
import ai.quranlab.tajweedformer.cloud.b64urlDecode
import ai.quranlab.tajweedformer.cloud.hex
import ai.quranlab.tajweedformer.cloud.sha256
import java.io.File

/**
 * The install certificate: base64url of its text, a dot, base64url of Quran Lab's signature. The SDK
 * reads it only to schedule (when to attest again, whether Play is owed a re-check) and sends it back as it came; the
 * server decides everything from it.
 */
internal class InstallCert private constructor(val encoded: String, private val f: Map<String, String>) {
    val att: String get() = f["att"] ?: "none"
    val platform: String? get() = f["platform"]
    val install: String? get() = f["install"]
    val sign: String? get() = f["sign"]
    val iat: Long get() = f["iat"]?.toLongOrNull() ?: 0L
    val exp: Long get() = f["exp"]?.toLongOrNull() ?: 0L
    val recheck: Boolean get() = f["recheck"] == "1"
    val hw: Boolean get() = f["hw"] == "1"
    operator fun get(k: String): String? = f[k]

    companion object {
        const val FIRST_LINE = "quranlab-install-cert 1"

        /** The certificate's fields, or null when [s] is not one (two base64url parts, the text's first line). */
        @JvmStatic
        fun parse(s: String?): InstallCert? {
            val t = s?.trim() ?: return null
            val dot = t.indexOf('.')
            if (dot <= 0 || dot != t.lastIndexOf('.')) return null
            val text = try { String(b64urlDecode(t.substring(0, dot)), Charsets.UTF_8) } catch (_: Exception) { return null }
            val lines = text.split('\n')
            if (lines.firstOrNull() != FIRST_LINE || !text.endsWith("\n")) return null
            val m = LinkedHashMap<String, String>()
            for (l in lines.drop(1)) {
                if (l.isEmpty()) continue
                val sp = l.indexOf(' ')
                if (sp <= 0) return null
                m[l.substring(0, sp)] = l.substring(sp + 1)
            }
            return InstallCert(t, m)
        }
    }
}

/** What the SDK keeps of the lease in force, beside the Core's own copy: for which build, where its files are, and when
 *  to ask again (`<storage>/core/lease.json`). */
internal data class LeaseRecord(
    val build: String,
    val base: String?,
    val exp: Long,
    val refreshAfter: Long,
    /** Refreshes that failed in a row, and when the next one may run (ms, this device's clock). */
    val failures: Int = 0,
    val nextTryMs: Long = 0,
    /** The lease's issue time (the answer's `iat`, server seconds; 0 in a record of SDK 4.0.1): a record never gives way
     *  to one whose lease the server issued before it. */
    val iat: Long = 0,
    /** SDK 4.1.0: when the Core took this lease (ms, this device's clock; 0 in a record of an SDK before 4.1.0): no
     *  refresh within [LeaseClient.FLOOR_MS] of it. */
    val okAtMs: Long = 0,
    /** SDK 4.1.0: good leases in a row of this build that the Core called due at once ([LeaseClient.heldAfter]). */
    val dueRun: Int = 0,
) {
    fun json(): Map<String, Any?> = linkedMapOf("build" to build, "base" to base, "exp" to exp, "refresh_after" to refreshAfter,
        "failures" to failures, "next_try_ms" to nextTryMs, "iat" to iat, "ok_at_ms" to okAtMs, "due_run" to dueRun)

    companion object {
        fun of(o: Map<*, *>?): LeaseRecord? {
            o ?: return null
            return LeaseRecord(o["build"] as? String ?: return null, o["base"] as? String, (o["exp"] as? Double)?.toLong() ?: 0,
                (o["refresh_after"] as? Double)?.toLong() ?: 0, (o["failures"] as? Double)?.toInt() ?: 0, (o["next_try_ms"] as? Double)?.toLong() ?: 0,
                (o["iat"] as? Double)?.toLong() ?: 0, (o["ok_at_ms"] as? Double)?.toLong() ?: 0, (o["due_run"] as? Double)?.toInt() ?: 0)
        }
    }
}

/**
 * One Core per storage folder and install key in the process (the same design for Apple and Android). A
 * lease client takes the live Core of its folder and key while any holder still has it (an open client, an attempt in
 * flight of a client that closed), so a new client never makes a second Core over the same saved state, and the late
 * answer of a closed client's attempt goes into the Core the new client uses. The Core is destroyed when its last holder
 * lets go ([Core.close]: after its calls in flight). A test makes a registry of its own for another process.
 */
internal class CoreRegistry {
    private class Entry(val core: Core, var holds: Int) {
        /** SDK 4.0.3: for each model open or opening in this Core, the lease client it belongs to (one entry per model). */
        val models = ArrayList<Any>()
    }
    private val entries = HashMap<String, Entry>()
    private val modelsChanged = Object()
    private val folderLocks = HashMap<String, Any>()
    private val clears = HashMap<String, Long>()

    /** The live Core of [dir] and [key] with one hold more, or a new one from [make] (its first hold). */
    fun hold(dir: File, key: AgreementKey, make: () -> Core): Core = synchronized(this) {
        val k = name(dir) + "|" + key.alias
        entries[k]?.let { e -> e.holds++; return e.core }
        make().also { entries[k] = Entry(it, 1) }
    }

    /** SDK 4.0.5: [core], made over [key] for an upgrade and holding the lease it accepted,
     *  becomes the live Core of [dir] and [key] (its first hold); one that another holder made meanwhile is returned. */
    fun adopt(dir: File, key: AgreementKey, core: Core): Core = synchronized(this) {
        val k = name(dir) + "|" + key.alias
        entries[k]?.let { e -> e.holds++; return e.core }
        entries[k] = Entry(core, 1)
        core
    }

    /** One hold more of [core], when it is still live (false: its last holder let it go). */
    fun retain(core: Core): Boolean = synchronized(this) {
        val e = entries.values.firstOrNull { it.core === core } ?: return false
        e.holds++
        true
    }

    /** One hold less of [core]; the last one destroys it, waiting at most [waitMs] on this thread ([Core.close]). */
    fun release(core: Core, waitMs: Long = Core.CLOSE_WAIT_MS) {
        synchronized(this) {
            val e = entries.entries.firstOrNull { it.value.core === core } ?: return
            if (--e.value.holds > 0) return
            entries.remove(e.key)
        }
        core.close(waitMs)
    }

    /** Whether [core] is still live here (tests). */
    fun live(core: Core): Boolean = synchronized(this) { entries.values.any { it.core === core } }

    /**
     * SDK 4.0.3: a model of [owner] is about to open in [core]: one hold more, kept until [modelEnded] (the open failed,
     * or its model is really closed), so the Core is never destroyed under an open or an open model (qlc_destroy does
     * not close the Core's model). False when [core] is not live any more.
     */
    fun modelBegins(core: Core, owner: Any): Boolean = synchronized(this) {
        val e = entries.values.firstOrNull { it.core === core } ?: return false
        e.holds++
        e.models += owner
        true
    }

    /** The open [modelBegins] began failed, or its model is closed: its hold goes ([release]). */
    fun modelEnded(core: Core, owner: Any) {
        synchronized(this) {
            entries.values.firstOrNull { it.core === core }?.models?.remove(owner)
        }
        synchronized(modelsChanged) { modelsChanged.notifyAll() }
        release(core)
    }

    /** The models open or opening in [core]: [owner]'s and the other owners' (null when [core] is not live). */
    private fun counts(core: Core, owner: Any): Pair<Int, Int>? = synchronized(this) {
        entries.values.firstOrNull { it.core === core }?.models?.let { m -> m.count { it === owner } to m.count { it !== owner } }
    }

    /** Whether [owner] has a model open in [core] besides the open it is making (which [modelBegins] counted). */
    fun ownModelOpen(core: Core, owner: Any): Boolean = (counts(core, owner)?.first ?: 0) > 1

    /** Whether a model of another owner is open or opening in [core]. */
    fun othersOpen(core: Core, owner: Any): Boolean = (counts(core, owner)?.second ?: 0) > 0

    /**
     * After an open of [owner] in [core] met QLC_E_BUSY (that open counted by [modelBegins]), on a thread that may
     * block (a sync call off the main looper, [OpenWait]): waits at most [waitMs] while a model of ANOTHER owner is
     * open or opening in [core] (a Client that was closed while its model opened closes that model as soon as its open
     * returns). True when none is left: the open may be tried once more. False at once when [owner] has a model of its
     * own open there (its Client's, which only its Client closes), when [core] is not live, and when the wait ends
     * with one still open.
     */
    fun awaitOthers(core: Core, owner: Any, waitMs: Long): Boolean {
        val end = System.nanoTime() + waitMs * 1_000_000
        synchronized(modelsChanged) {
            while (true) {
                val counts = counts(core, owner) ?: return false
                if (counts.first > 1) return false
                if (counts.second == 0) return true
                val ms = (end - System.nanoTime()) / 1_000_000
                if (ms <= 0) return false
                try { modelsChanged.wait(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
            }
        }
    }

    /**
     * SDK 4.1.0: waits at most [waitMs] while any model is open or opening in [core] (any owner's: the Core installs
     * nothing while one is), looking at [stop] every 200 ms. True when none is left; false when the wait ran out, [stop]
     * said so or the thread was interrupted (its interrupt kept).
     */
    fun awaitNone(core: Core, waitMs: Long, stop: () -> Boolean): Boolean {
        val end = System.nanoTime() + waitMs * 1_000_000
        synchronized(modelsChanged) {
            while (true) {
                val open = synchronized(this) { entries.values.firstOrNull { it.core === core }?.models?.size } ?: return true
                if (open == 0) return true
                if (stop()) return false
                val ms = (end - System.nanoTime()) / 1_000_000
                if (ms <= 0) return false
                try { modelsChanged.wait(minOf(ms, 200L)) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
            }
        }
    }

    /** The lock of [dir]'s lease files: lease.json is read, compared and written under it, by every client of the folder. */
    fun folderLock(dir: File): Any = synchronized(this) { folderLocks.getOrPut(name(dir)) { Any() } }

    /** How many clears of [dir]'s lease (a stop) this process has made: a lease answer to a request that went out
     *  before the last one is never accepted. */
    fun clears(dir: File): Long = synchronized(this) { clears[name(dir)] ?: 0 }

    /** A clear of [dir]'s lease (under the folder's lock). */
    fun cleared(dir: File) = synchronized(this) { clears[name(dir)] = (clears[name(dir)] ?: 0) + 1 }

    private fun name(dir: File): String = try { dir.canonicalPath } catch (_: Exception) { dir.absoluteFile.normalize().path }

    companion object {
        /** The process's registry. */
        @JvmField val PROCESS = CoreRegistry()
    }
}

/**
 * A model build the lease is asked for (18.4.4): the model id, version, build and key id the signed config names
 * (18.4.5: `recommended.key_id`, each model's `key_id`). [manifest] gives the build's signed manifest, verified, for the
 * lease answer's `base` (the build's folder, null when the answer has none): the Core accepts the lease for those bytes.
 */
internal class LeaseTarget(val model: String, val version: String, val build: String, val keyId: String, val manifest: (base: String?) -> ByteArray)

/** Why a lease or an attest failed, for the `lease.failed` histogram (17.8): offline, refused, expired, clock,
 *  attestation, other. */
internal class LeaseFailure(val kind: String, val error: TajweedError, /** a stop the Core verified (18.4.10) */ val stopped: Boolean = false) :
    Exception(error.message) {
    /** 18.4.7.1: the attempt ended at the API's own refusal (a 4xx other than 429 with a JSON `error` string), or a
     *  refusal for attestation held from one (24.14 item 4); false for every outcome that is `unreachable`. */
    @Volatile var refused: Boolean = false

    /** SDK 4.0.5: how an attestation's tries in the call ended, when this failure is one's:
     *  `pending` (the background takes over), `judged`, `unsupported` or `refusal`; null otherwise. */
    @Volatile var attestClass: String? = null

    /** The answer's `Retry-After` (s, 0 for none): the floor of the next attempt's wait (18.4.7.3; an update's own row,
     *  contract 44.6 item 3). */
    @Volatile var retryAfterS: Int = 0

    override fun fillInStackTrace(): Throwable = this
}

/**
 * SDK 4.1.0, contract 44.5 and 44.7 item 2: an update's window, from its lease to the build in use's lease put back. A
 * take that starts [stop]s it: a lease of the update not yet in the Core never goes in ([accepting] throws
 * [SideStopped]), the install stops between files, and when the Core did take the update's lease the take waits for
 * the window's [end] (the put-back, a local call) before it starts.
 */
internal class SideWindow(
    /** The update's build, whose lease this window may put into the Core. */
    val build: String = "",
    /** Who runs it (a Client): its close ends it. */
    val owner: Any? = null,
) {
    private val lock = Any()
    private var stopped = false
    private var accepted = false
    private val ended = java.util.concurrent.CountDownLatch(1)

    /** [accept] (the Core's accept of the update's lease) unless a take started: then [SideStopped], nothing accepted. */
    fun <T> accepting(accept: () -> T): T = synchronized(lock) {
        if (stopped) throw SideStopped()
        accept().also { accepted = true }
    }

    /** [accept] (a kept lease put into the Core, true when the Core took it) unless the window was stopped: false. */
    fun acceptingKept(accept: () -> Boolean): Boolean = synchronized(lock) {
        if (stopped) return false
        accept().also { if (it) accepted = true }
    }

    /** The Core accepted the update's lease in this window. */
    val wasAccepted: Boolean get() = synchronized(lock) { accepted }

    /** A take started. */
    val isStopped: Boolean get() = synchronized(lock) { stopped }

    /** A take starts: the window ends at the next step; true when the Core took the update's lease (the take then waits
     *  for [end]). */
    fun stop(): Boolean = synchronized(lock) {
        stopped = true
        accepted
    }

    private val atEnd = ArrayList<() -> Unit>()

    /** The window ended: the build in use's lease is back where the Core had taken the update's. What waited for the end
     *  runs now ([whenEnded]). */
    fun end() {
        val todo = synchronized(lock) {
            ended.countDown()
            atEnd.toList().also { atEnd.clear() }
        }
        for (a in todo) try { a() } catch (_: Exception) {}
    }

    /** [action] when the window ends (at once when it has): a Client closed during its window
     *  keeps its lease client open until the window's put-back is done. */
    fun whenEnded(action: () -> Unit) {
        val now = synchronized(lock) {
            if (ended.count == 0L) true else { atEnd.add(action); false }
        }
        if (now) try { action() } catch (_: Exception) {}
    }

    fun awaitEnd(ms: Long): Boolean = ended.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
}

/** Contract 44.7 item 2: a take started during the update's window before its lease went into the Core. */
internal class SideStopped : RuntimeException("a take started: the update's window ends") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * The update's windows and trials of the process, one per lease folder (a storage), whatever Client
 * runs them: a Client of the platform's work, the app's Client that replaced it, a second Client of the storage. A
 * take, an open or a Client's close of any of them ends the window; a sentinel or a window flag that a live trial or
 * window of this process wrote is no death.
 */
internal object UpdateWindows {
    private val windows = java.util.concurrent.ConcurrentHashMap<String, SideWindow>()

    /** The trial of each storage in the process, whatever Client runs it (one at a time, and
     *  never beside a window). */
    private val trials = java.util.concurrent.ConcurrentHashMap<String, Trial>()
    private val gate = Any()

    /**
     * An update's trial (44.3). [stage] where it stands; [stop] (an app's open) ends it while it
     * is still in its lease or install ([cancel] ends the install's work); in its open, warm chunk and close it runs on and
     * the open waits for its end.
     */
    class Trial(val owner: Any?, /** The trial of an app's own open (never stopped by another open of its Client). */ val atOpen: Boolean = false) {
        @Volatile var stage: String = "lease"

        /** It passed and the new build is current: nothing of the build in use is put back after this. */
        @Volatile var switched = false
        private val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        private val ended = java.util.concurrent.CountDownLatch(1)
        val cancel = ai.quranlab.tajweedformer.Cancellation()

        /** Ends the trial when it is still in its lease or install; later stages run on (the open waits for them). */
        fun stop() = synchronized(this) {
            if (stage == "lease" || stage == "install") {
                stopped.set(true)
                cancel.cancel()
            }
        }

        /** An open ended it in its lease or install: not now with no hold (44.7 item 0). */
        val isStopped: Boolean get() = stopped.get()

        /** [block] unless an open ended the trial (null then): the update's lease goes into the Core only while it runs. */
        fun <T> whileRunning(block: () -> T): T? = synchronized(this) { if (stopped.get()) null else block() }

        /** The trial moves on to [s]; false when an open ended it before (it ends here). */
        fun at(s: String): Boolean = synchronized(this) {
            if (stopped.get()) return false
            stage = s
            true
        }

        private val atEnd = ArrayList<() -> Unit>()

        fun end() {
            val todo = synchronized(atEnd) {
                ended.countDown()
                atEnd.toList().also { atEnd.clear() }
            }
            for (a in todo) try { a() } catch (_: Exception) {}
        }

        /** [action] when the trial ends (at once when it has): a Client closed during its trial keeps its lease client. */
        fun whenEnded(action: () -> Unit) {
            val now = synchronized(atEnd) { if (ended.count == 0L) true else { atEnd.add(action); false } }
            if (now) try { action() } catch (_: Exception) {}
        }

        fun awaitEnd(ms: Long): Boolean = ended.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun key(dir: File) = dir.absoluteFile.normalize().invariantSeparatorsPath

    /** [w] is the window of [dir] now; false when another one runs (one window at a time), or a trial. */
    fun open(dir: File, w: SideWindow): Boolean = synchronized(gate) {
        if (trials.containsKey(key(dir))) false else windows.putIfAbsent(key(dir), w) == null
    }

    fun current(dir: File): SideWindow? = windows[key(dir)]

    fun close(dir: File, w: SideWindow) {
        windows.remove(key(dir), w)
    }

    /** The window of [dir] ends now (between files) and, when the Core took the update's lease, the build in use's is put
     *  back first: waited for at most [ms]. True when no window runs any more. */
    fun end(dir: File, ms: Long): Boolean {
        val w = current(dir) ?: return true
        if (!w.stop()) return true
        return w.awaitEnd(ms)
    }

    /** [t] is the trial of [dir] now; false when a trial or a window of it runs (whatever Client runs it). */
    fun trialBegins(dir: File, t: Trial): Boolean = synchronized(gate) {
        val k = key(dir)
        // a background trial never begins during an app's open of the storage
        if (windows.containsKey(k) || trials.containsKey(k) || (!t.atOpen && (opens[k]?.get() ?: 0) > 0)) false else { trials[k] = t; true }
    }

    fun trialEnds(dir: File, t: Trial) {
        trials.remove(key(dir), t)
        t.end()
    }

    fun currentTrial(dir: File): Trial? = trials[key(dir)]

    /** An app's open (44.3): the trial of [dir] ends now when it is still in its lease or install;
     *  in its open, warm chunk and close it is waited for. At most [ms]; true when none runs any more. */
    fun endTrial(dir: File, ms: Long, sparing: Any? = null): Boolean {
        // one read: the trial of [sparing]'s own open (a Client never stops the trial its own open runs) is left alone
        val t = currentTrial(dir)?.takeIf { !(it.atOpen && sparing != null && it.owner === sparing) } ?: return true
        t.stop()
        return t.awaitEnd(ms)
    }

    /** Per storage, process-wide (a Client that replaces another keeps them): the update's lease failures in a row and
     *  their next try (44.6 item 5's backoff, in memory). */
    val sideFails = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()

    fun sideKey(dir: File, build: String) = key(dir) + "|" + build

    /** A trial or a window of [dir] runs in this process now. */
    fun live(dir: File): Boolean = trials.containsKey(key(dir)) || windows.containsKey(key(dir))

    /** The app's model opens in progress per storage; a window starts during none (the open
     *  marks itself before it ends a window, and a window checks after it is visible). */
    private val opens = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    fun openBegins(dir: File) = synchronized(gate) {
        opens.computeIfAbsent(key(dir)) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
    }

    fun openEnds(dir: File) {
        opens[key(dir)]?.decrementAndGet()
    }

    fun opening(dir: File): Boolean = (opens[key(dir)]?.get() ?: 0) > 0

    /** 44.1: per storage and build, the device forms this process installed for the update's
     *  trial (its paths), in memory only: a form an earlier process made is never fresh. */
    private val fresh = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    private fun freshKey(dir: File, build: String) = key(dir) + "|" + build

    fun madeFresh(dir: File, build: String, path: String) {
        fresh.computeIfAbsent(freshKey(dir, build)) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(path)
    }

    /** Every one of [paths] was installed by this process since the build's last trial ended. */
    fun allFresh(dir: File, build: String, paths: Collection<String>): Boolean {
        val s = fresh[freshKey(dir, build)] ?: return false
        return paths.isNotEmpty() && s.containsAll(paths)
    }

    /** The build's trial ended: its forms are fresh no more (44.1). */
    fun freshNoMore(dir: File, build: String) {
        fresh.remove(freshKey(dir, build))
    }

    /** Tests: what a new process knows (no form of this one is fresh, nothing kept in memory, no wait in memory). */
    internal fun newProcessForTests() {
        fresh.clear()
        sideFails.clear()
        LeaseClient.forgetKeptForTests()
    }
}

/**
 * The protected model's keys and lease for this install: the install certificate, the attest that
 * makes it (a NEW agreement key every time, Key Attestation first, Play Integrity only where there is no usable
 * chain and the signed config gives a project number), the lease request and its refusals, and the refresh with the
 * server's jitter. The Core keeps the lease, its clock and the saved state; this class talks to the server and to the
 * key store.
 *
 * Files (`<storage>/core`): `install_cert.txt` (the certificate in force), `previous_cert.txt` (the last one, any age,
 * for a re-attest), `lease.json` ([LeaseRecord]), `state.bin` (the Core's sealed state), and the Core's own (the
 * recited journal). Nothing here is a model file.
 */
internal class LeaseClient(
    val dir: File,
    private val identity: InstallIdentity,
    private val vault: StateVault,
    private val api: QuranLabApi,
    private val key: QuranLabKey,
    private val app: AppIdentity,
    /** A fresh app token, and what to do after a 401 `invalid_token` and with a token an attest answered. */
    private val token: () -> String,
    private val invalidateToken: () -> Unit,
    private val adoptToken: (AppToken) -> Unit,
    private val integrity: IntegrityProvider?,
    private val projectNumber: () -> Long?,
    /** A verified stop removes every model file (SPEC 15.3). */
    private val removeModels: () -> Boolean,
    /** An issue for Quran Lab (`kind`, `code`): an SDK bug the server named (400 `invalid_body`, `install_sig_invalid`). */
    private val report: (String, String) -> Unit = { _, _ -> },
    /** A lease refresh ended: null ok, else the failure's kind (17.8 `lease`). */
    leaseEvent: (String?) -> Unit = {},
    private val bootId: ByteArray = ByteArray(32),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Tests: the Core's clocks come from [hostClock] (wall ms, boot ms). */
    private val hostClock: Pair<() -> Long, () -> Long>? = null,
    /** The platform's risk signals beside the key store's (18.6.4). */
    private val platformSignals: Int = 0,
    /** 18.4.7.1: an open in the lease's grace, reported silently. */
    private val onGrace: (ai.quranlab.tajweedformer.cloud.ErrorCause) -> Unit = {},
    /** 18.4.7.1: how long a model open past `exp` waits for a lease attempt (10 s), and how long an unreachable outcome
     *  of this process serves the next open with no request (60 s). Tests shorten them. */
    private val graceWaitMs: Long = 10_000,
    private val graceReuseMs: Long = 60_000,
    /** 18.4.7.3: the random source of the backoff's drawn waits (uniform in [0, 1)); tests fix it. */
    private val random: () -> Double = { java.util.concurrent.ThreadLocalRandom.current().nextDouble() },
    /** Where the Core of this folder and key is shared ([CoreRegistry.PROCESS]; a test's own for another process). */
    private val registry: CoreRegistry = CoreRegistry.PROCESS,
    /** SDK 4.0.5: the Ed25519 keys an install certificate must be signed by (the SDK's pinned keys, the
     *  signed config's); null: its signature is not checked here. */
    private val certKeys: List<ByteArray>? = null,
    /** 40.2 item 3: the platform says there is no network now (Android: ConnectivityManager); the tries wait for it. */
    private val offline: () -> Boolean = { false },
    /** 40.2: the random source of the attestation's draws (uniform in [0, 1)); tests fix it. */
    private val attestRandom: () -> Double = { java.util.concurrent.ThreadLocalRandom.current().nextDouble() },
    /** 40.2 item 3: how a try inside the call waits for the next (ms); tests shorten it. */
    private val sleep: (Long) -> Unit = { ms -> Thread.sleep(ms) },
    /** 40.2 item 1: the signed config in force says `attest: "required"` (the lease route refuses an unattested certificate
     *  of this SDK): the install attests before it leases. False: the lease is asked at once, the attestation follows. */
    private val attestRequired: () -> Boolean = { true },
) : AutoCloseable {
    private val lock = Any()
    private val certFile = File(dir, "install_cert.txt")
    private val previousFile = File(dir, "previous_cert.txt")
    private val leaseFile = File(dir, "lease.json")
    private val stateFile = File(dir, "state.bin")
    private val playRetryFile = File(dir, "play_retry")
    /** 24.14 item 5: the app's version and build the certificate in force was attested with. */
    private val certAppFile = File(dir, "install_cert_app.json")
    /** 24.14 item 4: the last `403 lease_attestation_required`, kept across restarts ([refusalHeld]). */
    private val refusedFile = File(dir, "lease_refused.json")

    /** SDK 4.0.5: the attestation owed, its row and hold, its kept key ([AttestState]). Read and
     *  changed under [attestLock]; one attestation runs at a time ([attestRun]). */
    private val attestLock = Any()
    private val attestRun = Any()
    private val attestState: AttestState by lazy { AttestState(File(dir, "attest.json"), clock) }

    /** 40.2 item 4: the Client's background try (an attestation owed and due, then the lease; or a renewal that is due),
     *  run when the timer, the network coming back (true), an app start or a model open finds it due. */
    @Volatile var onDue: ((network: Boolean) -> Unit)? = null

    /** 40.6 item 2: the cause of the last lease attempt of this process that brought no lease, with its chain. */
    @Volatile var lastFailure: ai.quranlab.tajweedformer.cloud.ErrorCause? = null
        private set

    /** 40.7 item 2: a server that refused `unattested` (`400 invalid_body`): asked without it from then on, this process. */
    @Volatile private var unattestedRefused = false
    private var core: Core? = null
    @Volatile private var modelsOpen = 0

    private val onLeaseEvent = leaseEvent

    /** A lease attempt ended: told to the Client (17.8 `lease`), except a failure that [close] caused (never a failed
     *  attempt). */
    private fun leaseEvent(kind: String?) {
        if (kind != null && closing) return
        onLeaseEvent(kind)
    }

    /** [close] has waited for the attempt in flight and cancels what is left: an attempt that ends from here was
     *  cancelled by it, never a failed attempt (no outcome told to the Core, no row of 18.4.7.3, no failure event). */
    @Volatile private var closing = false

    /** [close] has run: no Core is made again. */
    @Volatile private var closed = false
    private var closeStarted = false

    val cert: InstallCert? get() = InstallCert.parse(try { certFile.readText() } catch (_: Exception) { null })

    /** The lease record; a folder in it that is not Quran Lab's ([baseOk]) is not taken. */
    val record: LeaseRecord?
        get() = try {
            LeaseRecord.of(Json.parse(leaseFile.readText()) as? Map<*, *>)?.let { r -> if (r.base != null && !baseOk(r.base)) r.copy(base = null) else r }
        } catch (_: Exception) {
            null
        }

    /** The lock of this folder's lease files, shared by every client of the folder ([CoreRegistry.folderLock]). */
    private val folderLock: Any = registry.folderLock(dir)

    /**
     * lease.json, read, compared and written whole under the folder's lock: a record never replaces one whose lease the
     * server issued later ([LeaseRecord.iat]; another client of the folder took a newer one), unless [accepted] (the
     * Core holds this one now). Null removes it. Whether it was written.
     */
    private fun saveRecord(r: LeaseRecord?, accepted: Boolean = false): Boolean = synchronized(folderLock) {
        try {
            if (r == null) { leaseFile.delete(); return true }
            val cur = record
            if (!accepted && cur != null && cur.iat > r.iat) return false
            dir.mkdirs()
            val tmp = File(dir, "lease.json.tmp")
            tmp.writeText(Json.write(r.json()))
            replace(tmp, leaseFile)
        } catch (_: Exception) {
            false
        }
    }

    private fun write(f: File, text: String) {
        dir.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        replace(tmp, f)
    }

    /**
     * SDK 4.1.0: [tmp] put in place of [f] in one step. On the desktop JVM on Windows a rename never replaces a file and
     * a reader (or the system's scanner) holding [f] makes a replace fail for a moment: 4.0.5 deleted [f] first, so a
     * reader could find no lease.json, and a write that met a reader was lost (a failed attempt not counted, a hold not
     * kept). An atomic replace, tried again for up to 200 ms; Android's rename replaces in place.
     */
    private fun replace(tmp: File, f: File): Boolean {
        repeat(10) {
            try {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                return true
            } catch (_: Exception) {
                if (tmp.renameTo(f)) return true
                try { Thread.sleep(20) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
            }
        }
        return false
    }

    /** The Core for the install key in force, made at first need with the saved state; null before the first attest. */
    fun core(): Core? = synchronized(lock) {
        core?.let { return it }
        if (closed) return null
        val k = identity.current() ?: return null
        // the live Core of this folder and key when another holder has it, else a new one from the saved state
        val c = registry.hold(dir, k) { openCore(k) }
        core = c
        c
    }

    /**
     * `diagnose()`'s `protected` object: which key store
     * holds the install's agreement key (`strongbox`, `tee`, `software`; null before the install has one), the lease
     * as the Core holds it (`valid`, `grace`, `expired`, `stopped`, `none`), its `leaseExpires` and `refreshAfter`
     * (unix seconds), its `leaseClass` (`attested` when the lease's flags allow accelerator programs, which 18.4.6 gives
     * only the attested class, else `standard`; never from the lease's times, which are the server's), `graceUntil`
     * (only while `lease` is `grace`, 18.4.7.1) and the Core's release and target. No key, path or identifier.
     */
    fun diagnosis(): Map<String, Any?> {
        val k = try { identity.current() } catch (_: Exception) { null }
        val keyStore = k?.let { if (it.strongBox) "strongbox" else if (it.hardware) "tee" else "software" }
        val c = try { core() } catch (_: Throwable) { null }
        val st = try { c?.tick() } catch (_: Exception) { null }
        val grace = try { c?.grace() } catch (_: Exception) { null }
        val lease = when {
            st == null -> "none"
            st.stopped -> "stopped"
            st.valid -> "valid"
            grace?.first == true -> "grace"
            st.hasLease -> "expired"
            else -> "none"
        }
        val held = st != null && st.hasLease && lease != "stopped" && lease != "none"
        val cls = if (!held) null else try { if (c!!.accelAllowed()) "attested" else "standard" } catch (_: Exception) { null }
        return linkedMapOf(
            "keyStore" to keyStore,
            "lease" to lease,
            "leaseExpires" to st?.takeIf { it.hasLease && it.exp > 0 }?.exp,
            "leaseClass" to cls,
            "refreshAfter" to st?.takeIf { held && it.refreshAfter > 0 }?.refreshAfter,
            "graceUntil" to grace?.takeIf { lease == "grace" && it.second > 0 }?.second,
            "core" to try { CoreLibrary.version } catch (_: Throwable) { null },
            // SDK 4.0.5 (DIAGNOSIS_40 25.4, ATTEST_40 40.6 item 2)
            "attestation" to attestation(),
            "lastFailure" to lastFailure?.let { c ->
                linkedMapOf("stage" to c.stage, "reason" to c.reason, "httpStatus" to c.httpStatus, "errorCode" to c.errorCode,
                    "hostRole" to c.hostRole, "fallback" to c.fallback, "chain" to c.chain?.map { ai.quranlab.tajweedformer.cloud.OpChain.camel(it) })
            },
        )
    }

    /**
     * 40.6 item 2: `{state, why, failures, nextTry}`. `attested` (the certificate in force names `keyattest`, `play` or
     * `apple`), `pending` (an attestation is owed and retrying for a transient cause), `unattested` (an `att none`
     * certificate; `why` its 40.3 name or `judged`), `none` (no certificate yet); `failures` 40.2's row; `nextTry` the next
     * background try (or the end of the judged hold), unix seconds.
     */
    fun attestation(): Map<String, Any?> {
        val c = cert
        val (pending, why, n, next) = synchronized(attestLock) {
            val s = attestState
            listOf(s.pending, s.why, s.n, maxOf(s.nextTryMs, s.holdUntilMs))
        }
        val state = when {
            pending == true && why == null -> "pending"
            c == null -> "none"
            c.att in ATTESTED -> "attested"
            else -> "unattested"
        }
        return linkedMapOf("state" to state, "why" to (why as String?).takeIf { state == "unattested" }, "failures" to n,
            "nextTry" to (next as Long).takeIf { pending == true && it > 0 }?.let { it / 1000 })
    }

    private fun openCore(k: AgreementKey, held: Boolean = false): Core {
        val host = LeaseHost(k, held)
        val state = try { stateFile.takeIf { it.isFile }?.readBytes() } catch (_: Exception) { null }
        val flags = if (hostClock != null) Core.FLAG_HOST_CLOCKS else 0
        return Core.open(host, k, state, dir, bootId, identity.signals or platformSignals, flags).also { c -> synchronized(hosts) { hosts[c] = host } }
    }

    /** The host of each Core this client made. */
    private val hosts = java.util.WeakHashMap<Core, LeaseHost>()

    /**
     * The Core's host. SDK 4.0.5: [held], the Core of an upgrade: whatever it saves (its state and
     * the counter raised with it) is held back until it has accepted the full lease and becomes the Core in force
     * ([commitSaves]); a Core dropped before saves nothing, so the state of the Core in force (the capped lease) is never
     * overwritten by it. [silenced]: a Core put out of force by an upgrade saves nothing more.
     */
    private inner class LeaseHost(k: AgreementKey, @Volatile var held: Boolean) : CoreHost(identity, k, vault, stateFile, removeModels) {
        @Volatile var silenced = false
        private var blob: ByteArray? = null
        private var counter: Long? = null

        override fun wallMs(): Long = hostClock?.first?.invoke() ?: super.wallMs()
        override fun bootMs(): Long = hostClock?.second?.invoke() ?: super.bootMs()

        override fun saveState(blob: ByteArray) {
            if (silenced) return
            synchronized(this) { if (held) { this.blob = blob; return } }
            super.saveState(blob)
        }

        override fun counterGet(): Long = synchronized(this) { counter?.let { maxOf(it, super.counterGet()) } } ?: super.counterGet()

        override fun counterRaise(v: Long): Boolean {
            if (silenced) return true
            synchronized(this) { if (held) { counter = maxOf(counter ?: v, v); return true } }
            return super.counterRaise(v)
        }

        /** From now on the saves are held back ([commitSaves] writes them, [drop] lets them go). */
        fun hold() = synchronized(this) { held = true }

        /** The Core is out of force: the saves held back go unwritten, and it saves nothing more. */
        fun drop() = synchronized(this) {
            silenced = true
            held = false
            blob = null
            counter = null
        }

        /** The saves held back, written in their order (the state, then the counter raised after it); from now on as usual. */
        fun commitSaves() = synchronized(this) {
            held = false
            blob?.let { super.saveState(it) }
            counter?.let { super.counterRaise(it) }
            blob = null
            counter = null
        }
    }

    /** SDK 4.0.3 ([CoreRegistry.modelBegins]): a model of this client is about to open in [c], which is held until
     *  [modelEnded]; false when [c] is not live any more. */
    fun modelBegins(c: Core): Boolean = registry.modelBegins(c, this)

    /** The open [modelBegins] began failed, or its model is really closed. */
    fun modelEnded(c: Core) = registry.modelEnded(c, this)

    /** After a busy open in [c], blocking: waits at most [waitMs] for another client's model there to close
     *  ([CoreRegistry.awaitOthers]); true when the open may be tried once more. */
    fun awaitOtherModels(c: Core, waitMs: Long): Boolean = registry.awaitOthers(c, this, waitMs)

    /** Whether this client has a model open in [c] besides the open it is making. */
    fun ownModelOpen(c: Core): Boolean = registry.ownModelOpen(c, this)

    /** Whether another client's model is open or opening in [c]. */
    fun otherModelsOpen(c: Core): Boolean = registry.othersOpen(c, this)

    /** SDK 4.1.0: blocking, at most [waitMs]: until no model (any client's) is open or opening in [c], [stop], or an
     *  interrupt. True when none is left ([CoreRegistry.awaitNone]). */
    fun awaitNoModels(c: Core, waitMs: Long, stop: () -> Boolean): Boolean = registry.awaitNone(c, waitMs, stop)

    /** A model of the Core opened or closed: the install key is not replaced while one is open (the Core's model is
     *  bound to the handle it was opened on). */
    fun modelOpened(roots: ((Core) -> Unit)? = null) {
        synchronized(lock) {
            modelsOpen++
            if (roots != null) openRoots = roots
        }
    }

    /** The storage roots of the build whose model is open: an install of another build beside it sets them back after
     *  (the Core's roots are one per handle, and the open model's later reads, its reference data and its accelerator
     *  program, stay on its own folder). */
    @Volatile private var openRoots: ((Core) -> Unit)? = null

    /** After an install with other roots: the open model's roots again (none open: nothing to do). */
    fun restoreOpenRoots(c: Core) {
        val r = synchronized(lock) { if (modelsOpen > 0) openRoots else null } ?: return
        try { r(c) } catch (_: Exception) {}
    }

    fun modelClosed() {
        synchronized(lock) {
            if (modelsOpen > 0) modelsOpen--
            if (modelsOpen == 0) openRoots = null
        }
    }

    // ---------------------------------------------------------------- attest (18.4.3, 18.4.8; SDK 4.0.5: 40.2)

    /** A certificate in force for at least [marginS] more seconds, attesting when there is none ([owedFor]: why). */
    fun ensureCert(marginS: Long = 300, owedFor: String = OWED_CERT): InstallCert {
        val now = clock() / 1000
        cert?.takeIf { it.exp - now > marginS && identity.current() != null && sha256(identity.current()!!.spki).hex() == it.install && ownKey(it) }?.let { return it }
        // 40.2 item 1: without `attest: "required"` one try, and a certificate without attestation stands in for a
        // transient failure of the platform's attestation (the lease is asked at once)
        val required = required()
        return attest(owedFor = owedFor, patient = required, standIn = !required)
    }

    /** 40.2 item 1: the config in force says `attest: "required"`. */
    private fun required(): Boolean = try { attestRequired() } catch (_: Exception) { true }

    /** SDK 4.1.2: [c] was issued for this Client's key (18.4.3 `key`; one that names none is taken
     *  as it is, the server's check holds). Another key's certificate on the same storage is attested again before the
     *  first lease, not after the refusal `install_cert_invalid` (18.4.10). */
    private fun ownKey(c: InstallCert): Boolean = c["key"]?.let { it == key.keyId } ?: true

    /** One try of the attestation that failed (40.2 item 2): its class, the failure the call ends with, a Retry-After,
     *  whether Quran Lab answered in it, and the platform's service that failed (`play`), for [Attest40.named]. */
    private class AttestFailure(val cls: String, val failure: LeaseFailure, val retryAfterS: Int = 0, val answered: Boolean = false,
                                val service: String? = null) : Exception(failure.message) {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * The attestation, with SDK 4.0.5's retries (40.2): the tries of [Attest40.InCall] (at most
     * 3 within 20 s, jittered; while the platform says there is no network, a wait for it), each one [attestOnce]. A try
     * that fails for a transient cause keeps its key and challenge for the next, and never turns into a certificate
     * without attestation: the call fails as 24.4 says for its last failure, and the background goes on (40.2 item 4,
     * [onDue]). Only a platform that cannot attest (40.3) or a judged failure goes on unattested. [owedFor]: why the
     * attestation is owed (kept with it); [keepHeld]: a certificate without attestation does not replace the install key
     * while a lease that can open is held (40.2 item 8).
     */
    fun attest(withPlay: Boolean = false, owedFor: String = OWED_CERT, keepHeld: Boolean = false, patient: Boolean = true,
               standIn: Boolean = false, onlyAttested: Boolean = false): InstallCert {
        synchronized(lock) {
            if (modelsOpen > 0 && identity.current() != null) {
                throw LeaseFailure("attestation", RecognizerException.NeedsConnection(IllegalStateException("a model is open: the install key is renewed when it closes")))
            }
        }
        // one attestation at a time: a caller that waited while another made one (an app's call waiting for the network,
        // the network-back try behind it) takes the certificate it made, and makes no second key
        val gen = attestations.get()
        synchronized(attestRun) {
            if (attestations.get() != gen) cert?.let { return it }
            synchronized(attestLock) {
                val s = attestState
                s.pending = true
                s.owedFor = owedFor
                s.save()
            }
            // 40.2 item 1: item 3's patient tries where the config requires the attestation, else one, with no wait
            val plan = Attest40.InCall(Attest40.inCallTries(patient))
            val t0 = System.nanoTime()
            fun t() = (System.nanoTime() - t0) / 1e9
            while (true) {
                plan.started(t())
                val f = try {
                    return attestOnce(withPlay, keepHeld, standIn, onlyAttested)
                } catch (x: AttestFailure) {
                    x
                }
                failed(f)
                val step = plan.after(f.cls, t(), { draw() }, offline = isOffline())
                when (step) {
                    is Attest40.InCall.Step.Done -> throw f.failure.also { it.attestClass = step.outcome }
                    is Attest40.InCall.Step.Wait -> if (step.seconds > 0) sleep((step.seconds * 1000).toLong())
                    is Attest40.InCall.Step.UntilNetwork -> if (!awaitNetwork((step.atMostSeconds * 1000).toLong())) throw f.failure.also { it.attestClass = "pending" }
                }
                if (closing) throw f.failure.also { it.attestClass = "pending" }
            }
        }
    }

    /** 40.2's draw: uniform in [0.5, 1.5). */
    private fun draw(): Double = Attest40.DRAW_MIN + (Attest40.DRAW_MAX - Attest40.DRAW_MIN) * minOf(maxOf(attestRandom(), 0.0), 0.999999)

    private fun isOffline(): Boolean = try { offline() } catch (_: Exception) { false }

    /** 40.2 item 3: waits at most [ms] for the network to come back ([networkBack], or the platform's state); whether it did. */
    private fun awaitNetwork(ms: Long): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        synchronized(netLock) {
            while (isOffline()) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0 || closing) return false
                try { netLock.wait(minOf(left, 500)) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
            }
        }
        return true
    }

    /** The class of a request of the attestation that did not succeed (40.2 item 2). */
    private fun classOf(e: CloudException): String {
        val a = e.api
        return Attest40.classify(app.platform, when {
            a == null -> Attest40.Failure(if (ai.quranlab.tajweedformer.cloud.ErrorRules.timedOut(e)) "timeout" else "no_answer")
            e.check != null -> Attest40.Failure("invalid_answer")
            else -> Attest40.Failure("http", a.status, a.code)
        })
    }

    /** The key kept for the attestation and its challenge: gone (deleted from the key store unless it is the install's). */
    private fun dropKept() = synchronized(attestLock) {
        val s = attestState
        s.keyAlias?.let { alias ->
            if (alias != try { identity.current()?.alias } catch (_: Exception) { null }) {
                try { (keptKey?.takeIf { it.alias == alias } ?: identity.prepared(alias))?.let { identity.discard(it) } } catch (_: Exception) {}
            }
        }
        keptKey = null
        if (upgradeKey?.alias == s.keyAlias) { upgradeKey = null; upgradeCert = null }
        s.forgetKey()
        s.save()
    }

    /** The key of the attestation owed, as this process made or read it back (its alias is in [AttestState.keyAlias]). */
    @Volatile private var keptKey: AgreementKey? = null

    /** 40.2 item 10: the next install key of an upgrade and its attested certificate, kept apart (in the process) until a
     *  Core over that key accepts the full lease, and for the next try when it does not. */
    @Volatile private var upgradeKey: AgreementKey? = null
    @Volatile private var upgradeCert: InstallCert? = null

    /** A try that failed (40.2 items 2 and 4): the row, the failures since the last success, the next background try (or
     *  the judged hold), and the timer for it. */
    private fun failed(f: AttestFailure) {
        val now = clock()
        synchronized(attestLock) {
            val s = attestState
            s.pending = true
            s.failed(Attest40.Past(now / 1000, f.cls, f.answered, f.service))
            when (f.cls) {
                in Attest40.TRANSIENT -> {
                    s.n++
                    s.nextTryMs = now + (Attest40.background(f.cls, s.n, draw(), f.retryAfterS) ?: 0L) * 1000
                }
                "judged" -> {
                    // SDK 4.0.2's hold, kept for the failures it was made for (the server or the platform judged): the key goes
                    s.judged++
                    s.holdUntilMs = now + (Attest40.background("judged", 0, 1.0, 0, s.judged) ?: 0L) * 1000
                    s.nextTryMs = s.holdUntilMs
                }
                "new_key" -> s.nextTryMs = now
                // a platform that cannot attest, a refusal that is not about the attestation: no background try
                else -> s.nextTryMs = 0
            }
            s.save()
        }
        if (f.cls !in Attest40.TRANSIENT) dropKept()
        schedule()
    }

    /**
     * One try of the attestation (18.4.8 steps 1 to 4): the key made for it and its challenge, kept until the server
     * judges them and sent again while the challenge is fresh (40.2 item 7; a new challenge needs a new key, since the
     * chain embeds it); its chain, the signing key's `install_sig`, the last certificate as `previous_cert`; Play
     * Integrity's token where the signed config gives the project number and the key has no usable chain (or the last
     * certificate came from Play), asked again only after a transient Play error. On 200 the key and certificate are kept
     * and the old key deleted. Throws [AttestFailure] for a try that failed, [LeaseFailure] for a client that closed.
     */
    private fun attestOnce(withPlay: Boolean, keepHeld: Boolean, standIn: Boolean = false, onlyAttested: Boolean = false): InstallCert {
        val nowS = clock() / 1000
        var k: AgreementKey? = null
        var challenge: String? = null
        val (keptAlias, keptChallenge) = synchronized(attestLock) { attestState.keyAlias to attestState.challenge }
        if (keptAlias != null) {
            val kept = if (Attest40.fresh(keptChallenge, nowS)) keptKey?.takeIf { it.alias == keptAlias }
                ?: try { identity.prepared(keptAlias) } catch (_: Exception) { null } else null
            if (kept != null && kept.alias != identity.current()?.alias) {
                k = kept
                challenge = keptChallenge
            } else {
                dropKept()
            }
        }
        if (k == null || challenge == null) {
            val ch = try { api.challenge(key) } catch (e: CloudException) {
                answered(e)
                throw AttestFailure(classOf(e), failure(e, "attestation"), e.api?.retryAfter ?: e.retryAfterMax ?: 0, answered = e.api != null)
            }
            answered(200, false, 0)
            val made = try { identity.prepare(ch) } catch (e: Exception) {
                // the key store failed for the moment (40.2: a provider failure is transient): no key, nothing attested
                ai.quranlab.tajweedformer.cloud.OpChain.add("attest", "attestation_failed", errorName = ai.quranlab.tajweedformer.cloud.ErrorRules.platformName(e),
                    errorCode = "provider")
                throw AttestFailure(Attest40.classify(app.platform, Attest40.Failure("keystore", code = "provider")),
                    LeaseFailure("attestation", RecognizerException.StorageFailed("the key store did not make the install key: ${e.javaClass.simpleName}")),
                    answered = true)
            }
            synchronized(attestLock) {
                val s = attestState
                s.keyAlias = made.alias
                s.challenge = ch
                s.install = sha256(made.spki).hex()
                s.play = null
                s.save()
                keptKey = made
            }
            k = made
            challenge = ch
        }
        val installHex = sha256(k.spki).hex()
        val previous = (cert?.encoded ?: try { previousFile.readText().trim() } catch (_: Exception) { null })?.takeIf { InstallCert.parse(it) != null }
        val prevAtt = InstallCert.parse(previous)?.att
        val project = projectNumber()
        // 40.3: a usable hardware chain attests by itself; without one Play Integrity is the attestation, where the app has it
        val usable = k.hardware && k.chain.isNotEmpty()
        val playOn = integrity != null && project != null && app.platform == "android"
        val play = playOn && (withPlay || !usable || prevAtt == "play")
        var named: String? = if (!usable && !playOn) "unsupported" else null
        var judgedPlay = false
        // 40.2 item 1, no `attest: "required"`: Play failing for the moment, a certificate without attestation stands in
        var standingIn = false
        var token = synchronized(attestLock) { attestState.play }
        if (play && token == null) {
            try {
                token = integrity!!.token(requestHash(challenge, installHex), project!!)
                synchronized(attestLock) { attestState.play = token; attestState.save() }
            } catch (e: Exception) {
                val pf = e as? IntegrityFailure
                val kind = if (pf?.timedOut == true) "timeout" else "play"
                val code = pf?.code
                val cls = Attest40.classify(app.platform, Attest40.Failure(kind, code = code))
                ai.quranlab.tajweedformer.cloud.OpChain.add("attest", "attestation_failed",
                    errorName = ai.quranlab.tajweedformer.cloud.ErrorRules.platformName(pf?.cause ?: e), errorCode = code ?: kind.takeIf { it == "timeout" })
                // with a usable chain Play only adds to it: the attest goes on with the chain
                if (!usable) when (cls) {
                    "transient", "slow_down" -> {
                        // Play failing for the moment: the same key, again later; a day of it while Quran Lab answered is the
                        // named path (40.3 play_unavailable), and Play over its quota (a slow down) is at once
                        val past = Attest40.Past(nowS, cls, true, "play")
                        named = synchronized(attestLock) { Attest40.named(app.platform, attestState.history + past) }
                        if (named == null && standIn) {
                            standingIn = true
                            synchronized(attestLock) { attestState.failed(past); attestState.save() }
                        } else if (named == null) {
                            val err = (if (code == "NETWORK_ERROR" || kind == "timeout") RecognizerException.NeedsConnection(e) else
                                RecognizerException.DownloadFailed("attest", "Play Integrity did not answer: ${code ?: kind}"))
                                .at("attest", "attestation_failed", null, code ?: kind)
                            throw AttestFailure(cls, LeaseFailure("attestation", err), answered = true, service = "play")
                        }
                    }
                    // Play Integrity is not on this device (no Play Store or services, too old): the named path
                    "unsupported" -> named = "play_unavailable"
                    // Play judged this request: unattested now, and SDK 4.0.2's hold before the next attestation
                    else -> judgedPlay = true
                }
            }
        }
        val body = LinkedHashMap<String, Any?>()
        body["platform"] = app.platform
        body["bundle_id"] = app.bundleId
        body["challenge"] = challenge
        body["install_key"] = b64url(k.spki)
        body["install_sign_key"] = b64url(identity.signingSpki())
        body["install_sig"] = b64url(identity.sign(attestText(challenge, installHex)))
        body["install_hw"] = if (k.hardware) 1 else 0
        if (app.platform == "android") {
            if (k.chain.isNotEmpty()) body["key_attestation"] = k.chain.map { b64url(it) }
            if (previous != null) body["previous_cert"] = previous
            if (play && token != null) body["integrity_token"] = token
        }
        // 40.4 item 3, 40.5: only a token and a certificate of this install that verifies are taken; anything else makes
        // that host unreachable, and the next one is asked
        val r = try {
            api.attestInstall(key, body) { s -> Attest40.certCheck(s, certKeys, installHex) }
        } catch (e: CloudException) {
            answered(e)
            // no answer, or a 2xx that was not the attest's on every host: the key and its challenge are kept for the next try
            throw AttestFailure(classOf(e), failure(e, "attestation"), e.api?.retryAfter ?: e.retryAfterMax ?: 0, answered = e.api != null)
        }
        answered(r.status, r.status !in 200..299 && r.error.apiRefusal, r.retryAfter ?: 0, r.fallback)
        if (r.status in 200..299) {
            val c = InstallCert.parse(r.json()?.get("install_cert") as? String)
                ?: throw AttestFailure("transient", LeaseFailure("attestation", RecognizerException.DownloadFailed("attest", "the answer carries no certificate")
                    .at("attest", "invalid_answer", r.status, "cert_format")), answered = true)
            // a client that closed meanwhile commits nothing: a new client of the folder keeps its key and certificate
            if (closing) {
                dropKept()
                throw LeaseFailure("attestation", RecognizerException.NeedsConnection())
            }
            val evidence = usable || (play && token != null)
            val why = when {
                c.att != "none" || c.recheck -> null
                named != null -> named
                judgedPlay || evidence -> WHY_JUDGED
                else -> null
            }
            // 40.2 item 8: a certificate without attestation never takes the place of the install key while a lease that
            // can open is held (that lease would be left behind for nothing)
            // ...nor (40.2 item 1, no `attest: "required"`) does a background try that does not end attested replace the
            // key or the certificate: the capped lease stays in use
            if ((keepHeld && c.att == "none" && leaseCanOpen()) || (onlyAttested && c.att !in ATTESTED)) {
                dropKept()
                settled(c, why, kept = false)
                return c
            }
            // 40.2 item 10: the upgrade's attestation, with the NEXT install key: its certificate kept apart, the key,
            // certificate and Core in force untouched; they switch only once a Core over this key has accepted the full lease
            if (onlyAttested) {
                synchronized(attestLock) {
                    upgradeKey = k
                    upgradeCert = c
                }
                try { adoptToken(AppToken.from(r)) } catch (_: Exception) {}
                return c
            }
            // the folder's lock before the client's: the one order of the two (an accept writes the certificate so)
            synchronized(folderLock) {
                synchronized(lock) {
                    certFile.takeIf { it.isFile }?.let { try { write(previousFile, it.readText()) } catch (_: Exception) {} }
                    identity.commit(k)
                    write(certFile, c.encoded)
                    write(previousFile, c.encoded)
                    try { write(certAppFile, Json.write(linkedMapOf("app_version" to app.version, "app_build" to app.build))) } catch (_: Exception) {}
                    // the Core is made again for the new key: its lease part starts over, the clock and usage carry over
                    core?.let { registry.release(it) }
                    core = null
                    saveRecord(null)
                }
            }
            synchronized(attestLock) {
                attestState.forgetKey()
                keptKey = null
                // the next key of an upgrade is the install's now by this attestation: nothing is left to upgrade with
                if (upgradeKey?.alias == k.alias) { upgradeKey = null; upgradeCert = null }
            }
            settled(c, why, standIn = standingIn)
            try { adoptToken(AppToken.from(r)) } catch (_: Exception) {}
            // `att none` where Play could have answered: one more attest with Play, at most once a day
            if (c.att == "none" && !play && !withPlay && playOn && playRetryDue()) {
                markPlayRetry()
                return try { attest(withPlay = true, owedFor = OWED_CERT) } catch (_: LeaseFailure) { c }
            }
            return c
        }
        // a refusal, a slow down, or the hosts' failure (a 5xx): its class decides (40.2 item 2); a held answer of the route
        // (28.11 item 2) is a slow down, no try against it
        val e = r.error
        val cls = if (r.held) "slow_down" else Attest40.classify(app.platform, Attest40.Failure("http", r.status, e.code))
        if (e.code == "challenge_invalid") dropKept()
        if (cls == "refusal" && (e.code == "install_sig_invalid" || e.code == "invalid_body")) report("other", "bad_request:attest:${e.code}")
        throw AttestFailure(cls, refused(r, "attestation", "attest"), r.retryAfter ?: 0, answered = true)
    }

    /** An attestation that ended with [c] (40.2): the row ends; an install that went on unattested keeps its name, a judged
     *  one its hold, and `play_unavailable` stays owed (40.3 item 1: tried again by the background). */
    /** The attestations this client completed ([settled]): a caller that waited for another's sees it moved. */
    private val attestations = java.util.concurrent.atomic.AtomicLong()

    private fun settled(c: InstallCert, why: String?, standIn: Boolean = false, kept: Boolean = true) {
        attestations.incrementAndGet()
        val now = clock()
        synchronized(attestLock) {
            val s = attestState
            if (kept || why != null) s.why = why
            when {
                // 40.2 item 1, no `attest: "required"`: the certificate without attestation stands in, the attestation stays
                // owed and the background tries it (even while the capped lease can open: once attested, the full lease)
                standIn && c.att !in ATTESTED -> {
                    s.n++
                    s.pending = true
                    s.owedFor = OWED_STANDIN
                    s.nextTryMs = now + (Attest40.background("transient", s.n, draw()) ?: 0L) * 1000
                }
                // a try that did not end attested and replaced nothing: the attestation stays owed as it was
                !kept && why == null && c.att !in ATTESTED -> {
                    s.n++
                    s.pending = true
                    s.nextTryMs = now + (Attest40.background("transient", s.n, draw()) ?: 0L) * 1000
                }
                else -> settledWhy(s, c, why, now)
            }
            s.save()
        }
        schedule()
    }

    /** [settled] by the attestation's outcome: attested, a 40.3 name, or judged. */
    private fun settledWhy(s: AttestState, c: InstallCert, why: String?, now: Long) {
        run {
            when (why) {
                WHY_JUDGED -> {
                    s.judged++
                    s.holdUntilMs = now + (Attest40.background("judged", 0, 1.0, 0, s.judged) ?: 0L) * 1000
                    s.pending = true
                    s.owedFor = OWED_CERT
                    s.nextTryMs = s.holdUntilMs
                    s.n = 0
                }
                "play_unavailable" -> {
                    s.n++
                    s.pending = true
                    s.owedFor = OWED_CERT
                    s.nextTryMs = now + (Attest40.background("transient", s.n, draw()) ?: 0L) * 1000
                }
                else -> {
                    s.pending = false
                    s.owedFor = null
                    s.n = 0
                    s.nextTryMs = 0
                    s.history.clear()
                    if (c.att != "none") { s.judged = 0; s.holdUntilMs = 0 }
                }
            }
        }
    }

    /** Whether the Core holds a lease that can open the model: valid, or within its grace (18.4.7.1). */
    private fun leaseCanOpen(): Boolean {
        val st = try { core()?.tick() } catch (_: Exception) { null } ?: return false
        return st.hasLease && !st.stopped && (st.valid || st.now < st.exp + GRACE_WINDOW_S)
    }

    /**
     * 40.2 item 4: an attestation is owed and its background try is due: its row's time has passed ([network]: the
     * network came back, which tries whatever the row's wait), never inside a judged hold, and (40.2 item 8) no lease
     * that can open is held, unless the attestation is owed for `401 install_cert_invalid` or `403
     * lease_attestation_required`.
     */
    fun attestDue(network: Boolean = false): Boolean {
        val now = clock()
        val (owed, forHeld) = synchronized(attestLock) {
            val s = attestState
            val ok = s.pending && s.nextTryMs > 0 && now >= s.holdUntilMs && (network || now >= s.nextTryMs)
            // the held lease's wait (40.2 item 8) is not for an attestation owed for 401, 403, or where the config does not
            // require it (40.2 item 1: the capped lease stays in use, and a try that does not end attested replaces nothing)
            ok to (s.owedFor == OWED_CERT_INVALID || s.owedFor == OWED_REQUIRED || s.owedFor == OWED_STANDIN || !required())
        }
        return owed && (forHeld || !leaseCanOpen())
    }

    /** Why the attestation is owed, when it is. */
    private fun owedFor(): String? = synchronized(attestLock) { attestState.owedFor?.takeIf { attestState.pending } }

    private val netLock = Object()
    @Volatile private var lastNetworkTryMs = Long.MIN_VALUE / 2

    @Volatile private var timerMade = false
    private val timer: java.util.concurrent.ScheduledExecutorService by lazy {
        timerMade = true
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "tajweedformer-attest").apply { isDaemon = true } }
    }
    @Volatile private var timed: java.util.concurrent.ScheduledFuture<*>? = null

    /** The background try at its time, while the process runs (40.2 item 4). */
    fun schedule() {
        if (closed || closing || onDue == null) return
        val at = synchronized(attestLock) { attestState.takeIf { it.pending && it.nextTryMs > 0 }?.let { maxOf(it.nextTryMs, it.holdUntilMs) } }
        try {
            timed?.cancel(false)
            timed = at?.let { timer.schedule({ if (!closed && !closing && attestDue()) onDue?.invoke(false) }, maxOf(0L, it - clock()),
                java.util.concurrent.TimeUnit.MILLISECONDS) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    /** An app start or a model open (40.2 item 4): an attestation owed whose time has passed is tried now, in the background. */
    fun kick() {
        if (closed || closing) return
        if (attestDue()) try { timer.execute { if (!closed && !closing) onDue?.invoke(false) } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    /**
     * The network came back (the platform's callback turning to a usable network, 40.2 item 4, 40.4 item 1): the tries in
     * a call that wait for it go on at once; and the background try (an attestation owed, a renewal due) runs after a draw
     * of 0 to 3 s, at most once a minute.
     */
    fun networkBack() {
        synchronized(netLock) { netLock.notifyAll() }
        if (closed || closing) return
        val now = clock()
        synchronized(netLock) {
            if (now - lastNetworkTryMs < Attest40.PATH_MIN_GAP_S * 1000) return
            lastNetworkTryMs = now
        }
        val delay = (minOf(maxOf(attestRandom(), 0.0), 1.0) * Attest40.PATH_DELAY_MAX_S * 1000).toLong()
        try {
            timer.schedule({ if (!closed && !closing) onDue?.invoke(true) }, delay, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    /** The background try of this thread came from the network coming back: it does not wait for the row (40.2 item 4). */
    private val afterNetwork = ThreadLocal<Boolean>()

    /**
     * The background try (40.2 item 4): the attestation owed, then, with [t] (the build the install uses), the lease
     * asked at once ([attempt]: the attestation owed is made first, then the ask). Without a build only the attestation.
     * [network]: the try of the network coming back. [failed] gets a failure (the Client's silent report).
     */
    fun backgroundTry(t: LeaseTarget?, roots: ((Core) -> Unit)?, network: Boolean = false, failed: (LeaseFailure) -> Unit = {}) {
        if (closed || closing || !attestDue(network)) return
        afterNetwork.set(network)
        try {
            if (!required()) {
                // 40.2 items 1 and 10, no `attest: "required"`: the upgrade of the capped install
                val op = ai.quranlab.tajweedformer.cloud.OpChain.begin()
                try { upgrade(t, roots) } finally { ai.quranlab.tajweedformer.cloud.OpChain.end(op) }
            } else if (t != null && roots != null) {
                attempt(t, roots)
            } else {
                val op = ai.quranlab.tajweedformer.cloud.OpChain.begin()
                try { attest(owedFor = owedFor() ?: OWED_CERT, keepHeld = true) } finally { ai.quranlab.tajweedformer.cloud.OpChain.end(op) }
            }
        } catch (f: LeaseFailure) {
            try { failed(f) } catch (_: Exception) {}
        } catch (_: Exception) {
        } finally {
            afterNetwork.remove()
        }
        synchronized(lock) { core }?.let { restoreOpenRoots(it) }
    }

    /**
     * 40.2 item 10: one upgrade try of a capped install (no `attest: "required"`), with no model open (a take in progress:
     * the next try). (1) The attestation with the NEXT install key, its certificate kept apart (or the ones a try before
     * kept, while the certificate holds); (2) a Core over the next key made for this request, never ticked, its saves held
     * back ([LeaseHost]); (3) the full lease request with the attested certificate, through the `api` hosts as any; (4)
     * only once that Core has accepted the lease, under the folder's lock: the next key becomes the install's, its
     * certificate the one in force, its Core the one in force (the old one saves nothing more). (5) Any other end drops
     * the new Core unsaved and keeps the capped lease, its certificate and key in force and opening the model; the next
     * key and its certificate stay for the next try, and the upgrade stays owed on its schedule; a refusal is judged.
     * [Attest40.upgrade] says what each end leaves.
     */
    private fun upgrade(t: LeaseTarget?, roots: ((Core) -> Unit)?) {
        if (modelsOpen > 0) return
        val now = clock() / 1000
        var k: AgreementKey?
        var ac: InstallCert?
        synchronized(attestLock) {
            k = upgradeKey
            ac = upgradeCert?.takeIf { it.exp - now > 300 }
        }
        if (k == null || ac == null || (try { identity.prepared(k!!.alias) } catch (_: Exception) { null }) == null) {
            // a failure of the attestation leaves everything as it is (the caller reports it; the row by its class)
            val c = attest(owedFor = owedFor() ?: OWED_STANDIN, patient = false, onlyAttested = true)
            synchronized(attestLock) {
                k = upgradeKey
                ac = upgradeCert
            }
            if (c.att !in ATTESTED || k == null || ac == null) return
        }
        // no build known yet (its files are not on the device): the full lease waits for the next try, the next key kept
        if (t == null || roots == null) return
        val lease = upgradeLease(t, roots, k!!, ac!!)
        val (inForce, keyInForce, owed, nextKept) = Attest40.upgrade(false, "attested", lease)
        val nowMs = clock()
        synchronized(attestLock) {
            val s = attestState
            if (keyInForce == "new" && inForce == "full") {
                upgradeKey = null
                upgradeCert = null
                s.forgetKey()
                keptKey = null
            } else if (!nextKept) {
                upgradeKey = null
                upgradeCert = null
            }
            if (!owed) {
                s.pending = false
                s.owedFor = null
                s.n = 0
                s.nextTryMs = 0
                s.why = null
                s.judged = 0
                s.holdUntilMs = 0
                s.history.clear()
            } else if (lease == "refused") {
                // 40.2 item 10: a refusal of the upgrade's request is judged (4.0.2's hold)
                s.pending = true
                s.judged++
                s.holdUntilMs = nowMs + (Attest40.background("judged", 0, 1.0, 0, s.judged) ?: 0L) * 1000
                s.nextTryMs = s.holdUntilMs
            } else {
                s.pending = true
                s.owedFor = s.owedFor ?: OWED_STANDIN
                s.n++
                s.nextTryMs = nowMs + (Attest40.background("transient", s.n, draw()) ?: 0L) * 1000
            }
            s.save()
        }
        if (keyInForce == "new") attestations.incrementAndGet()
        schedule()
    }

    /** The switch of an upgrade could not be made now (a model opened meanwhile): the new Core is dropped unsaved. */
    private class UpgradeWaits : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * 40.2 item 10 steps 2 to 5: the full lease asked with [ac] and [k] through a Core made over [k] for this request.
     * How it ended: `accepted` (switched), `unreachable` (no answer, a 5xx, a 429, every host), `refused` (the API's own
     * refusal), `core_refused` (every host's lease refused by that Core), as [Attest40.upgrade] takes it.
     */
    private fun upgradeLease(t: LeaseTarget, roots: (Core) -> Unit, k: AgreementKey, ac: InstallCert): String {
        // one at a time with the capped install's own lease requests (40.2 item 10)
        leaseRun.lock()
        // the Core in force holds its saves back from before the try's Core is made until the try ends: the try's Core
        // reads the state and the counter as they are, and its accepted state is never older than the counter (Core c3
        // saves at every tick, each save raising the counter; a state below the counter loads without its lease)
        val old = synchronized(lock) { core }
        val oldHost = old?.let { synchronized(hosts) { hosts[it] } }
        oldHost?.hold()
        var ended = "unreachable"
        try {
            ended = upgradeAsk(t, roots, k, ac)
            return ended
        } finally {
            // any end but the switch (which let them go): the Core in force writes what it held back, its latest state
            if (ended != "accepted") oldHost?.commitSaves()
            leaseRun.unlock()
        }
    }

    /** 40.2 item 10: an upgrade try and the install's own lease attempts run one at a time ([attempt], [upgradeLease]). */
    private val leaseRun = java.util.concurrent.locks.ReentrantLock()

    private fun upgradeAsk(t: LeaseTarget, roots: (Core) -> Unit, k: AgreementKey, ac: InstallCert): String {
        val next = try { openCore(k, held = true) } catch (_: Exception) { return "unreachable" }
        val host = synchronized(hosts) { hosts[next] }
        var switched = false
        try {
            roots(next)
            var renewedToken = false
            var newChallenge = false
            while (true) {
                if (closing) return "unreachable"
                val tok = token()
                val challenge = try { api.challenge(tok) } catch (e: CloudException) {
                    if (e.api?.code == "invalid_token" && e.api.reason == null && !renewedToken) { renewedToken = true; invalidateToken(); continue }
                    throw e
                }
                val (coreJson, installSig) = next.leaseAsk(challenge, t.build)
                val body = LinkedHashMap<String, Any?>()
                body["v"] = 1
                body["platform"] = app.platform
                body["install_cert"] = ac.encoded
                body["install_key"] = b64url(k.spki)
                body["install_sign_key"] = b64url(identity.signingSpki())
                body["challenge"] = challenge
                body["install_sig"] = installSig
                body["model"] = t.model
                body["version"] = t.version
                body["build"] = t.build
                body["key_id"] = t.keyId
                body["core"] = coreObject(coreJson)
                val clearsBefore = registry.clears(dir)
                val r = api.modelKey(tok, body) { a ->
                    accept(next, t, a, clearsBefore) {
                        switchTo(k, ac, next, host)
                        switched = true
                    }
                }
                if (r.status in 200..299) {
                    if (!switched) return "unreachable"
                    leaseEvent(null)
                    return "accepted"
                }
                val e = r.error
                when {
                    r.status == 401 && e.code == "invalid_token" && !renewedToken -> { renewedToken = true; invalidateToken() }
                    r.status == 401 && e.code == "challenge_invalid" && !newChallenge -> newChallenge = true
                    e.apiRefusal -> return "refused"
                    else -> return "unreachable"
                }
            }
        } catch (f: LeaseFailure) {
            // every host's lease refused by that Core (28.3), with the first host's check
            return if (f.error.cause40?.reason == "invalid_answer") "core_refused" else "unreachable"
        } catch (_: Exception) {
            return "unreachable"
        } finally {
            if (!switched) {
                host?.silenced = true
                try { next.close(Core.CLOSE_WAIT_MS) } catch (_: Exception) {}
            }
        }
    }

    /**
     * 40.2 item 10 step 4, inside the accept of the full lease ([accept], under the folder's lock, right after the Core over
     * [k] accepted it): the next key becomes the install's, [ac] the certificate in force, [next] the Core in force (its
     * held saves written now), and the Core before it saves nothing more. A model opened meanwhile: not now ([UpgradeWaits]).
     */
    private fun switchTo(k: AgreementKey, ac: InstallCert, next: Core, host: LeaseHost?) {
        synchronized(lock) {
            if (modelsOpen > 0) throw UpgradeWaits()
            certFile.takeIf { it.isFile }?.let { try { write(previousFile, it.readText()) } catch (_: Exception) {} }
            identity.commit(k)
            write(certFile, ac.encoded)
            write(previousFile, ac.encoded)
            try { write(certAppFile, Json.write(linkedMapOf("app_version" to app.version, "app_build" to app.build))) } catch (_: Exception) {}
            val old = core
            // the Core before it is out of force: what it held back during the try goes unwritten, and it saves no more
            old?.let { o -> synchronized(hosts) { hosts[o] }?.drop() }
            host?.commitSaves()
            core = registry.adopt(dir, k, next)
            old?.let { registry.release(it) }
        }
    }

    /**
     * An attestation owed before a lease ask (40.2 item 1): made now. A transient failure never turns into a lease without
     * attestation: the attempt fails with it and waits for the background (no lease is asked). A judged failure, a
     * refusal and a platform that cannot attest leave the ask to go on with the certificate in force, as before.
     */
    /**
     * 40.2 item 8, a `403 lease_attestation_required` to a request that carried [sent]: when [sent] says `att none` and the
     * platform can attest (no 40.3 name), the attestation is owed for it and its row's wait ends. False (no attestation
     * now) for an attested certificate refused and on a named path (attesting again would make a new install key and the
     * same refusal), and inside a judged hold, which keeps running (the attestation then stays owed until it ends): a
     * judged install would otherwise attest and be refused at every ask.
     */
    private fun attestOn403(sent: InstallCert): Boolean {
        if (sent.att != "none") return false
        val now = clock()
        synchronized(attestLock) {
            val s = attestState
            if (s.why in Attest40.SENT_UNATTESTED) return false
            s.pending = true
            s.owedFor = OWED_REQUIRED
            val held = now < s.holdUntilMs
            if (held) s.nextTryMs = s.holdUntilMs
            s.save()
            if (!held) return true
        }
        schedule()
        return false
    }

    private fun attestBeforeAsk(owedFor: String, keepHeld: Boolean): InstallCert? {
        // 40.2 item 1: patient, and no ask after a transient failure, where the config requires the attestation; else one
        // try, the ask going on with the certificate in force (or one that stands in) as 4.0.2 did
        val required = required()
        return try {
            attest(owedFor = owedFor, keepHeld = keepHeld, patient = required, standIn = !required)
        } catch (f: LeaseFailure) {
            // [Attest40.plan]: no lease is asked (null) after a transient failure where the attestation is required
            if (Attest40.plan(required, f.attestClass ?: "judged").first == null || cert == null) throw f
            null
        }
    }
    private fun playRetryDue(): Boolean = try {
        !playRetryFile.isFile || clock() - playRetryFile.readText().trim().toLong() > 86_400_000L
    } catch (_: Exception) {
        true
    }

    private fun markPlayRetry() = try { write(playRetryFile, clock().toString()) } catch (_: Exception) {}

    /**
     * 24.14 item 5: an install whose certificate says `att none` with no Play re-check owed attests again before its
     * next lease ask when the app's version or build is not the one it attested with (a certificate of an SDK before
     * 4.0.5 has none on record: it differs), so a release that can be attested reaches its installs at their first
     * launch. Never while a model is open (the install key is renewed only when none is), and never while the Core holds
     * a lease that can still open the model, valid or within its grace window (18.4.7.1: up to a day past `exp`): a new
     * install key leaves that lease behind, and an ask that then fails would end what still opens the model (24.14 item
     * 3). An install with no lease, or whose lease is past its grace window, has nothing to lose and attests at once.
     */
    private fun reattestDue(): Boolean {
        val c = cert ?: return false
        if (c.att != "none" || c.recheck || modelsOpen > 0) return false
        val with = try { Json.parse(certAppFile.readText()) as? Map<*, *> } catch (_: Exception) { null }
        if (with != null && with["app_version"] == app.version && with["app_build"] == app.build) return false
        val st = (try { core()?.tick() } catch (_: Exception) { return false }) ?: return true
        return !st.hasLease || st.now >= st.exp + GRACE_WINDOW_S
    }

    // ---------------------------------------------------------------- 24.14 item 4: a lease refused for attestation

    /**
     * An app's call within [ATTESTATION_REFUSAL_MS] of a `403 lease_attestation_required` (an app's or a background
     * attempt's) gets that error again with its cause and asks nothing, while the app's version and build are those it
     * was refused with: another release asks at once. The time is the answer's; a call it serves does not renew it, and
     * one dated after now is over. Kept in `lease_refused.json` beside `lease.json`, so a relaunch within the 10 minutes
     * asks nothing either; a lease the Core accepts and a stop remove it. The SDK's own attempts keep 18.4.7.3's
     * times and never read it.
     */
    private fun refusalHeld(): LeaseFailure? {
        val o = try { Json.parse(refusedFile.readText()) as? Map<*, *> } catch (_: Exception) { null } ?: return null
        val at = (o["at_ms"] as? Double)?.toLong() ?: return null
        val age = clock() - at
        if (age < 0 || age >= ATTESTATION_REFUSAL_MS) return null
        if (o["app_version"] != app.version || o["app_build"] != app.build) return null
        val status = (o["status"] as? Double)?.toInt() ?: 403
        return LeaseFailure("attestation", RecognizerException.ServerRejected(ATTESTATION_REQUIRED, app.bundleId)
            .at("lease", "refused", status, ATTESTATION_REQUIRED).via(QuranLabApi.ROLE, o["fallback"] == true))
    }

    /** An attempt ended in `403 lease_attestation_required` from the lease route: kept for [refusalHeld]. */
    private fun noteRefusal(f: LeaseFailure) {
        val c = f.error.cause40 ?: return
        if (c.stage != "lease" || c.errorCode != ATTESTATION_REQUIRED || c.httpStatus != 403) return
        synchronized(folderLock) {
            try {
                write(refusedFile, Json.write(linkedMapOf("at_ms" to clock(), "status" to c.httpStatus, "fallback" to (c.fallback == true),
                    "app_version" to app.version, "app_build" to app.build)))
            } catch (_: Exception) {
            }
        }
    }

    // ---------------------------------------------------------------- the lease (18.4.4 to 18.4.10)

    /**
     * A valid lease of [t] in the Core: the one it holds when it is for this build and valid now, else a new one asked
     * for at once (the app's call waits). A refresh that is due runs later in the background ([refreshIfDue]).
     * Throws a [LeaseFailure] whose error is the app's.
     */
    /**
     * SDK 4.0.5: a lease in force names [build]'s folder: the Core holds a lease valid now, and
     * the lease record is of that build with a folder. Asks nothing of the server.
     */
    fun inForce(build: String): Boolean = try {
        val r = record
        val c = if (r?.build == build && r.base != null) core() else null
        c != null && c.tick().valid
    } catch (_: Exception) {
        false
    }

    fun ensure(t: LeaseTarget, roots: (Core) -> Unit): Core = try {
        val w = UpdateWindows.current(dir)
        if (w != null && w.build == t.build) windowCore(w, roots) else ensureOwn(t, roots, w)
    } catch (e: CoreException) {
        // the Core closed under the call (the Client closing): the app's error through the usual path, never a crash
        if (e.status != Core.E_CLOSED) throw e
        throw LeaseFailure("other", e.toError())
    } finally {
        // the roots of another build, set for this lease, never stay under an open model
        synchronized(lock) { core }?.let { restoreOpenRoots(it) }
    }

    /** The window's own install: the Core holds the lease the window put in; it is never put in again
     *  here (a take or an open ended the window: then nothing of it goes on), and lease.json stays the build in use's. */
    private fun windowCore(w: SideWindow, roots: (Core) -> Unit): Core {
        val c = core() ?: throw SideStopped()
        roots(c)
        if (w.isStopped || !w.wasAccepted || !c.tick().valid) throw SideStopped()
        return c
    }

    private fun ensureOwn(t: LeaseTarget, roots: (Core) -> Unit, window: SideWindow?): Core {
        // an open of another build (the build in use) ends an update's window first (44.3): its lease is back before
        if (window != null) UpdateWindows.end(dir, graceWaitMs)
        val c = core()
        if (c != null) roots(c)
        val r = record
        val st = c?.tick()
        // whose lease the Core holds; another build's (a refused put-back, a death in a window
        // whose put-back failed) is no lease of this one, whatever lease.json names. Unknown (an install of an SDK before
        // 4.1.0, nothing kept): lease.json's
        val holder = if (c != null && st!!.hasLease) coreHolds() else null
        val other = holder != null && holder != t.build
        return when {
            // an update's trial: its own kept lease, put into the Core, while lease.json stays the build in use's until the
            // switch
            c != null && localOnlyBuild == t.build && holder == t.build && st!!.valid -> c
            c != null && st!!.valid && r?.build == t.build && !other -> c
            // 18.4.7.1: this build's lease has expired: an attempt first, then the Core's grace decides
            c != null && st!!.hasLease && !st.stopped && r?.build == t.build && !other -> pastExp(c, t, roots)
            // SDK 4.1.0: another build's lease in force (an update's trial or preparation, a
            // process that ended in one): this build's kept lease goes back into the Core with no request, when the Core
            // still takes it
            c != null && !st!!.stopped && (r?.build != t.build || other) && restoreKept(c, t) -> c
            // 24.14 item 4: refused for attestation less than 10 minutes ago: that error again, no request
            else -> refusalHeld()?.let { it.refused = true; throw it }
                // the Core holds another build's lease (a put-back that was refused): the open's wait for
                // this build's lease is bounded as an open past exp is (18.4.7.1); its answer is used when it comes
                ?: if (c != null && st!!.hasLease && !st.stopped && (r?.build != t.build || other)) attemptWithin(t, roots, graceWaitMs) else attempt(t, roots)
        }
    }

    /**
     * SDK 4.1.0: [t]'s lease asked for again whatever the record says ([ensure] asks nothing while the record names the
     * build and the Core's lease is valid). For an open the Core refused because the lease it holds is another key id's
     * (`QLC_D_LEASE_KEY_ID`): the lease held is no lease of this build, so nothing holds the request back.
     */
    fun renew(t: LeaseTarget, roots: (Core) -> Unit): Core = try {
        core()?.let { roots(it) }
        attempt(t, roots)
    } catch (e: CoreException) {
        if (e.status != Core.E_CLOSED) throw e
        throw LeaseFailure("other", e.toError())
    } finally {
        synchronized(lock) { core }?.let { restoreOpenRoots(it) }
    }

    // ---------------------------------------------------------------- the build whose lease the Core holds

    /** The build of the lease the Core accepted last (the Core's status names none), in memory
     *  and in `in_core.txt`, written at every accept; a verified stop removes it. */
    @Volatile private var inCore: String? = null
    private val inCoreFile = File(dir, "in_core.txt")

    private fun noteInCore(build: String) {
        inCore = build
        try { write(inCoreFile, build) } catch (_: Exception) {}
    }

    /**
     * The build whose lease the Core holds now: the last accept's (memory, else `in_core.txt`), checked against the kept
     * leases' `exp` (one kept lease with the Core's `exp` names it when the mark is missing or names another); null when
     * the Core holds no lease or it cannot be told.
     */
    fun coreHolds(): String? {
        val c = try { core() } catch (_: Exception) { null } ?: return null
        val st = try { c.tick() } catch (_: Exception) { return null }
        if (!st.hasLease || st.stopped) return null
        val mark = inCore ?: try { inCoreFile.readText().trim().takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
        val byExp = try {
            keptDir.listFiles()?.mapNotNull { f ->
                (Json.parse(f.readText()) as? Map<*, *>)?.let { LeaseRecord.of(it["record"] as? Map<*, *>) }?.takeIf { it.exp == st.exp }?.build
            } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        return when {
            mark != null && (byExp.isEmpty() || mark in byExp) -> mark
            byExp.size == 1 -> byExp.single()
            else -> mark
        }
    }

    // ---------------------------------------------------------------- the kept leases (SDK 4.1.0)

    /**
     * Every lease the Core accepted, kept by build (`<dir>/kept/<build>.json`: the lease's bytes
     * and its record). The Core holds one lease, and qlc_lease_accept takes any lease that is valid at its clock for its
     * manifest and build, so a build's kept lease goes back into the Core with no network ([restore]) after another
     * build's lease took its place (an update's preparation or trial). A verified stop removes them all.
     */
    internal class Kept(val lease: ByteArray, val record: LeaseRecord)

    private val keptDir = File(dir, "kept")

    private fun keptFile(build: String): File = File(keptDir, build.filter { it.isLetterOrDigit() }.ifEmpty { "x" } + ".json")

    /** [build]'s kept lease, or null. */
    fun kept(build: String): Kept? {
        val disk = try {
            val o = Json.parse(keptFile(build).readText()) as Map<*, *>
            Kept(b64urlDecode(o["lease"] as String), LeaseRecord.of(o["record"] as? Map<*, *>)!!)
        } catch (_: Exception) {
            null
        }
        // 44.6 item 5: what this process kept is never lowered by what is (or is not) on disk
        val mem = keptMem[build] ?: return disk
        return if (disk == null || disk.record.okAtMs < mem.record.okAtMs) mem else disk
    }

    /** The leases this process kept, by build, whether or not their file could be written: per storage folder, for every
     *  Client of it in the process. */
    private val keptMem: java.util.concurrent.ConcurrentHashMap<String, Kept> =
        KEPT.computeIfAbsent(dir.absoluteFile.normalize().invariantSeparatorsPath) { java.util.concurrent.ConcurrentHashMap() }

    /** [build]'s accepted lease kept, in memory always and on disk; false when the file could not be written. */
    private fun keepLease(build: String, lease: ByteArray, rec: LeaseRecord): Boolean {
        keptMem[build] = Kept(lease, rec)
        return try {
            keptDir.mkdirs()
            val f = keptFile(build)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(Json.write(linkedMapOf("lease" to ai.quranlab.tajweedformer.cloud.b64url(lease), "record" to rec.json())))
            replace(tmp, f)
            keptFile(build).isFile
        } catch (_: Exception) {
            false
        }
    }

    /** The kept leases but those of [builds] go (a build that is neither the current one nor its update any more). */
    fun keepOnly(builds: Set<String>) {
        val names = builds.map { keptFile(it).name }.toSet()
        try { keptDir.listFiles()?.forEach { if (it.name !in names) it.delete() } } catch (_: Exception) {}
        keptMem.keys.retainAll(builds)
    }

    /**
     * Contract 44.5 item 2: [build]'s kept lease put back into the Core after an update's window, with
     * no request; lease.json is left as it is when it names [build] (the build in use's newest record and row: a refresh
     * or a backoff made meanwhile stays), else it takes the kept record. False when nothing is kept, the Core is stopped,
     * or it does not take the lease any more.
     */
    fun putBack(build: String, manifest: ByteArray): Boolean {
        val k = kept(build) ?: return false
        val c = try { core() } catch (_: Exception) { null } ?: return false
        return try {
            synchronized(folderLock) {
                if (c.tick().stopped) return false
                c.leaseAccept(k.lease, manifest, build)
                noteInCore(build)
                if (record?.build != build) saveRecord(k.record, accepted = true)
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            restoreOpenRoots(c)
        }
    }

    /** Contract 44.3 item 3: [build]'s kept lease into the Core with no request, lease.json untouched:
     *  true when the Core took it (valid at its clock). */
    fun acceptKept(build: String, manifest: ByteArray): Boolean {
        val k = kept(build) ?: return false
        val c = try { core() } catch (_: Exception) { null } ?: return false
        return try {
            synchronized(folderLock) {
                if (c.tick().stopped) return false
                c.leaseAccept(k.lease, manifest, build)
                noteInCore(build)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * The Core holds [build]'s lease, valid at its clock for at least [marginMs] more (so not in its
     * grace), and lease.json names it: an update's window may take that lease out of the Core and put it back after.
     */
    fun healthy(build: String, marginMs: Long): Boolean {
        val c = try { core() } catch (_: Exception) { null } ?: return false
        if (record?.build != build || kept(build) == null) return false
        // the Core's lease is this build's (after a refused put-back it may be the update's)
        if (coreHolds() != build) return false
        val st = try { c.tick() } catch (_: Exception) { return false }
        return st.hasLease && st.valid && !st.stopped && (st.exp - st.now) * 1000 >= marginMs
    }

    /** 18.4.7.1: an attempt on the open's path waited for at most [ms]; the attempt goes on, and its
     *  answer is used when it comes. No answer by then: `needs_connection`. */
    fun attemptWithin(t: LeaseTarget, roots: (Core) -> Unit, ms: Long): Core {
        val run = executor.submit(java.util.concurrent.Callable { attempt(t, roots) })
        return try {
            run.get(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause as? LeaseFailure ?: (e.cause ?: e)
        } catch (_: java.util.concurrent.TimeoutException) {
            throw LeaseFailure("offline", RecognizerException.NeedsConnection().at("lease", "timeout"))
        }
    }

    /** [renew] for an open's path: at most the open's bound ([graceWaitMs], 18.4.7.1). */
    fun renewWithin(t: LeaseTarget, roots: (Core) -> Unit): Core = try {
        core()?.let { roots(it) }
        attemptWithin(t, roots, graceWaitMs)
    } catch (e: CoreException) {
        if (e.status != Core.E_CLOSED) throw e
        throw LeaseFailure("other", e.toError())
    } finally {
        synchronized(lock) { core }?.let { restoreOpenRoots(it) }
    }

    /** [ensure]'s step: [t]'s kept lease back into the Core when another build's lease is in force. It uses
     *  [putBack], so lease.json keeps the build's newest record and row when it names the build. */
    private fun restoreKept(c: Core, t: LeaseTarget): Boolean {
        val k = kept(t.build) ?: return false
        val bytes = try { t.manifest(k.record.base) } catch (_: Exception) { return false }
        return putBack(t.build, bytes) && core() === c
    }

    /** The switch to [build] (44.2 item 3): lease.json becomes its kept record when it names another build. */
    fun adopt(build: String) {
        synchronized(folderLock) {
            if (record?.build == build) return
            val k = kept(build) ?: return
            saveRecord(k.record, accepted = true)
        }
    }

    /**
     * Contract 44.5 item 1 (amended 2026-12-05, 1.23.3): [build] (the build in use) cannot be leased: lease.json names it
     * and its last lease attempt was refused or failed (the row has a failure: a build no longer leased, 404
     * `build_unknown`, a refusal that is not a stop), and its lease has ended past any grace at the Core's clock (the
     * Core's lease of it is not valid and gives no grace, or the Core holds another build's lease and its kept lease has
     * ended). An update's window then runs with nothing of it to keep or put back.
     */
    fun unleasable(build: String): Boolean {
        val r = record?.takeIf { it.build == build } ?: return false
        if (r.failures <= 0) return false
        val c = try { core() } catch (_: Exception) { null } ?: return false
        val st = try { c.tick() } catch (_: Exception) { return false }
        if (st.stopped) return false
        val holder = coreHolds()
        if (holder == build || (holder == null && st.hasLease)) return !st.valid && !(try { c.grace().first } catch (_: Exception) { false })
        val k = kept(build) ?: return true
        return k.record.exp <= st.now
    }

    /**
     * [t]'s lease asked in the background as an ordinary attempt: never while its row
     * waits (18.4.7.3), and never within [FLOOR_MS] of its last good lease while the Core holds a valid lease of it. True
     * when an attempt brought a lease.
     */
    fun renewInBackground(t: LeaseTarget, roots: (Core) -> Unit): Boolean {
        val r = record?.takeIf { it.build == t.build }
        if (r != null && r.failures > 0 && clock() < r.nextTryMs) return false
        val okAt = maxOf(r?.okAtMs ?: 0L, lastGood?.first ?: 0L)
        val holds = coreHolds() == t.build && (try { core()?.tick()?.valid } catch (_: Exception) { null } == true)
        if (okAt > 0 && clock() - okAt in 0 until FLOOR_MS && holds) return false
        return try {
            renew(t, roots)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** The attempt on this thread is a side lease ([sideLease]). */
    private val side = ThreadLocal<Boolean>()

    /** Contract 44.6 item 4: when each build's re-lease was last asked of the server ([reLeaseAllowed]). */
    private val reLetFile = File(dir, "relet.json")
    private val reLet = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Contract 44.6 item 4: whether a lease of [build] may be asked of the server because an open (the app's or a
     * trial's) met another build's lease in the Core and [build]'s kept lease could not go back: at most once per build
     * per [FLOOR_MS] across opens and processes. True records the ask, on disk (`relet.json`, the device's clock) and in
     * memory (a write that fails never lifts the bound).
     */
    fun reLeaseAllowed(build: String): Boolean = synchronized(folderLock) {
        val now = clock()
        val disk = try {
            (Json.parse(reLetFile.readText()) as Map<*, *>).entries.mapNotNull { e -> (e.value as? Double)?.let { e.key as String to it.toLong() } }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
        val last = maxOf(disk[build] ?: 0L, reLet[build] ?: 0L)
        if (last > 0 && now - last in 0 until FLOOR_MS) return false
        reLet[build] = now
        try { write(reLetFile, Json.write(disk.filterValues { now - it in 0 until FLOOR_MS } + (build to now))) } catch (_: Exception) {}
        true
    }

    /** The build whose lease no attempt may ask for now ([localOnly]). */
    @Volatile private var localOnlyBuild: String? = null

    /**
     * Contract 44.3 and 44.5 item 6 (amended 2026-12-05): [block] (an update's trial at an open: its kept lease put into
     * the Core, its install, its open) with no lease attempt for [build] on any thread: the switch happens only while the
     * Core holds that build's lease or its kept lease is valid, and never makes the open wait on the network.
     */
    fun <T> localOnly(build: String, block: () -> T): T {
        localOnlyBuild = build
        try {
            return block()
        } finally {
            localOnlyBuild = null
        }
    }

    /** An update's trial of [build] runs ([localOnly]). */
    fun isLocalOnly(build: String): Boolean = localOnlyBuild == build

    /** The window of the side lease on this thread ([sideLease]). */
    private val sideWindow = ThreadLocal<SideWindow?>()

    /**
     * Contract 44.6 item 6: [t]'s lease for an update's window, the business of that build only:
     * accepted by the Core and kept ([kept]), but never the record of the build in use, and a failure is no failure of that
     * build's row (18.4.7.3), is never told to the Core (`qlc_lease_attempt` marks the lease the Core holds, the build in
     * use's: its grace stays as it was), holds no attestation refusal and leaves the build in use's attempt state alone.
     * [window] says when the Core accepted the lease (44.5 item 4: the caller puts the build in use's lease back after it
     * only then, [restore]), and a take that started before the answer came keeps it out of the Core (44.7 item 2:
     * [SideStopped]).
     */
    fun sideLease(t: LeaseTarget, roots: (Core) -> Unit, window: SideWindow): Core {
        side.set(true)
        sideWindow.set(window)
        try {
            return attempt(t, roots)
        } finally {
            side.remove()
            sideWindow.remove()
            synchronized(lock) { core }?.let { restoreOpenRoots(it) }
        }
    }

    /**
     * Whether the lease in force is due for its renewal and a refresh may run now (18.4.7's backoff). SDK 4.0.5 (contract
     * 40.4 item 1): due from `min(refresh_after, iat + (exp - iat) / 2)` on the Core's clock ([Attest40.renewDue]; the
     * record's `iat`, none in a record of an SDK before 4.0.2), so no lease is left to its last day by a late
     * `refresh_after`.
     *
     * SDK 4.1.0 (the lease floor): never within [FLOOR_MS] of the last good lease ([LeaseRecord.okAtMs]), and never before
     * the record's [LeaseRecord.nextTryMs], which a lease the Core called due at once holds to the normal schedule
     * ([heldAfter]). A refresh is for a lease that is due; a lease that is not valid any more is asked for by the open that
     * needs it ([ensure]), floor or not. 4.0.5 asked again at every minute's tick when the Core's clock ran ahead, so such
     * a phone could ask for a lease every minute.
     *
     * The floor and the hold are kept in memory too ([lastGood]), so a record that could not be written (the
     * storage full) asks nothing sooner. The hold of a lease due at once follows the server's schedule on the
     * device's clock, and a Core whose clock runs ahead ends the lease before it: a lease the Core no longer takes is
     * renewed past the floor, hold or not. The row's wait after a failure (18.4.7.3) always holds.
     */
    fun refreshDue(): Boolean {
        val c = core() ?: return false
        val r = record ?: return false
        val mem = lastGood
        val okAt = maxOf(r.okAtMs, mem?.first ?: 0L)
        if (okAt > 0 && clock() - okAt in 0 until FLOOR_MS) return false
        val st = try { c.tick() } catch (_: Exception) { return false }
        if (!st.hasLease || !dueOn(st, r.iat)) return false
        if (r.failures > 0) return clock() >= r.nextTryMs
        return !st.valid || clock() >= maxOf(r.nextTryMs, mem?.second ?: 0L)
    }

    /** The last lease the Core accepted in this process: when it was taken and its hold (ms, the
     *  device's clock), whether its record was written or not. */
    @Volatile private var lastGood: Pair<Long, Long>? = null

    /** The Core's answer [st] says the lease (issued at [iat], server seconds; 0: not known) is due for its renewal. */
    private fun dueOn(st: LeaseStatus, iat: Long): Boolean {
        val halfLife = st.refreshAfter > 0 && st.exp > 0 && st.now >= Attest40.renewDue(iat.takeIf { it > 0 }, st.exp, st.refreshAfter)
        return st.refreshDue || halfLife
    }

    /**
     * SDK 4.1.0: the record of a good lease, as [accept] writes it, when the Core calls the lease it has just taken due at
     * once (its clock ahead of the server's: the c3 Core adds a reboot it saw to its clock, and that clock never goes
     * back). Said once a UTC day (an issue report, as the SDK reports its other faults); the next refresh then waits the
     * normal schedule on this device's clock (the lease's own `min(refresh_after, half its life)` after the accept), or
     * [backoffMs] of the run of such leases when that is longer. Never a loop: one lease a schedule at most.
     */
    private fun heldAfter(rec: LeaseRecord, before: LeaseRecord?, st: LeaseStatus?): LeaseRecord {
        if (st == null || !st.hasLease || !dueOn(st, rec.iat)) return rec
        val run = (before?.takeIf { it.build == rec.build }?.dueRun ?: 0) + 1
        val scheduleMs = if (rec.iat > 0 && rec.refreshAfter > rec.iat) (Attest40.renewDue(rec.iat, rec.exp, rec.refreshAfter) - rec.iat) * 1000 else 0L
        try { report("other", DUE_AT_ONCE) } catch (_: Exception) {}
        return rec.copy(nextTryMs = clock() + maxOf(scheduleMs, backoffMs(run, 0, random), FLOOR_MS), dueRun = run)
    }

    /**
     * A refresh in the background (18.4.7): at the first app start or model open after `refresh_after`. After a
     * failure the next try waits the backoff of 18.4.7.3 ([backoffMs]; a `Retry-After` is a floor, never a reset). A
     * valid lease is never in question while it waits.
     */
    fun refreshIfDue(t: LeaseTarget, roots: (Core) -> Unit, failed: (LeaseFailure) -> Unit = {}) {
        // no refresh while an update's window or trial runs (its lease, not the build in use's, is in
        // the Core then); the next tick after it asks
        if (UpdateWindows.live(dir) || localOnlyBuild != null) return
        if (!refreshDue()) return
        try {
            attempt(t, roots)
            synchronized(lock) { core }?.let { restoreOpenRoots(it) }
        } catch (f: LeaseFailure) {
            try { failed(f) } catch (_: Exception) {}
            synchronized(lock) { core }?.let { restoreOpenRoots(it) }
        }
    }

    /**
     * 18.4.7.3: an attempt that brought no lease (any outcome but a verified stop) is one more failure in the row, and
     * the SDK's own next attempt (the refresh, its retries, an open in the grace) waits [backoffMs] of the row's length,
     * or the answer's `Retry-After` when that is longer. Every attempt counts, an app's call too (item 4). The row ends at
     * a lease the Core accepts (the record is written again) and at a verified stop (the record goes).
     */
    private fun failedInRow(retryAfterS: Int) {
        synchronized(folderLock) {
            val r = record ?: return
            val n = r.failures + 1
            saveRecord(r.copy(failures = n, nextTryMs = clock() + backoffMs(n, retryAfterS, random)))
        }
    }

    /** 18.4.7.3 item 3: the SDK's own attempts wait while the row says so; an app's call that needs a lease does not. */
    private fun rowWaits(): Boolean = record?.let { it.failures > 0 && clock() < it.nextTryMs } ?: false

    /**
     * The lease request, with the one repeat each refusal allows (18.4.10), and one more for a proof refused under a
     * new data piece (18.6.7: 403 `lease_integrity_failed`, why `core`): the refusal sent the Core back to its last good
     * piece, so the repeat is asked under that one. A piece that was the last good one already is refused the same
     * way, and the request fails.
     */
    fun request(t: LeaseTarget, roots: (Core) -> Unit): Core {
        var renewedToken = false
        var attested = false
        var newChallenge = false
        var keystoreRetry = false
        var pieceRetry = false
        var reattested = false
        var certInvalid = false
        var withoutUnattested = false
        while (true) {
            // 50.2 item 5: a certificate of another key is one the server refuses (`install_cert_invalid`): attested first,
            // as after that refusal, once
            val otherKey = !attested && cert?.let { !ownKey(it) } == true
            if (cert == null || identity.current() == null || otherKey) {
                ensureCert(owedFor = if (certInvalid || otherKey) OWED_CERT_INVALID else owedFor() ?: OWED_CERT)
                attested = true
            }
            // 40.2 items 1 and 4: an attestation owed and due (a 403's, a background try's, a judged one past its hold) is
            // made before the ask; a transient failure of it ends the attempt with no ask
            if (!attested && required() && attestDue(afterNetwork.get() == true)) {
                attested = true
                attestBeforeAsk(owedFor() ?: OWED_CERT, keepHeld = true)
            }
            // 24.14 item 5: an unattested certificate of another release of the app is attested again first, once. SDK
            // 4.0.5 (40.2 item 1): a transient failure of it ends the attempt with no ask; a judged one, a refusal or a
            // platform that cannot attest leave the ask to go on with the certificate in force (it was valid a moment ago)
            if (!attested && !reattested && reattestDue()) {
                reattested = true
                attestBeforeAsk(OWED_RELEASE, keepHeld = false)
            }
            val c = core() ?: throw LeaseFailure("attestation", RecognizerException.NeedsConnection())
            // the attempt holds the Core it asks with until it ends, also when the client closes meanwhile (its lease is kept)
            attemptHolds.get()?.let { h -> if (h.none { it === c } && registry.retain(c)) h += c }
            roots(c)
            val tok = try { token() } catch (e: CloudException) { answered(e); throw failure(e, "offline").also { leaseEvent(it.kind) } } catch (e: TajweedError) {
                throw LeaseFailure("other", e).also { leaseEvent(it.kind) }
            }
            val challenge = try { api.challenge(tok) } catch (e: CloudException) {
                answered(e)
                if (e.api?.code == "invalid_token" && e.api.reason == null && !renewedToken) { renewedToken = true; invalidateToken(); continue }
                throw failure(e, "offline", "lease").also { leaseEvent(it.kind) }
            }
            answered(200, false, 0)
            val (coreJson, installSig) = c.leaseAsk(challenge, t.build)
            val cert = this.cert ?: continue
            val body = LinkedHashMap<String, Any?>()
            body["v"] = 1
            body["platform"] = app.platform
            body["install_cert"] = cert.encoded
            body["install_key"] = b64url(c.key.spki)
            body["install_sign_key"] = b64url(identity.signingSpki())
            body["challenge"] = challenge
            body["install_sig"] = installSig
            body["model"] = t.model
            body["version"] = t.version
            body["build"] = t.build
            body["key_id"] = t.keyId
            val coreObj = coreObject(coreJson)
            body["core"] = coreObj
            val underPiece = ((coreObj["piece"] as? Number)?.toLong() ?: 0L) > 0L
            // a certificate that owes Play a re-check (Play was not answering at the attest) carries a fresh token
            val project = projectNumber()
            if (cert.recheck && integrity != null && project != null) {
                try { body["integrity_token"] = integrity.token(requestHash(challenge, sha256(c.key.spki).hex()), project) } catch (_: Exception) {}
            }
            // 40.3 item 2: why this platform could not attest, with a certificate of `att none` only (a server without the
            // field refused it once: asked without it)
            val unattested = synchronized(attestLock) { attestState.why }?.takeIf { it in Attest40.SENT_UNATTESTED }
            if (cert.att == "none" && unattested != null && !withoutUnattested && !unattestedRefused) body["unattested"] = unattested
            // 28.3, 28.5 (SDK 4.0.1): the request goes through the api hosts, and a 200 is taken only as a lease the Core
            // accepts ([accept]); one that is no lease answer of 18.4.5 (no lease, a base off the allow-list) or whose lease
            // the Core refuses makes that host unreachable, and the next host is asked with the same challenge. A stop
            // cleared the folder's lease after the request went out: its answer is not accepted ([accept])
            val clearsBefore = registry.clears(dir)
            val r = try {
                api.modelKey(tok, body) { a -> accept(c, t, a, clearsBefore) }
            } catch (e: CloudException) {
                answered(e)
                throw failure(e, "offline").also { leaseEvent(it.kind) }
            } catch (f: LeaseFailure) {
                // 28.7, 40.5: an answer every host gave that was no lease (the first host's check), with the hosts asked
                answered(200, false, 0, api.lastRequestFallback())
                f.error.via(QuranLabApi.ROLE, api.lastRequestFallback())
                leaseEvent(f.kind)
                throw f
            } catch (e: TajweedError) {
                answered(200, false, 0, api.lastRequestFallback())
                // the manifest of the answer's folder could not be had (the network, a manifest that is not this build)
                throw LeaseFailure(if (e is RecognizerException.NeedsConnection || e is RecognizerException.NetworkNotPermitted) "offline" else "other", e)
                    .also { leaseEvent(it.kind) }
            } catch (e: CoreException) {
                answered(200, false, 0, api.lastRequestFallback())
                // the key store could not open the outer wrap (a key the store lost): a new key, once
                if (e.status == Core.E_KEYSTORE && !keystoreRetry) {
                    keystoreRetry = true
                    dropCert()
                    continue
                }
                // 40.5: the Core's refusal of the answer names its check (`unwrap`, `core:keystore`)
                val err = e.toError()
                if (e.call == "qlc_lease_accept" && e.status != Core.E_CLOSED && e.status != Core.E_STOPPED) {
                    err.at("lease", "invalid_answer", 200, Attest40.coreAccept(e.status, e.detail)).via(QuranLabApi.ROLE, api.lastRequestFallback())
                }
                throw LeaseFailure("other", err).also { leaseEvent(it.kind) }
            }
            answered(r.status, r.status !in 200..299 && r.error.apiRefusal, r.retryAfter ?: 0, r.fallback)
            if (r.status in 200..299) {
                leaseEvent(null)
                return c
            }
            val e = r.error
            // every refusal of the route goes to the Core (18.4.10, 18.6.7): a signed stop that verifies clears its lease
            // and removes the models; any other refusal while a new data piece is in force sends the Core back to its
            // last good piece for the next ask (a proof the server refused under the new one). A refusal is a 4xx with a
            // body, never a 429: a rate limit, a server failure or no answer say nothing about the request and are
            // tried again later (18.4.7's backoff), the piece in force unchanged.
            // a clear (a stop) runs under the folder's lock, after any accept already started there, and no lease answer
            // to a request that went out before it is accepted after it (another attempt of the folder in flight)
            val stop = (r.status == 401 || r.status == 403) && ModelGate.stops(r.status, e.reason ?: e.code)
            val verified = synchronized(folderLock) {
                val v = r.status in 400..499 && r.status != 429 && r.body.isNotEmpty() &&
                    try { c.refusalAccept(r.body, key.keyId) } catch (_: Exception) { false }
                // only a stop the Core verified clears the install's leases (24.4 rule 3: one it did not
                // verify is a refusal, server_rejected); so an update's side lease, answered with a stop that does not
                // verify, never touches the build in use's files (44.6 item 6)
                val clears = v
                if (clears) registry.cleared(dir)
                // lease.json goes whatever its lease's issue time (a clear never passes the monotonic save)
                if (clears && stop) {
                    saveRecord(null)
                    refusedFile.delete()
                    try { keptDir.deleteRecursively() } catch (_: Exception) {}
                    keptMem.clear()
                    inCore = null
                    inCoreFile.delete()
                }
                v
            }
            when {
                // a stop of 15.3, signed (18.4.10): the Core clears its lease and the models go when it verifies. Contract
                // 24.4 rule 3: only a stop the Core verified is a stop (reason `stopped`: `invalid_key` or `server_rejected`
                // by 15.3); one it did not verify is `server_rejected` with its error (reason `refused`)
                stop -> {
                    leaseEvent("refused")
                    val why = e.reason ?: e.code
                    val rules = ai.quranlab.tajweedformer.cloud.ErrorRules
                    throw LeaseFailure("refused", (if (verified) ModelGate.error(why, app.bundleId).at("lease", "stopped", r.status, why)
                        else RecognizerException.ServerRejected(why, app.bundleId).at("lease", "refused", r.status, rules.serverCode(e)))
                        .via(QuranLabApi.ROLE, r.fallback), stopped = verified)
                }
                r.status == 401 && e.code == "invalid_token" && !renewedToken -> { renewedToken = true; invalidateToken() }
                r.status == 401 && e.code == "install_cert_invalid" && !attested -> {
                    // the one attestation that does not wait for a held lease (40.2 item 8): no lease without it
                    attested = true
                    certInvalid = true
                    dropCert()
                }
                r.status == 401 && e.code == "challenge_invalid" && !newChallenge -> newChallenge = true
                r.status == 403 && e.code == "lease_integrity_failed" && r.json()?.get("why") == "core" && underPiece && !pieceRetry -> pieceRetry = true
                // 40.2 item 8: nothing usable comes without attestation: an `att none` install of a platform that can attest
                // attests (its row's wait ends; a judged hold runs on) and, attested, asks again at once. Until then the
                // refusal stands (24.14 item 4), with its chain
                r.status == 403 && e.code == ATTESTATION_REQUIRED && !attested && attestOn403(cert) -> {
                    attested = true
                    val again = try { attest(owedFor = OWED_REQUIRED, keepHeld = true) } catch (_: LeaseFailure) { null }
                    if (again == null || again.att !in ATTESTED) {
                        // the attempt ends at the refusal (18.4.7.1: told to the Core as refused), whatever the attestation met
                        answered(r.status, true, r.retryAfter ?: 0, r.fallback)
                        throw refused(r, "attestation").also { leaseEvent(it.kind) }
                    }
                }
                r.status == 404 && e.code == "build_unknown" -> throw LeaseFailure("other", RecognizerException.ModelUnavailable()).also { leaseEvent(it.kind) }
                r.status == 404 -> throw LeaseFailure("other", RecognizerException.ModelUnavailable()).also { leaseEvent(it.kind) }
                // 40.7: a server that does not take `unattested` yet: asked once more without it, so nothing is locked out
                r.status == 400 && e.code == "invalid_body" && body.containsKey("unattested") && !withoutUnattested -> {
                    withoutUnattested = true
                    unattestedRefused = true
                }
                r.status == 400 -> {
                    report("other", "bad_request:model-key")
                    throw refused(r, "other").also { leaseEvent(it.kind) }
                }
                else -> throw refused(r, if (r.status == 403) "attestation" else "other").also { leaseEvent(it.kind) }
            }
        }
    }

    // ---------------------------------------------------------------- grace (18.4.7.1, contract 1c971ab)

    /** The answer the last request of this thread's lease attempt got: its status (0: none at all), whether it is the
     *  API's own refusal (a 4xx other than 429 with a JSON `error` string), and its Retry-After. */
    private class Answer(val status: Int, val apiRefusal: Boolean, val retryAfterS: Int, val fallback: Boolean)
    private val lastAnswer = ThreadLocal<Answer?>()
    private fun answered(status: Int, apiRefusal: Boolean, retryAfterS: Int, fallback: Boolean = false) =
        lastAnswer.set(Answer(status, apiRefusal, retryAfterS, fallback))
    /** 28.5: an answer that every host was unreachable for carries the first host's status and the largest Retry-After. */
    private fun answered(e: CloudException) {
        val a = e.api
        if (a == null) answered(0, false, e.retryAfterMax ?: 0, e.fallback == true)
        else answered(a.status, a.apiRefusal, a.retryAfter ?: 0, e.fallback == true)
    }

    private val graceLock = Object()
    private var attempting = 0
    private var attEndMs = 0L
    private var attUnreachable = false
    private var attFailure: LeaseFailure? = null
    private var attStatus = 0
    private var attReason = "network"
    private var attRetryAfterS = 0
    private var attFallback = false
    private val executor = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "tajweedformer-lease").apply { isDaemon = true } }

    /**
     * One lease attempt (18.4.7.1): [request], and when it brings no lease, its outcome told to the Core by the answer
     * that ended it: refused for the API's own refusal (after 18.4.10's retries inside it), unreachable for anything
     * else (no answer, a stall, a 5xx, a 429, a redirect, a page that is not the API's, a 2xx that is not a lease the
     * Core accepts). An attempt that asked nothing of the server is not told, nor a verified stop (the Core cleared the
     * lease). The Core keeps it with the lease in its saved state.
     */
    private fun attempt(t: LeaseTarget, roots: (Core) -> Unit): Core {
        // contract 44.3 and 44.5 item 6 (amended 2026-12-05): the open that switches to an update makes no lease attempt
        // for it, whatever thread would ask ([localOnly]): no request, nothing recorded
        if (localOnlyBuild == t.build) throw LeaseFailure("offline", RecognizerException.NeedsConnection().at("lease", "network"))
        synchronized(graceLock) { attempting++ }
        lastAnswer.set(null)
        val holds = ArrayList<Core>(1)
        attemptHolds.set(holds)
        // 40.2 item 10: one at a time with an upgrade try (whose failure never moves this attempt's row)
        leaseRun.lock()
        // 40.6: the attempt is one operation of the cause chain (its token, challenge, attest and lease requests, and the
        // platform's attestation failures)
        val op = ai.quranlab.tajweedformer.cloud.OpChain.begin()
        try {
            val c = request(t, roots)
            // the build in use's last attempt ended at a lease (a side lease is another build's: contract 44.6 item 6)
            if (side.get() != true) synchronized(graceLock) { attEndMs = 0; attFailure = null; attRetryAfterS = 0 }
            return c
        } catch (f: LeaseFailure) {
            op.first.chain()?.let { ch -> f.error.cause40 = (f.error.cause40 ?: ai.quranlab.tajweedformer.cloud.ErrorCause.of(f.error)).copy(chain = ch) }
            // an attempt the Client's close cancelled is no failed attempt: the Core is told nothing, the row stays
            f.refused = lastAnswer.get()?.apiRefusal == true
            f.retryAfterS = lastAnswer.get()?.retryAfterS ?: 0
            // SDK 4.1.0: a side lease's failure is its build's business only ([sideLease])
            if (!closing && side.get() != true) {
                told(f)
                if (!f.stopped) failedInRow(lastAnswer.get()?.retryAfterS ?: 0)
                noteRefusal(f)
                lastFailure = try { ai.quranlab.tajweedformer.cloud.ErrorCause.of(f.error) } catch (_: Exception) { null }
            }
            throw f
        } finally {
            leaseRun.unlock()
            ai.quranlab.tajweedformer.cloud.OpChain.end(op)
            attemptHolds.remove()
            for (c in holds) registry.release(c)
            lastAnswer.set(null)
            synchronized(graceLock) { attempting--; graceLock.notifyAll() }
        }
    }

    /** The Cores the attempt on this thread holds ([CoreRegistry.retain]). */
    private val attemptHolds = ThreadLocal<MutableList<Core>?>()

    private fun told(f: LeaseFailure) {
        val a = lastAnswer.get() ?: return
        if (f.stopped) return
        try { core()?.leaseAttempt(a.apiRefusal) } catch (_: Exception) {}
        synchronized(graceLock) {
            attEndMs = clock()
            attUnreachable = !a.apiRefusal
            attFailure = f
            attStatus = a.status
            attReason = graceReason(f, a.status)
            attRetryAfterS = a.retryAfterS
            attFallback = a.fallback
        }
    }

    /** The 24.3 reason of the failure that ended an attempt, as the report of an open in grace names it. */
    private fun graceReason(f: LeaseFailure, status: Int): String {
        val r = try { ai.quranlab.tajweedformer.cloud.ErrorCause.of(f.error).reason } catch (_: Exception) { "" }
        if (r in GRACE_REASONS) return r
        return when {
            status == 0 -> "network"
            status == 429 -> "rate_limited"
            status in 300..399 -> "redirect"
            status in 200..299 -> "invalid"
            else -> "http"
        }
    }

    /**
     * A model open past the lease's `exp` (18.4.7.1): it waits for an attempt already running, an unreachable outcome
     * of this process less than [graceReuseMs] old serves it with no request, else it makes one and waits at most
     * [graceWaitMs] for it. With no outcome by then the Core is told unreachable, and the attempt goes on: its answer
     * is used when it comes (a lease accepted, a refusal told). The Core decides the open.
     */
    private fun pastExp(c: Core, t: LeaseTarget, roots: (Core) -> Unit): Core {
        // 18.4.7.3 item 3: an open in the grace while the row waits opens in it with no attempt; with no grace left, the
        // app's call asks at once (item 4)
        if (rowWaits()) inGrace(c)?.let { return it }
        // 24.14 item 4: refused for attestation less than 10 minutes ago: no request; the Core's grace decides the open
        refusalHeld()?.let { f -> f.refused = true; return inGrace(c) ?: throw f }
        val deadline = System.nanoTime() + graceWaitMs * 1_000_000
        synchronized(graceLock) {
            while (attempting > 0) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                graceLock.wait(left)
            }
            val f = attFailure
            if (attEndMs > 0 && attUnreachable && f != null && clock() - attEndMs < graceReuseMs) return inGrace(c) ?: throw f
        }
        val run = executor.submit(java.util.concurrent.Callable { attempt(t, roots) })
        return try {
            run.get(maxOf(1, (deadline - System.nanoTime()) / 1_000_000), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            val f = e.cause as? LeaseFailure ?: throw (e.cause ?: e)
            inGrace(c) ?: throw f
        } catch (_: java.util.concurrent.TimeoutException) {
            try { c.leaseAttempt(false) } catch (_: Exception) {}
            synchronized(graceLock) { attStatus = 0; attReason = "timeout" }
            inGrace(c) ?: throw LeaseFailure("offline", RecognizerException.NeedsConnection().at("lease", "timeout"))
        }
    }

    /** The Core in its grace, the open reported (24.1 item 2: lease, grace, the status and reason that ended the
     *  attempt); null when the Core gives none. */
    private fun inGrace(c: Core): Core? {
        if (!(try { c.grace().first } catch (_: Exception) { false })) return null
        val (st, why, fb) = synchronized(graceLock) { Triple(attStatus, attReason, attFallback) }
        try { onGrace(ai.quranlab.tajweedformer.cloud.ErrorCause("lease", "grace", st.takeIf { it > 0 }, null, why, hostRole = QuranLabApi.ROLE, fallback = fb)) } catch (_: Exception) {}
        return c
    }

    /** A certificate the server no longer takes: the next request attests again (with a new key). */
    private fun dropCert() = synchronized(lock) {
        certFile.takeIf { it.isFile }?.let { try { write(previousFile, it.readText()) } catch (_: Exception) {} }
        certFile.delete()
    }

    /**
     * A lease answer (18.4.5): the build's manifest from the answer's `base`, the binary lease accepted by the Core for
     * it, the answer's data piece (18.6.7), the renewed certificate and the record. The piece goes to the Core right
     * after the accept of the same answer, always (spec fix 16, quranlab-core d128af8): the Core keeps it pending, in its
     * saved state too, and puts it in force at the next model open, once that open has made the piece then in force the
     * last good one if a lease asked under it was accepted. Never before the accept (the Core would take a piece no
     * proof was made under as the good one). A piece that does not verify changes nothing.
     */
    private fun accept(c: Core, t: LeaseTarget, r: HttpResponse, clearsBefore: Long = registry.clears(dir), upgraded: (() -> Unit)? = null) {
        // no lease answer of 18.4.5, or a lease the Core refuses: that host was unreachable (28.3); when every host was,
        // the first one's failure. SDK 4.0.5 (40.5): it names the first check the answer failed, reason `invalid_answer`
        // (never `expired` or `invalid`, which stay the words for a lease the Core holds), and the app's code is
        // `download_failed` (24.4 rule 2: an answer is never `needs_connection`)
        fun notALease(check: String): Nothing = throw NotTaken(LeaseFailure("other", RecognizerException.DownloadFailed("model-key",
            "the lease answer failed the check $check").at("lease", "invalid_answer", r.status, check)), check)
        Attest40.leaseAnswer(r.body)?.let { notALease(it) }
        val o = r.json()!!
        // SDK 4.1.0 (spec fix 17, 18.4.7.4, contract 44.8): the answer's signed `time` goes to the Core before its lease,
        // so the lease is judged at the server's time (a Core whose clock ran ahead refused fresh leases as expired, and
        // the phone asked for leases in a loop). A Core without qlc_lease_time is handed nothing; a time it refuses changes nothing, and
        // the answer goes on either way. The put-back of a kept lease ([restore]) is no answer and hands over none.
        (o["time"] as? String)?.takeIf { it.length in 1..1024 }?.let { c.leaseTime(it) }
        val lease = b64urlDecode(o["lease"] as String)
        // the build's folder: only on a host of the allow-list (28.4, [baseOk]); no file is fetched from any other
        val base = (o["base"] as String).takeIf { baseOk(it) } ?: notALease("base_host")
        val manifest = t.manifest(base)
        val iat = (o["iat"] as? Double)?.toLong() ?: 0
        val exp = (o["exp"] as? Double)?.toLong() ?: 0
        val refresh = (o["refresh_after"] as? Double)?.toLong() ?: 0
        // read, compare and write under the folder's lock: a lease the server issued before the one in force (another
        // client of this folder took a newer one meanwhile) replaces nothing, neither in the Core nor in lease.json
        synchronized(folderLock) {
            // a stop cleared the folder's lease after this request went out: its lease is never put back (the answer is
            // the request's failure; a new request asks the server, which refuses a stopped key)
            if (registry.clears(dir) != clearsBefore) throw CoreException(Core.E_STOPPED, 0, "qlc_lease_accept")
            val cur = record
            val isSide = side.get() == true
            if (!isSide && upgraded == null && cur != null && cur.build == t.build && cur.iat > iat && (try { c.tick().valid } catch (_: Exception) { false })) return
            try {
                val w = sideWindow.get()
                if (isSide && w != null) {
                    // an answer that comes after a take ended the window is kept (the next window reuses it
                    // with no request), never put into the Core
                    if (w.isStopped) {
                        keepLease(t.build, lease, LeaseRecord(t.build, base, exp, refresh, iat = iat, okAtMs = clock()))
                        throw SideStopped()
                    }
                    w.accepting { c.leaseAccept(lease, manifest, t.build) }
                } else c.leaseAccept(lease, manifest, t.build)
                noteInCore(t.build)
            } catch (e: CoreException) {
                // a lease the Core refuses is no lease (28.3: unreachable, the next host), named by its check
                // ([Attest40.coreAccept]); a key store that lost the key is the request's own failure (request(): a new key,
                // once), and so is a Core that is closed or stopped (no other host is asked after it)
                if (e.status == Core.E_KEYSTORE || e.status == Core.E_CLOSED || e.status == Core.E_STOPPED) throw e
                val check = Attest40.coreAccept(e.status, e.detail)
                if (e.status == Core.E_LEASE || e.status == Core.E_NEEDS_CONNECTION) notALease(check)
                // the signed manifest the lease was asked for (`signature_invalid` as at its own check), or the device's own
                // failure (`core:<status>`): the app's error stays the Core's, its cause names the check
                throw NotTaken(LeaseFailure("other", e.toError().at("lease", "invalid_answer", r.status, check)), check)
            }
            // 40.2 item 10: the upgrade's Core accepted the full lease: the switch, before anything else is written
            upgraded?.invoke()
            (o["piece"] as? String)?.takeIf { it.length in 1..8192 }?.let { p -> try { c.leasePiece(b64urlDecode(p)) } catch (_: Exception) {} }
            (o["install_cert"] as? String)?.let { s -> InstallCert.parse(s)?.let { synchronized(lock) { write(certFile, it.encoded) } } }
            // SDK 4.1.0: when it was taken (the floor of refreshDue), held to the normal schedule when the Core calls it due
            // at once; 4.0.5 wrote no wait here, and the next minute's tick asked again
            // SDK 4.1.0: every accepted lease is kept, to go back into the Core with no request
            val taken = LeaseRecord(t.build, base, exp, refresh, iat = iat, okAtMs = clock())
            if (isSide) {
                // 44.6 item 5: a side lease that cannot be kept on disk is a failure of the
                // update's lease (its row's backoff), so a full disk never makes every preparation ask again; this process
                // keeps it in memory meanwhile (its floor)
                if (!keepLease(t.build, lease, taken)) {
                    // the device's storage, not the host: no other host is asked (a TajweedError ends the request)
                    throw RecognizerException.StorageFailed("the update's lease could not be kept").at("lease", "storage")
                }
                return
            }
            val st = try { c.tick() } catch (_: Exception) { null }
            val held = heldAfter(taken, cur, st)
            lastGood = held.okAtMs to held.nextTryMs
            keepLease(t.build, lease, held)
            saveRecord(held, accepted = true)
            refusedFile.delete()
        }
    }

    /** What to send as `core` (18.4.4, R9): the Core's object as it wrote it, `piece` included (its data piece in force,
     *  0 without one); JSON numbers kept as integers. */
    private fun coreObject(json: String): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        val m = (Json.parse(json) as Map<String, Any?>).toMutableMap()
        for (k in m.keys.toList()) {
            val v = m[k]
            if (v is Double && v == Math.floor(v)) m[k] = v.toLong()
        }
        return m
    }

    /** A request of the lease that did not succeed; its error names the request's stage. */
    private fun failure(e: CloudException, kind: String, stage: String? = null): LeaseFailure {
        val cause = ai.quranlab.tajweedformer.cloud.ErrorCause.ofCloud(e, stage ?: ai.quranlab.tajweedformer.cloud.ErrorRules.stageOfPath(e.path) ?: "lease")
        return when {
            e.notPermitted -> LeaseFailure("offline", RecognizerException.NetworkNotPermitted(e).at(cause))
            e.offline -> LeaseFailure("offline", RecognizerException.NeedsConnection(e).at(cause))
            // 40.5: a 2xx every host answered that failed its check: an answer, never needs_connection (24.4 rule 2)
            e.check != null -> LeaseFailure(kind, RecognizerException.DownloadFailed(cause.stage, "the answer failed the check ${e.check}").at(cause))
            else -> LeaseFailure(kind, (ai.quranlab.tajweedformer.TajweedError.ofServerCode(e.api!!.refusal, e.api.minSdk, appId = app.bundleId)
                ?: RecognizerException.DownloadFailed("lease", "HTTP ${e.api.status} ${e.api.code}")).at(cause))
        }
    }

    private fun refused(r: HttpResponse, kind: String, stage: String = "lease"): LeaseFailure {
        val e = r.error
        val body = r.json()
        val why = body?.get("why") as? String
        val integrity = e.code == "lease_integrity_failed"
        val err = when {
            e.code == "sdk_too_old" -> TajweedError.ofServerCode("sdk_too_old", e.minSdk, appId = app.bundleId)
            r.status == 429 || r.status >= 500 || r.status in 300..399 -> RecognizerException.DownloadFailed("lease", "HTTP ${r.status} ${e.code}")
            // 18.4.10: the refusal names the check that failed (an unlocked bootloader, the signing digest, ...); the
            // developer's message says it in words and with the server's tokens
            integrity -> RecognizerException.ServerRejected(integrityDetail(why, body?.get("check") as? String), app.bundleId)
            else -> TajweedError.ofServerCode(e.refusal, e.minSdk, appId = app.bundleId)
        } ?: RecognizerException.ServerRejected(why?.let { "${e.code}:$it" } ?: e.code, app.bundleId)
        // contract 24.3: the attest's refusal is the stage `attest`, the lease's `lease`
        val rules = ai.quranlab.tajweedformer.cloud.ErrorRules
        val reason = when {
            e.code == "lease_integrity_failed" -> "integrity_failed"
            e.code == "attestation_failed" || e.code == "integrity_failed" -> e.code
            // 24.3: the lease route's 503 lease_unavailable, a dependency down with no last good value
            stage == "lease" && r.status == 503 && e.code == "lease_unavailable" -> "lease_unavailable"
            else -> rules.reasonOf(r.status, e.code, e.reason)
        }
        err.at(stage, reason, r.status, when {
            reason == "lease_unavailable" -> "lease_unavailable"
            // the reason integrity_failed already says lease_integrity_failed; error_code says which check (24.2)
            integrity -> integrityErrorCode(why, body?.get("check") as? String) ?: rules.serverCode(e)
            else -> rules.serverCode(e)
        }).via(QuranLabApi.ROLE, r.fallback)
        return LeaseFailure(if (r.status == 429 || r.status >= 500) "offline" else kind, err)
    }

    /**
     * Ends the lease client, once (a second call does nothing). An attempt in flight (the background refresh, a model
     * open's attempt, an app's call) ends first, at most [CLOSE_WAIT_MS]: a lease it brings is accepted, and saved with
     * the Core's state. One still running then goes on and holds its Core until it ends ([CoreRegistry]); whatever it
     * ends with is never a failed attempt ([closing]). The Core is destroyed with its last holder, after its calls in
     * flight ([Core.close]).
     */
    override fun close() {
        val deadline = System.nanoTime() + CLOSE_WAIT_MS * 1_000_000
        synchronized(graceLock) {
            if (closeStarted) return
            closeStarted = true
            while (attempting > 0) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                try { graceLock.wait(left) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
        }
        closing = true
        // no interrupt: an attempt still running ends on its own, and holds its Core until then (a lease it brings is
        // accepted and kept, in the Core a new client of the folder shares)
        executor.shutdown()
        // 40.2 item 4: the background tries end with the client (the next client reads the attestation owed back)
        try { timed?.cancel(false) } catch (_: Exception) {}
        if (timerMade) try { timer.shutdownNow() } catch (_: Exception) {}
        synchronized(netLock) { netLock.notifyAll() }
        synchronized(lock) {
            closed = true
            // the destroy waits for the Core's calls in flight within what is left of the same deadline (then on a thread
            // of its own): close() blocks about CLOSE_WAIT_MS in all
            core?.let { registry.release(it, maxOf(0L, (deadline - System.nanoTime()) / 1_000_000)) }
            core = null
        }
    }

    companion object {
        /** The leases kept in memory, per storage folder ([keptMem]). */
        private val KEPT = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, Kept>>()

        internal fun forgetKeptForTests() = KEPT.values.forEach { it.clear() }

        /** How long [close] waits for a lease attempt in flight before it cancels it. */
        const val CLOSE_WAIT_MS = 3_000L

        /** SDK 4.1.0, the lease floor: no refresh of a lease within this time of the good lease before it ([refreshDue]). */
        const val FLOOR_MS = 30 * 60_000L

        /** SDK 4.1.0: the issue's code when the Core calls a lease it has just taken due at once ([heldAfter]). */
        const val DUE_AT_ONCE = "lease:due_at_once"

        /**
         * Whether a lease answer's `base` may be used as the build's folder: https, a host of
         * the allow-list (`quranlab.ai`, `tajweedformer.com`, `quran-lab.com` or a subdomain; 4.0.0 took `*.quranlab.ai`
         * only), a path that starts and ends with `/`, and no port, user, query, fragment, backslash, space or `..`. Its
         * path is fetched through the `models` hosts; no other host is ever asked.
         */
        @JvmStatic
        fun baseOk(b: String): Boolean = HostNames.base(b) != null

        /** 18.4.7.1: the reasons a report of an open in grace names (24.3). */
        val GRACE_REASONS = setOf("network", "connect_timeout", "timeout", "http", "rate_limited", "redirect", "invalid_answer", "invalid", "lease_unavailable")

        /** The lease route's refusal of an install that is not attested enough (ERRORS_40 24.14). */
        const val ATTESTATION_REQUIRED = "lease_attestation_required"

        /** 40.2: why an attestation is owed ([AttestState.owedFor]): no certificate in force (or it ended), `401
         *  install_cert_invalid`, another release of the app (24.14 item 5), `403 lease_attestation_required`. */
        const val OWED_CERT = "cert"
        const val OWED_CERT_INVALID = "cert_invalid"
        const val OWED_RELEASE = "release"
        const val OWED_REQUIRED = "required"

        /** 40.2 item 1: the attestation owed behind a certificate without attestation that stands in (no `attest:
         *  "required"`): tried in the background whatever the lease in force. */
        const val OWED_STANDIN = "standin"

        /** 40.6 item 2: the `why` of an install the server or the platform judged (never a 40.3 name). */
        const val WHY_JUDGED = "judged"

        /** The `att` of an attested certificate (18.4.3). */
        val ATTESTED = setOf("apple", "keyattest", "play")

        /** 24.14 item 4: how long an app's call gets that refusal again without a request. */
        const val ATTESTATION_REFUSAL_MS = 10 * 60_000L

        /** 18.4.7.1: how long past its `exp` a lease may still open in its grace (the Core's rule), in seconds. */
        const val GRACE_WINDOW_S = 86_400L

        /**
         * 18.4.7.3 (SDK 4.0.2): after every failed attempt (a 5xx, a 429, no answer) the next background attempt waits a
         * time drawn uniformly from [RETRY_MIN_S] to [RETRY_MIN_S] + [RETRY_SPREAD_S], afresh at each failure from
         * [random] (uniform in [0, 1)), so installs that failed together do not come back together. [retryAfterS] (the
         * answer's `Retry-After`, up to [MAX_RETRY_AFTER_S]; 0 for none) is the floor: the wait is the larger of the two,
         * never shorter. [n] (the failures in a row) does not change the wait. Before 4.0.2 a `Retry-After` replaced
         * the step of the backoff, so a short one brought every install back at once.
         */
        @Suppress("UNUSED_PARAMETER")
        fun backoffMs(n: Int, retryAfterS: Int, random: () -> Double): Long {
            val drawnS = RETRY_MIN_S + (minOf(maxOf(random(), 0.0), 0.999999) * RETRY_SPREAD_S).toLong()
            val floorS = retryAfterS.toLong().takeIf { it in 1..MAX_RETRY_AFTER_S } ?: 0L
            return maxOf(drawnS, floorS) * 1000
        }

        /** 18.4.7.3: the shortest wait after a failed attempt, and the spread of the draw above it (seconds). */
        const val RETRY_MIN_S = 600L
        const val RETRY_SPREAD_S = 1200L

        /** The longest `Retry-After` read (seconds); a longer one is none. */
        const val MAX_RETRY_AFTER_S = 21_600L

        /** A token of the server's `why` or `check` (never free text in a message or a report). */
        private fun integrityToken(v: String?): String? = v?.takeIf { Regex("^[a-z][a-z0-9_]{0,31}$").matches(it) }

        /**
         * The detail of a `403 lease_integrity_failed` (18.4.10) for the developer's message: which check failed, in
         * words, then the server's own tokens. `why`: `verdict` (with `check`, the failed check of 18.4.8: `software`,
         * `boot`, `origin`, `purpose`, `package`, `digest`; `recorded` while a failed verdict recorded at a lease
         * stands; or Play Integrity's failure: `device_integrity`, `app_*`, `unlicensed`, `package_mismatch`, ...),
         * `downgrade` or `core`.
         */
        @JvmStatic
        fun integrityDetail(why: String?, check: String?): String {
            val w = integrityToken(why)
            val c = integrityToken(check)
            val words = when (w) {
                "verdict" -> when {
                    c == "boot" -> "this phone's bootloader is unlocked or its boot is not verified, and Quran Lab gives such a phone no lease"
                    c == "digest" -> "the app's signing certificate is not one declared for this app on sdk.quranlab.ai (a device lab that re-signs the APK needs its digest on a development key)"
                    c == "software" -> "the phone's key attestation does not come from secure hardware"
                    c == "origin" -> "the install's key was not made inside the phone's secure hardware"
                    c == "purpose" -> "the install's key does not have the purpose the SDK made it with"
                    c == "package" || c == "package_mismatch" -> "the attested package name is not this app's"
                    c == "recorded" -> "a failed check of this install, recorded in the last 24 hours, still stands"
                    c == "device_integrity" -> "Play Integrity does not confirm this device's integrity"
                    c == "unlicensed" -> "Google Play says this install is not licensed"
                    c != null && c.startsWith("app_") -> "Play Integrity does not recognize this app as Google Play delivers it"
                    else -> "the install's attestation did not pass"
                }
                "downgrade" -> "this install attested with a stronger check before and did not this time"
                "core" -> "the Quran Lab Core in this app could not be verified"
                else -> "the install could not be verified"
            }
            val tokens = listOfNotNull(w?.let { "why $it" }, c?.let { "check $it" })
            return "$words (lease_integrity_failed${tokens.joinToString("") { ", $it" }})"
        }

        /** The report's `error_code` (24.2) of a `403 lease_integrity_failed`: `why` and `check`, as `verdict:boot`, or
         *  `why` alone; null when the body names neither (the server's error string is used then). */
        @JvmStatic
        fun integrityErrorCode(why: String?, check: String?): String? {
            val w = integrityToken(why) ?: return null
            val c = integrityToken(check)
            return listOfNotNull(w, c).joinToString(":").takeIf { it.length <= 32 } ?: w
        }

        /** What `install_sig` signs at POST /v1/attest (18.4.3). */
        @JvmStatic
        fun attestText(challenge: String?, installHex: String): ByteArray =
            "quranlab-attest 1\n${challenge ?: "-"}\n$installHex\n".toByteArray(Charsets.UTF_8)

        /** Play Integrity's requestHash for SDK 4.0 (18.4.3, keyattest.json `play`): base64url of SHA-256 of
         *  `challenge \n install hash hex`, no padding. */
        @JvmStatic
        fun requestHash(challenge: String, installHex: String): String = b64url(sha256("$challenge\n$installHex".toByteArray(Charsets.UTF_8)))
    }
}
