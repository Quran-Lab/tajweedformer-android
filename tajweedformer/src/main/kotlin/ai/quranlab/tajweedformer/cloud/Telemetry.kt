package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.DownloadCarrier
import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.Quran
import ai.quranlab.tajweedformer.RecitedReport
import ai.quranlab.tajweedformer.Restart
import ai.quranlab.tajweedformer.SdkInfo
import java.io.File

/**
 * Telemetry v2 (docs/platform-client.md): on by default, silent, anonymous by construction. The
 * recorder sums what happens per UTC day. SDK-measured: per cohort (model version and build, context, backend)
 * sums and histograms, and since 3.0 the takes, the seconds of audio, speech, silence and compute and the greedy
 * tokens per head; downloads, launches, promotions, the sharing sheet's asks and answers. App-reported (only when the
 * app calls `session.reportRecited` or `client.analytics.reportChecks`): ayahs, the ayahs per surah, words and
 * per-rule checks and flags, listed in the payload's `reported`. No audio, text, phonemes, timestamps finer than
 * the day, or identifiers are ever recorded, so none can be sent.
 *
 * Deltas (2.0.1): what was counted since the last send point waits in `<dir>/<yyyy-mm-dd>.json` (one per
 * UTC day, written when a session ends, when a download or load is recorded, and at most every 30 s while
 * chunks come in). At a send point ([seal]) each day's counts become a sealed report: the exact body, with
 * a fresh random `report_id`, written to `<dir>/sealed/` before it is sent, so a retry sends the same bytes
 * and the server counts it once. A report never spans midnight; reports go oldest first; unsent ones older
 * than 7 days are deleted.
 */
internal class Telemetry(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) : ModelHostMeter, ApiMeter {
    /** The learner's own days (17.8), kept beside the counts (`<storage>/core/learner.json`); never sent. */
    private val learnerFile: File = File(dir.parentFile ?: dir, "core/learner.json")

    /**
     * The remote switches of 17.8 and 17.9 (`flags.metrics`, a map of group to boolean, absent = on): `juz`, `hours`,
     * `lengths`, `learner`, `repeats`, `health`, `judged`. A group that is off is not counted, and what it counted before
     * is not sent. 17.1's `app_ayahs` and `app_surah_ayahs` have no switch: the app's reports are always sent.
     */
    @Volatile var metric: (String) -> Boolean = { true }

    /** The device's time zone for the local hour and day (17.8): never sent, only the bucket. */
    @Volatile var zone: java.time.ZoneId = java.time.ZoneId.systemDefault()

    private val learnerDays by lazy { LearnerDays(learnerFile) }

    /** Off: nothing is recorded and the stored days are dropped (the signed config's `flags.analytics` false, the only
     *  switch: SDK 4.0 has no app option). */
    @Volatile var enabled = true
        set(v) {
            field = v
            if (!v) dropAll()
        }

    /** A sealed report was dropped unsent after 7 days. */
    @Volatile var expired: () -> Unit = {}

    private val lock = Any()
    private var day: String? = null
    private var agg: DayAggregate? = null
    private var session: CohortKey? = null
    private var sessionThrottled = false
    /** What the chunks of the open take added to its cohort so far: taken back when the take ends without audio. */
    private var added = Cohort()
    private var coldStartPending = true
    private var lastWrite = 0L
    private var dirty = false
    private var lastSeq = 0L
    private val sealedDir get() = File(dir, "sealed")

    // ---- recording (TajweedObserver calls these through QuranLabCloud) ----

    fun modelLoad(e: TajweedObserver.ModelLoad) = rec { a ->
        val c = a.cohort(CohortKey(e.revision, e.context, e.backend, e.build))
        Hist.startup(c.modelLoad, e.ms)
        persist(force = true)
    }

    fun selfTest(revision: String, context: String, backend: String, passed: Boolean, build: String = "") = rec { a ->
        val c = a.cohort(session ?: CohortKey(revision, context, backend, build))
        if (passed) c.selfTestPass++ else c.selfTestFail++
        persist(force = true)
    }

    fun fallback(revision: String, context: String, from: String, reason: TajweedObserver.FallbackReason, build: String = "") = rec { a ->
        val c = a.cohort(session ?: CohortKey(revision, context, from, build))
        c.fallbacks[reason.key] = (c.fallbacks[reason.key] ?: 0) + 1
        persist(force = true)
    }

    fun download(e: TajweedObserver.Download) = rec { a ->
        val k = DownloadKey(e.revision, DeviceProfile.token(e.profile) ?: "other", e.build)
        val d = a.downloads.getOrPut(k) { DownloadCounts() }
        d.bytes += e.bytes
        if (e.success) d.success++ else {
            d.failed++
            // 24.8: under the reason's telemetry name
            val r = e.failureReason?.takeIf { it in DownloadCounts.FAILURE_REASONS } ?: "other"
            d.reasons[r] = (d.reasons[r] ?: 0) + 1
        }
        if (e.resumed) d.resumed++
        persist(force = true)
    }

    /**
     * SDK 4.0.5: a download ended. `resumed` once per download (its files' own events carry none), and
     * its continuity counts, under the same entry (version, profile, build) as its files. Nothing is counted (and no entry
     * made) for a download that neither went on from kept bytes nor has a count of 38.8.
     */
    fun downloadEnded(e: TajweedObserver.DownloadEnded) = rec { a ->
        val n = DownloadCounts().also { it.ended(e) }
        if (!e.resumed && !n.hasContinuity) return@rec
        val d = a.downloads.getOrPut(DownloadKey(e.revision, DeviceProfile.token(e.profile) ?: "other", e.build)) { DownloadCounts() }
        if (e.resumed) d.resumed++
        d.addContinuity(n)
        persist(force = true)
    }

    fun sessionStart(e: TajweedObserver.SessionStart) = rec { a ->
        val k = CohortKey(e.revision, e.context, e.backend, e.build)
        session = k
        sessionThrottled = false
        added = Cohort()
        val c = a.cohort(k)
        if (coldStartPending) c.coldStartPending = true
    }

    /** The first chunk's latency of the first session of a launch is its cold start. */
    fun chunk(computeMs: Double, audioMs: Double) = rec { a ->
        val k = session ?: return@rec
        val c = a.cohort(k)
        c.chunks++
        Hist.latency(c.latency, computeMs)
        if (audioMs > 0) Hist.rtf(c.rtf, computeMs / audioMs)
        added.chunks++
        Hist.latency(added.latency, computeMs)
        if (audioMs > 0) Hist.rtf(added.rtf, computeMs / audioMs)
        if (c.coldStartPending && coldStartPending) {
            Hist.startup(c.coldStart, computeMs)
            Hist.startup(added.coldStart, computeMs)
            coldStartPending = false
        }
        c.coldStartPending = false
        persist(force = false)
    }

    fun tokens(margins: FloatArray?, confidences: FloatArray?) = rec { a ->
        val c = a.cohort(session ?: return@rec)
        margins?.forEach { Hist.margin(c.margin, it.toDouble()); Hist.margin(added.margin, it.toDouble()) }
        confidences?.forEach { Hist.confidence(c.confidence, it.toDouble()); Hist.confidence(added.confidence, it.toDouble()) }
    }

    /** The app was launched or came back to the foreground. */
    fun launch() = rec { a ->
        a.launches++
        persist(force = true)
    }

    /** A consent sheet was shown, or the app's own UI was asked to ask (where the SDK counts an ask). */
    fun shareAsked() = rec { a ->
        a.shareAsked++
        persist(force = true)
    }

    /** The learner answered a consent sheet (the SDK's or the app's own): share, or not now. */
    fun shareAnswer(yes: Boolean) = rec { a ->
        if (yes) a.shareYes++ else a.shareNo++
        persist(force = true)
    }

    /**
     * App-reported (SPEC 6.3): the learner recited ayahs [ayahFrom]..[ayahTo] of [surah] in a take the SDK did not
     * place (SDK 4.0: the app's fallback count, `app_ayahs` and `app_surah_ayahs`, always listed in `reported`). The
     * caller has validated the range. A take of the Client goes through [recordTake], which decides the source.
     */
    fun recited(surah: Int, ayahFrom: Int, ayahTo: Int) = rec { a ->
        if (surah !in 1..114 || ayahFrom < 1 || ayahTo < ayahFrom) return@rec
        val n = ayahTo - ayahFrom + 1
        a.m40.appAyahs += n
        a.m40.appSurah[surah] += n
        persist(force = true)
    }


    /**
     * One step of the accelerator's promotion (R2, SPEC 6.1 `promotions`): an attempt that promoted it or stopped at
     * the Core's prepare (`compile`), the golden test or (SDK 4.0) the measure stage, with the reason, the prepare's
     * time and the speedup (CPU median chunk time / the accelerator's); or a take that went back to the CPU
     * (`failovers`, and `demoted` with reason `failover`: later takes run on the CPU). An attempt that stayed on the CPU
     * engine because the accelerator was slower counts under `reasons.slower_than_cpu`, and its two medians are listed
     * (`slower_than_cpu`, at most [Promo.MAX_SLOWER] an entry and day), as the Apple SDK sends them.
     */
    fun promotion(p: ai.quranlab.tajweedformer.core.PromotionInfo) = rec { a ->
        val c = a.promotion(PromoKey("npu", p.version, p.context, p.build))
        if (p.notNow != null) {
            // SDK 4.0.5: a prepare the device's lock or the app's leaving cut: `not_now` only, never an
            // attempt, a failure or a reason
            if (p.notNow in Promo.NOT_NOW) inc(c.notNow, p.notNow)
        } else if (p.demoted) {
            // SDK 4.0.5: a live attempt's trouble took the promoted build back: no attempt, no failover
            c.demoted++
            inc(c.reasons, "failover")
        } else if (p.failover) {
            c.failovers++
            inc(c.causes, "exception")
            c.demoted++
            inc(c.reasons, "failover")
        } else {
            c.attempts++
            if (p.promoted) c.promoted++ else {
                p.failedAt?.takeIf { it in Promo.FAILED_AT }?.let { inc(c.failedAt, it) }
                // 21.2: `not_attested` goes out behind its switch; switched off the state is a `denylist` count
                val reason = if (p.reason == Promo.NOT_ATTESTED && !Promo.sendNotAttested) "denylist" else p.reason
                inc(c.reasons, reason?.takeIf { it in Promo.REASONS } ?: "other")
            }
            p.compileMs?.let { Hist.compile(c.compileMs, it) }
            val acc = p.acceleratorMs
            val cpu = p.cpuMs
            if (acc != null && cpu != null && acc > 0 && cpu > 0) {
                Hist.speedup(c.speedup, cpu / acc)
                if (p.reason == Promo.SLOWER_THAN_CPU && c.slower.size < Promo.MAX_SLOWER) c.slower.add(acc to cpu)
            }
        }
        persist(force = true)
    }

    /**
     * SDK 4.0.5: a take's live promotion tally ([ai.quranlab.tajweedformer.core.LiveDecide.addTally]) into
     * the day's `live` object of the key's `promotions` entry (backend `npu`, the model version, context and build).
     */
    fun liveTally(version: String, context: String, build: String, tally: Map<String, Any?>) = rec { a ->
        if (tally.isEmpty()) return@rec
        val c = a.promotion(PromoKey("npu", version, context, build))
        ai.quranlab.tajweedformer.core.LiveDecide.addTally(c.live, tally)
        persist(force = true)
    }

    // ---- 34.6: per `models` host (the model requests, through Endpoints.meter) ----

    override fun request(host: String, ttfbMs: Long?) = onHost(host, false) { c ->
        c.requests++
        ttfbMs?.let { c.ttfb[PerHostCounts.bucket(it.toDouble(), PerHostCounts.TTFB_MS)]++ }
    }

    override fun unreachable(host: String) = onHost(host, true) { it.unreachable++ }

    override fun transfer(host: String, bytes: Long, nanos: Long) = onHost(host, false) { c ->
        if (bytes <= 0) return@onHost
        c.bytes += bytes
        if (bytes >= PerHostCounts.MIN_TRANSFER) c.kbps[PerHostCounts.rateBucket(bytes, nanos)]++
    }

    override fun file(host: String) = onHost(host, true) { it.files++ }

    override fun hedged(host: String) = onHost(host, false) { it.hedged++ }

    override fun split(host: String, field: String, n: Long) = onHost(host, true) { c ->
        when (field) {
            "probes" -> c.probes++
            "would_probe" -> c.wouldProbe++
            "slow_switches" -> c.slowSwitches++
            // 35.7 item 3: the decide's bad_body is 34.9.1's class
            "bad_body" -> c.fail["bad_body"] = (c.fail["bad_body"] ?: 0) + 1
            "gain" -> if (n in 0 until c.gain.size) c.gain[n.toInt()]++
        }
    }

    override fun wasted(host: String, bytes: Long) = onHost(host, false) { c -> if (bytes > 0) c.wastedBytes += bytes }

    override fun arm(host: String, acted: Boolean, failed: Boolean) = onHost(host, true) { c ->
        (if (acted) c.armsActed else c.armsCount)[if (failed) 1 else 0]++
    }

    override fun fail(host: String, cls: String) = onHost(host, true) { c ->
        if (cls in FailClass.KEYS) c.fail[cls] = (c.fail[cls] ?: 0) + 1
    }

    override fun proto(host: String, version: String) = onHost(host, false) { c ->
        val i = FailClass.PROTO_KEYS.indexOf(version)
        if (i >= 0) c.proto[i]++
    }

    override fun move(from: String, to: String, why: String) {
        val t = to.lowercase(java.util.Locale.ROOT)
        if (!HostNames.allowed(t) || t == from.lowercase(java.util.Locale.ROOT)) return
        if (why !in FailClass.KEYS && why != "slow" && why != "hedge") return
        // 34.9.7 item 4: at most 32 distinct (from, to, why) a UTC day, across all of its sends
        onHost(from, true) { c ->
            val k = t to why
            val a = agg ?: return@onHost
            val dayKey = "$from|$t|$why"
            if (dayKey !in a.dayMoves && a.dayMoves.size >= PerHostCounts.MAX_MOVES) return@onHost
            a.dayMoves.add(dayKey)
            c.moves[k] = (c.moves[k] ?: 0) + 1
        }
    }

    override fun outcome(host: String, key: String, cls: String?) = onHost(host, true) { c ->
        if (key == "failed") {
            if (cls != null && cls in FailClass.KEYS) c.outcomeFailed[cls] = (c.outcomeFailed[cls] ?: 0) + 1
        } else if (key in OUTCOME_KEYS) {
            c.outcome[key] = (c.outcome[key] ?: 0) + 1
        }
    }

    // ---- 37 (SDK 4.0.5): the API requests per host and route, and the time to a ready model ----

    override fun api(host: String, route: String, r: ApiRequest) {
        val h = host.lowercase(java.util.Locale.ROOT)
        if (!HostNames.allowed(h) || route !in ApiRoutes.ALL) return
        rec { a ->
            val k = ApiEntry.key(h, route)
            // 37.4: at most 12 (host, route) pairs a UTC day; a request of a 13th is not counted
            val e = a.api[k] ?: if (k in a.dayApi || a.dayApi.size < ApiCounts.MAX_PAIRS) ApiEntry().also { a.api[k] = it; a.dayApi.add(k) } else null
            if (e != null) {
                e.add(r)
                persist(false)
            }
        }
    }

    override fun apiMove(from: String, route: String, to: String, why: String) {
        val f = from.lowercase(java.util.Locale.ROOT)
        val t = to.lowercase(java.util.Locale.ROOT)
        if (!HostNames.allowed(f) || !HostNames.allowed(t) || f == t || route !in ApiRoutes.ALL || why !in FailClass.KEYS) return
        rec { a ->
            val k = ApiEntry.key(f, route)
            val e = a.api[k] ?: return@rec
            // 37.4: at most 4 distinct (to, why) per entry a UTC day; a 5th is not counted (its request still is)
            val pairs = a.dayApiMoves.getOrPut(k) { LinkedHashSet() }
            val m = "$t $why"
            if (m !in pairs && pairs.size >= ApiCounts.MAX_MOVES) return@rec
            pairs.add(m)
            e.moves[t to why] = (e.moves[t to why] ?: 0) + 1
            persist(false)
        }
    }

    override fun ready(first: Boolean, seconds: Double?) = rec { a ->
        (a.ready ?: ReadyCounts().also { a.ready = it }).add(first, seconds)
        persist(force = true)
    }

    /** Tests (`steering_40.json` `hosts_send`): [add] (a vector's counts: 34.6's fields, `fail`, `proto`) into today's
     *  counts of [host], as the requests would have counted them. */
    internal fun addForTest(host: String, add: Map<*, *>) = onHost(host, true) { c ->
        fun n(k: String) = (add[k] as? Number)?.toLong() ?: 0L
        c.files += n("files").toInt(); c.bytes += n("bytes"); c.requests += n("requests").toInt(); c.unreachable += n("unreachable").toInt()
        c.hedged += n("hedged").toInt(); c.slowSwitches += n("slow_switches").toInt()
        (add["ttfb_ms"] as? List<*>)?.forEachIndexed { i, v -> if (i < c.ttfb.size) c.ttfb[i] += (v as Number).toInt() }
        (add["kbps"] as? List<*>)?.forEachIndexed { i, v -> if (i < c.kbps.size) c.kbps[i] += (v as Number).toInt() }
        (add["fail"] as? Map<*, *>)?.forEach { (k, v) -> c.fail[k as String] = (c.fail[k] ?: 0) + (v as Number).toInt() }
        (add["proto"] as? Map<*, *>)?.forEach { (k, v) -> val i = FailClass.PROTO_KEYS.indexOf(k as? String); if (i >= 0) c.proto[i] += (v as Number).toInt() }
    }

    /**
     * Contract 34.9.2 (SDK 4.0.4's, in Android from 4.0.5): the send after a download. Today's host counts not yet sealed
     * are sealed alone into a delta of their own (the v2 head, `cohorts: []`, a fresh `report_id`, `hosts`), at most
     * [PerHostCounts.dlSends] a UTC day; earlier days close as their deltas first. Returns whether a body was sealed:
     * nothing when nothing was counted since the last seal (34.9.2 item 4), after the day's fourth (34.9.3 item 5), or
     * with telemetry off.
     */
    fun sealHosts(ctx: TelemetryContext): Boolean {
        if (!enabled || !PerHostCounts.send || detached) return false
        return try {
            synchronized(lock) {
                val today = Day.of(clock())
                if (day != today) {
                    persistNow()
                    day = today
                    agg = load(today) ?: DayAggregate()
                }
                // a delta never spans midnight (34.9.3 item 4): the days before close as their own deltas first
                for (d in dayFiles()) if (d < today) sealDay(d, ctx)
                val a = agg!!
                val live = a.hosts.filterValues { !it.isBlank }
                if (live.isEmpty() || a.dlSends >= PerHostCounts.dlSends) return@synchronized false
                val id = newReportId()
                val body = TelemetryPayload.hostsOnly(today, a, ctx, id) ?: return@synchronized false
                writeSealed(today, id, body)
                // the sealed counts start again from zero; the day keeps its hosts, the ones sealed, and its sends
                a.sealedHosts.addAll(a.hosts.keys.take(PerHostCounts.MAX_HOSTS))
                a.hosts.clear()
                a.dlSends++
                dirty = true
                persistNow()
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /** [body] on today's counts of [host]: a name of the allow-list only, and at most [PerHostCounts.MAX_HOSTS] a day. */
    private fun onHost(host: String, force: Boolean, body: (HostCounts) -> Unit) {
        val h = host.lowercase(java.util.Locale.ROOT)
        if (!HostNames.allowed(h)) return
        rec { a ->
            val c = a.hosts[h] ?: if (h in a.dayHosts || a.dayHosts.size < PerHostCounts.MAX_HOSTS) {
                HostCounts().also { a.hosts[h] = it; a.dayHosts.add(h) }
            } else null
            if (c != null) {
                body(c)
                dirty = true
                persist(force)
            }
        }
    }

    /** A lease refresh ended (17.8 `lease`): null ok, else its failure's kind. */
    fun lease(failed: String?) = rec { a ->
        if (!metric("health")) return@rec
        a.m40.lease(failed)
        persist(force = true)
    }

    /** The session's ayahs counted so far (17.8 repeats, 17.9 first and repeat): kept for the Client's life only. */
    private val sessionAyahs = HashSet<Int>()

    /**
     * One finished take, counted once by its source (SPEC 17.1's precedence, 17.6): the detector's range when it found
     * one (`ayahs`, `surah_ayahs`, `juz_ayahs`, `repeat_ayahs`, and from SDK 4.1.0 `ayah_counts`), else the app's
     * report (`app_ayahs`, `app_surah_ayahs`), else nothing; and the app's judgement (17.9) paired with the measured
     * ayahs where there are, else with the app's. The count joins the take's own UTC day, and a take id counted before
     * counts nothing. Returns false when nothing could be written (the take stays to be counted).
     *
     * SDK 4.1.0 (ANALYTICS_40 22.7.2): the measured range adds 1 to each of its ayahs in `ayah_counts`,
     * in the same step, day and take-id check as `ayahs`, ties or not (only the juz and the repeats leave a tie out). A
     * range outside the ayah table (the Core never gives one) counts as nothing found (22.7.2 item 4), for `ayahs` too.
     */
    fun recordTake(t: TakeRecord): Boolean {
        var ok = false
        recDay(Day.of(t.day * 86_400_000L)) { a ->
            if (t.id in a.m40.recitedIds) { ok = true; return@recDay }
            val r = t.report
            val measured = t.found == true && Quran.inTable(t.surah, t.first, t.last)
            if (measured) {
                val n = t.last - t.first + 1
                a.ayahs += n
                a.coverage[t.surah] += n
                for (ay in t.first..t.last) a.ayahCounts.merge(t.surah * 1000 + ay, 1, Int::plus)
                // a take counted through a refrain tie (R5 `ties`): its copies elsewhere are not known here, so it counts
                // toward no juz (17.8: only when every copy lies in that juz) and no repeat (17.8: not through a tie)
                for (ay in t.first..t.last) {
                    if (t.ties == 0 && metric("juz")) a.m40.juz[Juz.of(t.surah, ay)]++
                    if (!sessionAyahs.add(t.surah * 1000 + ay) && t.ties == 0 && metric("repeats")) a.m40.repeatAyahs++
                }
                if (metric("health")) {
                    a.m40.recitedTake("measured")
                    if (t.context) a.m40.recitedTake("context")
                }
            } else if (r != null) {
                a.m40.appAyahs += r.ayahs
                a.m40.appSurah[r.surah] += r.ayahs
                if (metric("health")) a.m40.recitedTake("app")
            } else if (metric("health")) {
                a.m40.recitedTake("none")
            }
            if (t.recovered && metric("health")) a.m40.recitedTake("recovered")
            if (r != null && (r.outcome != null || r.perAyah.isNotEmpty()) && metric("judged")) judge(a, t, r, measured)
            a.m40.recitedIds.add(t.id)
            persistDay(a)
            ok = true
        }
        return ok
    }

    /** 17.9: each judged ayah once, the rules into `rule_checks` and `rule_flags`. */
    private fun judge(a: DayAggregate, t: TakeRecord, r: RecitedReport, measured: Boolean) {
        val (surah, ayahs) = if (measured) t.surah to (t.first..t.last) else r.surah to (r.ayahFrom..r.ayahTo)
        val tenure = learnerDays.tenureDays(t.day)?.let { Measured40.tenureBucket(it) }
        var judged = 0
        var correct = 0
        for (ay in ayahs) {
            val o = (if (!measured || surah == r.surah) r.perAyah[ay] else null) ?: r.outcome ?: continue
            val first = sessionAyahs.add(-(surah * 1000 + ay))
            a.m40.judge(surah, o, first, measured, tenure)
            judged++
            if (o.correct) correct++
            if (!o.correct) for (rule in o.rules) {
                if (rule !in a.dayRules && a.dayRules.size >= MAX_RULES) continue
                a.dayRules.add(rule)
                a.ruleChecks[rule] = (a.ruleChecks[rule] ?: 0) + 1
                a.ruleFlags[rule] = (a.ruleFlags[rule] ?: 0) + 1
            }
        }
        // perAyah entries the measured range does not hold
        if (measured) a.m40.unpaired(r.perAyah.keys.count { it !in ayahs || surah != r.surah })
        learnerDays.judged(t.day, judged, correct)
        if (a.m40.trend == null) learnerDays.trendDue(t.day)?.let { a.m40.trend = it }
        learnerDays.save()
    }

    /** Journal entries dropped (17.6 `recited_takes.dropped`): a corrupt or too old journal. */
    fun recitedDropped(n: Int) = rec { a ->
        if (n > 0 && metric("health")) repeat(n) { a.m40.recitedTake("dropped") }
        persist(force = true)
    }

    /**
     * App-reported (SPEC 6.3): the app's own judge checked [checked] places for [rule] and flagged [flagged] of them.
     * The caller has validated the input. A call with nothing checked counts nothing and takes no place among the
     * day's rules. At most [MAX_RULES] distinct rules a UTC day (kept with the day, across its deltas): a later one
     * is dropped (returns false). The rule `word` also counts `words`.
     */
    fun checks(rule: String, checked: Int, flagged: Int): Boolean {
        var kept = false
        rec { a ->
            if (!RULE_KEY.matches(rule) || checked <= 0 || flagged < 0 || flagged > checked) return@rec
            if (rule !in a.dayRules && a.dayRules.size >= MAX_RULES) return@rec
            a.dayRules.add(rule)
            a.ruleChecks[rule] = (a.ruleChecks[rule] ?: 0) + checked
            if (flagged > 0) a.ruleFlags[rule] = (a.ruleFlags[rule] ?: 0) + flagged
            if (rule == "word") a.words += checked
            kept = true
            persist(force = true)
        }
        return kept
    }




    private fun inc(h: MutableMap<String, Int>, k: String) { h[k] = (h[k] ?: 0) + 1 }

    fun thermal(throttled: Boolean) = rec { a ->
        val c = a.cohort(session ?: return@rec)
        c.thermalTransitions++
        if (throttled) sessionThrottled = true
    }

    fun sessionEnd(e: TajweedObserver.SessionEnd) = rec { a ->
        val k = session ?: return@rec
        if (e.withoutAudio) {
            // a take without audio is not a session (SPEC 6.1, contract 1.13.0): no `sessions`, no `aborted`, no
            // `minutes`, and what its chunks added (an engine gives a last chunk also for a take that got no sample:
            // `chunks`, the latency, the cold start, the margins) is taken back. The cohort its start made, when nothing
            // else is counted in it, goes again; the launch's cold start is still to be measured
            a.cohorts[k]?.let { c ->
                c.takeBack(added)
                if (c.isBlank()) a.cohorts.remove(k)
            }
            if (added.coldStart.isNotEmpty()) coldStartPending = true
            added = Cohort()
            session = null
            return@rec
        }
        val c = a.cohort(k)
        c.sessions++
        c.minutes += e.audioSeconds / 60
        if (!e.completed) c.aborted++
        // SDK 4.0 (17.8): a closed session by its seconds of audio (`session_s`; a Session of this SDK is one take,
        // finished or not), and the day's learner facts at its first take with audio (an active day)
        val now = clock()
        if (metric("lengths")) a.m40.sessionLength(e.audioSeconds)
        if (metric("learner") && !a.m40.learnerDone) {
            val (l, gap, streak) = learnerDays.activate(now / 86_400_000L, LearnerDays.localDay(now, zone))
            a.m40.learner = l
            a.m40.learnerGap = gap
            a.m40.streak = streak
            a.m40.learnerDone = true
            // the day's facts are in the aggregate first; then the learner's days
            persistNow()
            learnerDays.save()
        }
        if (sessionThrottled) c.throttledSessions++
        // SPEC 6.2: what the SDK measured of the take, from the model's own outputs. Only a take that ended with its
        // Heads counts: a cancelled or failed one adds nothing here, so takes = sessions - aborted.
        if (e.completed) {
            c.takes++
            c.audioMs += e.audioMs
            c.speechMs += 40L * e.speechFrames
            c.silenceMs += 40L * e.silenceFrames
            c.computeUs += e.computeUs
            for ((h, n) in e.tokens) if (n > 0) c.tokens[h] = (c.tokens[h] ?: 0) + n
            // SDK 4.0 (17.8): the finished take's length and its speech by the learner's local hour
            if (metric("lengths")) a.m40.takeLength(e.audioMs / 1000.0)
            if (metric("hours")) a.m40.hourSpeechMs[LearnerDays.localHour(now, zone)] += 40L * e.speechFrames
        }
        session = null
        persist(force = true)
    }

    /**
     * Runs [body] on today's sums, under the lock. Telemetry never disturbs recognition: whatever it throws is dropped.
     *
     * A plain function, never `inline`: the copy Kotlin keeps of an inline function's own body puts a call between the
     * end of the lock's catch-all range and its `monitorexit`, inside this `try`. Android's verifier rejects a class
     * with such a method (`VerifyError: ... expected to be within a catch-all for an instruction where a monitor is
     * held`), and the app dies when the Client is made. SDK 2.0.0 to 2.0.2 shipped it. scripts/check_monitor_handlers.py
     * fails the build on any method of that shape.
     */
    private fun rec(body: (DayAggregate) -> Unit) {
        if (!enabled) return
        try {
            synchronized(lock) {
                val today = Day.of(clock())
                if (day != today) {
                    persistNow()
                    day = today
                    agg = load(today) ?: DayAggregate()
                }
                body(agg!!)
                dirty = true
            }
        } catch (_: Exception) {
            // telemetry never disturbs recognition
        }
    }

    /** [body] on [d]'s sums (today's, or another day's file), under the lock; the caller persists ([persistDay]). */
    private fun recDay(d: String, body: (DayAggregate) -> Unit) {
        if (!enabled) return
        try {
            synchronized(lock) {
                val today = Day.of(clock())
                if (day != today) {
                    persistNow()
                    day = today
                    agg = load(today) ?: DayAggregate()
                }
                if (d == day) {
                    body(agg!!)
                    dirty = true
                } else {
                    // a take of another day (a take over midnight, or one finalised after a restart): that day's file
                    if (age(d) > 7 || age(d) < -1) return
                    val other = load(d) ?: DayAggregate()
                    otherDay = d to other
                    try { body(other) } finally { otherDay = null }
                }
            }
        } catch (_: Exception) {
        }
    }

    private var otherDay: Pair<String, DayAggregate>? = null

    /** Writes [a] now: today's aggregate, or the other day's [recDay] is running on. */
    private fun persistDay(a: DayAggregate) {
        val o = otherDay
        if (o != null && o.second === a) write(o.first, a) else { dirty = true; persistNow() }
    }

    private fun write(d: String, a: DayAggregate) {
        if (detached) return
        dir.mkdirs()
        val tmp = File(dir, "$d.json.tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(Json.write(a.toStore()).toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        val f = File(dir, "$d.json")
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun persist(force: Boolean) {
        val now = clock()
        if (force || now - lastWrite > 30_000) persistNow()
    }

    /** A Client replaced by another writes its counts once and never again ([detach]). */
    @Volatile private var detached = false

    fun detach() = synchronized(lock) { detached = true }

    private fun persistNow() {
        if (detached) return
        val d = day ?: return
        val a = agg ?: return
        if (!dirty) return
        try {
            write(d, a)
            lastWrite = clock()
            dirty = false
        } catch (_: Exception) {
        }
    }

    /** Writes today's aggregate now (the app goes to the background). */
    fun flushToDisk() = synchronized(lock) { persistNow() }

    /** Today's counts as the body a send point would make of them, without sealing anything (the vector tests read it). */
    @Suppress("UNCHECKED_CAST")
    fun peek(ctx: TelemetryContext): Map<String, Any?>? = synchronized(lock) {
        // today's counts: in memory, or on disk when this process has counted nothing yet (a new process)
        val d = day ?: Day.of(clock())
        val a = (if (d == day) agg else load(d)) ?: return null
        TelemetryPayload.build(d, a, ctx, "0".repeat(32), metric)?.let { Json.parse(String(it, Charsets.UTF_8)) as Map<String, Any?> }
    }

    private fun load(d: String): DayAggregate? = try {
        DayAggregate.fromStore(Json.parse(File(dir, "$d.json").readText()))
    } catch (_: Exception) {
        null
    }

    // ---- sealing and sending ----

    private fun age(d: String): Long = try { Day.between(d, Day.of(clock())) } catch (_: Exception) { 99L }

    /**
     * Days with counts not sealed yet, oldest first (today's included). A day kept only for what must not be counted
     * again on it (its counted takes, its learner facts, its rule names) has nothing to send and is not open.
     */
    fun openDays(): List<String> = synchronized(lock) {
        dayFiles().filter { d -> (if (d == day) agg else load(d))?.isEmpty() == false }
    }

    /** Every day on disk, oldest first; days older than 7 are deleted. */
    private fun dayFiles(): List<String> = synchronized(lock) {
        persistNow()
        val out = ArrayList<String>()
        for (f in dir.listFiles() ?: emptyArray()) {
            val m = DAY_FILE.matchEntire(f.name) ?: continue
            val d = m.groupValues[1]
            if (age(d) > 7) f.delete() else out.add(d)
        }
        out.sorted()
    }

    /**
     * A send point: every day's counts since the last seal become one sealed report each (the v2 body with a
     * fresh `report_id`), on disk before anything is sent; the counting starts again from zero. Returns the
     * number of reports sealed.
     */
    fun seal(ctx: TelemetryContext): Int {
        if (!enabled || detached) return 0
        return try {
            synchronized(lock) {
                var n = 0
                for (d in dayFiles()) if (sealDay(d, ctx)) n++
                n
            }
        } catch (_: Exception) {
            0
        }
    }

    /** One day's counts since the last seal become one sealed report (the caller holds the lock). */
    private fun sealDay(d: String, ctx: TelemetryContext): Boolean {
        val f = File(dir, "$d.json")
        val a = if (d == day) agg else load(d)
        // 37.4: a delta whose only content is the events route's own taken requests is not sealed:
        // today it waits, unsealed, for a delta with anything else (or a failure); a day that ends so drops them
        val idle = a?.idle() == true
        if (idle && d == day) return false
        val id = newReportId()
        val body = if (idle) null else a?.let { TelemetryPayload.build(d, it, ctx, id, metric) }
        if (body != null) {
            writeSealed(d, id, body)
            // 34.9.4: the hosts this body carries had their day's first entry sealed
            if (PerHostCounts.send && a != null) a.sealedHosts.addAll(a.hosts.keys.take(PerHostCounts.MAX_HOSTS))
            // 37.3 item 7, 37.5 item 6: the routes and the `ready` this body carries had their day's first entry sealed
            if (ApiCounts.send && a != null) {
                a.api.keys.forEach { k -> a.sealedRoutes.add(k.substringAfter(' ')) }
                if (a.ready?.isEmpty == false) a.readySealed = true
            }
        }
        // what must not be counted again on this day (the takes it counted, its learner facts) stays with it
        val carried = a?.let { old -> DayAggregate().also { n -> old.m40.carryInto(n.m40); n.dayRules.addAll(old.dayRules); old.carryHosts(n) } }
        if (carried != null && (carried.m40.recitedIds.isNotEmpty() || carried.m40.learnerDone || carried.dayRules.isNotEmpty() ||
                carried.dayHosts.isNotEmpty() || carried.downloads.isNotEmpty() || carried.promotions.isNotEmpty())) {
            write(d, carried)
        } else {
            f.delete()
        }
        if (d == day) {
            // the open session goes on counting into a fresh aggregate (its cold start still pending); the
            // day's rules stay with the day, across its deltas
            val pending = session?.let { agg?.cohorts?.get(it)?.coldStartPending } == true
            agg = carried ?: DayAggregate()
            if (pending) session?.let { agg!!.cohort(it).coldStartPending = true }
            dirty = false
        }
        return body != null
    }

    /** A sealed body, on disk before anything is sent (the caller holds the lock). */
    private fun writeSealed(d: String, id: String, body: ByteArray) {
        sealedDir.mkdirs()
        lastSeq = maxOf(clock(), lastSeq + 1)
        val name = "%s.%015d.%s.json".format(d, lastSeq, id)
        val tmp = File(sealedDir, "$name.tmp")
        tmp.writeBytes(body)
        val out = File(sealedDir, name)
        if (!tmp.renameTo(out)) { out.delete(); if (!tmp.renameTo(out)) throw java.io.IOException("cannot write $name") }
    }

    /** Sealed reports not yet accepted, oldest first; unsent ones older than 7 days are deleted. */
    fun pendingReports(): List<File> = synchronized(lock) {
        val out = ArrayList<File>()
        for (f in sealedDir.listFiles() ?: emptyArray()) {
            val m = REPORT_FILE.matchEntire(f.name) ?: continue
            if (age(m.groupValues[1]) > 7) {
                if (f.delete()) try { expired() } catch (_: Exception) {}
            } else out.add(f)
        }
        out.sortedBy { it.name }
    }

    /** A report was accepted (202) or refused for good (400, 413): it is never sent again. */
    fun dropReport(f: File) = synchronized(lock) { f.delete() }

    private fun dropAll() = synchronized(lock) {
        dir.listFiles()?.forEach { it.deleteRecursively() }
        agg = DayAggregate()
        dirty = false
    }

    companion object {
        /** A send point while the app is in use: every 15 minutes (Quran Lab's choice for 2.0.1). */
        const val SEND_INTERVAL_MS = 15 * 60_000L
        /** `rule_checks` / `rule_flags` keys: the server's pattern, at most 32 of them. */
        val RULE_KEY = Regex("^[a-z][a-z0-9_]{0,23}$")
        const val MAX_RULES = 32
        private val DAY_FILE = Regex("^(\\d{4}-\\d{2}-\\d{2})\\.json$")
        private val REPORT_FILE = Regex("^(\\d{4}-\\d{2}-\\d{2})\\.(\\d+)\\.([0-9a-f]{32})\\.json$")
        private val random = java.security.SecureRandom()

        /** 16 random bytes, 32 lower-case hex: drawn per report, never per install or user. */
        fun newReportId(): String {
            val b = ByteArray(16)
            random.nextBytes(b)
            return b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        /** 34.9.7: the outcome keys other than `failed` (which is by class). */
        val OUTCOME_KEYS = setOf("moved", "cancelled", "paused", "ready", "not_ready")

        val FALLBACKS = TajweedObserver.FallbackReason.values().map { it.key }
        /** The head names a cohort's `tokens` may carry (the CTC heads). */
        val TOKEN_HEADS = ai.quranlab.tajweedformer.HeadId.CTC_HEADS.map { it.key }
    }
}

/** What the payload says about the install, besides the day's sums. */
internal data class TelemetryContext(val app: AppIdentity, val device: DeviceProfile, val product: String = "android")

/** One cohort: a model version ([revision], the wire's name) and build, a context, a backend. */
internal data class CohortKey(val revision: String, val context: String, val backend: String, val build: String = "")

internal data class DownloadKey(val revision: String, val profile: String, val build: String = "")

internal data class PromoKey(val backend: String, val revision: String, val context: String, val build: String = "")

/** One `promotions` entry's counts. */
internal class PromoCounts {
    var attempts = 0
    var promoted = 0
    val failedAt = LinkedHashMap<String, Int>()
    val reasons = LinkedHashMap<String, Int>()
    val compileMs = LinkedHashMap<String, Int>()
    val speedup = LinkedHashMap<String, Int>()
    var failovers = 0
    /** Promoted builds taken back to the CPU after an in-session failure. */
    var demoted = 0
    /** Blank suspicions the CPU confirmed as correct (no failover). */
    var blankConfirmedOk = 0
    val causes = LinkedHashMap<String, Int>()
    val stall = LinkedHashMap<String, Int>()
    /** SDK 4.0: the attempts that stayed on the CPU engine, the accelerator slower: (accelerator, CPU) median chunk ms. */
    val slower = ArrayList<Pair<Double, Double>>()
    /** SDK 4.0.5: the day's `live` object (attempts, the outcomes, held, latency_ms, seconds_after_swap). */
    val live = LinkedHashMap<String, Any?>()
    /** SDK 4.0.5: the prepares the device's lock or the app's leaving cut, by why ([Promo.NOT_NOW]). */
    val notNow = LinkedHashMap<String, Int>()

    /** Some `not_now` count is not 0. */
    val hasNotNow: Boolean get() = notNow.values.any { it > 0 }

    /** An entry the body carries something of: any count but `not_now`, or `not_now` while it is sent ([Promo.notNowOnWire]). */
    val sendable: Boolean
        get() = attempts != 0 || promoted != 0 || failovers != 0 || demoted != 0 || blankConfirmedOk != 0 || slower.isNotEmpty() ||
            live.isNotEmpty() || listOf(failedAt, reasons, compileMs, speedup, causes, stall).any { h -> h.values.any { it != 0 } } ||
            (hasNotNow && Promo.notNowOnWire)

    /** How busy the entry is, for the body's 8 (`not_now` while it is sent). */
    val busy: Int get() = attempts + failovers + blankConfirmedOk + (if (Promo.notNowOnWire) notNow.values.sum() else 0)
}

/** The `promotions` entry's closed key sets. */
internal object Promo {
    const val MAX = 8
    val FAILED_AT = listOf("download", "compile", "warmup", "golden")
    /** The 19 reasons in the server's order: the 14 of section 6, then the five of ACCEL_40 21.2 (`interrupted` is
     *  Apple's; Android never counts it). */
    val REASONS = listOf("network", "storage", "verify", "compile_error", "compile_timeout", "load_error", "crash", "hang", "non_finite",
        "golden_mismatch", "cpu_mismatch", "failover", "denylist", "other", "slower_than_cpu", "firmware", "dispatch", "interrupted",
        "not_attested")

    /** SDK 4.0: the accelerator passed the golden test and was slower than the CPU engine (the Apple SDK's name). */
    const val SLOWER_THAN_CPU = "slower_than_cpu"

    /** SDK 4.0.5 (21.2, 21.6): the lease in force allows no accelerator program (an install that is not attested). */
    const val NOT_ATTESTED = "not_attested"

    /**
     * The switch of [NOT_ATTESTED] on the wire: on since the server takes it. Off, the same
     * state is counted as `denylist`, as 4.0.2 to 4.0.4 counted it.
     */
    @Volatile @JvmField var sendNotAttested: Boolean = true

    /**
     * SDK 4.0.5: a promotions entry's `live` goes out only from an SDK of 4.0.5 or later; the
     * server refuses the whole delta that carries it from an earlier version.
     * The day file keeps it in any case. Tests set it.
     */
    @Volatile @JvmField var sendLive: Boolean =
        ai.quranlab.tajweedformer.ModelManifest.versionAtLeast(ai.quranlab.tajweedformer.SdkInfo.VERSION, "4.0.5")

    /** The fields that name an entry: one with nothing else (a `live` object held back by [sendLive]) is not sent. */
    val IDENTITY = setOf("backend", "revision", "build", "context")

    /** SDK 4.0.5: `not_now`'s keys, in the order of the server's `p2` doubles 15 and 16 (append only). */
    val NOT_NOW = ai.quranlab.tajweedformer.core.NotNowWatch.WHY

    /** 21.7 item 5: the server takes `not_now` in bodies of SDK 4.0.5 and later only (an earlier version's body with it
     *  is refused whole, 400 `body.promotions[<i>].not_now: from SDK 4.0.5`). */
    const val NOT_NOW_FROM = "4.0.5"

    /**
     * 21.7 item 7: the switch of `not_now` on the wire: on since the server takes it. Off: the
     * cuts are counted and kept with the day, never sent (held across send points until it is on). Tests set it.
     */
    @Volatile @JvmField var sendNotNow: Boolean = true

    /** `not_now` goes on the wire: [sendNotNow] on, in a body of [NOT_NOW_FROM] or later ([TelemetryPayload.sdkVersion]). */
    val notNowOnWire: Boolean
        get() = sendNotNow && ai.quranlab.tajweedformer.ModelManifest.versionAtLeast(TelemetryPayload.sdkVersion, NOT_NOW_FROM)

    /** The `slower_than_cpu` list's length at most, an entry and day. */
    const val MAX_SLOWER = 8

    /** A median as the list carries it: ms to 0.1, 0 to 600,000. */
    private fun ms(x: Double): Double = Math.round(x.coerceIn(0.0, 600_000.0) * 10) / 10.0
    val CAUSES = listOf("exception", "non_finite", "out_of_range", "blank", "deadline")

    /** The entry as the payload has it (and as the day file keeps it): zero counts and empty objects left out. */
    fun json(k: PromoKey, c: PromoCounts, store: Boolean = false): Map<String, Any?> {
        fun cap(n: Int) = n.coerceIn(0, 10_000_000)
        fun hist(h: Map<String, Int>, names: List<String>): Map<String, Int>? =
            names.filter { (h[it] ?: 0) > 0 }.associateWith { cap(h[it]!!) }.takeIf { it.isNotEmpty() }
        val o = LinkedHashMap<String, Any?>()
        o["backend"] = k.backend
        o["revision"] = k.revision
        if (k.build.isNotEmpty()) o["build"] = k.build
        o["context"] = k.context
        if (c.attempts > 0 || store) o["attempts"] = cap(c.attempts)
        if (c.promoted > 0 || store) o["promoted"] = cap(c.promoted)
        hist(c.failedAt, FAILED_AT)?.let { o["failed_at"] = it }
        hist(c.reasons, REASONS)?.let { o["reasons"] = it }
        hist(c.compileMs, Hist.COMPILE)?.let { o["compile_ms"] = it }
        hist(c.speedup, Hist.SPEEDUP)?.let { o["speedup"] = it }
        if (c.failovers > 0 || store) o["failovers"] = cap(c.failovers)
        hist(c.causes, CAUSES)?.let { o["failover_causes"] = it }
        hist(c.stall, Hist.STALL)?.let { o["failover_stall_ms"] = it }
        if (c.demoted > 0 || store) o["demoted"] = cap(c.demoted)
        if (c.blankConfirmedOk > 0 || store) o["blank_confirmed_ok"] = cap(c.blankConfirmedOk)
        if (c.slower.isNotEmpty()) o["slower_than_cpu"] = c.slower.take(MAX_SLOWER).map { (a, p) ->
            linkedMapOf("accelerator_ms" to ms(a), "cpu_ms" to ms(p))
        }
        // SDK 4.0.5: only an object the server takes (a refused one would lose the whole delta)
        if (c.live.isNotEmpty() && (store || (sendLive && ai.quranlab.tajweedformer.core.LiveDecide.liveProblem(c.live) == null))) o["live"] = liveCopy(c.live)
        // SDK 4.0.5: `locked` then `background`, each left out when 0, the object when both are; on the
        // wire only from a 4.0.5 body with the switch on, kept in the day file in any case
        if (store || notNowOnWire) hist(c.notNow, NOT_NOW)?.let { o["not_now"] = it }
        return o
    }

    /** The `live` object with its counts as whole numbers and its two maps copied (the day file reads every number as a
     *  Double). */
    @Suppress("UNCHECKED_CAST")
    fun liveCopy(l: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val o = LinkedHashMap<String, Any?>()
        for ((k, v) in l) o[k] = when {
            k == "seconds_after_swap" -> (v as? Number)?.toDouble()
            v is Map<*, *> -> LinkedHashMap<String, Any?>().also { m -> for ((x, y) in v) m[x as String] = (y as? Number)?.toLong() }
            else -> (v as? Number)?.toLong()
        }
        return o
    }

    @Suppress("UNCHECKED_CAST")
    fun fromJson(o: Map<String, Any?>): Pair<PromoKey, PromoCounts> {
        val c = PromoCounts()
        fun n(v: Any?) = (v as? Double)?.toInt() ?: 0
        fun h(key: String, dst: MutableMap<String, Int>) { (o[key] as? Map<String, Any?>)?.forEach { (b, v) -> dst[b] = n(v) } }
        c.attempts = n(o["attempts"]); c.promoted = n(o["promoted"]); c.failovers = n(o["failovers"]); c.demoted = n(o["demoted"])
        c.blankConfirmedOk = n(o["blank_confirmed_ok"])
        h("failed_at", c.failedAt); h("reasons", c.reasons); h("compile_ms", c.compileMs); h("speedup", c.speedup)
        h("failover_causes", c.causes); h("failover_stall_ms", c.stall)
        (o["live"] as? Map<String, Any?>)?.let { c.live.putAll(liveCopy(it)) }
        h("not_now", c.notNow)
        (o["slower_than_cpu"] as? List<*>)?.forEach { x ->
            val m = x as? Map<*, *> ?: return@forEach
            val a = (m["accelerator_ms"] as? Double) ?: return@forEach
            val p = (m["cpu_ms"] as? Double) ?: return@forEach
            if (c.slower.size < MAX_SLOWER) c.slower.add(a to p)
        }
        return PromoKey(o["backend"] as String, o["revision"] as String, o["context"] as String, o["build"] as? String ?: "") to c
    }
}

internal class DownloadCounts(var bytes: Long = 0, var success: Int = 0, var failed: Int = 0, var resumed: Int = 0,
                              /** Contract 24.8: the failed downloads by their telemetry reason (`network`, `http`, `hash_mismatch`,
                               *  `signature`, `storage`, `other`). */
                              val reasons: MutableMap<String, Int> = LinkedHashMap()) {
    // SDK 4.0.5: continuity, sent while [onWire], each left out when 0
    /** `resumed_kb`: kB (1000 bytes, each download's own floored) of kept bytes the downloads used. */
    var resumedKb = 0L
    /** `resume_ms`: the start's resumes (one per process) by their time from the Client's creation to the first byte, in
     *  the 9 counts of [RESUME_MS_BOUNDS]. */
    val resumeMs = IntArray(RESUME_MS_BOUNDS.size + 1)
    /** `continued`: downloads that went on after a break, by who carried them ([CONTINUED]). */
    val continued = LinkedHashMap<String, Int>()
    /** `handed`: downloads the platform's work carried while the app was away. */
    var handed = 0
    /** `restarted`: files that started over, by [RESTART_WHY]. */
    val restarted = LinkedHashMap<String, Int>()

    fun copy(): DownloadCounts = DownloadCounts(bytes, success, failed, resumed, LinkedHashMap(reasons)).also { it.addContinuity(this) }

    fun add(o: DownloadCounts) {
        bytes += o.bytes; success += o.success; failed += o.failed; resumed += o.resumed
        for ((k, v) in o.reasons) reasons[k] = (reasons[k] ?: 0) + v
        addContinuity(o)
    }

    /** [o]'s continuity counts added to these. */
    fun addContinuity(o: DownloadCounts) {
        resumedKb += o.resumedKb
        for (i in resumeMs.indices) resumeMs[i] += o.resumeMs[i]
        for ((k, v) in o.continued) continued[k] = (continued[k] ?: 0) + v
        handed += o.handed
        for ((k, v) in o.restarted) restarted[k] = (restarted[k] ?: 0) + v
    }

    /**
     * One download's end counted: under `continued` only when it went on after a break, and then its kept kB; its time to
     * the first byte only with `continued.start` (so `resume_ms` never sums above it); keys of the server's lists only.
     */
    fun ended(e: TajweedObserver.DownloadEnded) {
        val who = e.continued?.takeIf { it in CONTINUED }
        if (who != null) {
            continued[who] = (continued[who] ?: 0) + 1
            resumedKb += maxOf(0L, e.resumedKb)
            if (who == DownloadCarrier.START) e.resumeMs?.let { resumeMs[resumeBucket(it)]++ }
        }
        if (e.handed) handed++
        for ((w, n) in e.restarted) if (w in RESTART_WHY && n > 0) restarted[w] = (restarted[w] ?: 0) + n
    }

    /** Some count of 38.8 is not 0. */
    val hasContinuity: Boolean
        get() = resumedKb > 0 || resumeMs.any { it > 0 } || continued.values.any { it > 0 } || handed > 0 || restarted.values.any { it > 0 }

    /** Some count of the fields every SDK sends is not 0 (bytes, success, failed, resumed, failure reasons). */
    val hasBase: Boolean get() = bytes != 0L || success != 0 || failed != 0 || resumed != 0 || reasons.values.any { it != 0 }

    /** An entry the body carries: its base counts, or its continuity while that is sent. */
    val sendable: Boolean get() = hasBase || (onWire && hasContinuity)

    /** The continuity counts alone (held across a send point while they are not sent, [onWire]). */
    fun continuityOnly(): DownloadCounts = DownloadCounts().also { it.addContinuity(this) }

    /**
     * The 38.8 fields into the entry [o] as the body sends them: each left out when 0, counts 0 to 10,000,000, and never a
     * body the server refuses: `resume_ms` 9 counts that sum to no more than `continued.start` (the largest buckets give
     * way), `continued` and `restarted` with their lists' keys only, `resumed_kb` only beside a `continued` count.
     */
    fun putContinuity(o: MutableMap<String, Any?>) {
        fun cap(n: Long) = n.coerceIn(0, COUNT_MAX)
        val cont = CONTINUED.mapNotNull { k -> cap((continued[k] ?: 0).toLong()).takeIf { it > 0 }?.let { k to it } }.toMap(LinkedHashMap())
        val kb = cap(resumedKb)
        if (kb > 0 && cont.isNotEmpty()) o["resumed_kb"] = kb
        val ms = LongArray(resumeMs.size) { cap(resumeMs[it].toLong()) }
        var over = ms.sum() - (cont[DownloadCarrier.START] ?: 0L)
        var i = ms.size - 1
        while (over > 0 && i >= 0) {
            val t = minOf(over, ms[i])
            ms[i] -= t
            over -= t
            i--
        }
        if (ms.any { it > 0 }) o["resume_ms"] = ms.toList()
        if (cont.isNotEmpty()) o["continued"] = cont
        cap(handed.toLong()).takeIf { it > 0 }?.let { o["handed"] = it }
        val rs = RESTART_WHY.mapNotNull { k -> cap((restarted[k] ?: 0).toLong()).takeIf { it > 0 }?.let { k to it } }.toMap(LinkedHashMap())
        if (rs.isNotEmpty()) o["restarted"] = rs
    }

    /** The 38.8 counts as the day file keeps them (the wire's names, all of them). */
    fun storeContinuity(o: MutableMap<String, Any?>) {
        o["resumed_kb"] = resumedKb
        o["resume_ms"] = resumeMs.toList()
        o["continued"] = LinkedHashMap(continued)
        o["handed"] = handed
        o["restarted"] = LinkedHashMap(restarted)
    }

    /** The 38.8 counts a day file keeps (a day of 4.0.4 has none); what is not a count of the lists' keys is read as 0. */
    fun loadContinuity(o: Map<*, *>) {
        fun count(v: Any?): Long = ((v as? Number)?.toDouble() ?: 0.0).let { if (it.isFinite()) it.toLong().coerceIn(0, Int.MAX_VALUE.toLong()) else 0L }
        resumedKb = count(o["resumed_kb"])
        (o["resume_ms"] as? List<*>)?.let { l -> for (i in resumeMs.indices) resumeMs[i] = count(l.getOrNull(i)).toInt() }
        (o["continued"] as? Map<*, *>)?.forEach { (k, v) -> (k as? String)?.takeIf { it in CONTINUED }?.let { w -> count(v).toInt().takeIf { it > 0 }?.let { continued[w] = it } } }
        handed = count(o["handed"]).toInt()
        (o["restarted"] as? Map<*, *>)?.forEach { (k, v) -> (k as? String)?.takeIf { it in RESTART_WHY }?.let { w -> count(v).toInt().takeIf { it > 0 }?.let { restarted[w] = it } } }
    }

    companion object {
        /** The names of 24.8, in the server's order. */
        val FAILURE_REASONS = listOf("network", "http", "hash_mismatch", "signature", "storage", "other")

        /** 38.8 `resume_ms`: the upper bounds (ms, exclusive) of its first 8 counts; the 9th is over the last. */
        val RESUME_MS_BOUNDS = listOf(250L, 500L, 1000L, 2000L, 5000L, 10000L, 30000L, 60000L)

        /** 38.8 `continued`'s keys, in the server's order. */
        val CONTINUED: List<String> = DownloadCarrier.KEYS

        /** 38.8 `restarted`'s keys (38.6's reasons), in the server's order. */
        val RESTART_WHY: List<String> = Restart.WHY

        /** PLATFORM_CLIENT 6: a count's bound. */
        const val COUNT_MAX = 10_000_000L

        /**
         * The switch of 38.8's five fields on the wire: on since the server takes
         * them. Off: counted and kept with the day, never sent (held across send points until it is on).
         */
        @Volatile @JvmField var sendContinuity: Boolean = true

        /** 38.9: the server takes the five fields in the bodies of SDK 4.0.5 and later only (an earlier version's body
         *  with one is refused whole). */
        const val FROM_SDK = "4.0.5"

        /** The fields go on the wire: [sendContinuity] on, in a body of [FROM_SDK] or later ([TelemetryPayload.sdkVersion]).
         *  Otherwise they are counted and held with the day, as with the switch off, until both hold. */
        val onWire: Boolean
            get() = sendContinuity && ai.quranlab.tajweedformer.ModelManifest.versionAtLeast(TelemetryPayload.sdkVersion, FROM_SDK)

        /** The `resume_ms` count of [ms]: under 250, 500, 1000, 2000, 5000, 10000, 30000, 60000 ms, and over. */
        fun resumeBucket(ms: Long): Int {
            for (i in RESUME_MS_BOUNDS.indices) if (ms < RESUME_MS_BOUNDS[i]) return i
            return RESUME_MS_BOUNDS.size
        }
    }
}

internal class Cohort {
    var sessions = 0
    var minutes = 0.0
    var chunks = 0
    var aborted = 0
    val fallbacks = LinkedHashMap<String, Int>()
    var selfTestPass = 0
    var selfTestFail = 0
    val latency = LinkedHashMap<String, Int>()
    val rtf = LinkedHashMap<String, Int>()
    val coldStart = LinkedHashMap<String, Int>()
    val modelLoad = LinkedHashMap<String, Int>()
    var thermalTransitions = 0
    var throttledSessions = 0
    val margin = LinkedHashMap<String, Int>()
    val confidence = LinkedHashMap<String, Int>()
    // SPEC 6.2 (SDK 3.0)
    var takes = 0
    var audioMs = 0L
    var speechMs = 0L
    var silenceMs = 0L
    var computeUs = 0L
    val tokens = LinkedHashMap<String, Int>()
    @Transient var coldStartPending = false

    /** What the chunks of a take added ([o]: its `chunks` and the figures of each chunk) is taken out again. */
    fun takeBack(o: Cohort) {
        chunks = maxOf(0, chunks - o.chunks)
        for ((dst, src) in listOf(latency to o.latency, rtf to o.rtf, coldStart to o.coldStart, margin to o.margin, confidence to o.confidence)) {
            for ((k, v) in src) {
                val left = (dst[k] ?: 0) - v
                if (left > 0) dst[k] = left else dst.remove(k)
            }
        }
    }

    /** Nothing is counted in it. */
    fun isBlank(): Boolean = sessions == 0 && minutes == 0.0 && chunks == 0 && aborted == 0 && fallbacks.isEmpty() &&
        selfTestPass == 0 && selfTestFail == 0 && latency.isEmpty() && rtf.isEmpty() && coldStart.isEmpty() && modelLoad.isEmpty() &&
        thermalTransitions == 0 && throttledSessions == 0 && margin.isEmpty() && confidence.isEmpty() && takes == 0 &&
        audioMs == 0L && speechMs == 0L && silenceMs == 0L && computeUs == 0L && tokens.isEmpty()

    fun merge(o: Cohort) {
        sessions += o.sessions; minutes += o.minutes; chunks += o.chunks; aborted += o.aborted
        selfTestPass += o.selfTestPass; selfTestFail += o.selfTestFail
        thermalTransitions += o.thermalTransitions; throttledSessions += o.throttledSessions
        takes += o.takes; audioMs += o.audioMs; speechMs += o.speechMs; silenceMs += o.silenceMs; computeUs += o.computeUs
        for ((dst, src) in listOf(fallbacks to o.fallbacks, latency to o.latency, rtf to o.rtf, coldStart to o.coldStart,
            modelLoad to o.modelLoad, margin to o.margin, confidence to o.confidence, tokens to o.tokens)) {
            for ((k, v) in src) dst[k] = (dst[k] ?: 0) + v
        }
    }
}

internal class DayAggregate {
    val cohorts = LinkedHashMap<CohortKey, Cohort>()
    val coverage = IntArray(115)
    val downloads = LinkedHashMap<DownloadKey, DownloadCounts>()
    var launches = 0
    var ayahs = 0
    var words = 0
    val ruleChecks = LinkedHashMap<String, Int>()
    val ruleFlags = LinkedHashMap<String, Int>()
    var shareAsked = 0
    var shareYes = 0
    var shareNo = 0
    val promotions = LinkedHashMap<PromoKey, PromoCounts>()
    /** The distinct rules the app reported today (at most [Telemetry.MAX_RULES]), kept across the day's deltas. */
    val dayRules = LinkedHashSet<String>()
    /** 34.6: the counts per `models` host since the last send point, in the order the hosts were first asked. */
    val hosts = LinkedHashMap<String, HostCounts>()
    /** 34.6: the hosts counted today (at most [PerHostCounts.MAX_HOSTS]), kept across the day's deltas. */
    val dayHosts = LinkedHashSet<String>()
    /** 34.9.4: the hosts whose entry the install sealed today (`day_first` 0 from then on), kept across the deltas. */
    val sealedHosts = LinkedHashSet<String>()
    /** 34.9.7 item 4: today's distinct (from, to, why), at most 32. */
    val dayMoves = LinkedHashSet<String>()
    /** 34.9.3 item 5: today's sends after a download. */
    var dlSends = 0
    /** 37.4: the API counts per (host, route) since the last send point (`host route`), in the order first counted. */
    val api = LinkedHashMap<String, ApiEntry>()
    /** 37.4: today's (host, route) pairs (at most 12) and each one's distinct (to, why) (at most 4), across the deltas. */
    val dayApi = LinkedHashSet<String>()
    val dayApiMoves = LinkedHashMap<String, LinkedHashSet<String>>()
    /** 37.3 item 7: the routes whose entry was sealed today (`day_first` 0 from then on). */
    val sealedRoutes = LinkedHashSet<String>()
    /** 37.5: the time to a ready model since the last send point, and whether today's first `ready` was sealed. */
    var ready: ReadyCounts? = null
    var readySealed = false
    /** SDK 4.0: [ayahs] and [coverage] are the MEASURED ayahs (17.1); the app's fallback and 17.8, 17.9 are here. */
    val m40 = Measured40()
    /** SDK 4.1.0 (22.7): how many measured takes of the delta held each ayah, by `surah * 1000 + ayah`; written with [ayahs]. */
    val ayahCounts = HashMap<Int, Int>()

    fun cohort(k: CohortKey): Cohort = cohorts.getOrPut(k) { Cohort() }

    fun promotion(k: PromoKey): PromoCounts = promotions.getOrPut(k) { PromoCounts() }

    /** Nothing to send (the day's rule names alone are not something to send, nor host counts that are not sent). */
    fun isEmpty(): Boolean = emptyBesideApi() && (!ApiCounts.send || (api.isEmpty() && ready?.isEmpty != false))

    /** Nothing of PLATFORM_CLIENT 6, no hosts: what is left is section 37's `api` and `ready`. */
    private fun emptyBesideApi(): Boolean = cohorts.isEmpty() && downloads.values.none { it.sendable } && coverage.all { it == 0 } && launches == 0 &&
        ayahs == 0 && words == 0 && ruleChecks.isEmpty() && shareAsked == 0 && shareYes == 0 && shareNo == 0 && promotions.values.none { it.sendable } &&
        m40.isEmpty() && (hosts.isEmpty() || !PerHostCounts.send)

    /**
     * 37.4: the delta's only content would be `api` entries of the `events` route, none with a
     * failure. Each send is itself an events request, counted in the next delta, so without this an idle install would
     * post at every send point, forever.
     */
    fun idle(): Boolean = ApiCounts.send && api.isNotEmpty() && ready?.isEmpty != false && emptyBesideApi() &&
        api.all { (k, e) -> k.substringAfter(' ') == "events" && e.fail.isEmpty() }

    /** At a send point: the day's hosts stay with the day (the cap of 8 is a day's); their counts too while they are not
     *  sent ([PerHostCounts.send] off), else they start again from zero like every count. */
    fun carryHosts(to: DayAggregate) {
        to.dayHosts.addAll(dayHosts)
        to.sealedHosts.addAll(sealedHosts)
        to.dayMoves.addAll(dayMoves)
        to.dlSends = dlSends
        if (!PerHostCounts.send) to.hosts.putAll(hosts)
        to.dayApi.addAll(dayApi)
        dayApiMoves.forEach { (k, v) -> to.dayApiMoves[k] = LinkedHashSet(v) }
        to.sealedRoutes.addAll(sealedRoutes)
        to.readySealed = readySealed
        // held (not sent): they stay to be sent once the switch is on
        if (!ApiCounts.send) {
            to.api.putAll(api)
            to.ready = ready
        }
        // 38.8 (SDK 4.0.5): a download's continuity counts too, under their entry's key
        if (!DownloadCounts.onWire) for ((k, d) in downloads) if (d.hasContinuity) to.downloads[k] = d.continuityOnly()
        // 21.7 item 7 (SDK 4.0.5): the cuts while `not_now` is not sent, under their entry's key
        if (!Promo.notNowOnWire) for ((k, c) in promotions) if (c.hasNotNow) to.promotion(k).notNow.putAll(c.notNow)
    }

    /** The on-disk form (the payload's fields plus the cohort keys). */
    fun toStore(): Map<String, Any?> = linkedMapOf(
        "cohorts" to cohorts.map { (k, c) -> TelemetryPayload.cohortJson(k, c, store = true) },
        "coverage" to coverage.withIndex().filter { it.value > 0 }.associate { it.index.toString() to it.value },
        "ayah_counts" to ayahCounts.entries.sortedBy { it.key }.associate { (k, n) -> "${k / 1000}:${k % 1000}" to n },
        "downloads" to downloads.map { (k, d) -> linkedMapOf<String, Any?>("revision" to k.revision, "build" to k.build, "profile" to k.profile, "bytes" to d.bytes,
            "success" to d.success, "failed" to d.failed, "resumed" to d.resumed, "failure_reasons" to d.reasons).also { d.storeContinuity(it) } },
        "launches" to launches, "ayahs" to ayahs, "words" to words, "rule_checks" to ruleChecks, "rule_flags" to ruleFlags,
        "share" to linkedMapOf("asked" to shareAsked, "yes" to shareYes, "no" to shareNo),
        "promotions" to promotions.map { (k, c) -> Promo.json(k, c, store = true) },
        "day_rules" to dayRules.toList(),
        "m40" to m40.toStore(),
        "hosts" to hosts.map { (h, c) -> c.toStore(h) },
        "day_hosts" to dayHosts.toList(),
        "sealed_hosts" to sealedHosts.toList(),
        "day_moves" to dayMoves.toList(),
        "dl_sends" to dlSends,
        "api" to api.map { (k, e) -> e.toStore(k) },
        "day_api" to dayApi.toList(),
        "day_api_moves" to dayApiMoves.mapValues { it.value.toList() },
        "sealed_routes" to sealedRoutes.toList(),
        "ready" to ready?.toStore(),
        "ready_sealed" to readySealed,
    )

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun fromStore(v: Any?): DayAggregate {
            val m = v as Map<String, Any?>
            val a = DayAggregate()
            for (x in m["cohorts"] as List<Any?>) {
                val o = x as Map<String, Any?>
                val k = CohortKey(o["revision"] as String, o["context"] as String, o["backend"] as String, o["build"] as? String ?: "")
                val c = a.cohort(k)
                fun i(key: String) = (o[key] as? Double)?.toInt() ?: 0
                fun h(key: String, dst: MutableMap<String, Int>) {
                    (o[key] as? Map<String, Any?>)?.forEach { (b, n) -> dst[b] = (n as Double).toInt() }
                }
                fun pair(key: String, a: String, b: String): Pair<Int, Int> {
                    val p = o[key] as? Map<String, Any?> ?: return 0 to 0
                    return ((p[a] as? Double)?.toInt() ?: 0) to ((p[b] as? Double)?.toInt() ?: 0)
                }
                c.sessions = i("sessions"); c.minutes = o["minutes"] as? Double ?: 0.0; c.chunks = i("chunks"); c.aborted = i("aborted")
                h("fallbacks", c.fallbacks)
                pair("self_test", "pass", "fail").let { c.selfTestPass = it.first; c.selfTestFail = it.second }
                h("latency_ms", c.latency); h("rtf", c.rtf); h("cold_start_ms", c.coldStart); h("model_load_ms", c.modelLoad)
                pair("thermal", "transitions", "throttled_sessions").let { c.thermalTransitions = it.first; c.throttledSessions = it.second }
                h("margin", c.margin); h("confidence", c.confidence)
                c.takes = i("takes"); h("tokens", c.tokens)
                fun l(key: String) = (o[key] as? Double)?.toLong() ?: 0L
                c.audioMs = l("audio_ms"); c.speechMs = l("speech_ms"); c.silenceMs = l("silence_ms"); c.computeUs = l("compute_us")
            }
            (m["coverage"] as? Map<String, Any?>)?.forEach { (s, n) -> s.toIntOrNull()?.takeIf { it in 1..114 }?.let { a.coverage[it] = (n as Double).toInt() } }
            // SDK 4.1.0 (22.7; a day stored before has none)
            (m["ayah_counts"] as? Map<String, Any?>)?.forEach { (k, n) ->
                val s = k.substringBefore(':').toIntOrNull() ?: return@forEach
                val ay = k.substringAfter(':').toIntOrNull() ?: return@forEach
                val c = (n as? Double)?.toInt() ?: 0
                if (c > 0 && Quran.inTable(s, ay, ay)) a.ayahCounts[s * 1000 + ay] = c
            }
            (m["downloads"] as? List<Any?>)?.forEach { x ->
                val o = x as Map<String, Any?>
                a.downloads[DownloadKey(o["revision"] as String, o["profile"] as String, o["build"] as? String ?: "")] = DownloadCounts(
                    (o["bytes"] as? Double)?.toLong() ?: 0, (o["success"] as? Double)?.toInt() ?: 0,
                    (o["failed"] as? Double)?.toInt() ?: 0, (o["resumed"] as? Double)?.toInt() ?: 0,
                    (o["failure_reasons"] as? Map<String, Any?>)?.entries?.mapNotNull { (k, v) -> (v as? Double)?.toInt()?.let { k to it } }
                        ?.toMap(LinkedHashMap()) ?: LinkedHashMap()).also { it.loadContinuity(o) }
            }
            fun n(v: Any?) = (v as? Double)?.toInt() ?: 0
            a.launches = n(m["launches"]); a.ayahs = n(m["ayahs"]); a.words = n(m["words"])
            (m["rule_checks"] as? Map<String, Any?>)?.forEach { (k, v) -> a.ruleChecks[k] = n(v) }
            (m["rule_flags"] as? Map<String, Any?>)?.forEach { (k, v) -> a.ruleFlags[k] = n(v) }
            (m["share"] as? Map<String, Any?>)?.let { sh -> a.shareAsked = n(sh["asked"]); a.shareYes = n(sh["yes"]); a.shareNo = n(sh["no"]) }
            (m["promotions"] as? List<Any?>)?.forEach { x -> val (k, c) = Promo.fromJson(x as Map<String, Any?>); a.promotions[k] = c }
            (m["day_rules"] as? List<Any?>)?.forEach { r -> (r as? String)?.let { a.dayRules.add(it) } }
            (m["m40"] as? Map<String, Any?>)?.let { a.m40.fromStore(it) }
            // 34.6 (SDK 4.0.2; a day of 4.0.1 has none)
            (m["hosts"] as? List<Any?>)?.forEach { x -> (x as? Map<*, *>)?.let { HostCounts.fromStore(it) }?.let { (h, c) -> a.hosts[h] = c } }
            (m["day_hosts"] as? List<Any?>)?.forEach { h -> (h as? String)?.let { a.dayHosts.add(it) } }
            a.dayHosts.addAll(a.hosts.keys)
            // 34.9 (SDK 4.0.5; a day stored before has none)
            (m["sealed_hosts"] as? List<Any?>)?.forEach { h -> (h as? String)?.let { a.sealedHosts.add(it) } }
            (m["day_moves"] as? List<Any?>)?.forEach { h -> (h as? String)?.let { a.dayMoves.add(it) } }
            a.dlSends = n(m["dl_sends"])
            // 37 (SDK 4.0.5)
            (m["api"] as? List<Any?>)?.forEach { x -> (x as? Map<*, *>)?.let { ApiEntry.fromStore(it) }?.let { (k, e) -> a.api[k] = e } }
            (m["day_api"] as? List<Any?>)?.forEach { k -> (k as? String)?.let { a.dayApi.add(it) } }
            a.dayApi.addAll(a.api.keys)
            (m["day_api_moves"] as? Map<String, Any?>)?.forEach { (k, v) -> a.dayApiMoves[k] = LinkedHashSet((v as? List<*>)?.mapNotNull { it as? String } ?: emptyList()) }
            (m["sealed_routes"] as? List<Any?>)?.forEach { r -> (r as? String)?.let { a.sealedRoutes.add(it) } }
            (m["ready"] as? Map<*, *>)?.let { a.ready = ReadyCounts.fromStore(it) }
            a.readySealed = m["ready_sealed"] == true
            return a
        }
    }
}

/** The histogram buckets of section 6, exactly as the server's schema names them. */
internal object Hist {
    private fun add(h: MutableMap<String, Int>, k: String) { h[k] = (h[k] ?: 0) + 1 }

    private fun bucket(h: MutableMap<String, Int>, v: Double, edges: DoubleArray, names: List<String>) {
        if (!v.isFinite()) return
        for (i in edges.indices) if (v <= edges[i]) return add(h, names[i])
        add(h, names.last())
    }

    val LATENCY = listOf("le_5", "le_10", "le_20", "le_40", "le_80", "le_160", "le_320", "gt_320")
    val RTF = listOf("le_0_1", "le_0_25", "le_0_5", "le_1", "gt_1")
    val STARTUP = listOf("le_250", "le_500", "le_1000", "le_2000", "le_4000", "gt_4000")
    val MARGIN = listOf("le_0_5", "le_1", "le_2", "le_4", "le_8", "gt_8")
    val CONFIDENCE = listOf("le_0_5", "le_0_7", "le_0_8", "le_0_9", "le_0_95", "gt_0_95")

    val COMPILE = listOf("le_1000", "le_5000", "le_15000", "le_30000", "le_60000", "le_120000", "gt_120000")
    val SPEEDUP = listOf("lt_0_5", "lt_1", "le_1_5", "le_2", "le_3", "le_5", "gt_5")
    val STALL = listOf("le_50", "le_100", "le_200", "le_300", "le_500", "le_1000", "gt_1000")

    fun latency(h: MutableMap<String, Int>, ms: Double) = bucket(h, ms, doubleArrayOf(5.0, 10.0, 20.0, 40.0, 80.0, 160.0, 320.0), LATENCY)
    fun rtf(h: MutableMap<String, Int>, r: Double) = bucket(h, r, doubleArrayOf(0.1, 0.25, 0.5, 1.0), RTF)
    fun startup(h: MutableMap<String, Int>, ms: Double) = bucket(h, ms, doubleArrayOf(250.0, 500.0, 1000.0, 2000.0, 4000.0), STARTUP)
    fun margin(h: MutableMap<String, Int>, m: Double) = bucket(h, m, doubleArrayOf(0.5, 1.0, 2.0, 4.0, 8.0), MARGIN)
    fun confidence(h: MutableMap<String, Int>, c: Double) = bucket(h, c, doubleArrayOf(0.5, 0.7, 0.8, 0.9, 0.95), CONFIDENCE)

    fun compile(h: MutableMap<String, Int>, ms: Double) = bucket(h, ms, doubleArrayOf(1000.0, 5000.0, 15000.0, 30000.0, 60000.0, 120000.0), COMPILE)
    fun stall(h: MutableMap<String, Int>, ms: Double) = bucket(h, ms, doubleArrayOf(50.0, 100.0, 200.0, 300.0, 500.0, 1000.0), STALL)

    /** CPU median over the accelerator's: `lt_0_5` and `lt_1` mean the accelerator was slower (and promoted anyway). */
    fun speedup(h: MutableMap<String, Int>, x: Double) {
        if (!x.isFinite()) return
        val k = when {
            x < 0.5 -> "lt_0_5"
            x < 1.0 -> "lt_1"
            x <= 1.5 -> "le_1_5"
            x <= 2.0 -> "le_2"
            x <= 3.0 -> "le_3"
            x <= 5.0 -> "le_5"
            else -> "gt_5"
        }
        add(h, k)
    }

}

/** The v2 body: closed schema, zero buckets left out ("missing buckets mean 0"), at most 64 KB. */
internal object TelemetryPayload {
    /** SDK 4.1.0 (ANALYTICS_40 22.7.3 item 3): the server takes an SDK 4 body up to 65,536 bytes (it took 32,768
     *  before, and still does for a body of an SDK before 4.0): `ayah_counts` alone may take 36,002. */
    const val MAX_BYTES = 64 * 1024

    /** SDK 4.1.0 (22.7.3): the keys of `ayah_counts` a body carries at most. */
    const val AYAH_KEYS_MAX = 2_000

    /** Every body's `sdk_version`: [SdkInfo.VERSION]. A test sets a later one to build the body that SDK builds (38.8's
     *  fields go only in a body of 4.0.5 or later, [DownloadCounts.onWire]). */
    @Volatile @JvmField var sdkVersion: String = SdkInfo.VERSION
    const val MAX_COHORTS = 16
    const val MAX_DOWNLOADS = 8

    private fun hist(h: Map<String, Int>, names: List<String>): Map<String, Int>? =
        names.filter { (h[it] ?: 0) > 0 }.associateWith { minOf(h[it]!!, 10_000_000) }.takeIf { it.isNotEmpty() }

    private fun cap(n: Int) = n.coerceIn(0, 10_000_000)

    /** A cohort as the payload has it; with [store] (the day file) the 6.2 sums keep their whole ms and microseconds. */
    fun cohortJson(k: CohortKey, c: Cohort, store: Boolean = false): Map<String, Any?> {
        val o = LinkedHashMap<String, Any?>()
        o["revision"] = k.revision
        if (k.build.isNotEmpty()) o["build"] = k.build
        o["context"] = k.context
        o["backend"] = k.backend
        o["sessions"] = cap(c.sessions)
        o["minutes"] = Math.round(c.minutes * 100) / 100.0
        o["chunks"] = cap(c.chunks)
        if (c.aborted > 0) o["aborted"] = cap(c.aborted)
        hist(c.fallbacks, Telemetry.FALLBACKS)?.let { o["fallbacks"] = it }
        if (c.selfTestPass + c.selfTestFail > 0) o["self_test"] = linkedMapOf("pass" to cap(c.selfTestPass), "fail" to cap(c.selfTestFail))
        hist(c.latency, Hist.LATENCY)?.let { o["latency_ms"] = it }
        hist(c.rtf, Hist.RTF)?.let { o["rtf"] = it }
        hist(c.coldStart, Hist.STARTUP)?.let { o["cold_start_ms"] = it }
        hist(c.modelLoad, Hist.STARTUP)?.let { o["model_load_ms"] = it }
        if (c.thermalTransitions + c.throttledSessions > 0) {
            o["thermal"] = linkedMapOf("transitions" to cap(c.thermalTransitions), "throttled_sessions" to cap(c.throttledSessions))
        }
        hist(c.margin, Hist.MARGIN)?.let { o["margin"] = it }
        hist(c.confidence, Hist.CONFIDENCE)?.let { o["confidence"] = it }
        // SPEC 6.2: each left out when zero
        if (c.takes > 0) o["takes"] = cap(c.takes)
        if (store) {
            o["audio_ms"] = c.audioMs; o["speech_ms"] = c.speechMs; o["silence_ms"] = c.silenceMs; o["compute_us"] = c.computeUs
        } else {
            // whole ms sent as seconds; the compute time in whole microseconds, rounded to the ms
            if (c.audioMs > 0) o["audio_s"] = c.audioMs / 1000.0
            if (c.speechMs > 0) o["speech_s"] = c.speechMs / 1000.0
            if (c.silenceMs > 0) o["silence_s"] = c.silenceMs / 1000.0
            val computeMs = (c.computeUs + 500) / 1000
            if (computeMs > 0) o["compute_s"] = computeMs / 1000.0
        }
        hist(c.tokens, Telemetry.TOKEN_HEADS)?.let { o["tokens"] = it }
        return o
    }

    /** SDK 4.1.0 (22.7.3 item 1): the delta's counted ayahs, the largest count first, equal counts in mushaf order. */
    private fun ayahRanked(a: DayAggregate): List<Map.Entry<Int, Int>> =
        a.ayahCounts.entries.filter { it.value > 0 }.sortedWith(compareBy<Map.Entry<Int, Int>>({ -it.value }, { it.key }))

    /**
     * `ayah_counts` with the first [n] of [ranked] in mushaf order (`"<surah>:<ayah>"`, no leading zero, each at most
     * 10,000,000), and `ayah_counts_dropped`, how many ayahs were left out (keys, not their counts), only beside them.
     */
    private fun putAyahCounts(b: MutableMap<String, Any?>, ranked: List<Map.Entry<Int, Int>>, n: Int) {
        b.remove("ayah_counts")
        b.remove("ayah_counts_dropped")
        if (n <= 0) return
        b["ayah_counts"] = ranked.take(n).sortedBy { it.key }.associate { (k, c) -> "${k / 1000}:${k % 1000}" to minOf(c, 10_000_000) }
        if (ranked.size > n) b["ayah_counts_dropped"] = minOf(ranked.size - n, 6_236)
    }

    /** The v2 body of one delta; [reportId] (32 lower-case hex) is always sent. Null when nothing was counted. */
    /** 34.6, 34.9: the `hosts` entries, at most 8 in the order the hosts were first asked; `day_first` 1 for a host whose
     *  entry was not sealed yet today (34.9.4). */
    fun hostEntries(a: DayAggregate): List<Map<String, Any?>> = a.hosts.entries.take(PerHostCounts.MAX_HOSTS).map { (h, c) ->
        val m = LinkedHashMap(c.json(h))
        if (PerHostCounts.sendFailProto) m["day_first"] = if (h in a.sealedHosts) 0 else 1
        m
    }

    /** 37.4: the `api` entries, at most 12; `day_first` 1 in the first entry of a route not sealed yet today (37.3 item 7). */
    fun apiEntries(a: DayAggregate): List<Map<String, Any?>> {
        val firsts = HashSet<String>()
        return a.api.entries.take(ApiCounts.MAX_PAIRS).map { (k, e) ->
            val host = k.substringBefore(' ')
            val route = k.substringAfter(' ')
            e.json(host, route, dayFirst = route !in a.sealedRoutes && firsts.add(route))
        }
    }

    /** The head of every v2 body: `v`, `day`, `product`, `platform`, `sdk_version`, `app_version`, `device`. */
    private fun head(day: String, ctx: TelemetryContext): LinkedHashMap<String, Any?> {
        val dev = LinkedHashMap<String, Any?>()
        dev["class"] = ctx.device.deviceClass
        ctx.device.soc?.let { dev["soc"] = it }
        dev["os_major"] = ctx.device.osMajor.coerceIn(1, 99)
        ctx.device.ramTier?.let { dev["ram_tier"] = it }
        val b = LinkedHashMap<String, Any?>()
        b["v"] = 2
        b["day"] = day
        b["product"] = ctx.product
        b["platform"] = ctx.app.platform
        b["sdk_version"] = sdkVersion
        b["app_version"] = ctx.app.version
        b["device"] = dev
        return b
    }

    /** 34.9.2 item 2: the body of a send after a download: the v2 head, `cohorts: []`, `report_id`, `hosts`, nothing else. */
    fun hostsOnly(day: String, a: DayAggregate, ctx: TelemetryContext, reportId: String): ByteArray? {
        if (a.hosts.isEmpty()) return null
        val b = head(day, ctx)
        b["cohorts"] = emptyList<Any?>()
        b["report_id"] = reportId
        b["hosts"] = hostEntries(a)
        return Json.write(b).toByteArray(Charsets.UTF_8)
    }

    fun build(day: String, a: DayAggregate, ctx: TelemetryContext, reportId: String, metric: (String) -> Boolean = { true }): ByteArray? {
        if (a.isEmpty()) return null
        // the 16 largest cohorts by sessions; the rest merged into the 16th
        val sorted = a.cohorts.entries.sortedByDescending { it.value.sessions }
        val kept = sorted.take(MAX_COHORTS).map { it.key to Cohort().apply { merge(it.value) } }.toMutableList()
        for (e in sorted.drop(MAX_COHORTS)) kept.last().second.merge(e.value)
        // 38.8: an entry that holds only counts not sent ([DownloadCounts.onWire]) is not one of the body's
        val dl = a.downloads.entries.filter { it.value.sendable }
        val dlKept = dl.take(MAX_DOWNLOADS).map { it.key to it.value.copy() }
        for (e in dl.drop(MAX_DOWNLOADS)) dlKept.last().second.add(e.value)
        val b = head(day, ctx)
        b["cohorts"] = kept.map { cohortJson(it.first, it.second) }
        // SDK 4.0 (17.1): `coverage` is not sent; `surah_ayahs` carries the measured ayahs per surah
        val cov = a.coverage.withIndex().filter { it.index in 1..114 && it.value > 0 }.associate { it.index.toString() to minOf(it.value, 1_000_000) }
        if (dlKept.isNotEmpty()) b["downloads"] = dlKept.map { (k, d) ->
            val o = LinkedHashMap<String, Any?>()
            o["revision"] = k.revision
            if (k.build.isNotEmpty()) o["build"] = k.build
            o["profile"] = k.profile
            o["bytes"] = d.bytes.coerceIn(0, 1_000_000_000_000)
            o["success"] = cap(d.success)
            o["failed"] = cap(d.failed)
            o["resumed"] = cap(d.resumed)
            // 24.8: the failed ones by reason, zero reasons left out
            val reasons = DownloadCounts.FAILURE_REASONS.mapNotNull { r -> d.reasons[r]?.takeIf { it > 0 }?.let { r to cap(it) } }
            if (reasons.isNotEmpty()) o["failure_reasons"] = reasons.toMap(LinkedHashMap())
            // 38.8 (SDK 4.0.5): resumed_kb, resume_ms, continued, handed, restarted
            if (DownloadCounts.onWire) d.putContinuity(o)
            o
        }
        // 2.0.1: the delta's id and counters, each left out when zero
        b["report_id"] = reportId
        if (a.launches > 0) b["launches"] = cap(a.launches)
        if (a.ayahs > 0) b["ayahs"] = cap(a.ayahs)
        if (cov.isNotEmpty()) b["surah_ayahs"] = cov
        // SDK 4.1.0 (22.7.1, 22.7.3): how often each measured ayah was recited, at most [AYAH_KEYS_MAX] keys: the largest
        // counts kept, equal counts in mushaf order; `ayah_counts_dropped` says how many ayahs were left out. SDK-measured:
        // never listed in `reported`
        val ranked = ayahRanked(a)
        putAyahCounts(b, ranked, minOf(ranked.size, AYAH_KEYS_MAX))
        if (a.words > 0) b["words"] = cap(a.words)
        val checks = a.ruleChecks.filter { (k, n) -> n > 0 && Telemetry.RULE_KEY.matches(k) }.entries.take(Telemetry.MAX_RULES).associate { it.key to cap(it.value) }
        if (checks.isNotEmpty()) b["rule_checks"] = checks
        // every flagged key is a checked key, with a count no larger
        val flags = checks.mapNotNull { (k, n) -> minOf(a.ruleFlags[k] ?: 0, n).takeIf { it > 0 }?.let { k to it } }.toMap()
        if (flags.isNotEmpty()) b["rule_flags"] = flags
        if (a.shareAsked > 0) b["share_asked"] = cap(a.shareAsked)
        if (a.shareYes > 0) b["share_yes"] = cap(a.shareYes)
        if (a.shareNo > 0) b["share_no"] = cap(a.shareNo)
        // SPEC 6.3 and 17.1: the app-reported fields this payload carries; the measured `ayahs` and `surah_ayahs` never
        val reported = ArrayList<String>()
        a.m40.putApp(b, reported)
        listOf("words", "rule_checks", "rule_flags").filterTo(reported) { b.containsKey(it) }
        a.m40.putInto(b, reported, metric)
        if (reported.isNotEmpty()) b["reported"] = reported
        // the accelerator's promotions and failovers: at most 8 entries, the busiest kept
        val promos = a.promotions.entries.filter { it.value.sendable }.sortedByDescending { it.value.busy }.take(Promo.MAX)
            .map { (k, c) -> Promo.json(k, c) }.filter { e -> e.keys.any { it !in Promo.IDENTITY } }
        if (promos.isNotEmpty()) b["promotions"] = promos
        // 34.6: the counts per `models` host, at most 8, in the order they were first asked
        if (PerHostCounts.send && a.hosts.isNotEmpty()) b["hosts"] = hostEntries(a)
        // 37.4, 37.5 (SDK 4.0.5): the API requests and the time to a ready model, never in a send after a download
        if (ApiCounts.send) {
            if (a.api.isNotEmpty()) b["api"] = apiEntries(a)
            a.ready?.takeIf { !it.isEmpty }?.let { r -> b["ready"] = r.json(dayFirst = !a.readySealed) }
        }
        var bytes = Json.write(b).toByteArray(Charsets.UTF_8)
        // SDK 4.1.0 (22.7.3 item 3): over the cap with `ayah_counts`: more of the smallest counts go, by the same rule,
        // until it fits (a key and its count take 8 to 18 bytes, so each round drops no more than the excess needs)
        var keys = (b["ayah_counts"] as? Map<*, *>)?.size ?: 0
        while (bytes.size > MAX_BYTES && keys > 0) {
            keys = maxOf(0, keys - maxOf(1, (bytes.size - MAX_BYTES + 17) / 18))
            putAyahCounts(b, ranked, keys)
            bytes = Json.write(b).toByteArray(Charsets.UTF_8)
        }
        // over the cap (never seen in practice): the histograms of quality go first, then cohorts
        if (bytes.size > MAX_BYTES) {
            @Suppress("UNCHECKED_CAST")
            val cs = (b["cohorts"] as List<Map<String, Any?>>).map { it.filterKeys { k -> k !in setOf("margin", "confidence") } }
            b["cohorts"] = cs
            bytes = Json.write(b).toByteArray(Charsets.UTF_8)
            while (bytes.size > MAX_BYTES && (b["cohorts"] as List<*>).size > 1) {
                b["cohorts"] = (b["cohorts"] as List<*>).dropLast(1)
                bytes = Json.write(b).toByteArray(Charsets.UTF_8)
            }
        }
        return bytes
    }
}
