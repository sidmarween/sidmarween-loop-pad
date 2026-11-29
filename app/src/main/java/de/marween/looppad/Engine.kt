package de.marween.looppad

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tanh

/** Ein fertiger Loop. [start] ist der Ausgabe-Frame, an dem Position 0 erklingt. */
class Loop(val data: FloatArray) {
    @Volatile var start: Long = 0L
    @Volatile var muted: Boolean = false
    /** ONE SHOT: spielt nur einmal nach Anschlag, ab [shotStart] (Ausgabe-Frame). */
    @Volatile var oneShot: Boolean = false
    @Volatile var shotStart: Long = Long.MIN_VALUE
    /** Lautstärke des aktuellen Anschlags (Sequenzer-Schritt). */
    @Volatile var shotGain: Float = 1f
    /** Vorheriger Anschlag (klingt bis zum neuen weiter) und seine Lautstärke. */
    @Volatile var prevStart: Long = Long.MIN_VALUE
    @Volatile var prevGain: Float = 1f
    /** Aktuelle Ein/Aus-Blende (nur Mischer-Thread). */
    var fade: Float = 1f
    /** Tonhöhe (Halbtöne) für ONE SHOTS, als Abspielrate. */
    @Volatile var semi: Int = 0
    @Volatile var rate: Double = 1.0
    /** Slice-Grenzen (n+1 Werte) – gesetzt, wenn der Loop in Slices zerlegt wurde und dem Tempo folgt. */
    @Volatile var slices: IntArray? = null
    /** Fertig ausgeschnittene Slices (mit kurzen Blenden) – damit Piano-Roll-Noten sie anschlagen. */
    @Volatile var sliceBufs: Array<FloatArray>? = null
    /** Länge in Takten (bei Slices), passt sich dem Master-Tempo an. */
    @Volatile var bars: Float = 1f
    /** Warp: Original-Audio, sein Tempo und seine Länge in Takten – bei Tempowechsel wird neu gedehnt. */
    @Volatile var srcRef: PcmSource? = null
    /** Original als Array (bei ausgelagerten Songs wird es dafür von der Platte gelesen – nur selten nutzen). */
    var src: FloatArray?
        get() = srcRef?.let { s -> if (s is ArraySource && s.whole) s.a else s.copy(0, s.size) }
        set(v) { srcRef = v?.let { ArraySource(it) } }
    @Volatile var srcBpm: Float = 0f
    @Volatile var warpBars: Float = 0f
    /** Audio direkt vor [src] im Original (Song-Ausschnitt) – für den nahtlosen Übergang Ende → Anfang. */
    @Volatile var srcPre: FloatArray? = null
    /** Lautstärke des Pads (Wischen hoch/runter). */
    @Volatile var gain: Float = 1f
    /** Original-Tempo: nicht ins Raster gedehnt (Auto-Beatmatch war aus). */
    @Volatile var free: Boolean = false
    /** Quantisierter Start/Stopp: Ausgabe-Frame und Ziel (true = spielen). */
    @Volatile var pendAt: Long = Long.MIN_VALUE
    @Volatile var pendOn: Boolean = false
    /** Eigener Startpunkt (Frame in [data]): ⚡ spielt ab hier, ∞ setzt beim Starten hier ein. */
    @Volatile var cue: Int = 0
    /** Name des Samples (aus der Bibliothek / Drumset), sonst null. */
    @Volatile var name: String? = null
}

/** Eine laufende Aufnahme (neu oder Overdub) auf einem Pad. */
class Take(val overdub: Boolean, val fromIn: Long, val downNanos: Long, val oneShot: Boolean = false) {
    @Volatile var toIn: Long = Long.MAX_VALUE
    @Volatile var upNanos: Long = 0L
    @Volatile var released: Boolean = false
    @Volatile var armed: Boolean = false
    var cursor: Long = fromIn
    /** Erster Eingangs-Frame des fertigen Loops (bei Sync auf das Raster gerückt). */
    @Volatile var fromQ: Long = fromIn
    /** Ausgabe-Frame, an dem der Loop startet (Rasterpunkt), oder NO_GRID. */
    @Volatile var qOut: Long = NO_GRID
    /** 0 = Mikrofon, 1 = Resample (Master-Ausgang). */
    var src: Int = 0
    /** Live-Aufnahme (Antippen statt Halten). */
    var live: Boolean = false
    /** Bounce: Pads, die während dieser Wave-Aufnahme mitspielten. */
    var bounceSrc: IntArray? = null
    /** Bei src = 2: welche Pads aufgenommen werden (Bitmaske). */
    var mask: Int = 0
    /** ⏺ SAMPLE aus einem Instrument: Quellen laufen weiter, das Ergebnis liegt stumm auf dem Pad (nichts doppelt). */
    var keep: Boolean = false
    /** Taktlänge, auf die gerastert wird, wenn es noch kein Master-Tempo gibt (Sequenzer-Takt). */
    var gridBar: Long = 0L
    /** Bei Resample: Ausgabe-Frames der Aufnahme. */
    @Volatile var fromOut: Long = 0L
    @Volatile var toOut: Long = Long.MAX_VALUE
    /** Overdub per Tipp eingerastet (läuft bis zum nächsten Tipp). */
    @Volatile var latched: Boolean = false
    /** Overdub: Loop-Inhalt vor der Aufnahme (zum Abbrechen per Geste). */
    var before: FloatArray? = null
    /** Wave-Eingang: während der Aufnahme war ein XY-Effekt aktiv (steckt im Ergebnis). */
    @Volatile var fxBaked: Boolean = false

    companion object {
        const val NO_GRID = Long.MIN_VALUE
    }
}

/** Ordnet Frame-Zähler eines Audio-Streams der Systemzeit (System.nanoTime) zu. */
class FrameClock {
    private var anchorFrame = 0L
    private var anchorNanos = 0L

    @Synchronized fun set(frame: Long, nanos: Long) {
        anchorFrame = frame
        anchorNanos = nanos
    }

    @Synchronized fun frameAt(nanos: Long, rate: Int): Long =
        anchorFrame + (nanos - anchorNanos) * rate / 1_000_000_000L

    @Synchronized fun nanosAt(frame: Long, rate: Int): Long =
        anchorNanos + (frame - anchorFrame) * 1_000_000_000L / rate
}

/**
 * Audio-Engine: nimmt dauerhaft ins Mikrofon-Ringpuffer auf und mischt alle Loops.
 * Aufnahme- und Wiedergabe-Zeitstempel werden über [FrameClock] verbunden, damit
 * Loops exakt so lang sind wie gehalten und Overdubs im Takt landen.
 */
object Engine {
    const val PADS = 16
    /** Effekt-Ketten: 16 Pads + Mikrofon (Live-Effekte). */
    const val MIC_CHAIN = PADS
    const val CHAINS = PADS + 1
    /** Längste Aufnahme (16 Takte bei 60 BPM passen hinein). */
    const val MAX_SECONDS = 66
    /** Längste Datei, die auf ein Pad geladen wird (ganze Songs). */
    const val MAX_IMPORT_SECONDS = 600
    private const val MIN_HOLD_NANOS = 180_000_000L
    private const val FADE_MS = 4

    enum class PadState { EMPTY, RECORDING, PLAYING, MUTED, OVERDUB, ONESHOT }

    // ---------------------------------------------------------------- Sequenzer
    const val STEPS = 16
    /** Lautstärke je Schritt (0 = aus, bis 1). */
    private val seq = Array(PADS) { FloatArray(STEPS) }
    @Volatile var seqPlaying = false
        private set
    @Volatile var seqRecording = false
        private set
    /** Zuletzt angeschlagenes ONE-SHOT-Pad – dessen Schritte zeigt und bearbeitet der Sequenzer. */
    @Volatile var seqSelected = -1
    @Volatile private var seqOrigin = 0L

    private fun seqBar(): Long = if (masterLen > 0L) masterLen else sampleRate * 2L

    // ---------------------------------------------------------------- Virtuelle Instrumente (ACID 303 / DRUM 909)
    @Volatile var acid: AcidSynth? = null
        private set
    @Volatile var drum: DrumMachine? = null
        private set
    @Volatile var synths: Array<PolySynth>? = null
        private set
    /** Synth der gerade bearbeiteten Spur (Touchpad, Editor). */
    val synth: PolySynth? get() = synths?.getOrNull(InstState.synCur)
    private var instRate = 0

    /** Ein Sequenzer-Schritt für die Instrumente (sample-genau). */
    /** Zufall, der für Schritt [n] und Spur [salt] immer gleich ausfällt (−1 … 1). */
    private fun grooveRand(n: Long, salt: Int): Float {
        var x = n * 6364136223846793005L + salt * 1442695040888963407L
        x = x xor (x ushr 29); x *= -0x4b47d5b1a1d3a2e5L; x = x xor (x ushr 32)
        return ((x and 0xFFFFFF).toFloat() / 0xFFFFFF) * 2f - 1f
    }

    /** Verzögerung eines Schritts für Spur [inst]: eigener Swing (ungerade 1/16) + Humanize. */
    private fun grooveOff(inst: Int, n: Long, stepLen: Long, salt: Int = 0): Long {
        val st = InstState
        val sws = st.grooveSwing[inst].let { if (it < 0f) swing else it }
        var off = if (Math.floorMod(n, 2L) == 1L) (sws * 0.5f * stepLen).toLong() else 0L
        val ht = st.humTime[inst]
        if (ht > 0.001f) off += ((grooveRand(n, inst * 31 + salt) * 0.5f + 0.5f) * ht * 0.02f * sampleRate).toLong()
        return off
    }

    private fun grooveVel(inst: Int, n: Long, v: Float, salt: Int = 0): Float {
        val hv = InstState.humVel[inst]
        if (hv <= 0.001f) return v
        return (v * (1f + grooveRand(n, inst * 57 + 13 + salt) * 0.3f * hv)).coerceIn(0.05f, 1f)
    }

    private val liveOut = LiveDrums.Out()
    private val liveUsed = BooleanArray(InstState.DV)
    private var liveUsedStep = Long.MIN_VALUE

    /** Zufall 0..1, für Schritt [n] und [salt] immer gleich. */
    private fun rnd01(n: Long, salt: Int): Float = grooveRand(n, salt) * 0.5f + 0.5f

    /** Hat die Drum-Spur [v] überhaupt Schläge? (Ghost-Notes nur dort, wo es die Spur gibt) */
    private fun rowUsed(v: Int): Boolean {
        val row = InstState.drumSteps[v]
        for (k in 0 until InstState.drumLen.coerceIn(1, InstState.MAX)) if (row[k] > 0) return true
        return false
    }

    /** Nächster Ton der Tonleiter (oder ±2 Halbtöne ohne Tonleiter). */
    private fun scaleNeighbor(semi: Int, dir: Int): Int {
        if (InstState.scaleType == 0) return semi + 2 * dir
        var s = semi
        repeat(12) { s += dir; if (InstState.inScale(s)) return s }
        return semi
    }

    private fun instStep(n: Long, base: Long, w: Long, stepLen: Long) {
        val st = InstState
        if (Math.floorMod(n, 16L) == 0L && GrooveOrganism.on) GrooveOrganism.onBar()
        if (scOn && scSource == 1 && Math.floorMod(n, 4L) == 0L) scKick(base)
        var f = base + grooveOff(0, n, stepLen)
        val a = acid
        val al = st.acidLen.coerceIn(1, InstState.MAX)
        val step = Math.floorMod(n, al.toLong()).toInt()
        val acidOut = Midi.outActive(0)
        val acidIn = Midi.internalOn(0)
        if (a != null && st.acidOn && st.acidGate[step]) {
            val prev = Math.floorMod(step - 1, al)
            val next = (step + 1) % al
            val tied = st.acidTie[step] && st.acidGate[prev]
            if (!tied) {
                val slideIn = st.acidSlide[prev] && st.acidGate[prev]
                var semi = st.acidSemi[step]
                var acc = st.acidAcc[step]
                val la = st.liveAmt
                if (la > 0f && Math.floorMod(n, 4L) != 0L) {
                    // Lebendig: ab und zu Oktave hoch oder Akzent wechseln (nie auf dem Schlag)
                    if (rnd01(n, 701) < la * 0.08f) semi += 12
                    if (rnd01(n, 702) < la * 0.12f) acc = !acc
                }
                val vel = grooveVel(0, n, st.acidVel[step])
                if (acidIn) a.queue(f, true, semi, acc, slideIn, vel)
                if (acidOut) {
                    // Slide = Legato: neue Note an, dann erst die alte aus (Synths gleiten bei überlappenden Noten)
                    val nn = 36 + 12 * st.acidOct + st.acidTune + semi
                    val at = frameNanos(f)
                    val prev = acidMidiNote
                    Midi.outNote(0, at, nn, ((if (acc) 127f else 96f) * vel).toInt(), true)
                    if (prev >= 0 && prev != nn) Midi.outNote(0, at + 2_000_000L, prev, 0, false)
                    acidMidiNote = nn
                }
            }
            // Ton endet nach halbem Schritt – außer Slide oder der nächste Schritt hält ihn (Tie)
            val holds = st.acidGate[next] && (st.acidSlide[step] || st.acidTie[next])
            if (!holds) {
                if (acidIn) a.queue(f + stepLen / 2, false, 0, false, false)
                if (acidOut && acidMidiNote >= 0) { Midi.outNote(0, frameNanos(f + stepLen / 2), acidMidiNote, 0, false); acidMidiNote = -1 }
            }
        }
        val sys = synths
        if (sys != null) for (ti in 0 until InstState.SYN_TRACKS) {
            val t = InstState.synTracks[ti]
            val sy = sys.getOrNull(ti) ?: continue
            if (!t.on) continue
            val sl = t.len.coerceIn(1, InstState.MAX)
            val k = Math.floorMod(n, sl.toLong()).toInt()
            f = base + grooveOff(2 + ti, n, stepLen)
            if (t.arp != 0) {
                arpStep(t, sy, k, sl, f, stepLen, ti)
                continue
            }
            if (t.gate[k] && !(t.tie[k] && t.gate[Math.floorMod(k - 1, sl)])) {
                // Länge: so viele Schritte, wie danach gehalten werden
                var len = 1
                while (len < sl && t.gate[(k + len) % sl] && t.tie[(k + len) % sl]) len++
                val tag = 1000 + k
                var semi = t.semi[k]
                val la = st.liveAmt
                var skip = false
                if (la > 0f && Math.floorMod(n, 4L) != 0L && InstState.chordOf(t, k).size == 1) {
                    // Lebendig: Nachbarton der Tonleiter, Oktavsprung oder ausgelassene Note – zweite Phrasenhälfte öfter
                    val late = Math.floorMod(Math.floorDiv(n, 16L), 8L) >= 4
                    val r = rnd01(n, 800 + ti)
                    val pv = la * (if (late) 0.16f else 0.08f)
                    if (r < pv * 0.5f) semi = scaleNeighbor(semi, if (rnd01(n, 810 + ti) < 0.5f) 1 else -1)
                    else if (r < pv * 0.8f) semi += 12
                    else if (r < pv) skip = true
                }
                if (skip) continue
                val iv = InstState.chordOf(t, k)
                val vel = grooveVel(2 + ti, n, t.vel[k])
                // ORGAN-BASS mit AUTO-LEGATO: direkt folgende Noten überlappen → gebunden statt neu angeschlagen
                val legatoNext = t.wave == OrganBass.WAVE && OrganBass.legato && t.gate[(k + len) % sl] && !t.tie[(k + len) % sl]
                val offAt = if (legatoNext) f + stepLen * len + stepLen / 4 else f + stepLen * len - stepLen / 8
                if (Midi.internalOn(2 + ti)) {
                    sy.queue(f, true, semi, vel, tag, iv)
                    sy.queue(offAt, false, 0, 0f, tag)
                }
                if (Midi.outActive(2 + ti)) synMidi(ti, t, semi, iv, vel, f, offAt)
            }
        }
        val d = drum
        if (d != null && st.drumOn) {
            val ds = Math.floorMod(n, st.drumLen.coerceIn(1, InstState.MAX).toLong()).toInt()
            val la = st.liveAmt
            val bar = Math.floorDiv(n, 16L)
            val inBar = Math.floorMod(n, 16L).toInt()
            val ph = max(1, st.livePhrase).toLong()
            val o = liveOut
            val drumIn = Midi.internalOn(1)
            val drumOut = Midi.outActive(1)
            for (v in 0 until InstState.DV) { o.x[v] = st.drumSteps[v][ds]; o.vel[v] = st.drumVel[v][ds] }
            if (la > 0f) {
                if (inBar == 0 || liveUsedStep != n - 1) for (v in 0 until InstState.DV) liveUsed[v] = rowUsed(v)
                liveUsedStep = n
                // Takt-Variationen und Fills (mehrere Arten je Stufe)
                LiveDrums.apply(n, la, st.liveFills, ph.toInt(), liveUsed, o)
                if (o.fill < 0) for (v in 0 until InstState.DV) {
                    // zusätzlich je Schritt: gelegentlich ausgelassene Schläge, lebendige Lautstärke
                    if (o.x[v] > 0 && v != 0 && v != 1 && inBar % 4 != 0 && rnd01(n, 930 + v) < la * 0.07f) o.x[v] = 0
                    if (o.x[v] > 0) o.vel[v] = (o.vel[v] * (1f + (rnd01(n, 940 + v) - 0.5f) * 0.35f * la)).coerceIn(0.1f, 1f)
                }
                // Crash auf der Eins nach einem Fill (große Phrase sicherer, kleine Fills manchmal)
                val bigCrash = st.liveFills && bar > 0 && Math.floorMod(bar, ph) == 0L && inBar == 0
                val smallCrash = st.liveFills && bar > 0 && ph >= 8 && Math.floorMod(bar, 4L) == 0L && inBar == 0 && rnd01(bar, 951) < la * 0.5f
                if ((bigCrash && rnd01(n, 950) < 0.4f + la * 0.6f) || smallCrash) { o.x[9] = 2; o.vel[9] = if (bigCrash) 0.9f else 0.6f }
            } else o.exN = 0
            for (v in 0 until InstState.DV) {
                val x = o.x[v]
                if (x > 0 && !st.drumMute[v]) {
                    val fd = base + grooveOff(1, n, stepLen, v)
                    if (v == 0 && scSource == 0) scKick(fd)
                    val gv = grooveVel(1, n, o.vel[v], v)
                    if (drumIn) d.trigger(v, (fd - w).toInt(), x == 2, gv)
                    if (drumOut) drumMidi(v, fd, if (x == 2) 1f else gv * 0.85f)
                }
            }
            // Zwischenschläge (32tel, Vorschläge)
            for (i in 0 until o.exN) {
                val v = o.exV[i]
                if (st.drumMute[v]) continue
                val fd = base + grooveOff(1, n, stepLen, v) + (o.exFrac[i] * stepLen).toLong()
                val gv = grooveVel(1, n, o.exVel[i], v + 40)
                if (drumIn) d.triggerExtra(v, (fd - w).toInt(), gv)
                if (drumOut) drumMidi(v, fd, gv * 0.85f)
            }
        }
        // Slicer-Pattern (Groove wie die Drums)
        if (Slicer.on && Slicer.data != null) {
            val k = Math.floorMod(n, Slicer.len.toLong()).toInt()
            for (sIdx in 0 until Slicer.N) {
                val v = Slicer.steps[sIdx][k]
                if (v > 0f) Slicer.queue(base + grooveOff(1, n, stepLen, 20 + sIdx), sIdx, grooveVel(1, n, v, 20 + sIdx))
            }
        }
    }

    /** Slicer-Pad angeschlagen (live): spielt sofort, bei Pattern-Aufnahme wird es gerastert eingetragen. */
    fun slicerHit(s: Int, vel: Float) {
        if (recLive()) {
            val (step, ahead) = liveStep(Slicer.len)
            Slicer.steps[s][step] = vel.coerceIn(0.05f, 1f)
            if (ahead) return
        }
        Slicer.queue(-1, s, vel)
    }

    private val ARP_ONE = intArrayOf(0)

    /** Gerade per MIDI klingende 303-Note (für Slide/Legato), −1 = keine. */
    private var acidMidiNote = -1

    /** Ausgabe-Frame → Zeitpunkt (System.nanoTime), an dem er zu hören ist. */
    fun frameNanos(frame: Long): Long = outClock.nanosAt(frame, sampleRate)

    /** Drum-Schlag per MIDI (General-MIDI-Noten, kurze Note). */
    private fun drumMidi(v: Int, frame: Long, vel: Float) {
        val a = frameNanos(frame)
        val nn = Midi.DRUM_NOTES[v]
        Midi.outNote(1, a, nn, (vel * 127f).toInt(), true)
        Midi.outNote(1, a + 40_000_000L, nn, 0, false)
    }

    /** Synth-Note (mit Akkord) per MIDI senden. */
    private fun synMidi(ti: Int, t: InstState.SynTrack, semi: Int, iv: IntArray, vel: Float, on: Long, off: Long) {
        val base = 60 + 12 * t.oct + t.transpose + semi
        val a = frameNanos(on)
        val b = frameNanos(off)
        val v = (vel * 112f).toInt()
        for (o in iv) { Midi.outNote(2 + ti, a, base + o, v, true); Midi.outNote(2 + ti, b, base + o, 0, false) }
    }

    /** Arpeggiator: solange eine Note (bzw. ein Akkord) gehalten wird, ihre Töne nacheinander spielen. */
    private fun arpStep(t: InstState.SynTrack, sy: PolySynth, k: Int, sl: Int, f: Long, stepLen: Long, track: Int) {
        if (!t.gate[k]) return
        // Kopf der Note, die diesen Schritt abdeckt
        var h = k
        var guard = 0
        while (t.tie[h] && t.gate[Math.floorMod(h - 1, sl)] && guard < sl) { h = Math.floorMod(h - 1, sl); guard++ }
        val pos = Math.floorMod(k - h, sl)
        val iv = InstState.chordOf(t, h)
        val oct = t.arpOct.coerceIn(1, 3)
        val tones = IntArray(iv.size * oct) { iv[it % iv.size] + 12 * (it / iv.size) }
        java.util.Arrays.sort(tones)
        val nT = tones.size
        // Ticks in diesem Schritt: 1/8 jeden zweiten Schritt, 1/16 einmal, 1/32 zweimal
        val subs = when (t.arpRate) { 0 -> if (pos % 2 == 0) 1 else 0; 2 -> 2; else -> 1 }
        val tickLen = when (t.arpRate) { 0 -> stepLen * 2; 2 -> stepLen / 2; else -> stepLen }
        for (sub in 0 until subs) {
            val ti = when (t.arpRate) { 0 -> pos / 2; 2 -> pos * 2 + sub; else -> pos }
            val idx = when (t.arp) {
                2 -> nT - 1 - ti % nT
                3 -> if (nT <= 1) 0 else { val m = ti % (2 * nT - 2); if (m < nT) m else 2 * nT - 2 - m }
                4 -> { var x = (ti * 1103515245 + h * 12345 + 7) and 0x7fffffff; x = x xor (x ushr 13); x % nT }
                else -> ti % nT
            }
            val at = f + sub * tickLen
            val tag = 3000 + k * 2 + sub
            val ve = t.vel[h] * (if (ti == 0) 1f else 0.85f)
            if (Midi.internalOn(2 + track)) {
                sy.queue(at, true, t.semi[h] + tones[idx], ve, tag, ARP_ONE)
                sy.queue(at + tickLen * 3 / 4, false, 0, 0f, tag)
            }
            if (Midi.outActive(2 + track)) synMidi(track, t, t.semi[h] + tones[idx], ARP_ONE, ve, at, at + tickLen * 3 / 4)
        }
    }

    /** Aktueller Schritt eines Instrument-Patterns (Länge [len]), oder -1. */
    fun instCurrentStep(len: Int): Int {
        if (!seqPlaying) return -1
        val bar = seqBar()
        val rel = outClock.frameAt(System.nanoTime(), sampleRate) - seqStart()
        if (rel < 0) return -1
        return Math.floorMod(Math.floorDiv(rel * STEPS, bar), len.toLong()).toInt()
    }

    /** Nächster Rasterschritt (für Live-Aufnahme): Schritt und ob er noch bevorsteht. */
    private fun liveStep(len: Int = STEPS): Pair<Int, Boolean> {
        val bar = seqBar()
        val origin = seqStart()
        val heard = outClock.frameAt(System.nanoTime(), sampleRate)
        val n = Math.floorDiv((heard - origin) * STEPS + bar / 2, bar)
        val f = stepFrame(origin, bar, n)
        return Math.floorMod(n, len.toLong()).toInt() to (f >= written)
    }

    /** Touchpad: ACID-Ton an (slide = vom vorigen Ton gleiten). */
    fun acidLiveOn(semi: Int, slide: Boolean, acc: Boolean = false, vel: Float = 1f) {
        if (recLive() && !slide) {
            val (step, ahead) = liveStep(InstState.acidLen)
            InstState.acidGate[step] = true
            InstState.acidTie[step] = false
            InstState.acidSemi[step] = semi
            InstState.acidAcc[step] = acc
            if (ahead) return
        }
        acid?.queue(-1, true, semi, acc, slide, vel)
    }

    fun acidLiveOff() {
        acid?.queue(-1, false, 0, false, false)
    }

    /** Touchpad: SYNTH-Ton an/aus (tag = Finger). */
    fun synthLiveOn(semi: Int, tag: Int) {
        if (recLive()) {
            val (step, ahead) = liveStep(InstState.synLen)
            InstState.synGate[step] = true
            InstState.synTie[step] = false
            InstState.synSemi[step] = semi
            InstState.synVel[step] = 1f
            if (ahead) return
        }
        synth?.queue(-1, true, semi, 1f, tag)
    }

    /** Live-Ton mit Verzögerung in Frames (Strum). */
    fun synTrackLiveAt(track: Int, on: Boolean, semi: Int, vel: Float, tag: Int, delay: Long) {
        synths?.getOrNull(track)?.queue(if (delay <= 0L) -1L else written + delay, on, semi, vel, tag, intArrayOf(0))
    }

    /** Live-Ton auf einer Synth-Spur – bei ⏺ AUFNAHME und laufendem Sequencer auch ins Muster der Spur. */
    fun synTrackLiveRec(track: Int, on: Boolean, semi: Int, vel: Float, tag: Int) {
        val t = InstState.synTracks.getOrNull(track) ?: return
        if (on && recLive()) {
            val (step, ahead) = liveStep(t.len)
            t.gate[step] = true; t.tie[step] = false; t.semi[step] = semi; t.vel[step] = vel
            if (ahead) return
        }
        synths?.getOrNull(track)?.queue(-1, on, semi, vel, tag)
    }

    /** Live-Ton auf einer bestimmten Synth-Spur (Bass-Labor-Tasten). */
    fun synTrackLive(track: Int, on: Boolean, semi: Int, vel: Float, tag: Int) {
        synths?.getOrNull(track)?.queue(-1, on, semi, vel, tag)
    }

    fun synthLiveOff(tag: Int) {
        synth?.queue(-1, false, 0, 0f, tag)
    }

    /** Vorhören eines Drum-Klangs (ohne Aufnahme). */
    fun previewDrum(v: Int) { drum?.trigger(v, 0, false) }

    /** Touchpad/Pads: DRUM-Instrument anschlagen. */
    fun drumHit(v: Int, accent: Boolean, vel: Float = 1f) {
        if (recLive()) {
            val (step, ahead) = liveStep(InstState.drumLen)
            InstState.drumSteps[v][step] = if (accent) 2 else 1
            if (ahead) return
        }
        drum?.trigger(v, 0, accent, vel)
        if (v == 0 && scSource == 0) scKick(written)
    }

    // ---------------------------------------------------------------- Sidechain (Pumpen im Takt der Kick)
    @Volatile var scOn = false
    /** 0 = Bass Drum der DRUM 909, 1 = jede Viertel (auch ohne Drums). */
    @Volatile var scSource = 0
    @Volatile var scDepth = 0.7f
    /** 0..1 → 60 … 500 ms bis wieder voll. */
    @Volatile var scRelease = 0.4f
    @Volatile var scAcid = true
    val scSyn = BooleanArray(InstState.SYN_TRACKS) { true }
    @Volatile var scPads = false
    private val scKicks = LongArray(8) { Long.MIN_VALUE }
    private var scKickW = 0

    private fun scKick(frame: Long) {
        synchronized(scKicks) { scKicks[scKickW] = frame; scKickW = (scKickW + 1) % scKicks.size }
    }

    /** Verstärkung je Sample: bei der Kick sofort leiser, dann weich zurück auf voll. */
    private fun scEnvelope(env: FloatArray, w: Long, block: Int) {
        val rel = (0.06 + scRelease * 0.44) * sampleRate
        val att = sampleRate * 0.002
        val depth = scDepth.coerceIn(0f, 1f)
        val ks = synchronized(scKicks) { scKicks.copyOf() }
        for (i in 0 until block) {
            val fr = w + i
            var last = Long.MIN_VALUE
            for (k in ks) if (k <= fr && k > last) last = k
            if (last == Long.MIN_VALUE) { env[i] = 1f; continue }
            val t = (fr - last).toDouble()
            if (t >= rel) { env[i] = 1f; continue }
            val x = t / rel
            val down = min(1.0, t / att)
            env[i] = (1.0 - depth * down * (1 - x) * (1 - x)).toFloat()
        }
    }

    /** Shuffle/Swing 0..1: verschiebt jede zweite 1/16 um bis zu eine halbe 1/16 nach hinten (50 % … 75 %). */
    @Volatile var swing = 0f

    // ---------------------------------------------------------------- Pad-Loop (Ausschnitt eines laufenden Loops wiederholen)
    val PAD_LOOP_BEATS = floatArrayOf(0.125f, 0.25f, 0.5f, 1f, 2f, 4f, 8f, 16f)
    val padLoopOn = BooleanArray(PADS)
    /** Größe in Schlägen (Vierteln). */
    val padLoopBeats = FloatArray(PADS) { 1f }
    private val padLoopSt = IntArray(PADS)
    private val padLoopData = IntArray(PADS)
    private val padLoopReset = BooleanArray(PADS)

    /** Länge des Pad-Loops in Samples (ein Schlag = Takt/4; ohne Takt: Loop = 1 Takt). */
    private fun padLoopLen(p: Int, len: Int, mlen: Long): Int {
        val beat = if (mlen > 0L) mlen / 4.0 else len / 4.0
        return (beat * padLoopBeats[p]).toInt().coerceIn(32, len)
    }

    /** Größte sinnvolle Größe: der ganze Loop. */
    fun padLoopMaxBeats(p: Int): Float {
        val l = loops.get(p) ?: return 4f
        val m = masterLen
        return if (m > 0L) (l.data.size * 4.0 / m).toFloat() else 4f
    }

    fun padLoopToggle(p: Int) {
        if (p !in 0 until PADS) return
        padLoopReset[p] = true
        padLoopOn[p] = !padLoopOn[p]
    }

    /** Kleiner (−1) / größer (+1). */
    fun padLoopResize(p: Int, dir: Int) {
        if (p !in 0 until PADS) return
        val i = PAD_LOOP_BEATS.indexOfFirst { it >= padLoopBeats[p] - 1e-4f }.coerceAtLeast(0)
        val mx = padLoopMaxBeats(p)
        var ni = (i + dir).coerceIn(0, PAD_LOOP_BEATS.size - 1)
        while (ni > 0 && PAD_LOOP_BEATS[ni] > mx + 1e-4f) ni--
        padLoopBeats[p] = PAD_LOOP_BEATS[ni]
        padLoopReset[p] = true
    }

    fun padLoopLabel(p: Int): String = when (val b = padLoopBeats[p]) {
        0.125f -> "1/32"; 0.25f -> "1/16"; 0.5f -> "1/8"; 1f -> "1/4"; 2f -> "1/2"; 4f -> "1 T"; 8f -> "2 T"; 16f -> "4 T"; else -> b.toString()
    }

    private fun swingOffset(bar: Long): Long = (swing * 0.5f * bar / STEPS).toLong()
    /** Swing-Versatz der ungeraden 16tel im laufenden Raster (für Zusatz-Instrumente, damit alle gleich grooven). */
    fun swingFrames(): Long = swingOffset(seqBar())
    private fun seqStart(): Long = if (masterLen > 0L) masterStart else seqOrigin

    /** Taktlänge für taktsynchrone Effekte: Master-Loop, sonst das laufende Instrumenten-Raster (0 = keins). */
    private fun fxBarLen(): Long = if (masterLen > 0L) masterLen else if (seqPlaying) seqBar() else 0L
    private fun stepFrame(origin: Long, bar: Long, n: Long): Long = origin + Math.floorDiv(n * bar, STEPS.toLong())

    /** ▶ – startet Loops, Sequenzer und Instrumente gemeinsam auf der Eins. */
    fun seqPlay() = transportPlay(false)

    /** ■ – hält alles an (Loops, Sequenzer, Instrumente). */
    fun seqStop() = transportStop()

    /** Pattern-Aufnahme an/aus. Steht der Transport, wird (falls eingeschaltet) ein Takt eingezählt. */
    fun seqToggleRec() {
        if (seqRecording) {
            seqRecording = false
            return
        }
        pushPatternUndo("Pattern-Aufnahme")
        if (!seqPlaying) transportPlay(countIn)
        seqRecording = true
    }

    fun seqClear() {
        pushPatternUndo("Pattern leeren")
        for (row in seq) java.util.Arrays.fill(row, 0f)
        for (p in 0 until PADS) clearNotes(p)
    }

    fun seqHas(p: Int, step: Int): Boolean = seq[p][step] > 0f
    fun seqVel(p: Int, step: Int): Float = seq[p][step]
    fun setSeqVel(p: Int, step: Int, v: Float) {
        if (p in 0 until PADS && step in 0 until STEPS) seq[p][step] = v.coerceIn(0f, 1f)
    }

    fun seqCount(step: Int): Int {
        var c = 0
        for (p in 0 until PADS) if (seq[p][step] > 0f) c++
        return c
    }

    fun seqToggle(p: Int, step: Int) {
        if (p in 0 until PADS && step in 0 until STEPS) seq[p][step] = if (seq[p][step] > 0f) 0f else 1f
    }

    /** Aktuell hörbarer Schritt 0..15, oder -1 wenn gestoppt. */
    fun seqCurrentStep(): Int {
        if (!seqPlaying) return -1
        val bar = seqBar()
        val rel = outClock.frameAt(System.nanoTime(), sampleRate) - seqStart()
        if (rel < 0) return -1
        return Math.floorMod(Math.floorDiv(rel * STEPS, bar), STEPS.toLong()).toInt()
    }

    /** Wird im Mischer-Thread pro Block aufgerufen: schlägt die ONE SHOTS der fälligen Schritte sample-genau an. */
    private fun runSequencer(w: Long, block: Int) {
        if (!seqPlaying) return
        val bar = seqBar()
        if (bar <= 0L) return
        runRoll(w, block)
        val origin = seqStart()
        val sw = swingOffset(bar)
        var n = -Math.floorDiv(-(w - origin) * STEPS, bar) - 1 // ceil, einen früher wegen Swing
        while (true) {
            val base = stepFrame(origin, bar, n)
            if (base >= w + block) break
            val f = if (Math.floorMod(n, 2L) == 1L) base + sw else base
            // Instrumente: ab dem ungeswingten Rasterpunkt, Swing und Humanize je Spur als Verzögerung
            if (base >= w && base < w + block && base >= origin) instStep(n, base, w, bar / STEPS)
            if (f >= w && f < w + block && base >= origin) {
                val step = Math.floorMod(n, STEPS.toLong()).toInt()
                for (p in 0 until PADS) {
                    val vel = seq[p][step]
                    if (vel <= 0f) continue
                    val l = loops.get(p)
                    if (l != null && l.oneShot && !l.muted && audible(p)) {
                        markPrev(l)
                        l.shotGain = vel
                        l.shotStart = f
                    }
                }
            }
            n++
        }
    }

    // ---------------------------------------------------------------- Projekte

    /** Wird nach jeder neuen Mikrofon-Aufnahme aufgerufen (Pad, Samples, Samplerate). */
    var onRecorded: ((Int, FloatArray, Int) -> Unit)? = null

    class PadSave(
        val data: FloatArray?, val oneShot: Boolean, val muted: Boolean,
        val slices: Int = 0, val bars: Float = 1f, val semi: Int = 0, val gain: Float = 1f,
        val free: Boolean = false, val cue: Int = 0, val name: String? = null
    )

    fun snapshotPads(): Array<PadSave> = Array(PADS) { p ->
        val l = loops.get(p)
        PadSave(
            l?.data?.copyOf(), l?.oneShot ?: padOneShot[p], l?.muted ?: false,
            l?.slices?.let { it.size - 1 } ?: 0, l?.bars ?: 1f, l?.semi ?: padSemi[p], l?.gain ?: 1f,
            l?.free ?: false, l?.cue ?: 0, l?.name
        )
    }

    /** Mikrofon-Zähler jetzt (Start einer Aufnahme für Vocal-Chop). */
    fun micMark(): Long = captured

    /** Mikrofon-Proben seit [from] (höchstens [maxSec] s, nur was der Ringpuffer noch hält). */
    fun micSince(from: Long, maxSec: Float = 12f): FloatArray {
        val c = captured
        val rs = ringSize
        if (rs <= 1 || ring.size < rs) return FloatArray(0)
        val n = (c - from).coerceIn(0L, min((maxSec * sampleRate).toLong(), (rs - sampleRate).toLong().coerceAtLeast(0L))).toInt()
        val out = FloatArray(n)
        for (i in 0 until n) out[i] = ring[((c - n + i) % rs).toInt()]
        return out
    }

    private var micTmp = FloatArray(0)
    /** Die zuletzt aufgenommenen [n] Mikrofon-Proben (für Live-Effekte wie den Harmonizer). */
    private fun micLatest(n: Int): FloatArray {
        if (micTmp.size < n) micTmp = FloatArray(n * 2)
        val c = captured
        val rs = ring.size
        for (i in 0 until n) {
            val f = c - n + i
            micTmp[i] = if (f >= 0 && rs > 0) ring[(f % rs).toInt()] else 0f
        }
        return micTmp
    }

    fun masterFrames(): Long = masterLen
    fun masterStartFrame(): Long = masterStart

    /** Zuletzt gerenderter Ausgabe-Frame (Zeitbasis der DJ-Automationen). */
    fun outFrameNow(): Long = written

    /** Schlag-Phase (0..1) des Master-Rasters an einem Ausgabe-Frame, oder -1 ohne Tempo. */
    fun beatPhaseAt(frame: Long): Double {
        val m = masterLen
        if (m <= 0L) return -1.0
        val beat = m / 4.0
        val r = (frame - masterStart).toDouble() / beat
        return r - kotlin.math.floor(r)
    }

    /** Ghost-Producer: Tempo und Takt-Eins hart auf das Deck legen (nur wenn es abweicht). */
    fun ghostLock(bpm: Float, barStart: Long) {
        val nl = (sampleRate * 240.0 / bpm).toLong()
        val ml = masterLen
        val err = if (ml > 0L) { val e = Math.floorMod(barStart - masterStart, ml); min(e, ml - e) } else Long.MAX_VALUE
        if (ml <= 0L || abs(nl - ml) > 2L || err > sampleRate / 400) {
            fixedBpm = bpm
            masterLen = nl
            masterStart = barStart
        }
    }

    /** Tempo setzen und das Raster so legen, dass an [beatFrame] ein Schlag liegt (DJ-Sync ohne Pads). */
    fun setBpmAnchored(bpm: Float, beatFrame: Long) {
        if (masterLen > 0L) {
            setBpm(bpm)
            return
        }
        val b = bpm.coerceIn(40f, 240f)
        fixedBpm = b
        masterLen = (sampleRate * 240.0 / b).toLong()
        masterStart = beatFrame
    }

    /** Ausgabe-Frame, der gerade zu hören ist. */
    fun heardFrame(): Long = outClock.frameAt(System.nanoTime(), sampleRate)

    fun seqSnapshot(): Array<FloatArray> = Array(PADS) { seq[it].copyOf() }

    fun seqHasAny(): Boolean {
        for (row in seq) for (b in row) if (b > 0f) return true
        for (p in 0 until PADS) if (noteCount(p) > 0) return true
        return false
    }

    /** Stellt einen gespeicherten Projektzustand wieder her (alle Loops starten gemeinsam auf der Eins). */
    fun restore(pads: Array<PadSave>, master: Long, bpm: Float, pattern: Array<FloatArray>?) {
        seqStop()
        clearUndo()
        clearSolo()
        resetScenes()
        arrClear()
        songMode = false
        repeatAllUp()
        for (p in 0 until PADS) {
            takes.set(p, null)
            loops.set(p, null)
            java.util.Arrays.fill(seq[p], 0f)
            clearNotes(p)
            padOneShot[p] = false
            rollBars[p] = 1
        }
        fixedBpm = bpm
        masterLen = master
        masterStart = written
        for (p in 0 until min(PADS, pads.size)) {
            val sv = pads[p]
            padOneShot[p] = sv.oneShot
            val d = sv.data ?: continue
            if (d.isEmpty()) continue
            val l = Loop(d)
            l.oneShot = sv.oneShot
            l.muted = sv.muted
            l.start = masterStart
            padSemi[p] = sv.semi
            l.semi = sv.semi
            l.rate = 2.0.pow(sv.semi / 12.0)
            l.gain = sv.gain
            if (sv.slices > 1 && !sv.oneShot) {
                l.slices = IntArray(sv.slices + 1) { (it.toLong() * d.size / sv.slices).toInt() }
                l.bars = sv.bars
                buildSliceBufs(l)
            }
            l.free = sv.free && !sv.oneShot
            l.cue = sv.cue.coerceIn(0, max(0, d.size - 2))
            l.name = sv.name
            if (!l.free) setWarpSource(l)
            loops.set(p, l)
        }
        if (pattern != null) {
            for (p in 0 until min(PADS, pattern.size)) {
                for (k in 0 until min(STEPS, pattern[p].size)) seq[p][k] = pattern[p][k]
            }
        }
        seqSelected = -1
    }

    fun newProject() {
        if (seqPlaying) transportStop()
        restore(Array(PADS) { PadSave(null, false, false) }, 0L, 0f, null)
        resetInstruments()
        arrClear()
        songMode = false
        padFxFromJson(null)
        java.util.Arrays.fill(padInst, -1)
        java.util.Arrays.fill(padInstMask, 7)
        java.util.Arrays.fill(instNoPad, false)
        swing = 0f
    }

    /** Alle Instrumente auf Anfang: Noten, Patterns A–D, Klänge, Spuren, Zusatz-Instrumente. */
    fun resetInstruments() {
        val st = InstState
        st.fromJson(null)                       // Noten, Patterns, Spuren leer
        st.fromJson(org.json.JSONObject())      // alle Regler auf Grundeinstellung
        for (v in 0 until InstState.DV) {
            st.drumTune[v] = 0.5f; st.drumDecay[v] = 0.5f; st.drumLevel[v] = 0.8f; st.drumModel[v] = 0; st.drumMute[v] = false
            java.util.Arrays.fill(st.drumVel[v], 1f)
        }
        java.util.Arrays.fill(st.acidVel, 1f)
        st.drumOn = true; st.drumFx = false; st.drumDrive = 0.15f; st.drumVol = 0.8f; st.drumPreset = -1
        st.acidOn = true; st.acidLen = 16; st.drumLen = 16
        st.scaleType = 0; st.scaleRoot = 0; st.scaleSnap = false
        for ((k, t) in st.synTracks.withIndex()) { t.clear(); t.len = 16; t.on = true; t.fx = true; t.arp = 0; t.transpose = 0; t.soundDefaults(k) }
        st.synCur = 0
        java.util.Arrays.fill(st.curPat, 0)
        // Zusatz-Instrumente aus und zurückgesetzt
        Euclid.on = false; Euclid.density = 0.45f; Euclid.complexity = 0.5f; Euclid.morph = 0.4f; Euclid.level = 0.7f
        Euclid.poly = false; Euclid.kit = 0; java.util.Arrays.fill(Euclid.laneOn, true)
        Atmos.on = false
        Harmonizer.on = false
        Wolf.on = false; Wolf.srcPad = -1; Wolf.presetIdx = -1; Wolf.hold = false
        Architect.on = false; Architect.presetIdx = -1
        for (t in 0 until Architect.T) { java.util.Arrays.fill(Architect.steps[t], 0); java.util.Arrays.fill(Architect.acc[t], false) }
        Orbits.on = false; Orbits.presetIdx = -1
        for (s in Orbits.sats) s.active = false
        for (w in Orbits.wells) w.active = false
        BassLab.mPreset = -1; BassLab.fPreset = -1
        GrooveGen.made = false
        Chaos.armed = false; Chaos.marrow = 0f; Chaos.scratch = 0f
        GrooveOrganism.on = false; GrooveOrganism.frozen = false; java.util.Arrays.fill(GrooveOrganism.locked, false)
        TouchLab.specPlay = false; TouchLab.allOff(); for (r in TouchLab.spec) java.util.Arrays.fill(r, 0f)
        Modular.drone = false; Modular.reset()
        FxGen.stopAll(); Vocoder.on = false; Vocoder.robot = false
        MixMorph.reset()
        VocalChop.clear(); VocalChop.allOff(); VocalChop.patIdx = -1; VocalChop.pitch = 0; VocalChop.stutter = 0; VocalChop.reverse = false
        ChordPad.recorded.clear(); ChordPad.recording = false; ChordPad.root = -1
    }

    /** Rendert das Sequenzer-Pattern als nahtlosen Ein-Takt-Loop. */
    fun renderPattern(): FloatArray? {
        val bar1 = seqBar().toInt()
        if (bar1 <= 0) return null
        var nb = 1
        for (p in 0 until PADS) if (noteCount(p) > 0) nb = max(nb, rollBars[p])
        val bar = bar1 * nb
        val out = FloatArray(bar)
        var any = false
        for (p in 0 until PADS) {
            val l = loops.get(p) ?: continue
            if (!l.oneShot) continue
            val d = l.data
            for (k in 0 until STEPS) {
                val vel = seq[p][k]
                if (vel <= 0f) continue
                any = true
                for (b in 0 until nb) {
                    val st = b * bar1 + ((k.toLong() * bar1) / STEPS).toInt() + if (k % 2 == 1) swingOffset(bar1.toLong()).toInt() else 0
                    for (i in d.indices) {
                        val idx = (st + i) % bar
                        out[idx] += d[i] * vel
                    }
                }
            }
        }
        for (p in 0 until PADS) {
            val l = loops.get(p) ?: continue
            val d = l.data
            if (d.size < 2) continue
            val rb = rollBars[p]
            for (ev in notesOf(p)) {
                any = true
                val rate = 2.0.pow(ev.semi / 12.0)
                val lenF = max(64, (ev.len * bar1).toInt())
                for (rep in 0 until nb / rb) {
                val u = (ev.pos * STEPS) % 2.0
                val st = ((rep * rb + ev.pos) * bar1).toInt() + if (abs(u - 1.0) < 0.25) swingOffset(bar1.toLong()).toInt() else 0
                val a3 = ev.vel
                val rel = (sampleRate * 0.03).toInt()
                var pos = 0.0
                for (i in 0 until lenF + rel) {
                    var i0 = pos.toInt()
                    if (i0 >= d.size - 1) {
                        if (l.oneShot) break
                        pos -= (d.size - 1).toDouble()
                        i0 = pos.toInt().coerceIn(0, d.size - 2)
                    }
                    val fr = (pos - i0).toFloat()
                    var v = (d[i0] + (d[i0 + 1] - d[i0]) * fr) * a3
                    if (i >= lenF) v *= 1f - (i - lenF).toFloat() / rel
                    out[(st + i) % bar] += v
                    pos += rate
                }
                }
            }
        }
        if (!any) return null
        for (i in out.indices) out[i] = softClip(out[i])
        return out
    }

    // ---------------------------------------------------------------- Bewegungs-Aufnahme (XY-Automation)

    const val MOT_IDLE = 0
    const val MOT_ARMED = 1
    const val MOT_REC = 2
    const val MOT_PLAY = 3

    @Volatile var motionState = MOT_IDLE
        private set
    /** Finger liegt wirklich auf der XY-Fläche (hat Vorrang vor der Automation). */
    @Volatile var liveTouch = false
    @Volatile var motCurX = 0.5f
        private set
    @Volatile var motCurY = 0.5f
        private set
    @Volatile var motCurTouch = false
        private set

    private const val MOT_CAP = 40000
    private val motX = FloatArray(MOT_CAP)
    private val motY = FloatArray(MOT_CAP)
    private val motT = BooleanArray(MOT_CAP)
    @Volatile private var motCount = 0
    private var motStart = 0L
    private var motLen = 1L
    private var motBlock = 256
    @Volatile private var motStopReq = false
    private var effX = 0.5f
    private var effY = 0.5f
    private var effTouch = false

    /** REC-Knopf der XY-Fläche: scharf schalten → (Aufnahme) → abspielen → aus. */
    fun motionButton() {
        when (motionState) {
            MOT_IDLE -> motionState = MOT_ARMED
            MOT_ARMED -> motionState = MOT_IDLE
            MOT_REC -> motStopReq = true
            else -> {
                motionState = MOT_IDLE
                motCount = 0
            }
        }
    }

    fun motionSeconds(): Float = when (motionState) {
        MOT_REC -> motCount * motBlock.toFloat() / sampleRate
        MOT_PLAY -> motLen.toFloat() / sampleRate
        else -> 0f
    }

    /** Fortschritt der Wiedergabe 0..1 (oder -1). */
    fun motionProgress(): Float {
        if (motionState != MOT_PLAY || motLen <= 0) return -1f
        val heard = outClock.frameAt(System.nanoTime(), sampleRate)
        return Math.floorMod(heard - motStart, motLen).toFloat() / motLen
    }

    private fun finishMotion() {
        val n = motCount
        if (n < 4) {
            motionState = MOT_IDLE
            motCount = 0
            return
        }
        var len = n.toLong() * motBlock
        val bar = masterLen
        if (bar > 0L) {
            val beat = max(1L, bar / 4)
            len = max(beat, ((len + beat / 2) / beat) * beat)
            motStart = masterStart + Math.floorDiv(motStart - masterStart + beat / 2, beat) * beat
        }
        motLen = len
        motionState = MOT_PLAY
    }

    /** Pro Mischer-Block: Bewegung aufnehmen bzw. abspielen und die wirksamen XY-Werte bestimmen. */
    private fun motionTick(w: Long, block: Int) {
        effX = fxX
        effY = fxY
        effTouch = fxTouch
        when (motionState) {
            MOT_ARMED -> if (liveTouch) {
                motBlock = block
                motCount = 0
                motStart = w
                motionState = MOT_REC
            }
            MOT_REC -> {
                val c = motCount
                if (c < MOT_CAP) {
                    motX[c] = fxX
                    motY[c] = fxY
                    motT[c] = liveTouch
                    motCount = c + 1
                }
                if (motStopReq || motCount >= MOT_CAP) {
                    motStopReq = false
                    finishMotion()
                }
            }
            MOT_PLAY -> {
                val n = motCount
                if (n > 0 && motLen > 0) {
                    val rel = Math.floorMod(w - motStart, motLen)
                    val idx = ((rel * n) / motLen).toInt().coerceIn(0, n - 1)
                    motCurX = motX[idx]
                    motCurY = motY[idx]
                    motCurTouch = motT[idx]
                    if (!liveTouch) {
                        effX = motCurX
                        effY = motCurY
                        effTouch = motCurTouch || fxTouch
                    }
                }
            }
        }
        if (motStopReq && motionState != MOT_REC) motStopReq = false
        // Song-Automation der Effekt-Fläche (eigener Finger hat Vorrang)
        val ax = autoFxX
        val ay = autoFxY
        if (!liveTouch && (!ax.isNaN() || !ay.isNaN())) {
            if (!ax.isNaN()) effX = ax
            if (!ay.isNaN()) effY = ay
            effTouch = true
        }
    }

    // ---------------------------------------------------------------- Effekt-Ziel

    /** -1 = Effekt auf den ganzen Song, sonst nur auf dieses Pad. */
    /** Effekt je Pad an/aus (true = Pad läuft durch den Effekt). */
    val padFx = BooleanArray(PADS) { true }

    /** Lade-Fortschritt je Pad (0..1, -1 = lädt nicht) und was gerade passiert. */
    val padLoadProg = FloatArray(PADS) { -1f }
    val padLoadText = Array(PADS) { "" }

    /** SELECT in der Pad-Ansicht: nur dieses Pad läuft durch die Effekt-Fläche (-1 = wie eingestellt). */
    @Volatile var fxOnlyPad = -1

    private fun toFx(p: Int): Boolean { val o = fxOnlyPad; return if (o >= 0) o == p else padFx[p] }

    fun setAllFx(on: Boolean) {
        for (p in 0 until PADS) padFx[p] = on
    }

    // ---------------------------------------------------------------- Tastatur (Stimmen)

    private class Voice {
        var data: FloatArray = FloatArray(0)
        var pos = 0.0
        var rate = 1.0
        var loop = false
        var gain = 1f
        var releasing = false
        var active = false
        var pad = -1
        var id = 0
        var vel = 1f
        var wait = 0
        var offFrame = Long.MAX_VALUE
    }

    private val voices = Array(16) { Voice() }
    private val voiceLock = Any()
    private var voiceIds = 0

    private fun startVoice(data: FloatArray, pad: Int, rate: Double, loop: Boolean, from: Double = 0.0): Int {
        if (data.size < 2) return -1
        synchronized(voiceLock) {
            var v = voices.firstOrNull { !it.active }
            if (v == null) v = voices.minByOrNull { it.id }!!
            v.data = data
            v.pos = from.coerceIn(0.0, (data.size - 2).toDouble())
            v.rate = rate
            v.loop = loop
            v.gain = 1f
            v.releasing = false
            v.pad = pad
            v.vel = 1f
            v.wait = 0
            v.offFrame = Long.MAX_VALUE
            v.id = ++voiceIds
            v.active = true
            return v.id
        }
    }

    /** Spielt das Sample eines Pads in einer Tonhöhe (Halbtöne relativ zum Original). */
    fun noteOn(p: Int, semi: Int): Int {
        val l = loops.get(p) ?: return -1
        val sb = l.sliceBufs
        if (sb != null) {
            val k = semi - SLICE_BASE
            return if (k in sb.indices) startVoice(sb[k], p, 1.0, false) else -1
        }
        return startVoice(l.data, p, 2.0.pow(semi / 12.0), !l.oneShot)
    }

    fun noteOff(id: Int) {
        synchronized(voiceLock) {
            for (v in voices) if (v.active && v.id == id) v.releasing = true
        }
    }

    fun allNotesOff() {
        synchronized(voiceLock) {
            for (v in voices) if (v.active) v.releasing = true
        }
    }

    /** Vorhören eines Ausschnitts (Wave-Editor). */
    fun preview(data: FloatArray): Int = startVoice(data, -1, 1.0, false)

    /** Vorhören mit anderer Geschwindigkeit (Pitch ohne Keylock). */
    fun previewRate(data: FloatArray, rate: Double, loop: Boolean): Int = startVoice(data, -1, rate, loop)

    /**
     * Pitch wie am DJ-Pult: [semi] Halbtöne schneller/langsamer.
     * Ohne Keylock ändern sich Tempo und Tonhöhe, mit Keylock nur das Tempo (Tonhöhe bleibt).
     */
    fun pitchProcess(x: FloatArray, semi: Float, keylock: Boolean): FloatArray {
        if (semi == 0f || x.size < 64) return x
        val f = 2.0.pow(semi / 12.0)
        val n = max(64, (x.size / f).toInt())
        return if (keylock) Warp.stretch(x, n, sampleRate) else Warp.resampleLen(x, n)
    }

    /** Endlos-Vorhören (Wave-Editor): [data] enthält am Ende eine Kopie des ersten Samples,
     *  damit der Übergang E→S exakt ohne ausgelassenes Sample läuft. */
    fun previewLoop(data: FloatArray): Int = startVoice(data, -1, 1.0, true)

    /** Abspielposition (Frames) einer Stimme, oder -1 wenn sie nicht mehr klingt. */
    fun voicePos(id: Int): Double = synchronized(voiceLock) {
        val v = voices.firstOrNull { it.active && it.id == id && !it.releasing }
        v?.pos ?: -1.0
    }

    private fun renderVoices(out: FloatArray, bus: FloatArray, block: Int, w: Long, chain: BooleanArray, padBufs: Array<FloatArray>) {
        synchronized(voiceLock) {
            val relStep = 1f / (0.12f * sampleRate)
            for (v in voices) {
                if (!v.active) continue
                val d = v.data
                val len = d.size
                val dst = if (v.pad in 0 until PADS && chain[v.pad]) padBufs[v.pad] else if (v.pad >= 0 && toFx(v.pad)) bus else out
                val pg = if (v.pad in 0 until PADS) (loops.get(v.pad)?.gain ?: 1f) else 1f
                var peak = 0f
                for (i in 0 until block) {
                    if (v.wait > 0) {
                        v.wait--
                        continue
                    }
                    if (!v.releasing && w + i >= v.offFrame) v.releasing = true
                    var i0 = v.pos.toInt()
                    if (i0 >= len - 1) {
                        if (v.loop) {
                            v.pos -= (len - 1).toDouble()
                            i0 = v.pos.toInt().coerceIn(0, len - 2)
                        } else {
                            v.active = false
                            break
                        }
                    }
                    val fr = (v.pos - i0).toFloat()
                    val sm = (d[i0] + (d[i0 + 1] - d[i0]) * fr) * v.gain * v.vel * pg
                    dst[i] += sm
                    val a = abs(sm)
                    if (a > peak) peak = a
                    if (v.releasing) {
                        v.gain -= relStep
                        if (v.gain <= 0f) {
                            v.active = false
                            break
                        }
                    }
                    v.pos += v.rate
                }
                if (v.pad in 0 until PADS) levels[v.pad] = max(levels[v.pad], peak)
            }
        }
    }

    // ---------------------------------------------------------------- Matrix / Piano-Roll (Tastatur-Aufnahme)

    /** Eine Note: Position und Länge in Takten (frei, nicht zwingend auf Raster), Halbton, Lautstärke. */
    class NoteEv(var pos: Double, var len: Double, var semi: Int, var vel: Float, var group: Int = 0, val id: Int = nextNoteId()) {
        /** Ausgabe-Frame, vor dem die Note nicht (nochmal) ausgelöst wird – verhindert Doppelschlag nach Live-Aufnahme. */
        @Volatile var validFrom: Long = Long.MIN_VALUE
        var startHeard: Long = 0L
    }

    private var noteIds = 0
    @Synchronized private fun nextNoteId(): Int = ++noteIds
    private var groupIds = 0
    private val notes = Array(PADS) { ArrayList<NoteEv>() }
    private val notesLock = Any()
    /** Länge der Matrix je Pad in Takten (1, 2, 4, 8). */
    val rollBars = IntArray(PADS) { 1 }
    /** Raster bei der Aufnahme: 0 = frei, sonst Teilung pro Takt (4, 8, 16, 32). */
    @Volatile var rollQuant = 16

    private fun qPos(v: Double, q: Int): Double = if (q <= 0) v else kotlin.math.round(v * q) / q
    private fun qLen(v: Double, q: Int): Double = if (q <= 0) max(1.0 / 64, v) else max(1.0 / q, kotlin.math.round(v * q) / q)

    /** Beginnt eine Note in der Pattern-Aufnahme (nur wenn REC Pattern läuft). */
    fun recordNoteOn(p: Int, semi: Int): NoteEv? {
        if (!recLive() || p !in 0 until PADS) return null
        val bar = seqBar()
        val origin = seqStart()
        val bars = rollBars[p]
        val loopLen = bar * bars
        val heard = outClock.frameAt(System.nanoTime(), sampleRate)
        val rel = Math.floorMod(heard - origin, loopLen)
        var pos = rel.toDouble() / bar
        pos = qPos(pos, rollQuant)
        if (pos >= bars) pos -= bars
        val ev = NoteEv(pos, 1.0 / max(4, rollQuant), semi, 1f)
        ev.startHeard = heard
        // in diesem Durchlauf schon live gespielt → erst im nächsten Durchlauf wieder auslösen
        ev.validFrom = heard + loopLen / 2
        synchronized(notesLock) {
            notes[p].removeAll { abs(it.pos - ev.pos) < 1e-6 && it.semi == semi }
            notes[p].add(ev)
        }
        return ev
    }

    fun recordNoteOff(ev: NoteEv) {
        val bar = seqBar()
        val heard = outClock.frameAt(System.nanoTime(), sampleRate)
        val raw = max(1L, heard - ev.startHeard).toDouble() / bar
        ev.len = qLen(raw, rollQuant)
    }

    // ---------------------------------------------------------------- Drum-Modus (Einspielen auf ⚡-Pads)

    /** Drum-Modus: Anschläge auf ⚡-Pads werden bei laufender Aufnahme als Noten mit feinem Timing aufgenommen. */
    @Volatile var drumRec = false
    /** Länge der Drum-Spur in Takten (1, 2, 4, 8). */
    @Volatile var drumBars = 2

    fun padName(p: Int): String? = loops.get(p)?.name

    /** Drumset auf mehrere Pads legen (alle als ⚡ One-Shot) – ein Undo-Schritt. */
    fun loadKit(pads: List<Int>, data: List<FloatArray>, names: List<String?>) {
        if (pads.isEmpty()) return
        pushPadUndo("Drumset laden", *pads.toIntArray())
        for (k in pads.indices) {
            val p = pads[k]
            if (p !in 0 until PADS || k >= data.size) continue
            padOneShot[p] = true
            importLoopRaw(p, data[k])
            loops.get(p)?.name = names.getOrNull(k)
        }
    }
    fun setPadName(p: Int, n: String?) { loops.get(p)?.name = n }

    /** Ein Anschlag als Note: Position auf [rollQuant] gerastert, Länge = ganzer Klang (wird nicht abgeschnitten). */
    private fun recordHit(p: Int, vel: Float, l: Loop, touchNanos: Long = 0L) {
        val bar = seqBar()
        if (bar <= 0L) return
        if (rollBars[p] != drumBars) fitRollBars(p, drumBars)
        val origin = seqStart()
        val bars = rollBars[p]
        val loopLen = bar * bars
        val heard = heardAtTouch(touchNanos)
        val rel = Math.floorMod(heard - origin, loopLen)
        var pos = qPos(rel.toDouble() / bar, rollQuant)
        if (pos >= bars) pos -= bars
        val dur = (l.data.size - l.cue) / l.rate / bar
        val ev = NoteEv(pos, dur.coerceIn(1.0 / 16, bars.toDouble()), padSemi[p], vel.coerceIn(0.05f, 1f))
        ev.startHeard = heard
        ev.validFrom = heard + loopLen / 2
        synchronized(notesLock) {
            notes[p].removeAll { abs(it.pos - ev.pos) < 1.0 / 128 }
            notes[p].add(ev)
        }
        editVersion++
    }

    /** Spur-Länge ändern: länger = vorhandenes Muster wiederholen, kürzer = abschneiden. */
    private fun fitRollBars(p: Int, bars: Int) {
        val old = rollBars[p]
        synchronized(notesLock) {
            if (bars > old && notes[p].isNotEmpty()) {
                val base = notes[p].toList()
                var k = 1
                while (k * old < bars) {
                    for (n in base) if (n.pos + k * old < bars) notes[p].add(NoteEv(n.pos + k * old, n.len, n.semi, n.vel))
                    k++
                }
            } else if (bars < old) notes[p].removeAll { it.pos >= bars }
            rollBars[p] = bars
        }
    }

    /** Länge der Drum-Spur für alle ⚡-Pads setzen. */
    fun changeDrumBars(bars: Int) {
        pushPatternUndo("Drum-Länge $bars Takte")
        drumBars = bars
        for (p in 0 until PADS) if (isOneShot(p) && (loops.get(p) != null || noteCount(p) > 0)) fitRollBars(p, bars)
    }

    /** Eingespielte Anschläge nachträglich aufs Raster ziehen (q Teilungen pro Takt, z. B. 2, 4, 8, 12, 16). Liefert die Anzahl. */
    fun quantizeHits(q: Int, strength: Float = 1f): Int {
        if (q <= 0) return 0
        pushPatternUndo("Drums quantisieren 1/$q")
        var n = 0
        synchronized(notesLock) {
            for (p in 0 until PADS) {
                if (!isOneShot(p) || notes[p].isEmpty()) continue
                val bars = rollBars[p].toDouble()
                for (ev in notes[p]) {
                    var t = ev.pos + (qPos(ev.pos, q) - ev.pos) * strength
                    if (t >= bars) t -= bars
                    if (t < 0) t += bars
                    ev.pos = t
                    n++
                }
                // doppelte Schläge auf derselben Stelle zusammenfassen (lauterer bleibt)
                val keep = HashMap<Long, NoteEv>()
                for (ev in notes[p]) {
                    val k = kotlin.math.round(ev.pos * 1024).toLong()
                    val o = keep[k]
                    if (o == null || ev.vel > o.vel) keep[k] = ev
                }
                notes[p].retainAll { keep.containsValue(it) }
            }
        }
        return n
    }

    /** Eingespielte Anschläge löschen (ein Pad oder alle ⚡-Pads). */
    fun clearHits(p: Int) {
        pushPatternUndo(if (p >= 0) "Drum-Spur Pad ${p + 1} leeren" else "Alle Drum-Spuren leeren")
        for (q in 0 until PADS) if (q == p || (p < 0 && isOneShot(q))) {
            clearNotes(q)
            java.util.Arrays.fill(seq[q], 0f)
        }
    }

    /** Position in der Drum-Spur 0..1 (oder -1). */
    fun drumProgress(): Float {
        if (!seqPlaying) return -1f
        val loopLen = seqBar() * drumBars
        val rel = heardNow() - seqStart()
        if (rel < 0) return -1f
        return Math.floorMod(rel, loopLen).toFloat() / loopLen
    }

    /** Läuft gerade der Einzähler? */
    fun countingIn(): Boolean = countTo != Long.MIN_VALUE && seqPlaying && heardNow() < countTo

    /** Sequenzer-Anzeige: liegt im ersten Takt eine Note auf diesem 1/16-Schritt? */
    fun noteAt(p: Int, step: Int): Boolean {
        if (p !in 0 until PADS) return false
        synchronized(notesLock) { return notes[p].any { ((it.pos * STEPS).toInt() % STEPS) == step } }
    }

    fun noteCount(p: Int): Int = if (p in 0 until PADS) synchronized(notesLock) { notes[p].size } else 0

    /** Kopie der Noten eines Pads (für Matrix-Ansicht). */
    fun notesOf(p: Int): List<NoteEv> = synchronized(notesLock) { notes[p].map { NoteEv(it.pos, it.len, it.semi, it.vel, it.group, it.id) } }

    /** Für Projekte: [Position in 1/16, Halbton, Länge in 1/16, Lautstärke] je Note. */
    fun getNotes(p: Int): List<FloatArray> = synchronized(notesLock) {
        notes[p].map { floatArrayOf((it.pos * STEPS).toFloat(), it.semi.toFloat(), (it.len * STEPS).toFloat(), it.vel, it.group.toFloat()) }
    }

    fun setNotes(p: Int, list: List<FloatArray>) {
        synchronized(notesLock) {
            notes[p].clear()
            for (a in list) if (a.size >= 4) {
                val g = if (a.size >= 5) a[4].toInt() else 0
                if (g > groupIds) groupIds = g
                notes[p].add(NoteEv(a[0] / STEPS.toDouble(), a[2] / STEPS.toDouble(), a[1].toInt(), a[3], g))
            }
        }
    }

    fun clearNotes(p: Int) {
        synchronized(notesLock) { notes[p].clear() }
    }

    /** Matrix: Note setzen oder (falls dort schon eine liegt) löschen. */
    fun toggleNote(p: Int, pos: Double, semi: Int, len: Double) {
        synchronized(notesLock) {
            val hit = notes[p].firstOrNull { it.semi == semi && pos >= it.pos - 1e-6 && pos < it.pos + it.len - 1e-6 }
            if (hit != null) notes[p].remove(hit) else notes[p].add(NoteEv(pos, len, semi, 1f))
        }
    }

    /** Entfernt die Note, die an dieser Stelle liegt. */
    fun removeNoteAt(p: Int, pos: Double, semi: Int): Boolean = synchronized(notesLock) {
        val hit = notes[p].firstOrNull { it.semi == semi && pos >= it.pos - 1e-6 && pos < it.pos + it.len - 1e-6 }
        if (hit != null) notes[p].remove(hit)
        hit != null
    }

    // ---------------------------------------------------------------- Piano-Roll bearbeiten (Auswahl, Kopieren, Gruppen)

    /** Noten mit diesen IDs (Kopien). */
    fun notesById(p: Int, ids: Set<Int>): List<NoteEv> = synchronized(notesLock) {
        notes[p].filter { it.id in ids }.map { NoteEv(it.pos, it.len, it.semi, it.vel, it.group, it.id) }
    }

    /** Verschiebt Noten um dPos Takte und dSemi Halbtöne (mit Umbruch am Ende der Matrix). */
    fun moveNotes(p: Int, ids: Set<Int>, dPos: Double, dSemi: Int) {
        synchronized(notesLock) {
            val bars = rollBars[p].toDouble()
            for (n in notes[p]) {
                if (n.id !in ids) continue
                var np = n.pos + dPos
                np = ((np % bars) + bars) % bars
                n.pos = np
                n.semi = (n.semi + dSemi).coerceIn(-48, 48)
            }
        }
    }

    /** Länge einer Note ändern (in Takten). */
    fun setNoteLen(p: Int, id: Int, len: Double) {
        synchronized(notesLock) { notes[p].firstOrNull { it.id == id }?.len = max(1.0 / 64, len) }
    }

    fun setNoteVel(p: Int, ids: Set<Int>, vel: Float) {
        synchronized(notesLock) { for (n in notes[p]) if (n.id in ids) n.vel = vel.coerceIn(0.05f, 1f) }
    }

    fun deleteNotes(p: Int, ids: Set<Int>) {
        synchronized(notesLock) { notes[p].removeAll { it.id in ids } }
    }

    /** Fügt Noten ein (Positionen in Takten) und liefert ihre neuen IDs. Gruppen bleiben als neue Gruppen erhalten. */
    fun addNotes(p: Int, list: List<NoteEv>): Set<Int> {
        val out = HashSet<Int>()
        synchronized(notesLock) {
            val bars = rollBars[p].toDouble()
            val gmap = HashMap<Int, Int>()
            for (n in list) {
                if (n.pos < 0 || n.pos >= bars) continue
                val g = if (n.group > 0) gmap.getOrPut(n.group) { ++groupIds } else 0
                notes[p].removeAll { abs(it.pos - n.pos) < 1e-6 && it.semi == n.semi }
                val ev = NoteEv(n.pos, min(n.len, bars - n.pos).coerceAtLeast(1.0 / 64), n.semi, n.vel, g)
                notes[p].add(ev)
                out.add(ev.id)
            }
        }
        return out
    }

    /** Gruppieren: alle gleiche Gruppe – oder (wenn schon eine Gruppe) auflösen. Liefert true = gruppiert. */
    fun toggleGroup(p: Int, ids: Set<Int>): Boolean {
        synchronized(notesLock) {
            val sel = notes[p].filter { it.id in ids }
            if (sel.isEmpty()) return false
            val g0 = sel[0].group
            val same = g0 > 0 && sel.all { it.group == g0 } && notes[p].none { it.group == g0 && it.id !in ids }
            return if (same) {
                for (n in sel) n.group = 0
                false
            } else {
                val g = ++groupIds
                for (n in sel) n.group = g
                true
            }
        }
    }

    /** IDs aller Noten derselben Gruppen (Auswahl erweitert sich auf ganze Gruppen). */
    fun expandGroups(p: Int, ids: Set<Int>): Set<Int> = synchronized(notesLock) {
        val gs = notes[p].filter { it.id in ids && it.group > 0 }.map { it.group }.toSet()
        if (gs.isEmpty()) ids else ids + notes[p].filter { it.group in gs }.map { it.id }
    }

    /** Nachträglich quantisieren: Positionen und Längen aufs Raster (q Teilungen pro Takt) – nur [ids], wenn angegeben. */
    fun quantizeNotes(p: Int, q: Int, ids: Set<Int>? = null) {
        if (q <= 0) return
        synchronized(notesLock) {
            val bars = rollBars[p].toDouble()
            for (n in notes[p]) {
                if (ids != null && n.id !in ids) continue
                n.pos = qPos(n.pos, q)
                if (n.pos >= bars) n.pos -= bars
                n.len = qLen(n.len, q)
            }
            // doppelte Noten nach dem Quantisieren entfernen
            val seen = HashSet<String>()
            notes[p].removeAll { !seen.add("${it.semi}@${kotlin.math.round(it.pos * 1024)}") }
        }
    }

    fun setRollBars(p: Int, bars: Int) {
        rollBars[p] = bars
        synchronized(notesLock) { notes[p].removeAll { it.pos >= bars } }
    }

    /** Fortschritt in der Matrix eines Pads 0..1 (oder -1). */
    fun rollProgress(p: Int): Float {
        if (!seqPlaying) return -1f
        val loopLen = seqBar() * rollBars[p]
        val rel = outClock.frameAt(System.nanoTime(), sampleRate) - seqStart()
        if (rel < 0) return -1f
        return Math.floorMod(rel, loopLen).toFloat() / loopLen
    }

    /** Spielt fällige Matrix-Noten sample-genau über die Stimmen. */
    private fun runRoll(w: Long, block: Int) {
        val bar = seqBar()
        if (bar <= 0L) return
        val origin = seqStart()
        val end = w + block
        synchronized(notesLock) {
            for (p in 0 until PADS) {
                val list = notes[p]
                if (list.isEmpty()) continue
                val l = loops.get(p) ?: continue
                if (l.muted || !audible(p)) continue
                val loopLen = bar * rollBars[p]
                for (ev in list) {
                    // Swing: Noten auf ungeraden 1/16 nach hinten schieben
                    val u = (ev.pos * STEPS) % 2.0
                    val off = (ev.pos * bar).toLong() + if (abs(u - 1.0) < 0.25) swingOffset(bar) else 0L
                    val k = -Math.floorDiv(-(w - origin - off), loopLen)
                    val f = origin + k * loopLen + off
                    if (f >= end || f < w || f < origin) continue
                    if (f < ev.validFrom) continue
                    val sb = l.sliceBufs
                    val id = if (sb != null) {
                        val k = ev.semi - SLICE_BASE
                        if (k !in sb.indices) continue
                        startVoice(sb[k], p, 1.0, false)
                    } else startVoice(l.data, p, 2.0.pow((ev.semi + 0) / 12.0), !l.oneShot, if (l.oneShot) l.cue.toDouble() else 0.0)
                    if (id < 0) continue
                    synchronized(voiceLock) {
                        for (v in voices) if (v.id == id) {
                            v.wait = (f - w).toInt().coerceAtLeast(0)
                            v.vel = ev.vel
                            v.offFrame = f + max(64L, (ev.len * bar).toLong())
                        }
                    }
                }
            }
        }
    }

    /** Feste Tonhöhe eines Pads (wirkt auf ONE SHOTS, auch im Sequenzer). */
    val padSemi = IntArray(PADS)

    fun setPadPitch(p: Int, semi: Int) {
        padSemi[p] = semi
        val l = loops.get(p) ?: return
        l.semi = semi
        l.rate = 2.0.pow(semi / 12.0)
    }

    // ---------------------------------------------------------------- Wave-Editor

    /** Schlägt die passende Länge in Takten (¼ … 8) für eine Länge in Frames vor. */
    fun suggestBars(frames: Int): Float {
        val m = masterLen
        if (m <= 0L) return 1f
        val opts = floatArrayOf(0.25f, 0.5f, 1f, 2f, 4f, 8f)
        var best = 1f
        var err = Double.MAX_VALUE
        for (o in opts) {
            val e = abs(kotlin.math.ln(frames.toDouble() / (m * o)))
            if (e < err) {
                err = e
                best = o
            }
        }
        return best
    }

    fun padSlices(p: Int): Int = loops.get(p)?.slices?.let { it.size - 1 } ?: 0
    fun padBars(p: Int): Float = loops.get(p)?.bars ?: 1f
    fun hasTempo(): Boolean = masterLen > 0L

    /** Schneidet einen Pad-Inhalt zu und zerlegt ihn optional in Slices, die dem Tempo folgen. */
    fun applyEdit(p: Int, start: Int, end: Int, slices: Int, bars: Float, pitch: Float = 0f, keylock: Boolean = false) {
        val l = loops.get(p) ?: return
        val slicing = !l.oneShot && slices > 1
        pushUndo(if (slicing) "Slices Pad ${p + 1}" else "Wave-Editor Pad ${p + 1}", intArrayOf(p), slicing)
        val s0 = start.coerceIn(0, max(0, l.data.size - 2))
        val e0 = end.coerceIn(s0 + 2, l.data.size)
        val data = pitchProcess(l.data.copyOfRange(s0, e0), pitch, keylock)
        if (l.oneShot || slices <= 1) {
            padOneShot[p] = l.oneShot
            val semi = l.semi
            if (l.free && !l.oneShot) {
                // Original-Tempo-Pad bleibt frei (neue Länge durch Pitch bleibt erhalten)
                importFree(p, data)
                return
            }
            val m = masterLen
            if (!l.oneShot && m > 0L && bars > 0f) {
                // Loop zuschneiden: Auswahl exakt auf [bars] Takte bringen (minimal dehnen statt
                // Stille anhängen oder abschneiden) – so läuft der Loop sauber im Raster
                val target = max(64L, (bars * m).toLong()).toInt()
                val fit = if (abs(data.size - target) <= 2) data.copyOf(target) else Warp.stretch(data, target, sampleRate)
                val fade = min(fit.size / 4, sampleRate * FADE_MS / 1000)
                for (i in 0 until fade) {
                    val g = i.toFloat() / fade
                    fit[i] *= g
                    fit[fit.size - 1 - i] *= g
                }
                val loop = Loop(fit)
                val heard = outClock.frameAt(System.nanoTime(), sampleRate)
                loop.start = masterStart + Math.floorDiv(heard - masterStart, fit.size.toLong()) * fit.size
                loop.muted = l.muted
                loop.gain = l.gain
                takes.set(p, null)
                setWarpSource(loop)
                loops.set(p, loop)
                return
            }
            importLoopRaw(p, data)
            if (l.oneShot) setPadPitch(p, semi)
            return
        }
        val len = data.size
        val fade = min(len / 4, sampleRate * FADE_MS / 1000)
        for (i in 0 until fade) {
            val g = i.toFloat() / fade
            data[i] *= g
            data[len - 1 - i] *= g
        }
        val loop = Loop(data)
        loop.slices = IntArray(slices + 1) { (it.toLong() * len / slices).toInt() }
        if (masterLen <= 0L) {
            masterLen = len.toLong()
            masterStart = written
            loop.bars = 1f
        } else {
            loop.bars = bars
        }
        val tl = max(1L, (masterLen * loop.bars).toLong())
        val heard = outClock.frameAt(System.nanoTime(), sampleRate)
        loop.start = masterStart + Math.floorDiv(heard - masterStart, tl) * tl
        loop.muted = l.muted
        loop.gain = l.gain
        buildSliceBufs(loop)
        takes.set(p, null)
        loops.set(p, loop)
        writeSliceNotes(p, slices, loop.bars)
    }

    /** Schneidet die Slices eines Loops als eigene Puffer aus (kurze Ein-/Ausblende gegen Knacksen). */
    fun buildSliceBufs(l: Loop) {
        val sl = l.slices
        if (sl == null || sl.size < 3) { l.sliceBufs = null; return }
        val d = l.data
        l.sliceBufs = Array(sl.size - 1) { k ->
            val a = sl[k].coerceIn(0, d.size)
            val b = sl[k + 1].coerceIn(a, d.size)
            val buf = d.copyOfRange(a, b)
            val f = min(96, buf.size / 4)
            for (i in 0 until f) {
                val g = i.toFloat() / f
                buf[i] *= g
                buf[buf.size - 1 - i] *= g
            }
            buf
        }
    }

    /** Slice → Taste: Slice 1 liegt auf C4 (Halbton 0), jeder weitere einen Halbton höher. */
    const val SLICE_BASE = 0

    /** Bildet die Slices als Noten in der Piano-Roll ab – in Originalreihenfolge auf ihrem Rasterplatz. */
    fun writeSliceNotes(p: Int, n: Int, bars: Float) {
        if (n < 2) return
        val rb = max(1, kotlin.math.ceil(bars.toDouble()).toInt()).coerceAtMost(16)
        val reps = max(1, kotlin.math.round(rb / bars.toDouble()).toInt())
        val sliceLen = bars.toDouble() / n
        synchronized(notesLock) {
            rollBars[p] = rb
            notes[p].clear()
            for (r in 0 until reps) for (k in 0 until n) {
                val pos = r * bars.toDouble() + k * sliceLen
                if (pos >= rb - 1e-9) continue
                notes[p].add(NoteEv(pos, sliceLen, SLICE_BASE + k, 1f))
            }
        }
    }

    /** Slice-Nummer (0-basiert) für einen Halbton, oder -1. */
    fun sliceOf(p: Int, semi: Int): Int {
        val b = loops.get(p)?.sliceBufs ?: return -1
        val k = semi - SLICE_BASE
        return if (k in b.indices) k else -1
    }

    /** Getrennte Stems als Loops auf freie Pads – synchron zum Quell-Pad, das stumm geschaltet wird. Liefert die Ziel-Pads. */
    fun stemsToPads(p: Int, stems: Array<FloatArray>, names: Array<String>, maxPad: Int): List<Int> {
        val l = loops.get(p) ?: return emptyList()
        val free = (0 until maxPad).filter { it != p && loops.get(it) == null && takes.get(it) == null }
        if (free.size < stems.size) return emptyList()
        val targets = free.take(stems.size)
        pushPadUndo("Stems Pad ${p + 1}", *(targets + p).toIntArray())
        val wasOn = !l.muted
        for ((i, q) in targets.withIndex()) {
            val c = cloneLoop(l, stems[i])
            c.src = null
            c.srcPre = null
            c.name = names[i]
            c.muted = !wasOn
            padOneShot[q] = false
            padSemi[q] = padSemi[p]
            loops.set(q, c)
        }
        l.muted = true
        return targets
    }

    /** Einzelne Samples (z. B. Vocal-Chops) als ⚡ One-Shots auf freie Pads legen. Liefert die Anzahl. */
    fun samplesToPads(parts: List<FloatArray>, maxPad: Int, undoName: String): Int {
        val mp = maxPad.coerceAtMost(PADS)
        pushPadUndo(undoName, *IntArray(mp) { it })
        var q = 0
        var count = 0
        for (d in parts) {
            while (q < mp && (loops.get(q) != null || takes.get(q) != null || padInst[q] >= 0)) q++
            if (q >= mp) break
            if (d.size < 64) continue
            padOneShot[q] = true
            importLoopRaw(q, d.copyOf())
            count++
            q++
        }
        return count
    }

    /** Die 16 Slicer-Stücke als ⚡ One-Shots auf freie Pads legen. */
    fun slicerToPads(maxPad: Int): Int {
        val d = Slicer.data ?: return 0
        pushPadUndo("Slicer → Pads", *IntArray(maxPad.coerceAtMost(PADS)) { it })
        var q = 0
        var count = 0
        for (k in 0 until Slicer.N) {
            while (q < maxPad && loops.get(q) != null) q++
            if (q >= maxPad) break
            val a = Slicer.bounds[k]
            val b = Slicer.bounds[k + 1]
            if (b - a < 8) continue
            padOneShot[q] = true
            importLoopRaw(q, d.copyOfRange(a, b))
            count++
            q++
        }
        return count
    }

    /** Verteilt die Slices eines Ausschnitts als ONE SHOTS auf freie Pads. Gibt die Anzahl zurück. */
    fun distributeSlices(p: Int, start: Int, end: Int, n: Int, maxPad: Int): Int {
        val l = loops.get(p) ?: return 0
        val s0 = start.coerceIn(0, max(0, l.data.size - 2))
        val e0 = end.coerceIn(s0 + 2, l.data.size)
        val len = e0 - s0
        pushPadUndo("Slices auf Pads", *IntArray(maxPad.coerceAtMost(PADS)) { it })
        var q = 0
        var count = 0
        for (k in 0 until n) {
            while (q < maxPad && (q == p || loops.get(q) != null)) q++
            if (q >= maxPad) break
            val a = s0 + (k.toLong() * len / n).toInt()
            val b = s0 + ((k + 1).toLong() * len / n).toInt()
            if (b - a < 2) continue
            padOneShot[q] = true
            importLoopRaw(q, l.data.copyOfRange(a, b))
            count++
            q++
        }
        return count
    }

    // ---------------------------------------------------------------- Analyse (Spektrum-Anzeigen)
    private const val SCOPE = 4096
    private val scope = FloatArray(SCOPE)
    @Volatile private var scopeW = 0

    /** Die letzten dst.size Samples des Master-Ausgangs. */
    fun copyOutput(dst: FloatArray) {
        val w = scopeW
        val n = dst.size
        for (i in 0 until n) dst[i] = scope[(w - n + i) and (SCOPE - 1)]
    }

    /** Die letzten dst.size Samples vom Mikrofon. */
    fun copyInput(dst: FloatArray) {
        val c = captured
        val n = dst.size
        val rs = ringSize
        if (ring.size < rs) return
        for (i in 0 until n) {
            val f = c - n + i
            dst[i] = if (f >= 0) ring[(f % rs).toInt()] else 0f
        }
    }

    // ---------------------------------------------------------------- Song-Aufnahme (Master-Ausgang)
    const val SONG_MAX_MINUTES = 15
    @Volatile var songRecording = false
        private set
    private val songLock = Any()
    private val songChunks = ArrayList<ShortArray>()
    private var songFrames = 0L

    /** Song-Aufnahme ohne Effekte (trocken). */
    @Volatile var songDry = false

    fun songStart(dry: Boolean = false) {
        songDry = dry
        synchronized(songLock) {
            songChunks.clear()
            songFrames = 0L
        }
        songRecording = true
    }

    /** Beendet die Song-Aufnahme und liefert sie als 16-Bit-Samples (mono). */
    fun songStop(): ShortArray? {
        if (!songRecording) return null
        songRecording = false
        synchronized(songLock) {
            if (songFrames <= 0L) return null
            val out = ShortArray(songFrames.toInt())
            var pos = 0
            val chunk = sampleRate
            for (c in songChunks) {
                val n = min(chunk, out.size - pos)
                if (n <= 0) break
                System.arraycopy(c, 0, out, pos, n)
                pos += n
            }
            songChunks.clear()
            songFrames = 0L
            return out
        }
    }

    fun songSeconds(): Float = synchronized(songLock) { songFrames.toFloat() / sampleRate }

    private fun songAppend(buf: FloatArray, n: Int) {
        synchronized(songLock) {
            val max = sampleRate.toLong() * 60L * SONG_MAX_MINUTES
            val chunk = sampleRate
            for (i in 0 until n) {
                if (songFrames >= max) break
                val ci = (songFrames / chunk).toInt()
                if (ci >= songChunks.size) songChunks.add(ShortArray(chunk))
                songChunks[ci][(songFrames % chunk).toInt()] = (buf[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                songFrames++
            }
        }
    }

    /** Modus je Pad: true = ONE SHOT, false = LOOP. */
    val padOneShot = BooleanArray(PADS)

    @Volatile var running = false
        private set
    @Volatile var error: String? = null
        private set
    var sampleRate = 48000
        private set

    private val loops = AtomicReferenceArray<Loop?>(PADS)
    private val takes = AtomicReferenceArray<Take?>(PADS)

    /** Pegel pro Pad (0..1+), für die Lichteffekte. */
    val levels = FloatArray(PADS)
    @Volatile var inputLevel = 0f
        private set
    @Volatile var outputLevel = 0f
        private set

    private val inClock = FrameClock()
    private val outClock = FrameClock()
    @Volatile private var captured = 0L
    @Volatile private var written = 0L
    private var ring = FloatArray(0)
    private var ringSize = 1

    /** Taktraster: der erste Loop legt Länge und Phase fest, alle anderen rasten darauf ein. */
    @Volatile private var masterLen = 0L
    /** Länge eines Schlags in Frames (0 = kein Tempo). */
    fun beatLen(): Double = if (masterLen > 0L) masterLen / 4.0 else 0.0
    /** Schlaglänge im Instrumenten-Raster (auch ohne Master-Loop). */
    fun seqBeatLen(): Double = seqBar() / 4.0
    /** Position im Schlag-Raster an Frame [w] (ganze Zahl = auf dem Schlag). */
    fun beatPos(w: Long): Double = (w - seqStart()).toDouble() / max(1.0, seqBeatLen())

    // ---------------------------------------------------------------- Master-Tempo
    /** Fest eingestelltes Tempo in BPM (4/4, ein Takt = Raster), 0 = automatisch durch den ersten Loop. */
    @Volatile var fixedBpm = 0f
        private set
    @Volatile var metronome = false

    fun setBpm(bpm: Float) {
        val b = bpm.coerceIn(40f, 240f)
        fixedBpm = b
        val old = masterLen
        val nl = (sampleRate * 240.0 / b).toLong()
        if (old <= 0L) {
            masterStart = written
        } else if (nl != old) {
            // Position im Takt beibehalten, damit der Groove beim Tempowechsel nicht springt
            val heard = heardNow()
            val frac = Math.floorMod(heard - masterStart, old).toDouble() / old
            masterStart = heard - (frac * nl).toLong()
        }
        masterLen = nl
        if (nl != old && old > 0L) scheduleRewarp()
    }

    fun setAutoTempo() {
        fixedBpm = 0f
        if (!anyLooping()) masterLen = 0L
    }

    /** Aktuelles Tempo in BPM (4 Schläge pro Takt), 0 wenn noch keins festgelegt ist. */
    fun currentBpm(): Float {
        val m = masterLen
        return if (m > 0L) (sampleRate * 240.0 / m).toFloat() else 0f
    }

    private fun releaseMaster() {
        if (fixedBpm <= 0f) masterLen = 0L
    }

    private var clickStart = Long.MIN_VALUE
    private var clickHigh = false

    /** Metronom-Klick auf jeden Schlag (nicht in der Song-Aufnahme). */
    private fun addClicks(out: FloatArray, w: Long, block: Int) {
        val bar = masterLen
        if (bar <= 0L) return
        val ms = masterStart
        var n = -Math.floorDiv(-(w - ms) * 4, bar)
        while (true) {
            val f = ms + Math.floorDiv(n * bar, 4L)
            if (f >= w + block) break
            if (f >= w) {
                clickStart = f
                clickHigh = Math.floorMod(n, 4L) == 0L
            }
            n++
        }
        if (clickStart == Long.MIN_VALUE) return
        val dur = sampleRate / 25
        val freq = if (clickHigh) 1600.0 else 1000.0
        for (i in 0 until block) {
            val t = w + i - clickStart
            if (t < 0 || t >= dur) continue
            val env = kotlin.math.exp(-t / (0.012 * sampleRate))
            out[i] += (kotlin.math.sin(2.0 * Math.PI * freq * t / sampleRate) * env * 0.35).toFloat()
        }
    }
    @Volatile private var masterStart = 0L
    private var lastWritten = 0L

    // Effekte: Typ, XY-Position der Touch-Fläche, Regler MIX / P1 / P2 / VOL
    private var fxs: Array<Fx>? = null
    private var fxRate = 0
    @Volatile var fxX = 0.5f
    @Volatile var fxY = 0.5f
    @Volatile var fxTouch = false
    /** Regler: MIX / P1 / P2 des gerade bearbeiteten Kettenplatzes, VOL (global). */
    val knobs = floatArrayOf(1f, Fx.P1_DEFAULT[0], Fx.P2_DEFAULT[0], 0.8f)

    // ---------------------------------------------------------------- Audio-Geräte (USB & Co.)

    /** Gewähltes Ausgabe-/Eingabegerät als „Typ|Name“, null = automatisch. */
    @Volatile var outKey: String? = null
    @Volatile var inKey: String? = null

    fun deviceKey(d: android.media.AudioDeviceInfo): String = "${d.type}|${d.productName}"

    fun findDevice(am: AudioManager, key: String?, flag: Int): android.media.AudioDeviceInfo? {
        if (key == null) return null
        return am.getDevices(flag).firstOrNull { deviceKey(it) == key }
    }

    /** 4-Kanal-Ausgabe (USB-Interface): Master auf 1/2, Vorhören auf 3/4. */
    @Volatile var quadOut = false
    /** Tatsächlich geöffnete Ausgabe-Kanäle (2 oder 4). */
    @Volatile var outChannels = 2
        private set

    /** Größte Kanalzahl eines angeschlossenen USB-Ausgangs (0 = keiner). */
    fun usbOutChannels(ctx: Context): Int {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        var best = 0
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!isUsb(d)) continue
            val cc = d.channelCounts
            val m = if (cc.isEmpty()) 2 else cc.maxOrNull() ?: 2
            best = max(best, m)
        }
        return best
    }

    fun isUsb(d: android.media.AudioDeviceInfo): Boolean =
        d.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE ||
            d.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET ||
            d.type == android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY

    /** Aktuell tatsächlich genutzte Geräte (für die Anzeige). */
    fun routedOutput(): android.media.AudioDeviceInfo? = try { track?.routedDevice } catch (e: Exception) { null }
    fun routedInput(): android.media.AudioDeviceInfo? = try { record?.routedDevice } catch (e: Exception) { null }

    // ---------------------------------------------------------------- Effekt-Kette (3 Plätze)
    const val SLOTS = 3
    val slotType = intArrayOf(0, Fx.DELAY, Fx.REVERB)
    val slotOn = booleanArrayOf(true, false, false)
    /** MIX / P1 / P2 je Platz (der bearbeitete Platz nutzt live die Regler oben). */
    val slotKnobs = Array(SLOTS) { s -> floatArrayOf(1f, Fx.P1_DEFAULT[slotType[s]], Fx.P2_DEFAULT[slotType[s]]) }
    @Volatile var editSlot = 0
        private set

    /** Effekt des gerade bearbeiteten Kettenplatzes. */
    val fxType: Int get() = slotType[editSlot]

    fun selectFx(type: Int) {
        val t = Math.floorMod(type, Fx.COUNT)
        knobs[1] = Fx.P1_DEFAULT[t]
        knobs[2] = Fx.P2_DEFAULT[t]
        slotType[editSlot] = t
        slotOn[editSlot] = true
    }

    /** Wechselt den bearbeiteten Kettenplatz (Regler-Werte werden je Platz gemerkt). */
    fun selectSlot(s: Int) {
        if (s !in 0 until SLOTS || s == editSlot) return
        for (k in 0 until 3) slotKnobs[editSlot][k] = knobs[k]
        for (k in 0 until 3) knobs[k] = slotKnobs[s][k]
        editSlot = s
    }

    fun toggleSlot(s: Int) {
        if (s in 0 until SLOTS) slotOn[s] = !slotOn[s]
    }

    fun activeSlots(): Int = (0 until SLOTS).count { slotOn[it] }

    /** Für Projekte: Regler eines Platzes (aktueller Stand). */
    fun slotKnob(s: Int, k: Int): Float = if (s == editSlot) knobs[k] else slotKnobs[s][k]

    fun setSlot(s: Int, type: Int, on: Boolean, mix: Float, p1: Float, p2: Float) {
        if (s !in 0 until SLOTS) return
        slotType[s] = Math.floorMod(type, Fx.COUNT)
        slotOn[s] = on
        slotKnobs[s][0] = mix; slotKnobs[s][1] = p1; slotKnobs[s][2] = p2
        if (s == editSlot) { knobs[0] = mix; knobs[1] = p1; knobs[2] = p2 }
    }

    private var record: AudioRecord? = null
    private var track: AudioTrack? = null

    // ---------------------------------------------------------------- Latenz
    /** 0 = Auto (so klein wie möglich, wächst nur bei Aussetzern), 1 = Minimal, 2 = Ausgewogen, 3 = Stabil. */
    @Volatile var latencyMode = 0
    val LATENCY_NAMES = arrayOf("AUTO – so klein wie möglich", "MINIMAL – 2 Puffer", "AUSGEWOGEN – 4 Puffer", "STABIL – 8 Puffer")
    /** Hardware-Puffergröße (Frames), aktuelle Ausgabe-Puffergröße und Aussetzer. */
    @Volatile var burstFrames = 256
        private set
    @Volatile var outBufferFrames = 0
        private set
    @Volatile var underruns = 0
        private set
    /** Rechenlast des Mischers (0..1+, Anteil der Blockdauer). */
    @Volatile var dspLoad = 0f
    /** Zeitpunkt (ms) der letzten Überlast. */
    @Volatile var overloadAt = 0L
    /** 🎯 RASTER: Generatoren (Orbits, Architect) spielen exakt im 16tel-Raster statt frei/verschleppt. */
    @Volatile var tightGrid = true
    @Volatile var fastPath = false
        private set

    /** Geschätzte Ausgabe-Latenz in Millisekunden (Puffer der App). */
    fun outputLatencyMs(): Float = if (sampleRate > 0) outBufferFrames * 1000f / sampleRate else 0f

    // ---------------------------------------------------------------- Live-Mikrofon (Mithören mit Effekten)
    /** Mikrofon live hören. */
    @Volatile var monitorOn = false
    /** Lautstärke beim Mithören. */
    @Volatile var monitorGain = 0.9f
    /** true = zusätzlich durch die XY-Master-Effekte (Effekt-Bus). */
    @Volatile var monitorMaster = false
    @Volatile var monitorLevel = 0f
    private var monCursor = -1L

    /** Liefert die neuesten Mikrofon-Samples mit so wenig Verzögerung wie möglich. */
    // ---------------------------------------------------------------- Mikro-Werkzeuge (Summen, Beatbox, Auto-Tune)

    /** Aufnahme-Zähler des Mikrofons (Frames). */
    fun micNow(): Long = captured

    /** Mikrofon-Audio [from, from+n) aus dem Ringpuffer (null, wenn nicht mehr/noch nicht vorhanden). */
    fun micCopy(from: Long, n: Int): FloatArray? {
        val c = captured
        if (from < 0 || n <= 0 || from + n > c || c - from > ringSize - sampleRate) return null
        val out = FloatArray(n)
        var idx = (from % ringSize).toInt()
        for (i in 0 until n) {
            out[i] = ring[idx]
            idx++
            if (idx == ringSize) idx = 0
        }
        return out
    }

    /**
     * Mikrofon-Frame → Sequenzer-Schritt (16 je Takt, mit Bruchteil): der Moment, in dem der Ton am Mikro ankam,
     * auf den gerade gehörten Ausgabe-Frame abgebildet. NaN, wenn nichts läuft.
     */
    fun micStep(frame: Long, raw: Boolean = false): Double {
        if (!seqPlaying) return Double.NaN
        val bar = seqBar()
        if (bar <= 0L) return Double.NaN
        val heard = outClock.frameAt(inClock.nanosAt(frame, sampleRate), sampleRate) - (if (raw) 0L else (micOffsetMs * sampleRate / 1000f).toLong())
        return (heard - seqStart()).toDouble() * STEPS / bar
    }

    /** Gerade hörbare Position in 1/16-Schritten (für Anzeigen), NaN wenn nichts läuft. */
    fun heardStep(): Double {
        if (!seqPlaying) return Double.NaN
        val bar = seqBar()
        if (bar <= 0L) return Double.NaN
        return (heardNow() - seqStart()).toDouble() * STEPS / bar
    }

    /** Mikro-Versatz (ms): so viel kommt das Mikro-Signal gegenüber dem Gehörten zu spät an (eingemessen) – wird abgezogen. */
    @Volatile var micOffsetMs = 0f
    /** true, sobald das Mikro-Timing eingemessen (oder bewusst übersprungen) wurde. */
    @Volatile var micCalibrated = false

    /** Mikro-Versatz in Frames: um so viel später liegt im Mikro-Puffer, was zu einem Moment gesungen/gespielt wurde. */
    private fun micShift(): Long = (micOffsetMs * sampleRate / 1000f).toLong()

    /** Länge eines 1/16 in ms (für Umrechnungen). */
    fun stepMs(): Float = if (sampleRate > 0) seqBar().toFloat() / STEPS * 1000f / sampleRate else 125f

    /** Live-Auto-Tune fürs Mikrofon (Monitor): an/aus, Geschwindigkeit (0 = Roboter … 1 = natürlich), Stärke. */
    @Volatile var autoTuneOn = false
    @Volatile var autoTuneSpeed = 0.25f
    @Volatile var autoTuneMix = 1f
    /** Tonart fürs Auto-Tune, wenn keine Tonleiter eingestellt ist (Keys-Zahl, -1 = chromatisch). */
    @Volatile var autoTuneKey = -1
    private var autoTune: MicTools.AutoTune? = null
    private val tuneAllowed: (Int) -> Boolean = { pc ->
        val st = InstState
        if (st.scaleType != 0) st.inScale(pc)
        else {
            val k = autoTuneKey
            if (k < 0) true else {
                val r = k % 12
                val iv = if (k < 12) intArrayOf(0, 2, 4, 5, 7, 9, 11) else intArrayOf(0, 2, 3, 5, 7, 8, 10)
                iv.contains(Math.floorMod(pc - r, 12))
            }
        }
    }
    /** Harmonizer fürs Live-Mikro: an/aus, Stimmen (Tonleiter-Stufen), Lautstärke der Begleitstimmen. */
    @Volatile var harmOn = false
    @Volatile var harmVoices = intArrayOf(2, 4)
    @Volatile var harmLevel = 0.7f
    private var harm: MicTools.Harmonizer? = null

    /** Stimmen-Synth: die gesungene Tonhöhe spielt live eine Synth-Spur. */
    @Volatile var voiceSynthOn = false
    @Volatile var voiceSynthTrack = 0
    @Volatile var voiceSynthOct = 0
    /** Nur den Synth hören (Stimme selbst stumm). */
    @Volatile var voiceSynthMute = true
    private var v2n: MicTools.VoiceToNotes? = null
    private var vsSynth: PolySynth? = null
    private var vsTrack: InstState.SynTrack? = null
    private const val VOICE_TAG = 77_777
    private val vsNote: (Int, Float) -> Unit = { note, vel ->
        val sy = vsSynth
        val t = vsTrack
        if (sy != null && t != null) {
            sy.queue(-1, false, 0, 0f, VOICE_TAG)
            if (note >= 0) sy.queue(-1, true, note + 12 * voiceSynthOct - 60 - 12 * t.oct - t.transpose, vel, VOICE_TAG)
        }
    }
    /** Für die Anzeige: gesungener Ton des Stimmen-Synths (MIDI, -1 = keiner). */
    fun voiceSynthNote(): Int = v2n?.playing ?: -1

    private fun voiceSynthRun(buf: FloatArray, n: Int) {
        val ti = voiceSynthTrack.coerceIn(0, InstState.SYN_TRACKS - 1)
        val sy = synths?.getOrNull(ti) ?: return
        if (vsSynth !== sy) { vsSynth?.queue(-1, false, 0, 0f, VOICE_TAG); vsSynth = sy }
        vsTrack = InstState.synTracks[ti]
        val v = v2n ?: MicTools.VoiceToNotes(sampleRate).also { v2n = it }
        v.process(buf, n, tuneAllowed, vsNote)
    }

    /** Stimmen-Synth aus: hängende Note beenden. */
    fun voiceSynthStop() {
        voiceSynthOn = false
        vsSynth?.queue(-1, false, 0, 0f, VOICE_TAG)
        v2n = null
    }

    /** Für die Anzeige: gehörte / korrigierte Tonhöhe (MIDI, NaN = nichts). */
    fun autoTuneHeard(): Double = autoTune?.heardMidi ?: Double.NaN
    fun autoTuneTarget(): Double = autoTune?.targetMidi ?: Double.NaN

    private fun fillMonitor(dst: FloatArray, n: Int): Boolean {
        val c = captured
        // Abstand zum Schreibzeiger: zwei Blöcke Reserve gegen Ruckler zwischen Aufnahme- und Ausgabe-Thread
        val lag = 2L * max(n.toLong(), burstFrames.toLong())
        if (monCursor < 0 || monCursor + n > c || c - monCursor > lag * 4 + n) monCursor = c - n - lag
        if (monCursor < 0) {
            java.util.Arrays.fill(dst, 0, n, 0f)
            monCursor += n
            return false
        }
        var idx = (monCursor % ringSize).toInt()
        for (i in 0 until n) {
            dst[i] = ring[idx]
            idx++
            if (idx == ringSize) idx = 0
        }
        monCursor += n
        return true
    }
    private var recordThread: Thread? = null
    private var mixThread: Thread? = null
    /** Android 12+: dem System sagen, wie viel Zeit der Mix-Thread pro Block braucht → CPU-Takt passt sich an (weniger Aussetzer). */
    private var hintMgr: Any? = null

    private fun openHint(block: Int): Any? {
        if (android.os.Build.VERSION.SDK_INT < 31) return null
        val m = hintMgr as? android.os.PerformanceHintManager ?: return null
        return try {
            // Ziel: ein Drittel der Blockdauer – das System hält den Takt lieber etwas höher (bei 70 % senkte es ihn
            // so weit, dass Lastspitzen beim Laden oder Zeichnen zu Knacksern führen konnten)
            val target = (block * 1_000_000_000L / max(1, sampleRate)) / 3
            m.createHintSession(intArrayOf(Process.myTid()), max(500_000L, target))
        } catch (e: Throwable) { null }
    }

    private fun reportHint(h: Any?, ns: Long) {
        if (h == null || android.os.Build.VERSION.SDK_INT < 31) return
        try { (h as android.os.PerformanceHintManager.Session).reportActualWorkDuration(max(1L, ns)) } catch (e: Throwable) {}
    }

    private fun closeHint(h: Any?) {
        if (h == null || android.os.Build.VERSION.SDK_INT < 31) return
        try { (h as android.os.PerformanceHintManager.Session).close() } catch (e: Throwable) {}
    }

    // ---------------------------------------------------------------- Lifecycle

    @Synchronized
    fun start(context: Context) {
        DiskPcm.init(context.filesDir)
        if (running) return
        error = null
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        sampleRate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        val burst = (am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 256).coerceIn(32, 2048)
        burstFrames = burst
        underruns = 0
        val unprocessed = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"

        val newSize = sampleRate * (MAX_SECONDS + 2)
        if (ring.size != newSize) ring = FloatArray(newSize)
        ringSize = newSize
        if (outRing.size != newSize) outRing = FloatArray(newSize)
        if (padRing.size != newSize) padRing = FloatArray(newSize)

        val t: AudioTrack = try {
            buildTrack(burst)
        } catch (e: Exception) {
            error = e.message ?: e.toString()
            return
        }
        val r: AudioRecord = try {
            try {
                buildRecord(if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION)
            } catch (e: Exception) {
                buildRecord(MediaRecorder.AudioSource.MIC)
            }
        } catch (e: Exception) {
            t.release()
            error = e.message ?: e.toString()
            return
        }
        track = t
        record = r
        // Bevorzugte Geräte (z. B. USB-Audio-Interface) setzen
        try {
            findDevice(am, outKey, AudioManager.GET_DEVICES_OUTPUTS)?.let { t.setPreferredDevice(it) }
            findDevice(am, inKey, AudioManager.GET_DEVICES_INPUTS)?.let { r.setPreferredDevice(it) }
        } catch (ignored: Exception) {}
        if (acid == null || instRate != sampleRate) {
            acid = AcidSynth(sampleRate)
            drum = DrumMachine(sampleRate)
            synths = Array(InstState.SYN_TRACKS) { PolySynth(sampleRate, InstState.synTracks[it]) }
            instRate = sampleRate
        }
        if (fxs == null || fxRate != sampleRate) {
            fxs = Array(SLOTS) { Fx(sampleRate) }
            fxRate = sampleRate
            for (p in 0 until CHAINS) for (sl in 0 until 3) if (pfxInst[p][sl] != null) pfxInst[p][sl] = Fx(sampleRate)
        }

        captured = 0L
        written = 0L
        val now = System.nanoTime()
        inClock.set(0L, now)
        outClock.set(0L, now)
        // Ausgabezähler beginnt wieder bei 0 -> alle Loops gemeinsam verschieben, Phasen bleiben erhalten
        val shift = lastWritten
        for (p in 0 until PADS) {
            takes.set(p, null)
            val l = loops.get(p)
            if (l != null) {
                l.start = l.start - shift
                l.shotStart = Long.MIN_VALUE
            }
        }
        masterStart -= shift
        seqOrigin -= shift
        countFrom = Long.MIN_VALUE
        countTo = Long.MIN_VALUE
        repeatAllUp()
        lastWritten = 0L

        val block = max(32, min(burst, t.bufferSizeInFrames / 2))
        running = true
        try {
            t.play()
            r.startRecording()
        } catch (e: Exception) {
            running = false
            error = e.message ?: e.toString()
            releaseDevices()
            return
        }
        hintMgr = if (android.os.Build.VERSION.SDK_INT >= 31) try { context.getSystemService(android.os.PerformanceHintManager::class.java) } catch (e: Throwable) { null } else null
        recordThread = Thread({ recordLoop(r, burst) }, "LoopPad-Record").also { it.start() }
        mixThread = Thread({ mixLoop(t, block) }, "LoopPad-Mix").also { it.start() }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        try { record?.stop() } catch (ignored: Exception) {}
        try { recordThread?.join(500) } catch (ignored: Exception) {}
        try { mixThread?.join(500) } catch (ignored: Exception) {}
        recordThread = null
        mixThread = null
        lastWritten = written
        releaseDevices()
        for (p in 0 until PADS) takes.set(p, null)
    }

    private fun releaseDevices() {
        try { record?.release() } catch (ignored: Exception) {}
        try {
            track?.pause()
            track?.flush()
        } catch (ignored: Exception) {}
        try { track?.release() } catch (ignored: Exception) {}
        record = null
        track = null
    }

    private fun bufferBursts(): Int = when (latencyMode) { 1 -> 2; 2 -> 4; 3 -> 8; else -> 2 }

    /** 4-Kanal-Ausgabe (Kanal-Index-Maske, wie USB-Interfaces sie erwarten) – oder null. */
    private fun buildQuad(burst: Int): AudioTrack? = try {
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sampleRate).setChannelIndexMask(0xF).build()
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(max(burst * 4 * 4 * 8, 16384))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        if (t.state != AudioTrack.STATE_INITIALIZED || t.channelCount != 4) { t.release(); null } else {
            try { t.setBufferSizeInFrames(burst * bufferBursts()) } catch (ignored: Exception) {}
            outBufferFrames = t.bufferSizeInFrames
            fastPath = try { t.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY } catch (e: Throwable) { false }
            t
        }
    } catch (e: Throwable) { null }

    private fun buildTrack(burst: Int): AudioTrack {
        outChannels = 2
        if (quadOut) {
            val q = buildQuad(burst)
            if (q != null) { outChannels = 4; return q }
        }
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf, 8 * burst * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            t.release()
            throw IllegalStateException("Audioausgabe konnte nicht gestartet werden")
        }
        // Puffer so klein wie möglich: wenige Hardware-Bursts (niedrige Latenz beim Antippen)
        try { t.setBufferSizeInFrames(burst * bufferBursts()) } catch (ignored: Exception) {}
        outBufferFrames = t.bufferSizeInFrames
        fastPath = try { t.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY } catch (e: Throwable) { false }
        return t
    }

    @SuppressLint("MissingPermission")
    private fun buildRecord(source: Int): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf, 4096))
            .build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("Mikrofon konnte nicht geöffnet werden")
        }
        return rec
    }

    // ---------------------------------------------------------------- Aufnahme

    private fun recordLoop(rec: AudioRecord, burst: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        // kleine Lesehappen = Mikrofon sofort im Ringpuffer (Live-Effekte, Overdub)
        val chunk = ShortArray(burst.coerceIn(64, 512))
        val ts = AudioTimestamp()
        while (running) {
            val n = try { rec.read(chunk, 0, chunk.size) } catch (ignored: Exception) { -1 }
            if (n <= 0) {
                if (n < 0) Thread.sleep(5)
                continue
            }
            var peak = 0f
            var idx = (captured % ringSize).toInt()
            for (i in 0 until n) {
                val v = chunk[i] / 32768f
                ring[idx] = v
                idx++
                if (idx == ringSize) idx = 0
                val a = abs(v)
                if (a > peak) peak = a
            }
            captured += n
            inputLevel = max(peak, inputLevel * 0.85f)
            updateInClock(rec, ts)
            processTakes()
        }
    }

    private fun updateInClock(rec: AudioRecord, ts: AudioTimestamp) {
        val now = System.nanoTime()
        var ok = false
        try {
            if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                val predicted = ts.framePosition + (now - ts.nanoTime) * sampleRate / 1_000_000_000L
                if (abs(predicted - captured) < sampleRate / 2) {
                    inClock.set(ts.framePosition, ts.nanoTime)
                    ok = true
                }
            }
        } catch (ignored: Exception) {}
        if (!ok) inClock.set(captured, now)
    }

    private fun processTakes() {
        val now = System.nanoTime()
        val maxFrames = sampleRate.toLong() * MAX_SECONDS
        for (p in 0 until PADS) {
            val take = takes.get(p) ?: continue
            if (take.src >= 1) continue
            if (!take.armed && now - take.downNanos >= MIN_HOLD_NANOS) {
                // Transport steht? Aufnahme startet ihn – die Eins liegt auf dem Tastendruck
                if (!seqPlaying && masterLen > 0L && !take.oneShot) startTransportAt(outClock.frameAt(take.downNanos, sampleRate))
                if (take.overdub) {
                    // Stand vor dem Overdub merken (für UNDO), bevor etwas hineingeschrieben wird
                    val l0 = loops.get(p)
                    if (l0 != null) {
                        val copy = l0.data.copyOf()
                        take.before = copy
                        pushEntry(UndoEntry("Overdub Pad ${p + 1}", listOf(snapPad(p, copy)), null))
                    }
                }
                take.armed = true
                if (take.overdub) loops.get(p)?.muted = false
            }
            if (take.overdub) {
                if (!take.armed) continue
                val loop = loops.get(p)
                if (loop == null) {
                    takes.compareAndSet(p, take, null)
                    continue
                }
                val oldest = captured - ringSize + sampleRate
                if (take.cursor < oldest) take.cursor = oldest
                val end = min(captured, take.toIn)
                if (take.cursor < end) {
                    val d = loop.data
                    val len = d.size.toLong()
                    val t0 = inClock.nanosAt(take.cursor, sampleRate)
                    var pos = Math.floorMod(outClock.frameAt(t0, sampleRate) - micShift() - loop.start, len).toInt()
                    var ri = Math.floorMod(take.cursor, ringSize.toLong()).toInt()
                    var c = take.cursor
                    while (c < end) {
                        d[pos] += ring[ri]
                        pos++
                        if (pos == d.size) pos = 0
                        ri++
                        if (ri == ringSize) ri = 0
                        c++
                    }
                    take.cursor = end
                }
                if (take.released && take.cursor >= take.toIn && takes.compareAndSet(p, take, null)) {
                    // Overdub fertig: der Loop ist jetzt das Original für künftiges Warpen
                    loop.src = loop.data
                    loop.srcBpm = currentBpm()
                }
            } else {
                if (!take.released && captured - take.fromIn >= maxFrames) {
                    releaseTake(take, inClock.nanosAt(take.fromIn + maxFrames, sampleRate))
                }
                if (take.released && captured >= take.toIn) {
                    if (takes.compareAndSet(p, take, null)) finishRecording(p, take)
                }
            }
        }
    }

    private fun finishRecording(p: Int, take: Take) {
        val from = take.fromQ
        val len = (take.toIn - from).toInt()
        val minFrames = (sampleRate * (MIN_HOLD_NANOS / 1_000_000L) / 1000L).toInt()
        if (len < minFrames) return
        val data = FloatArray(len)
        val oldest = captured - ringSize
        for (i in 0 until len) {
            val f = from + i
            if (f >= oldest && f >= 0 && f < captured) data[i] = ring[(f % ringSize).toInt()]
        }
        val fade = min(len / 4, sampleRate * FADE_MS / 1000)
        for (i in 0 until fade) {
            val g = i.toFloat() / fade
            data[i] *= g
            data[len - 1 - i] *= g
        }
        val loop = Loop(data)
        if (take.qOut != Take.NO_GRID) {
            // Startet exakt auf dem Rasterpunkt -> synchron zu allen anderen Loops
            loop.start = take.qOut
        } else {
            // Erster Loop: Position 0 erklingt im Moment des Loslassens und wird zum Taktgeber
            loop.start = outClock.frameAt(take.upNanos, sampleRate)
        }
        pushPadUndo("Aufnahme Pad ${p + 1}", p)
        if (take.oneShot) {
            loop.oneShot = true
        } else if (masterLen == 0L) {
            if (take.gridBar > 0L) {
                // Sequenzer-Raster wird zum Master-Tempo, Instrumente laufen ohne Sprung weiter
                masterStart = seqOrigin
                masterLen = take.gridBar
                // EUKLID lief ohne ▶: Transport im selben Raster starten, damit der Loop sofort mitläuft
                if (!seqPlaying) startTransportAt(seqOrigin)
            } else {
                masterStart = loop.start
                masterLen = len.toLong()
                if (!seqPlaying) startTransportAt(loop.start)
            }
        }
        padSemi[p] = 0
        setWarpSource(loop)
        loops.set(p, loop)
        // Mikrofon-Aufnahme automatisch sichern (läuft außerhalb des Audio-Threads weiter)
        onRecorded?.invoke(p, data.copyOf(), sampleRate)
    }

    /** Wählt die Loop-Länge aus 1/8, 1/4, 1/2, 1, 2, 4, 8 x Taktgeber, die der gehaltenen Zeit am nächsten liegt. */
    /** Gehaltene Aufnahme → 1, 2, 4, 8 oder 16 ganze Takte (was der Haltezeit am nächsten liegt). */
    private fun quantizeBars(held: Long, mOverride: Long = 0L): Long {
        val m = if (mOverride > 0L) mOverride else masterLen
        val maxFrames = sampleRate.toLong() * MAX_SECONDS
        val h = max(1L, held).toDouble()
        var best = m
        var bestErr = Double.MAX_VALUE
        for (b in intArrayOf(1, 2, 4, 8, 16, 32)) {
            val l = m * b
            if (l > maxFrames && b > 1) break
            val err = abs(kotlin.math.ln(h / l.toDouble()))
            if (err < bestErr) {
                bestErr = err
                best = l
            }
        }
        return best
    }

    private fun quantizeLen(held: Long): Long {
        val m = masterLen
        val maxFrames = sampleRate.toLong() * MAX_SECONDS
        var best = m
        var bestErr = Double.MAX_VALUE
        val h = max(1L, held).toDouble()
        for (k in -3..3) {
            val l = if (k >= 0) m shl k else m shr -k
            if (l < sampleRate / 20 || l > maxFrames) continue
            val err = abs(kotlin.math.ln(h / l.toDouble()))
            if (err < bestErr) {
                bestErr = err
                best = l
            }
        }
        return best
    }

    /** Beendet eine neue Aufnahme und rastet sie, falls es schon einen Taktgeber gibt, auf das Raster ein. */
    private fun releaseTake(take: Take, upNanos: Long) {
        synchronized(take) {
            if (take.released) return
            take.upNanos = upNanos
            if (take.src >= 1) {
                val rawOut = max(take.fromOut + 1, outClock.frameAt(upNanos, sampleRate))
                val m1 = if (masterLen > 0L) masterLen else take.gridBar
                if (m1 <= 0L || take.oneShot) {
                    take.toOut = rawOut
                } else {
                    val len = quantizeBars(rawOut - take.fromOut, m1)
                    val unit = min(len, m1)
                    val ms = if (masterLen > 0L) masterStart else seqOrigin
                    val qOut = ms + Math.floorDiv(take.fromOut - ms + unit / 2, unit) * unit
                    take.qOut = qOut
                    take.fromOut = qOut
                    take.toOut = qOut + len
                }
                take.released = true
                return
            }
            val rawTo = max(take.fromIn, inClock.frameAt(upNanos, sampleRate))
            // laufen nur Instrumente/Sequenzer (noch kein Master-Loop), gilt deren Raster – sonst springen sie
            // ohne Master-Tempo: läuft der Sequenzer oder EUKLID (der auch ohne ▶ im Raster spielt), gilt dessen Takt
            val m = if (masterLen > 0L) masterLen else if ((seqPlaying || (Euclid.on && take.src >= 1)) && !take.oneShot && !take.overdub) seqBar().also { take.gridBar = it } else 0L
            val sh = micShift()
            if (take.overdub) {
                take.toIn = rawTo + max(0L, sh)
            } else if (m <= 0L || take.oneShot) {
                // freie Aufnahme: Anfang und Ende um den Mikro-Versatz verschieben (Inhalt passt zu den Tipp-Momenten)
                take.fromQ = max(0L, take.fromIn + sh)
                take.toIn = rawTo + sh
            } else {
                val len = quantizeBars(rawTo - take.fromIn, m)
                val unit = min(len, m)
                val ms = seqStart()
                val pressOut = outClock.frameAt(take.downNanos, sampleRate)
                val qOut = ms + Math.floorDiv(pressOut - ms + unit / 2, unit) * unit
                // Mikro-Versatz: was auf der Eins gesungen wurde, liegt so viel später im Mikro-Puffer
                val qIn = inClock.frameAt(outClock.nanosAt(qOut, sampleRate), sampleRate) + sh
                take.qOut = qOut
                take.fromQ = qIn
                take.toIn = qIn + len
            }
            take.released = true
        }
    }

    // ---------------------------------------------------------------- Wiedergabe

    private fun mixLoop(t: AudioTrack, block: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val out = FloatArray(block)
        val bus = FloatArray(block)
        val dryBuf = FloatArray(block)
        val micBuf = FloatArray(block)
        val instScratch = FloatArray(block)
        val padBufs = Array(PADS) { FloatArray(block) }
        val capBuf = FloatArray(block)
        val instTmp = FloatArray(block)
        val scTmp = FloatArray(block)
        val stemBufs = Array(StemRecorder.COUNT) { FloatArray(block) }
        val scEnv = FloatArray(block) { 1f }
        val zeroBuf = FloatArray(block)
        val chainNow = BooleanArray(PADS)
        val chainFx = BooleanArray(PADS)
        val monBuf = FloatArray(block)
        val djL = FloatArray(block)
        val djR = FloatArray(block)
        val safety = SafetyLimiter(sampleRate)
        val cue = FloatArray(block)
        val mono = FloatArray(block)
        val stereo = FloatArray(block * 2)
        val quad = FloatArray(block * 4)
        val quadOn = outChannels == 4
        val mL = FloatArray(block)
        val mR = FloatArray(block)
        val recSt = FloatArray(block * 2)
        var lastUnder = try { t.underrunCount } catch (e: Throwable) { 0 }
        var blocks = 0
        micCursor = -1L
        monCursor = -1L
        val ts = AudioTimestamp()
        val hint = openHint(block)
        while (running) {
            val workStart = System.nanoTime()
            java.util.Arrays.fill(out, 0f)
            java.util.Arrays.fill(bus, 0f)
            val w = written
            updateLead(w, block)
            Ghost.tick(w)
            sceneTick(w, block)
            autoTick(w)
            runSequencer(w, block)
            runRepeat(w, block)
            val scNow = scOn
            val stemNow = StemRecorder.recording
            if (stemNow) for (b in stemBufs) java.util.Arrays.fill(b, 0f)
            if (scNow) scEnvelope(scEnv, w, block)
            val mlen = masterLen
            val transport = seqPlaying
            // Pad-/Instrument-Eingang: der Mitschnitt gehört genau EINEM Ziel-Pad – sonst landen
            // Quellen anderer bereitstehender Pads mit im Loop (doppelt, übersteuert, kratzt)
            var cm = 0
            var cim = 0
            var owner = -1
            for (p in 0 until PADS) {
                val tk = takes.get(p) ?: continue
                if (tk.src >= 2) { owner = p; break }
            }
            if (owner >= 0) {
                val tk = takes.get(owner)
                if (tk != null) {
                    if (tk.src == 2) cm = tk.mask
                    if (tk.src == 3) cim = tk.mask
                }
            } else {
                // bereitstehendes Pad: schon vorher mitschneiden, damit eine Aufnahme auch vor dem
                // Tastendruck (Raster, Übergang) Material hat – das zuletzt eingestellte Pad zuerst
                var sb = capOwner
                if (sb !in 0 until PADS || loops.get(sb) != null || takes.get(sb) != null || padSource[sb] < 2) {
                    sb = -1
                    for (p in 0 until PADS) if (loops.get(p) == null && takes.get(p) == null && padSource[p] >= 2) { sb = p; break }
                }
                if (sb >= 0) {
                    if (padSource[sb] == 2) cm = padSrcMask[sb] and (1 shl sb).inv()
                    if (padSource[sb] == 3) cim = padInstMask[sb] and 0x1FFF
                }
            }
            captureMask = cm
            captureInst = cim
            for (p in 0 until PADS) {
                chainFx[p] = padChainActive(p)
                chainNow[p] = chainFx[p] || (cm shr p) and 1 != 0 || xfGain(p) != 1f || xfCur[p] != 1f || (scNow && scPads) || stemNow
                if (chainNow[p]) java.util.Arrays.fill(padBufs[p], 0f)
            }
            for (p in 0 until PADS) {
                val loop = loops.get(p)
                if (loop == null) {
                    levels[p] *= 0.9f
                    continue
                }
                val dst = if (chainNow[p]) padBufs[p] else if (toFx(p)) bus else out
                val pa = loop.pendAt
                if (pa != Long.MIN_VALUE && pa < w + block) {
                    // quantisierter Start/Stopp genau auf dem Rasterpunkt
                    if (loop.pendOn) {
                        loop.start = pa - cueOf(loop)
                        loop.fade = 0f
                        loop.muted = false
                    } else {
                        loop.muted = true
                    }
                    loop.pendAt = Long.MIN_VALUE
                }
                val gn = loop.gain
                val d = loop.data
                val len = d.size
                if (loop.oneShot) {
                    var ss = loop.shotStart
                    if (ss == SHOT_NOW) {
                        ss = w
                        loop.shotStart = w
                    }
                    var peak = 0f
                    val rate = loop.rate
                    val cue = loop.cue.coerceIn(0, max(0, len - 2))
                    val total = ((len - cue) / rate).toLong()
                    if (len > 1) {
                        // vorheriger Anschlag klingt bis zum neuen weiter (weich übergeblendet statt hart abgeschnitten)
                        val ps = loop.prevStart
                        if (ps != Long.MIN_VALUE && ss != Long.MIN_VALUE) {
                            if (w - ps < total) peak = max(peak, renderShot(d, len, rate, cue, total, gn, dst, w, block, ps, loop.prevGain, ss))
                            else loop.prevStart = Long.MIN_VALUE
                        }
                        if (ss != Long.MIN_VALUE) peak = max(peak, renderShot(d, len, rate, cue, total, gn, dst, w, block, ss, loop.shotGain, Long.MAX_VALUE))
                    }
                    levels[p] = max(peak, levels[p] * 0.88f)
                    continue
                }
                val rel = w - loop.start
                val mute = loop.muted || !transport || !audible(p)
                val fadeTarget = if (mute) 0f else 1f
                val fadeStep = 1f / (0.006f * sampleRate)
                var fg = loop.fade
                var peak = 0f
                val sl = loop.slices
                if (sl != null && loop.sliceBufs != null && notes[p].isNotEmpty()) {
                    // Slices werden von den Piano-Roll-Noten angeschlagen (runRoll)
                } else if (sl != null && mlen > 0L && len > 0) {
                    // Slices: jeder Slice startet auf seinem Rasterplatz im aktuellen Tempo
                    val n = sl.size - 1
                    val tl = max(1L, (mlen * loop.bars).toLong())
                    val fadeN = 96
                    for (i in 0 until block) {
                        val r = rel + i
                        if (r < 0) continue
                        val pos = Math.floorMod(r, tl)
                        val k = ((pos * n) / tl).toInt().coerceIn(0, n - 1)
                        val slotStart = (k.toLong() * tl) / n
                        val slotEnd = ((k + 1).toLong() * tl) / n
                        val off = pos - slotStart
                        val sLen = (sl[k + 1] - sl[k]).toLong()
                        if (off >= sLen) continue
                        var v = d[sl[k] + off.toInt()]
                        if (off < fadeN) v *= off / fadeN.toFloat()
                        val endRem = min(sLen - off, slotEnd - pos)
                        if (endRem < fadeN) v *= endRem / fadeN.toFloat()
                        val a = abs(v)
                        if (a > peak) peak = a
                        fg = if (fg < fadeTarget) min(fadeTarget, fg + fadeStep) else max(fadeTarget, fg - fadeStep)
                        dst[i] += v * fg * gn
                    }
                } else if (padLoopOn[p] && rel + block > 0 && len > 1) {
                    // Pad-Loop: kleiner Ausschnitt wiederholt sich im Takt (läuft im Raster weiter, beim Ausschalten geht es synchron weiter)
                    val lp = padLoopLen(p, len, mlen)
                    if (padLoopReset[p] || padLoopData[p] != len) {
                        val cur = Math.floorMod(rel + block, len.toLong()).toInt()
                        padLoopSt[p] = min((cur / lp) * lp, len - lp).coerceAtLeast(0)
                        padLoopReset[p] = false
                        padLoopData[p] = len
                    }
                    val st0 = padLoopSt[p]
                    val fadeN = min(48, lp / 4).coerceAtLeast(1)
                    for (i in 0 until block) {
                        val r = rel + i
                        if (r < 0) continue
                        val off = ((r % len) % lp).toInt()
                        var v = d[(st0 + off).coerceAtMost(len - 1)]
                        if (off < fadeN) v *= off / fadeN.toFloat() else if (lp - off < fadeN) v *= (lp - off) / fadeN.toFloat()
                        val a = abs(v)
                        if (a > peak) peak = a
                        fg = if (fg < fadeTarget) min(fadeTarget, fg + fadeStep) else max(fadeTarget, fg - fadeStep)
                        dst[i] += v * fg * gn
                    }
                } else if (rel + block > 0 && len > 0) {
                    var i: Int
                    var idx: Int
                    if (rel < 0) {
                        i = (-rel).toInt()
                        idx = 0
                    } else {
                        i = 0
                        idx = (rel % len).toInt()
                    }
                    while (i < block) {
                        val v = d[idx]
                        val a = abs(v)
                        if (a > peak) peak = a
                        fg = if (fg < fadeTarget) min(fadeTarget, fg + fadeStep) else max(fadeTarget, fg - fadeStep)
                        dst[i] += v * fg * gn
                        idx++
                        if (idx == len) idx = 0
                        i++
                    }
                }
                loop.fade = fg
                levels[p] = max(if (mute) peak * 0.25f else peak, levels[p] * 0.88f)
            }
            renderVoices(out, bus, block, w, chainNow, padBufs)
            // Effekt-Kette je Pad (bis zu 3 Effekte), danach in den Mix
            val micP = fillMic(micBuf, block)
            // Live-Mikrofon: sofort hören, mit eigener Effekt-Kette (bis zu 3) und/oder über die XY-Effekte
            if (monitorOn) {
                if (fillMonitor(monBuf, block)) {
                    val g = monitorGain
                    for (i in 0 until block) monBuf[i] *= g
                    if (voiceSynthOn) {
                        voiceSynthRun(monBuf, block)
                        if (voiceSynthMute) java.util.Arrays.fill(monBuf, 0, block, 0f)
                    }
                    if (autoTuneOn) {
                        val at = autoTune ?: MicTools.AutoTune(sampleRate).also { autoTune = it }
                        at.process(monBuf, block, tuneAllowed, autoTuneSpeed, autoTuneMix)
                    }
                    if (harmOn) {
                        val hz = harm ?: MicTools.Harmonizer(sampleRate).also { harm = it }
                        hz.voices = harmVoices
                        hz.process(monBuf, block, tuneAllowed, harmLevel)
                    }
                    if (padChainActive(MIC_CHAIN)) {
                        for (sl in 0 until 3) {
                            val ty = pfxType[MIC_CHAIN][sl]
                            val fx = pfxInst[MIC_CHAIN][sl] ?: continue
                            if (ty < 0) continue
                            val pr = pfxPar[MIC_CHAIN][sl]
                            fx.process(monBuf, block, w, ty, pr[0], pr[1], true, pr[2], pr[3], pr[4], fxBarLen(), seqStart(), micP)
                        }
                    }
                    var mp = 0f
                    val dst = if (monitorMaster) bus else out
                    for (i in 0 until block) {
                        val v = monBuf[i]
                        dst[i] += v
                        val a = abs(v)
                        if (a > mp) mp = a
                    }
                    monitorLevel = max(mp, monitorLevel * 0.9f)
                }
            } else {
                // Stimmen-Synth braucht das Mikro auch ohne Mithören
                if (voiceSynthOn) { if (fillMonitor(monBuf, block)) voiceSynthRun(monBuf, block) } else monCursor = -1L
                monitorLevel *= 0.9f
            }
            val capOn = captureMask != 0
            if (capOn || captureInst != 0) java.util.Arrays.fill(capBuf, 0, block, 0f)
            for (p in 0 until PADS) {
                if (!chainNow[p]) continue
                val pb = padBufs[p]
                if (chainFx[p]) for (sl in 0 until 3) {
                    val t = pfxType[p][sl]
                    val fx = pfxInst[p][sl] ?: continue
                    if (t < 0) continue
                    val pr = pfxPar[p][sl]
                    fx.process(pb, block, w, t, pr[0], pr[1], true, pr[2], pr[3], pr[4], fxBarLen(), seqStart(), micP)
                }
                // Crossfader: Verstärkung über den Block rampen (kein Knistern beim schnellen Schieben)
                if (scNow && scPads) for (i in 0 until block) pb[i] *= scEnv[i]
                val xg = xfGain(p)
                val x0 = xfCur[p]
                if (xg != 1f || x0 != 1f) {
                    val d = (xg - x0) / block
                    for (i in 0 until block) pb[i] *= x0 + d * (i + 1)
                    xfCur[p] = xg
                }
                val dst = if (toFx(p)) bus else out
                for (i in 0 until block) dst[i] += pb[i]
                if (stemNow && audible(p)) { val sb = stemBufs[if (p < 12) StemRecorder.PAD0 + p else 5]; for (i in 0 until block) sb[i] += pb[i] }
                if (capOn && (captureMask shr p) and 1 != 0) for (i in 0 until block) capBuf[i] += pb[i]
            }

            // SOLO auf einem Pad: Instrumente laufen weiter, sind aber nicht zu hören
            val soloed = soloAny
            if (soloed) java.util.Arrays.fill(instScratch, 0f)
            val ci = captureInst
            for (kk in 0 until 3 + InstState.SYN_TRACKS) {
                val kind = min(kk, 2)
                val dst = if (soloed) instScratch else if (fxOnlyPad >= 0) out else when (kk) {
                    0 -> if (InstState.acidFx) bus else out
                    1 -> if (InstState.drumFx) bus else out
                    in 2 until 2 + InstState.SYN_TRACKS -> if (InstState.synTracks[kk - 2].fx) bus else out
                    else -> if (Slicer.fx) bus else out
                }
                val cap = (ci shr kind) and 1 != 0
                val tgt = if (cap) instTmp else dst
                if (cap) java.util.Arrays.fill(instTmp, 0f)
                // Sidechain: Spur getrennt rendern und im Takt der Kick wegducken
                val duck = scNow && ((kk == 0 && scAcid) || (kk in 2 until 2 + InstState.SYN_TRACKS && scSyn[kk - 2]) || (kk == 2 + InstState.SYN_TRACKS && scPads))
                val rt = if (duck || stemNow) scTmp.also { java.util.Arrays.fill(it, 0f) } else tgt
                when (kk) {
                    0 -> acid?.render(rt, block, w)
                    1 -> drum?.render(rt, block)
                    in 2 until 2 + InstState.SYN_TRACKS -> synths?.getOrNull(kk - 2)?.render(rt, block, w)
                    else -> { Slicer.render(rt, block, w); GhostLoop.render(rt, block, w) }
                }
                if (duck || stemNow) {
                    // Stems: ACID, DRUM, SYNTH1–3, PADS (Slicer), KEYS, BASSLINE
                    val si = if (kk == 2 + InstState.SYN_TRACKS) 5 else if (kk < 5) kk else kk + 1
                    val sb = if (stemNow && !soloed) stemBufs[min(si, StemRecorder.COUNT - 1)] else null
                    for (i in 0 until block) {
                        val v = if (duck) scTmp[i] * scEnv[i] else scTmp[i]
                        tgt[i] += v
                        if (sb != null) sb[i] += v
                    }
                }
                if (cap) for (i in 0 until block) { dst[i] += instTmp[i]; capBuf[i] += instTmp[i] }
            }
            writePadRing(if (capOn || ci != 0) capBuf else zeroBuf, w, block)
            if (songRecording && songDry) {
                for (i in 0 until block) dryBuf[i] = out[i] + bus[i]
            }
            motionTick(w, block)
            val chain = fxs
            var fxEngaged = false
            if (chain != null) {
                if (effTouch) for (s in 0 until SLOTS) if (slotOn[s]) fxEngaged = true
                val mic = micP
                val es = editSlot
                for (s in 0 until SLOTS) {
                    if (!slotOn[s]) continue
                    val kn = if (s == es) knobs else slotKnobs[s]
                    chain[s].process(
                        bus, block, w, slotType[s], effX, effY, effTouch,
                        kn[0], kn[1], kn[2], fxBarLen(), seqStart(), mic
                    )
                }
            }
            for (i in 0 until block) out[i] += bus[i]
            // DJ-Decks (Stereo) – laufen am Master vorbei, haben eigene EQs/Filter/Effekte
            val djOn = Dj.render(djL, djR, cue, block, w)
            if (djOn) {
                for (i in 0 until block) mono[i] = out[i] + (djL[i] + djR[i]) * 0.5f
                writeOutRing(mono, w, block)
            } else {
                writeOutRing(out, w, block)
            }
            processResampleTakes(w, block, fxEngaged)
            val vol = (if (autoMaster.isNaN()) knobs[3] else autoMaster) * 1.25f
            var mpeak = 0f
            // Master-Kette (Stereo): Pads mono + DJ-Decks, dann EQ/Kompressor/Multiband/Sättigung/Breite/Limiter
            for (i in 0 until block) {
                val m = out[i]
                mL[i] = (if (djOn) m + djL[i] else m) * vol
                mR[i] = (if (djOn) m + djR[i] else m) * vol
            }
            // ATMOS: Mitschnitt (für „Schnipsel einfangen“) und Klangteppich dazu
            Atmos.feed(mL, mR, block, sampleRate)
            // Zusatz-Instrumente getrennt rendern: in den Master (mit Lautstärke) und – wenn ein Pad sie aufnimmt – in den Pad-Mitschnitt
            if (xL.size < block) { xL = FloatArray(block); xR = FloatArray(block) }
            val ciX = captureInst
            fun mixX(bit: Int) {
                for (i in 0 until block) { mL[i] += xL[i] * vol; mR[i] += xR[i] * vol }
                if (stemNow) { val sb = stemBufs[StemRecorder.X0 + (bit - 3)]; for (i in 0 until block) sb[i] += (xL[i] + xR[i]) * 0.5f }
                if ((ciX shr bit) and 1 != 0) addPadRing(xL, xR, w, block)
                addOutRing(xL, xR, w, block)
            }
            if (Atmos.active()) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                // gleiches Takt-Raster wie Sequenzer und Instrumente (auch ohne Master-Loop)
                val ml = if (masterLen > 0L) masterLen else if (seqPlaying) seqBar() else 0L
                val bar0 = if (ml > 0L) (w - seqStart()).toDouble() / ml else -1.0
                Atmos.render(xL, xR, block, sampleRate, bar0, if (ml > 0L) 1.0 / ml else 0.0, 1f)
                mixX(4)
            }
            // EUKLID: generative Polyrhythmen im Master-Raster
            Euclid.tick()
            // gleiches Raster wie Sequenzer/909/303 (auch ohne Master-Tempo)
            if (Euclid.active()) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                Euclid.render(xL, xR, block, sampleRate, w, seqStart(), seqBar(), 1f, swingOffset(seqBar()))
                mixX(3)
            }
            // Vocal-Harmonizer (Deck-Gesang oder Mikrofon)
            if (Harmonizer.on || Harmonizer.meter > 0f || Harmonizer.source != 3) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                val mic = if (Harmonizer.on && Harmonizer.source == 3) micLatest(block) else null
                Harmonizer.render(xL, xR, block, sampleRate, mic, 1f)
                if (Harmonizer.on || Harmonizer.meter > 0f) mixX(5)
            }
            // WOLF: Loop-Zerhacker (Quelle: Loop eines Pads, läuft in dessen Raster)
            if (Wolf.active()) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                val wp = Wolf.srcPad
                Wolf.render(xL, xR, block, w, if (wp in 0 until PADS) loops.get(wp) else null, masterLen, transport)
                mixX(6)
            }
            // RHYTHM ARCHITECT: Polyrhythmus- & Textur-Synth im Instrumenten-Raster
            if (Architect.active()) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                Architect.render(xL, xR, block, sampleRate, w, seqStart(), seqBar())
                mixX(7)
            }
            // ORBITS: Gravitations-Synth (Schlag-Raster für Kern und Umlaufzeiten)
            if (Orbits.active()) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                Orbits.render(xL, xR, block, sampleRate, w, seqStart(), seqBar())
                mixX(8)
            }
            // TOUCH-LAB: Morph-Matrix, Wave Terrain, Spectral Painter, Gesten, Touch Modular
            if (TouchLab.active()) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                TouchLab.render(xL, xR, block, sampleRate, w, seqStart(), seqBar())
                mixX(9)
            }
            // FX-GENERATOR: Riser, Impacts, Drops im Takt
            if (FxGen.active()) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                FxGen.render(xL, xR, block, sampleRate, w, seqStart(), seqBar())
                mixX(10)
            }
            // VOCODER: Mikrofon steuert einen Synth-Akkord
            if (Vocoder.active()) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                Vocoder.render(xL, xR, block, sampleRate, if (Vocoder.on) micLatest(block) else null)
                mixX(11)
            }
            // VOCAL-CHOP: Silben einer Stimme auf Pads und Tasten, Muster im Sequenzer-Raster
            if (VocalChop.active()) {
                java.util.Arrays.fill(xL, 0, block, 0f); java.util.Arrays.fill(xR, 0, block, 0f)
                VocalChop.render(xL, xR, block, sampleRate, w, seqStart(), seqBar(), seqPlaying, seqBeatLen(), swingOffset(seqBar()))
                mixX(12)
            }
            // CHAOS-TRIGGER: zerlegt den laufenden Master inkl. aller Zusatz-Instrumente (Stutter, Resonatoren, Scratches, Portal)
            if (Chaos.active()) { Chaos.tick(); Chaos.process(mL, mR, block, w, sampleRate) }
            MasterBus.process(mL, mR, block, sampleRate)
            // Schutz-Limiter: Spitzen (z. B. zwei Decks gleichzeitig) sanft absenken statt hart zu clippen
            safety.process(mL, mR, block)
            val split = djOn && Dj.splitCue && !quadOn
            val cg = Dj.cueGain
            for (i in 0 until block) {
                var l = softClip(mL[i])
                var r = softClip(mR[i])
                recSt[2 * i] = l
                recSt[2 * i + 1] = r
                if (split) {
                    // Split-Cue: links Master (mono), rechts Vorhören
                    l = (l + r) * 0.5f
                    r = softClip(cue[i] * cg)
                }
                stereo[2 * i] = l
                stereo[2 * i + 1] = r
                val y = if (split) l else (l + r) * 0.5f
                out[i] = y
                val a = max(abs(l), abs(r))
                if (a > mpeak) mpeak = a
            }
            outputLevel = max(mpeak, outputLevel * 0.9f)
            if (songRecording) {
                if (songDry) {
                    for (i in 0 until block) dryBuf[i] = softClip(dryBuf[i] * vol)
                    songAppend(dryBuf, block)
                } else {
                    songAppend(out, block)
                }
            }
            var sp = scopeW
            for (i in 0 until block) {
                scope[sp and (SCOPE - 1)] = out[i]
                sp++
            }
            scopeW = sp

            // Set-Aufnahme: Master (Stereo) ohne Metronom und ohne Vorhör-Kanal
            if (SetRecorder.recording) SetRecorder.push(recSt, block)
            if (stemNow) StemRecorder.push(stemBufs, block)
            val splitNow = (djOn && Dj.splitCue) || quadOn
            if (splitNow) java.util.Arrays.fill(mono, 0f)
            val clickTo = if (splitNow) mono else out
            if (metronome && transport && (countTo == Long.MIN_VALUE || w >= countTo)) addClicks(clickTo, w, block)
            if (countTo != Long.MIN_VALUE) countClicks(clickTo, w, block)
            if (quadOn) {
                // 4 Kanäle: 1/2 Master (Stereo), 3/4 Vorhören (+ Klick)
                for (i in 0 until block) {
                    quad[4 * i] = stereo[2 * i]
                    quad[4 * i + 1] = stereo[2 * i + 1]
                    val cq = softClip(cue[i] * cg + mono[i])
                    quad[4 * i + 2] = cq
                    quad[4 * i + 3] = cq
                }
            } else if (splitNow) {
                // Klick nur auf dem Vorhör-Kanal
                for (i in 0 until block) stereo[2 * i + 1] = softClip(stereo[2 * i + 1] + mono[i])
            } else {
                // Metronom/Einzähler (nach dem Master) auf beide Seiten
                for (i in 0 until block) {
                    val c = out[i] - (stereo[2 * i] + stereo[2 * i + 1]) * 0.5f
                    if (c != 0f) {
                        stereo[2 * i] += c
                        stereo[2 * i + 1] += c
                    }
                }
            }
            val workNs = System.nanoTime() - workStart
            reportHint(hint, workNs)
            // Rechenlast: Anteil der Blockdauer, den das Mischen braucht (geglättet) – über ~85 % drohen Aussetzer
            val blockNs = block * 1_000_000_000.0 / sampleRate
            dspLoad += ((workNs / blockNs).toFloat() - dspLoad) * 0.05f
            if (dspLoad > 0.85f) overloadAt = System.currentTimeMillis()
            var off = 0
            val outBuf = if (quadOn) quad else stereo
            val total = block * (if (quadOn) 4 else 2)
            while (off < total && running) {
                val r = try { t.write(outBuf, off, total - off, AudioTrack.WRITE_BLOCKING) } catch (ignored: Exception) { -1 }
                if (r <= 0) {
                    Thread.sleep(5)
                    break
                }
                off += r
            }
            // Auto-Latenz: nur bei Aussetzern den Puffer um einen Burst vergrößern
            if (++blocks % 32 == 0) {
                val u = try { t.underrunCount } catch (e: Throwable) { 0 }
                if (u > lastUnder) {
                    underruns += u - lastUnder
                    lastUnder = u
                    if (latencyMode == 0) {
                        val cur = t.bufferSizeInFrames
                        val cap = burstFrames * 8
                        if (cur < cap) {
                            try { t.setBufferSizeInFrames(min(cap, cur + burstFrames)) } catch (ignored: Exception) {}
                        }
                    }
                }
                outBufferFrames = t.bufferSizeInFrames
            }
            written = w + block
            updateOutClock(t, ts)
        }
        closeHint(hint)
    }

    private var micCursor = -1L

    /** Liefert die neuesten Mikrofon-Samples für den Vocoder (läuft der Aufnahme leicht hinterher). */
    private fun fillMic(dst: FloatArray, n: Int): FloatArray {
        val c = captured
        if (micCursor < 0 || micCursor + n > c || c - micCursor > n * 16L) micCursor = c - 4L * n
        for (i in 0 until n) {
            val f = micCursor + i
            dst[i] = if (f >= 0) ring[(f % ringSize).toInt()] else 0f
        }
        micCursor += n
        return dst
    }

    private fun softClip(x: Float): Float {
        val a = abs(x)
        if (a <= 0.9f) return x
        val y = 0.9f + 0.1f * tanh((a - 0.9f) / 0.1f)
        return if (x < 0) -y else y
    }

    private fun updateOutClock(t: AudioTrack, ts: AudioTimestamp) {
        val now = System.nanoTime()
        var ok = false
        try {
            if (t.getTimestamp(ts)) {
                val predicted = ts.framePosition + (now - ts.nanoTime) * sampleRate / 1_000_000_000L
                if (predicted <= written && written - predicted < sampleRate) {
                    outClock.set(ts.framePosition, ts.nanoTime)
                    ok = true
                }
            }
        } catch (ignored: Exception) {}
        if (!ok) outClock.set(written - t.bufferSizeInFrames, now)
    }

    // ---------------------------------------------------------------- Steuerung (UI-Thread)

    /** Gibt true zurück, wenn ein ONE SHOT angeschlagen wurde (keine Aufnahme). */
    /** Marke: ONE SHOT startet im nächsten berechneten Block (kein abgeschnittener Anschlag). */
    const val SHOT_NOW = Long.MAX_VALUE - 7

    /** Laufenden Anschlag merken, damit er bis zum neuen weiterklingt. */
    private fun markPrev(l: Loop) {
        val old = l.shotStart
        if (old != Long.MIN_VALUE && old != SHOT_NOW) { l.prevStart = old; l.prevGain = l.shotGain }
    }

    /** Ein ONE-SHOT-Anschlag ab Ausgabe-Frame [st]; ab [cutAt] (absolut) in 64 Samples ausgeblendet. Liefert die Spitze. */
    private fun renderShot(d: FloatArray, len: Int, rate: Double, cue: Int, total: Long, gn: Float, dst: FloatArray, w: Long, block: Int, st: Long, sg: Float, cutAt: Long): Float {
        val rel = w - st
        if (rel + block <= 0 || rel >= total) return 0f
        var peak = 0f
        var i = if (rel < 0) (-rel).toInt() else 0
        while (i < block) {
            val sp = cue + (rel + i) * rate
            val i0 = sp.toInt()
            if (i0 >= len - 1) break
            var g = 1f
            val pastCut = w + i - cutAt
            if (pastCut >= 0) { if (pastCut >= 64) break; g = 1f - pastCut / 64f }
            val fr = (sp - i0).toFloat()
            var v = (d[i0] + (d[i0 + 1] - d[i0]) * fr) * sg * gn * g
            // eigener Startpunkt: ganz kurz einblenden (kein Knacksen)
            if (cue > 0 && rel + i < 96) v *= (rel + i) / 96f
            val a = abs(v)
            if (a > peak) peak = a
            dst[i] += v
            i++
        }
        return peak
    }

    // ---------------------------------------------------------------- Präzises Einspielen

    /** Jitterfrei: Anschläge erklingen mit fester Verzögerung ab der Berührung (statt „nächster Block“). */
    @Volatile var tightTiming = true
    /** Abstand geschriebener → gehörter Frame (Höchstwert, langsam fallend) – daraus die feste Verzögerung. */
    @Volatile private var leadMax = 0L
    @Volatile private var touchLagNs = 4_000_000L
    /** Einspiel-Ausgleich (ms): so viel liegen Anschläge systematisch zu spät (Touch-Verzögerung) – wird abgezogen. */
    @Volatile var recOffsetMs = 0f

    private fun updateLead(w: Long, block: Int) {
        val ld = w - outClock.frameAt(System.nanoTime(), sampleRate) + block
        val cur = leadMax
        leadMax = if (ld > cur) ld else cur - max(1L, cur / 2000)
    }

    /** Feste Auslöse-Verzögerung in ms (für die Anzeige). */
    fun triggerDelayMs(): Float = if (sampleRate > 0) leadMax * 1000f / sampleRate + touchLagNs / 1e6f else 0f

    /** Gehörter Frame im Moment der Berührung, abzüglich Einspiel-Ausgleich. */
    private fun heardAtTouch(touchNanos: Long): Long {
        val t = if (touchNanos > 0L && System.nanoTime() - touchNanos in 0..250_000_000L) touchNanos else System.nanoTime()
        return outClock.frameAt(t, sampleRate) - (recOffsetMs * sampleRate / 1000f).toLong()
    }

    /** Schlag zur Kalibrierung: Versatz (ms) des Tipps zum nächsten Viertel des laufenden Rasters, oder null. */
    fun beatOffsetMs(touchNanos: Long): Float? {
        if (!seqPlaying) return null
        val beat = seqBar() / 4
        if (beat <= 0L) return null
        val heard = outClock.frameAt(touchNanos, sampleRate)
        var g = Math.floorMod(heard - seqStart(), beat)
        if (g > beat / 2) g -= beat
        return g * 1000f / sampleRate
    }

    fun padDown(p: Int, velocity: Float = 1f, touchNanos: Long = 0L): Boolean {
        if (!running) return false
        val existing = takes.get(p)
        if (existing != null) {
            if (existing.overdub && existing.latched) {
                // eingerasteter Overdub: zweiter Tipp beendet ihn
                if (!existing.released) releaseTake(existing, System.nanoTime())
                return false
            }
            if (existing.live) {
                // Live: zweites Antippen beendet eine offene Aufnahme bzw. bricht eine geplante ab
                if (!existing.released) releaseTake(existing, System.nanoTime())
                else takes.compareAndSet(p, existing, null)
            }
            return false
        }
        val loop = loops.get(p)
        if (loop != null && loop.oneShot) {
            seqSelected = p
            if (recLive() && !drumRec) {
                val bar = seqBar()
                val origin = seqStart()
                val heard = heardAtTouch(touchNanos)
                val n = Math.floorDiv((heard - origin) * STEPS + bar / 2, bar)
                val f = stepFrame(origin, bar, n)
                seq[p][Math.floorMod(n, STEPS.toLong()).toInt()] = 1f
                // Liegt der Rasterpunkt noch vor uns, spielt ihn gleich der Sequenzer – kein Doppelschlag
                if (f >= written) return true
            } else if (recLive() && drumRec) recordHit(p, velocity, loop, touchNanos)
            // der laufende Anschlag klingt bis zum neuen weiter
            val old = loop.shotStart
            if (old != Long.MIN_VALUE && old != SHOT_NOW && old <= written) { loop.prevStart = old; loop.prevGain = loop.shotGain }
            loop.shotGain = velocity
            // jitterfrei: feste Verzögerung ab dem Berührungszeitpunkt, sonst im nächsten Block
            var at = SHOT_NOW
            if (tightTiming && touchNanos > 0L && leadMax > 0L) {
                // Verarbeitungs-Verzögerung (Berührung → hier) mit einrechnen, Höchstwert langsam fallend
                val dl = System.nanoTime() - touchNanos
                if (dl in 0..60_000_000L) touchLagNs = if (dl > touchLagNs) dl else touchLagNs - max(1L, touchLagNs / 30)
                val f = outClock.frameAt(touchNanos, sampleRate) + leadMax + touchLagNs * sampleRate / 1_000_000_000L
                if (f > written && f - written < sampleRate / 4) at = f
            }
            loop.shotStart = at
            return true
        }
        val now = System.nanoTime()
        if (loop == null && (liveBars != 0 || padSource[p] >= 1)) {
            startNewTake(p, now)
            return false
        }
        val from = max(0L, inClock.frameAt(now, sampleRate))
        takes.set(p, Take(loop != null, from, now, padOneShot[p]))
        return false
    }

    // ---------------------------------------------------------------- Resample & Live-Aufnahme

    /** Eingang je Pad: 0 = Mikrofon, 1 = Wave (nimmt auf, was die App ausgibt – inkl. Effekte),
     *  2 = andere Pads (Gruppe in [padSrcMask], jeweils nach ihren eigenen Effekten). */
    val padSource = IntArray(PADS)
    val padSrcMask = IntArray(PADS)

    /** Pads, die gerade als Eingang mitgeschnitten werden (Vereinigung aller laufenden Pad-Aufnahmen). */
    @Volatile private var captureMask = 0
    @Volatile private var captureInst = 0
    /** Bei Eingang 3: welche Instrumente (Bit 0 ACID 303, Bit 1 DRUM 909, Bit 2 SYNTH, 3 EUKLID, 4 ATMOS, 5 HARMONIZER). */
    val padInstMask = IntArray(PADS) { 7 }
    val INST_NAMES = arrayOf("ACID 303", "DRUM 909", "SYNTH", "EUKLID", "ATMOS", "HARMONIZER", "WOLF", "ARCHITECT", "ORBITS", "TOUCH-LAB", "FX-GEN", "VOCODER", "VOCAL-CHOP")
    private var padRing = FloatArray(0)

    fun maskPads(m: Int): List<Int> = (0 until PADS).filter { (m shr it) and 1 != 0 }

    /** Nachträglich in den Pad-Mitschnitt mischen (Instrumente, die erst in der Master-Stufe entstehen). */
    private fun addPadRing(l: FloatArray, r: FloatArray, w: Long, block: Int) {
        val size = padRing.size
        if (size == 0) return
        var idx = (w % size).toInt()
        for (i in 0 until block) {
            padRing[idx] += (l[i] + r[i]) * 0.5f
            idx++
            if (idx == size) idx = 0
        }
    }
    /** Zusatz-Instrumente auch in den Wave-Mitschnitt (Eingang „Wave“/Resampling). */
    private fun addOutRing(l: FloatArray, r: FloatArray, w: Long, block: Int) {
        val size = outRing.size
        if (size == 0) return
        var idx = (w % size).toInt()
        for (i in 0 until block) {
            outRing[idx] += (l[i] + r[i]) * 0.5f
            idx++
            if (idx == size) idx = 0
        }
    }
    private var xL = FloatArray(0)
    private var xR = FloatArray(0)

    private fun writePadRing(buf: FloatArray, w: Long, block: Int) {
        val size = padRing.size
        if (size == 0) return
        var idx = (w % size).toInt()
        for (i in 0 until block) {
            padRing[idx] = buf[i]
            idx++
            if (idx == size) idx = 0
        }
    }

    /**
     * Nur ein bestimmtes Instrument als Loop aufnehmen ([mask]: Bit 3 EUKLID, 4 ATMOS, 5 HARMONIZER …) – ab dem nächsten
     * Takt genau [bars] Takte ins erste freie Pad. Andere Instrumente (z. B. die 909) laufen unberührt weiter.
     * Ergebnis: Pad-Nummer oder −1 (kein freies Pad / kein Raster).
     */
    fun recordInstLoop(mask: Int, bars: Int, keep: Boolean = false, wholeMix: Boolean = false): Int {
        if (!running) return -1
        val p = (0 until 12).firstOrNull { loops.get(it) == null && takes.get(it) == null && padInst[it] < 0 } ?: return -1
        val oldSrc = padSource[p]; val oldMask = padInstMask[p]; val oldLive = liveBars
        padSource[p] = if (wholeMix) 1 else 3; padInstMask[p] = mask; liveBars = bars.coerceIn(1, 8)
        try { startNewTake(p, System.nanoTime()) } finally { padSource[p] = oldSrc; padInstMask[p] = oldMask; liveBars = oldLive }
        val t = takes.get(p) ?: return -1
        if (!t.armed) { takes.compareAndSet(p, t, null); return -1 }
        t.keep = keep
        return p
    }

    /** Pad, auf dem gerade ein ⏺ SAMPLE aufgenommen wird (−1 = keins) – für die Anzeige. */
    /** Erstes freies Pad (kein Loop, keine Aufnahme, kein Instrument) oder −1. */
    fun freePad(): Int = (0 until 12).firstOrNull { loops.get(it) == null && takes.get(it) == null && padInst[it] < 0 } ?: -1
    fun sampleTakePad(): Int = (0 until 12).firstOrNull { takes.get(it)?.keep == true } ?: -1

    /** Alle Pads auf einen Eingang stellen. */
    fun setAllSources(src: Int) {
        for (p in 0 until PADS) padSource[p] = src
    }

    /** 0 = alle Mikro, 1 = alle Wave, 2 = gemischt (nur sichtbare Pads). */
    fun sourceSummary(n: Int): Int {
        var mic = false
        var wave = false
        for (p in 0 until min(n, PADS)) if (padSource[p] >= 1) wave = true else mic = true
        return if (mic && wave) 2 else if (wave) 1 else 0
    }
    /** 0 = Halten zum Aufnehmen, sonst Live-Modus mit fester Länge in Takten (1, 2, 4). */
    /** 0 = HALTEN, -1 = TIPPEN (Start/Stopp per Tipp), >0 = LIVE mit fester Länge in Takten. */
    @Volatile var liveBars = 0

    private var outRing = FloatArray(0)

    private fun writeOutRing(out: FloatArray, w: Long, block: Int) {
        val size = outRing.size
        if (size == 0) return
        var idx = (w % size).toInt()
        for (i in 0 until block) {
            outRing[idx] = out[i]
            idx++
            if (idx == size) idx = 0
        }
    }

    private fun startNewTake(p: Int, now: Long) {
        val t = Take(false, max(0L, inClock.frameAt(now, sampleRate)), now, padOneShot[p])
        t.src = padSource[p]
        if (t.src >= 2) capOwner = p
        if (t.src == 2) {
            t.mask = padSrcMask[p] and (1 shl p).inv()
            if (t.mask == 0) t.src = 1
        } else if (t.src == 3) {
            t.mask = padInstMask[p] and 0x1FFF
            if (t.mask == 0) t.src = 1
        }
        t.live = liveBars != 0
        if (t.src >= 1) {
            val playing = ArrayList<Int>()
            for (q in 0 until PADS) {
                val l = loops.get(q) ?: continue
                if (t.src == 3) continue
                if (t.src == 2 && (t.mask shr q) and 1 == 0) continue
                // ⚡-Pads mit Sequenzer-/Noten-Muster stecken mit im Ergebnis – auch sie stumm schalten,
                // sonst klingen sie danach doppelt (lauter, übersteuert, kratzt)
                val auto = l.oneShot && (seq[q].any { it > 0f } || noteCount(q) > 0)
                if (q != p && (!l.oneShot || t.src == 2 || auto) && !l.muted) playing.add(q)
            }
            t.bounceSrc = playing.toIntArray()
        }
        val heard = outClock.frameAt(now, sampleRate)
        val m0 = masterLen
        // Transport steht: Wave- und Live-Aufnahmen starten ihn sofort (Eins = jetzt)
        if (!seqPlaying && m0 > 0L && !t.oneShot && (t.src >= 1 || liveBars > 0)) startTransportAt(heard)
        // Raster: Master-Tempo – oder, wenn es noch keins gibt, der Takt des laufenden Sequenzers
        // (z. B. wenn nur Instrumente oder ⚡-Pads spielen und jetzt resampelt wird)
        val seqGrid = m0 <= 0L && t.src >= 1 && (seqPlaying || Euclid.on) && !t.oneShot
        val m = if (seqGrid) seqBar() else m0
        val gs = if (seqGrid) seqOrigin else masterStart
        if (seqGrid) t.gridBar = m
        if (liveBars > 0 && m > 0L) {
            var len = m * liveBars
            val maxF = sampleRate.toLong() * MAX_SECONDS
            while (len > maxF && len > m) len -= m
            if (len > maxF) len = maxF
            // nächster Taktanfang – kurz nach der Eins zählt noch die Eins
            val prev = gs + Math.floorDiv(heard - gs, m) * m
            val start = if (heard - prev < m / 16) prev else prev + m
            t.qOut = start
            if (t.src >= 1) {
                t.fromOut = start
                t.toOut = start + len
            } else {
                val qIn = inClock.frameAt(outClock.nanosAt(start, sampleRate), sampleRate) + micShift()
                t.fromQ = qIn
                t.cursor = qIn
                t.toIn = qIn + len
            }
            t.armed = true
            t.released = true
        } else if (t.src >= 1) {
            t.fromOut = heard
        }
        takes.set(p, t)
    }

    private fun processResampleTakes(w: Long, block: Int, fxEngaged: Boolean) {
        val end = w + block
        val maxF = sampleRate.toLong() * MAX_SECONDS
        for (p in 0 until PADS) {
            val take = takes.get(p) ?: continue
            if (take.src < 1) continue
            // Wave-Eingang: lief ein XY-Effekt mit, steckt er schon im Loop
            if (fxEngaged && take.src == 1 && end > take.fromOut && w < take.toOut) take.fxBaked = true
            if (!take.released && end - take.fromOut >= maxF) {
                synchronized(take) {
                    if (!take.released) {
                        take.toOut = take.fromOut + maxF
                        take.upNanos = System.nanoTime()
                        take.released = true
                    }
                }
            }
            if (take.released && end >= take.toOut) {
                if (takes.compareAndSet(p, take, null)) {
                    val e = end
                    Thread { finishResample(p, take, e) }.start()
                }
            }
        }
    }

    private fun finishResample(p: Int, take: Take, endWritten: Long) {
        val ringSrc = if (take.src >= 2) padRing else outRing
        val size = ringSrc.size
        if (size == 0) return
        var from = take.fromOut
        if (from < endWritten - size + 1) from = endWritten - size + 1
        val len = (take.toOut - from).toInt()
        val minFrames = (sampleRate * (MIN_HOLD_NANOS / 1_000_000L) / 1000L).toInt()
        if (len < minFrames) return
        val data = FloatArray(len)
        for (i in 0 until len) data[i] = ringSrc[Math.floorMod(from + i, size.toLong()).toInt()]
        if (take.oneShot) {
            val fade = min(len / 4, sampleRate * FADE_MS / 1000)
            for (i in 0 until fade) {
                val g = i.toFloat() / fade
                data[i] *= g
                data[len - 1 - i] *= g
            }
        } else {
            // Nahtloser Loop: das Ende gleichmäßig in das hineinblenden, was direkt vor dem Anfang
            // lief (equal power) – so geht der Loop ohne Lücke, Knacks oder Lautstärke-Delle in sich über.
            val xf = min(len / 8, sampleRate * 12 / 1000)
            val preOk = from - xf > endWritten - size + 1
            if (preOk) {
                for (i in 0 until xf) {
                    val t = (i + 1).toFloat() / (xf + 1)
                    val pre = ringSrc[Math.floorMod(from - xf + i, size.toLong()).toInt()]
                    val k = len - xf + i
                    data[k] = data[k] * kotlin.math.cos(t * Math.PI.toFloat() / 2f) + pre * kotlin.math.sin(t * Math.PI.toFloat() / 2f)
                }
            } else {
                val fade = min(len / 4, sampleRate * FADE_MS / 1000)
                for (i in 0 until fade) {
                    val g = i.toFloat() / fade
                    data[i] *= g
                    data[len - 1 - i] *= g
                }
            }
        }
        val loop = Loop(data)
        loop.start = from
        if (take.oneShot) {
            loop.oneShot = true
        } else if (masterLen == 0L) {
            if (take.gridBar > 0L) {
                // Sequenzer-Raster wird zum Master-Tempo (ein Takt), der Groove läuft ohne Sprung weiter
                masterStart = seqOrigin
                masterLen = take.gridBar
                if (!seqPlaying) startTransportAt(seqOrigin)
            } else {
                masterStart = loop.start
                masterLen = len.toLong()
            }
        }
        padSemi[p] = 0
        if (takes.get(p) == null && loops.get(p) == null) {
            val src = take.bounceSrc
            pushPadUndo("Wave-Aufnahme Pad ${p + 1}", p, *(if (bounce && !take.oneShot) (src ?: IntArray(0)) else IntArray(0)))
            if (!take.oneShot && !seqPlaying && masterLen > 0L) seqPlaying = true
            setWarpSource(loop)
            if (take.keep) loop.muted = true
            loops.set(p, loop)
            // Effekt schon eingerechnet: Ergebnis am XY-Effekt vorbei, sonst wirkt er doppelt
            // (Stutter/Gate = Aussetzer im Takt, Verzerrer/Bitcrusher = Kratzen)
            if (take.src == 1 && take.fxBaked && padFx[p]) {
                padFx[p] = false
                onFxBaked?.invoke(p)
            }
            // Bounce: Quellen stummschalten, damit nichts doppelt klingt (in der Raster-Phase, mit Blende)
            if (bounce && !take.keep && src != null && src.isNotEmpty() && !take.oneShot) {
                val muted = ArrayList<Int>()
                for (q in src) {
                    val l = loops.get(q) ?: continue
                    if (!l.muted) {
                        l.muted = true
                        muted.add(q)
                    }
                }
                if (muted.isNotEmpty()) onBounced?.invoke(p, muted)
            }
            // Instrument-Eingang: aufgenommene Instrumente ausschalten (sonst doppelt)
            if (bounce && !take.keep && (take.src == 3 || take.src == 1) && !take.oneShot) {
                val off = ArrayList<String>()
                val im = if (take.src == 1) 0x1FFF else take.mask
                if ((im and 1) != 0 && InstState.acidOn) { InstState.acidOn = false; off.add("303") }
                if ((im and 2) != 0 && InstState.drumOn) { InstState.drumOn = false; off.add("909") }
                if ((im and 4) != 0 && InstState.synOn) { InstState.synOn = false; off.add("SYNTH") }
                if ((im and 8) != 0 && Euclid.on) { Euclid.on = false; off.add("EUKLID") }
                if ((im and 16) != 0 && Atmos.on) { Atmos.on = false; off.add("ATMOS") }
                if ((im and 32) != 0 && Harmonizer.on) { Harmonizer.on = false; off.add("HARMONIZER") }
                if ((im and 64) != 0 && Wolf.on) { Wolf.on = false; off.add("WOLF") }
                if ((im and 128) != 0 && Architect.on) { Architect.on = false; off.add("RHYTHM ARCHITECT") }
                if ((im and 256) != 0 && Orbits.on) { Orbits.on = false; off.add("ORBITS") }
                if ((im and 512) != 0 && TouchLab.specPlay) { TouchLab.specPlay = false; off.add("TOUCH-LAB") }
                if ((im and 2048) != 0 && Vocoder.on) { Vocoder.on = false; off.add("VOCODER") }
                if ((im and 4096) != 0 && VocalChop.patOn) { VocalChop.patOn = false; off.add("VOCAL-CHOP") }
                if (off.isNotEmpty()) onBouncedInst?.invoke(p, off.joinToString(", "))
            }
            onRecorded?.invoke(p, data.copyOf(), sampleRate)
        }
    }

    /** Bounce-Funktion (wie beim Mehrspurrekorder): nach einer Wave-Aufnahme die Quell-Pads stumm schalten. */
    @Volatile var bounce = true
    var onBounced: ((Int, List<Int>) -> Unit)? = null
    /** Wave-Aufnahme mit eingerechnetem XY-Effekt: Pad läuft jetzt am Effekt vorbei. */
    var onFxBaked: ((Int) -> Unit)? = null
    /** Hinweis an die Oberfläche (aus Hintergrund-Threads). */
    @Volatile var onWarn: ((String) -> Unit)? = null
    // ---------------------------------------------------------------- Crossfader (Mischpult)

    /** Crossfader zwischen zwei Pads: A links, B rechts (-1 = frei), Stellung 0 = nur A … 1 = nur B. */
    @Volatile var xfA = -1
    @Volatile var xfB = -1
    @Volatile var xfPos = 0.5f
    /** Kurve: 0 = sanft (gleiche Leistung), 1 = linear, 2 = Schnitt (Scratch: beide voll, Wechsel am Rand). */
    @Volatile var xfCurve = 0
    val XF_CURVES = arrayOf("SANFT", "LINEAR", "SCHNITT")
    private val xfCur = FloatArray(PADS) { 1f }

    fun xfActive(): Boolean = xfA in 0 until PADS && xfB in 0 until PADS && xfA != xfB

    /** Verstärkung, die der Crossfader einem Pad gibt (1 = unbeeinflusst). */
    fun xfGain(p: Int): Float {
        if (!xfActive() || (p != xfA && p != xfB)) return 1f
        val t = (if (p == xfA) 1f - xfPos else xfPos).coerceIn(0f, 1f)
        return when (xfCurve) {
            1 -> t
            2 -> min(1f, t * 12f)
            else -> kotlin.math.sin(t * Math.PI.toFloat() / 2f)
        }
    }

    /** Pad, dessen Pad-/Instrument-Eingang gerade bereitsteht (zuletzt eingestellt). */
    @Volatile var capOwner = -1
    var onBouncedInst: ((Int, String) -> Unit)? = null

    /**
     * Instrument-Pads: ein leeres Pad steht für ein Instrument (0 ACID, 1 DRUM, 2.. SYNTH, 10 EUKLID, 11 ATMOS, 12 HARMONIZER),
     * −1 = normales Pad. Wird automatisch vergeben, sobald ein Instrument benutzt wird (siehe [instPadsAuto]).
     */
    val padInst = IntArray(PADS) { -1 }

    fun instCodeOn(code: Int): Boolean = when (code) {
        in 0 until InstState.INSTS -> InstState.instOn(code)
        10 -> Euclid.on; 11 -> Atmos.on; 12 -> Harmonizer.on; 13 -> Wolf.on; 14 -> Architect.on; 15 -> Orbits.on; 16 -> TouchLab.specPlay || Modular.drone; 17 -> FxGen.active(); 18 -> Vocoder.on; 19 -> VocalChop.patOn
        else -> false
    }

    fun setInstCodeOn(code: Int, v: Boolean) {
        when (code) {
            in 0 until InstState.INSTS -> { InstState.setInstOn(code, v); if (v && !seqPlaying) transportPlay(false) }
            10 -> Euclid.on = v; 11 -> Atmos.on = v; 12 -> Harmonizer.on = v
            13 -> { Wolf.switch(v); if (v && !seqPlaying) transportPlay(false) }
            14 -> { Architect.on = v; if (v && !seqPlaying) transportPlay(false) }
            15 -> { Orbits.on = v; if (v && !seqPlaying) transportPlay(false) }
            17 -> if (!v) FxGen.stopAll()
            18 -> Vocoder.on = v
            19 -> { VocalChop.patOn = v && VocalChop.src != null; if (VocalChop.patOn && VocalChop.patIdx < 0) VocalChop.patIdx = 0; if (!v) VocalChop.allOff(); if (VocalChop.patOn && !seqPlaying) transportPlay(false) }
            16 -> { if (TouchLab.mode == TouchLab.SPECTRAL) TouchLab.specPlay = v else Modular.drone = v && TouchLab.mode == TouchLab.MODULAR; if (!v) { TouchLab.specPlay = false; Modular.drone = false; TouchLab.allOff() } }
        }
    }

    fun padOfInst(code: Int): Int = padInst.indexOf(code)

    /** Instrumente, die der Nutzer vom Pad genommen hat – bekommen nicht automatisch wieder eins. */
    val instNoPad = BooleanArray(32)
    /** Instrument-Pads überhaupt automatisch vergeben? */
    @Volatile var instPadsAutoOn = true

    /** Zuordnung lösen: Pad wird frei, das Instrument selbst läuft unverändert weiter. */
    fun unassignInstPad(p: Int) {
        if (p !in padInst.indices) return
        val c = padInst[p]
        if (c < 0) return
        padInst[p] = -1
        if (c in instNoPad.indices) instNoPad[c] = true
    }
    fun allowInstPadsAgain() { java.util.Arrays.fill(instNoPad, false) }
    fun instNoPadJson(): org.json.JSONArray = org.json.JSONArray().apply { for (i in instNoPad.indices) if (instNoPad[i]) put(i) }
    fun instNoPadFromJson(a: org.json.JSONArray?) {
        java.util.Arrays.fill(instNoPad, false)
        if (a != null) for (k in 0 until a.length()) { val i = a.optInt(k, -1); if (i in instNoPad.indices) instNoPad[i] = true }
    }

    /** Benutzte Instrumente bekommen das nächste freie Pad (1–12); ein Pad mit Aufnahme gibt seine Zuordnung ab. */
    fun instPadsAuto() {
        for (p in 0 until min(12, PADS)) if (padInst[p] >= 0 && loops.get(p) != null) padInst[p] = -1
        if (!instPadsAutoOn) return
        val used = ArrayList<Int>()
        for (i in 0 until InstState.INSTS) if (InstState.instOn(i) && InstState.instHasNotes(i)) used.add(i)
        if (Euclid.on) used.add(10)
        if (Atmos.on) used.add(11)
        if (Harmonizer.on) used.add(12)
        if (Wolf.on) used.add(13)
        if (Architect.on) used.add(14)
        if (Orbits.on) used.add(15)
        if (TouchLab.specPlay || Modular.drone) used.add(16)
        if (Vocoder.on) used.add(18)
        if (VocalChop.patOn) used.add(19)
        for (code in used) {
            if (padInst.contains(code) || (code in instNoPad.indices && instNoPad[code])) continue
            val p = (0 until min(12, PADS)).firstOrNull { loops.get(it) == null && takes.get(it) == null && padInst[it] < 0 } ?: return
            padInst[p] = code
        }
    }

    /** Läuft (oder wartet) auf diesem Pad eine Aufnahme? */
    fun isRecording(p: Int): Boolean = p in 0 until PADS && takes.get(p) != null

    /** Pad wartet im Live-Modus auf den nächsten Takt. */
    fun isArmed(p: Int): Boolean {
        val t = takes.get(p) ?: return false
        if (!t.live || t.qOut == Take.NO_GRID) return false
        return outClock.frameAt(System.nanoTime(), sampleRate) < t.qOut
    }

    /** Schaltet ein Pad zwischen LOOP und ONE SHOT um (auch mit vorhandener Aufnahme). */
    fun setPadMode(p: Int, oneShot: Boolean) {
        if (loops.get(p) != null) pushPadUndo("Modus Pad ${p + 1}", p)
        padOneShot[p] = oneShot
        val l = loops.get(p) ?: return
        if (oneShot) {
            // neues Objekt statt Umbau – so bleibt der alte Zustand für UNDO unverändert
            val c = cloneLoop(l, l.data.copyOf())
            c.oneShot = true
            c.muted = false
            c.shotStart = Long.MIN_VALUE
            loops.set(p, c)
            if (!anyLooping()) releaseMaster()
        } else if (l.oneShot) {
            importLoopRaw(p, l.data.copyOf())
        }
    }

    private fun anyLooping(): Boolean {
        for (i in 0 until PADS) {
            val l = loops.get(i)
            if (l != null && !l.oneShot) return true
        }
        return false
    }

    fun isOneShot(p: Int): Boolean = loops.get(p)?.oneShot ?: padOneShot[p]

    /** Wiedergabeposition eines ONE SHOT 0..1, oder -1 wenn er gerade nicht spielt. */
    fun shotProgress(p: Int): Float {
        val l = loops.get(p) ?: return -1f
        val ss = l.shotStart
        if (!l.oneShot || ss == Long.MIN_VALUE || l.data.isEmpty()) return -1f
        if (ss == SHOT_NOW) return 0f
        val rel = outClock.frameAt(System.nanoTime(), sampleRate) - ss
        val pos = rel + l.cue
        if (rel < 0 || pos >= l.data.size) return -1f
        return pos.toFloat() / l.data.size
    }

    /** Loops starten schon beim Berühren (nicht erst beim Loslassen). */
    @Volatile var instantStart = true
    /** Auch Stoppen beim Berühren (dann kein Overdub per Halten auf laufenden Loops). */
    @Volatile var instantStop = false

    /** Ergebnis von [liveDown]: Bit 1 = ONE SHOT angeschlagen, Bit 2 = Loop beim Berühren gestartet/gestoppt. */
    const val LIVE_SHOT = 1
    const val LIVE_LAUNCHED = 2

    /**
     * Pad gedrückt (Touch oder MIDI) – reagiert sofort: ONE SHOTS klingen im nächsten Block,
     * gestoppte Loops starten beim Berühren (im Start-Raster bzw. phasenrichtig im Takt).
     */
    fun liveDown(p: Int, velocity: Float = 1f, touchNanos: Long = 0L): Int {
        val l = loops.get(p)
        val wasMuted = l != null && !l.oneShot && (l.muted || !seqPlaying) && l.pendAt == Long.MIN_VALUE
        val wasPlaying = l != null && !l.oneShot && !l.muted && seqPlaying && l.pendAt == Long.MIN_VALUE
        val existing = takes.get(p)
        if (padDown(p, velocity, touchNanos)) return LIVE_SHOT
        if (existing != null || takes.get(p)?.let { it.live } == true) return 0
        if (l != null && instantStart && wasMuted) {
            launchToggle(p)
            return LIVE_LAUNCHED
        }
        if (l != null && instantStop && wasPlaying) {
            takes.set(p, null)
            launchToggle(p)
            return LIVE_LAUNCHED
        }
        return 0
    }

    /** Pad losgelassen (Touch oder MIDI). Liefert true, wenn es ein kurzer Tipp war. */
    fun liveUp(p: Int, launchedOnDown: Boolean): Boolean {
        val hadLoop = hasLoop(p)
        if (launchedOnDown) {
            // schon beim Berühren gestartet: ein kurzer Tipp rastet keinen Overdub ein
            val t = takes.get(p) ?: return true
            if (!t.live && !t.released && !t.latched && System.nanoTime() - t.downNanos < MIN_HOLD_NANOS) {
                takes.compareAndSet(p, t, null)
                return true
            }
        }
        val tap = padUp(p)
        if (tap && hadLoop && !launchedOnDown) launchToggle(p)
        return tap
    }

    /** Gibt true zurück, wenn es nur ein kurzer Tipp war (keine Aufnahme). */
    fun padUp(p: Int): Boolean {
        val take = takes.get(p) ?: return false
        if (take.live || take.released || take.latched) return false
        val now = System.nanoTime()
        if (now - take.downNanos < MIN_HOLD_NANOS) {
            val l = loops.get(p)
            if (take.overdub && tapOverdub && l != null && !l.oneShot && !l.muted && seqPlaying && l.pendAt == Long.MIN_VALUE) {
                // Tipp auf laufenden Loop = Overdub einrasten (gelb), nächster Tipp beendet
                take.latched = true
                return false
            }
            takes.compareAndSet(p, take, null)
            return true
        }
        releaseTake(take, now)
        return false
    }

    fun hasLoop(p: Int) = loops.get(p) != null

    /** Keine Aufnahme auf dem Pad offen. */
    fun takesIdle(p: Int): Boolean = takes.get(p) == null

    /** Kopie der Loop-Samples für den Export. */
    fun loopData(p: Int): FloatArray? = loops.get(p)?.data?.copyOf()
    fun padDataLen(p: Int): Int = loops.get(p)?.data?.size ?: 0

    /** Setzt eine importierte Datei als Loop ein – synchron zum Takt, falls es schon einen gibt. */
    fun importLoop(p: Int, src: FloatArray) {
        if (src.isEmpty()) return
        pushPadUndo("Laden Pad ${p + 1}", p)
        importLoopRaw(p, src)
        // Ein neuer Loop bei stehendem Transport startet die Wiedergabe (läuft im Raster weiter)
        if (!padOneShot[p] && !seqPlaying && masterLen > 0L) startTransportAt(heardNow())
    }

    private fun importLoopRaw(p: Int, src: FloatArray) {
        if (src.isEmpty()) return
        padSemi[p] = 0
        if (padOneShot[p]) {
            val fade = min(src.size / 4, sampleRate * FADE_MS / 1000)
            for (i in 0 until fade) src[src.size - 1 - i] *= i.toFloat() / fade
            val shot = Loop(src)
            shot.oneShot = true
            takes.set(p, null)
            loops.set(p, shot)
            if (!anyLooping()) releaseMaster()
            return
        }
        val m = masterLen
        val data: FloatArray
        val start: Long
        if (m > 0L) {
            val len = quantizeLen(src.size.toLong()).toInt()
            data = src.copyOf(len)
            val heard = outClock.frameAt(System.nanoTime(), sampleRate)
            start = masterStart + Math.floorDiv(heard - masterStart, len.toLong()) * len
        } else {
            data = src
            start = written
        }
        val len = data.size
        val fade = min(len / 4, sampleRate * FADE_MS / 1000)
        for (i in 0 until fade) {
            val g = i.toFloat() / fade
            data[i] *= g
            data[len - 1 - i] *= g
        }
        val loop = Loop(data)
        loop.start = start
        takes.set(p, null)
        if (m <= 0L) {
            masterStart = start
            masterLen = len.toLong()
        }
        setWarpSource(loop)
        loops.set(p, loop)
    }

    /** Stummschalten: Loops verstummen (laufen im Takt weiter), ⚡-Pads werden vom Sequenzer nicht mehr angeschlagen. */
    fun toggleMute(p: Int) {
        loops.get(p)?.let { it.muted = !it.muted }
    }

    fun toggleMuteAll() {
        var anyOn = false
        for (p in 0 until PADS) {
            val l = loops.get(p)
            if (l != null && !l.muted && !l.oneShot) anyOn = true
        }
        for (p in 0 until PADS) {
            val l = loops.get(p)
            if (l != null && !l.oneShot) l.muted = anyOn
        }
    }

    fun anyPlaying(): Boolean {
        for (p in 0 until PADS) {
            val l = loops.get(p)
            if (l != null && !l.muted && !l.oneShot) return true
        }
        return false
    }

    fun clear(p: Int) {
        if (loops.get(p) != null) pushUndo("Pad ${p + 1} löschen", intArrayOf(p), padHasEvents(p))
        takes.set(p, null)
        loops.set(p, null)
        java.util.Arrays.fill(seq[p], 0f)
        clearNotes(p)
        var any = false
        for (i in 0 until PADS) {
            val l = loops.get(i)
            if ((l != null && !l.oneShot) || takes.get(i) != null) any = true
        }
        if (!any) releaseMaster()
    }

    /** Position im Takt des Taktgebers 0..1, oder -1 wenn es noch keinen gibt. */
    fun masterProgress(): Float {
        val m = masterLen
        if (m <= 0L) return -1f
        val heard = outClock.frameAt(System.nanoTime(), sampleRate)
        return Math.floorMod(heard - masterStart, m).toFloat() / m
    }

    fun masterSeconds(): Float = masterLen.toFloat() / sampleRate

    fun state(p: Int): PadState {
        val take = takes.get(p)
        val loop = loops.get(p)
        if (take != null) {
            if (!take.overdub) return PadState.RECORDING
            if (!take.released && System.nanoTime() - take.downNanos >= MIN_HOLD_NANOS) return PadState.OVERDUB
        }
        if (loop == null) return PadState.EMPTY
        if (loop.oneShot) return PadState.ONESHOT
        return if (loop.muted) PadState.MUTED else PadState.PLAYING
    }

    /** Abspielposition 0..1 dessen, was gerade zu hören ist. */
    fun progress(p: Int): Float {
        if (!seqPlaying) return 0f
        val loop = loops.get(p) ?: return 0f
        val len = loop.data.size
        if (len == 0) return 0f
        val heard = outClock.frameAt(System.nanoTime(), sampleRate)
        val rel = heard - loop.start
        if (rel < 0) return 0f
        return (rel % len).toFloat() / len
    }

    fun loopSeconds(p: Int): Float = (loops.get(p)?.data?.size ?: 0).toFloat() / sampleRate

    fun recordingSeconds(p: Int): Float {
        val take = takes.get(p) ?: return 0f
        if (take.live && take.qOut != Take.NO_GRID) {
            val heard = outClock.frameAt(System.nanoTime(), sampleRate)
            return max(0L, heard - take.qOut).toFloat() / sampleRate
        }
        val end = if (take.released) take.upNanos else System.nanoTime()
        return (end - take.downNanos) / 1e9f
    }

    // ================================================================ Maschine-Workflow
    // Transport mit Einzähler, Undo/Redo, Mute/Solo, Note Repeat, Szenen, Duplizieren

    // ---------------------------------------------------------------- Transport & Einzähler

    /** Einzähler: ein Takt Klicks vor der Pattern-Aufnahme, wenn der Transport steht. */
    @Volatile var countIn = true
    @Volatile private var countFrom = Long.MIN_VALUE
    @Volatile private var countTo = Long.MIN_VALUE
    private var countClickStart = Long.MIN_VALUE
    private var countClickHigh = false

    private fun heardNow(): Long = outClock.frameAt(System.nanoTime(), sampleRate)

    /** Hörbare Abspielstelle eines Pads in seinen Audiodaten (Frames), oder -1 wenn es gerade nicht klingt. */
    fun padPlayPos(p: Int): Double {
        val l = loops.get(p) ?: return -1.0
        val len = l.data.size
        if (len < 2) return -1.0
        val heard = heardNow()
        if (l.oneShot) {
            val ss = l.shotStart
            if (ss == Long.MIN_VALUE || ss == SHOT_NOW) return -1.0
            val pos = l.cue + (heard - ss) * l.rate
            return if (pos >= l.cue && pos < len - 1) pos else -1.0
        }
        if (!seqPlaying || l.muted) return -1.0
        val rel = heard - l.start
        if (rel < 0) return -1.0
        val sl = l.slices
        val m = masterLen
        if (sl != null) {
            if (l.sliceBufs != null && noteCount(p) > 0) return -1.0
            if (m <= 0L) return -1.0
            val n = sl.size - 1
            val tl = max(1L, (m * l.bars).toLong())
            val pos = Math.floorMod(rel, tl)
            val k = ((pos * n) / tl).toInt().coerceIn(0, n - 1)
            val off = pos - (k.toLong() * tl) / n
            val sLen = (sl[k + 1] - sl[k]).toLong()
            return if (off < sLen) (sl[k] + off).toDouble() else -1.0
        }
        return Math.floorMod(rel, len.toLong()).toDouble()
    }

    /** Legt die Eins aller Loops und des Sequenzers auf [start] und lässt den Transport laufen. */
    private fun startTransportAt(start: Long) {
        seqOrigin = start
        if (masterLen > 0L) masterStart = start
        for (p in 0 until PADS) {
            val l = loops.get(p) ?: continue
            if (!l.oneShot) l.start = start
        }
        sceneBarCount = 0
        arrBar = if (songMode) playFromBar.coerceIn(0, max(0, songBars - 1)) else 0
        arrBarStart = start
        arrApplyNow = true
        seqPlaying = true
    }

    /** ▶: alles startet gemeinsam auf der Eins – auf Wunsch nach einem Takt Einzählen. */
    fun transportPlay(withCountIn: Boolean) {
        if (seqPlaying) return
        val bar = seqBar()
        val start = written + sampleRate / 50 + if (withCountIn) bar else 0L
        if (withCountIn) {
            countFrom = start - bar
            countTo = start
        } else {
            countFrom = Long.MIN_VALUE
            countTo = Long.MIN_VALUE
        }
        countClickStart = Long.MIN_VALUE
        startTransportAt(start)
    }

    fun transportStop() {
        if (songAuto && !songRec) { songAuto = false; songMode = false }
        if (songRec) {
            songAuto = false; songMode = false
            // laufender Takt zählt mit (auch wenn er nicht zu Ende gespielt wurde)
            if (seqPlaying) { arrCaptureBar(arrBar, 12); recLastBar = max(recLastBar, arrBar) }
            songRecStop()
        }
        val now = System.nanoTime()
        for (p in 0 until PADS) {
            val t = takes.get(p) ?: continue
            if (t.overdub && !t.released) releaseTake(t, now)
            loops.get(p)?.pendAt = Long.MIN_VALUE
        }
        seqPlaying = false
        seqRecording = false
        countFrom = Long.MIN_VALUE
        countTo = Long.MIN_VALUE
        acid?.queue(-1, false, 0, false, false)
        acidMidiNote = -1
        Midi.outAllOff()
    }

    /** Läuft gerade der Einzähler? Schlag 1..4, sonst 0. */
    fun countInBeat(): Int {
        val to = countTo
        val from = countFrom
        if (to == Long.MIN_VALUE || from == Long.MIN_VALUE || !seqPlaying) return 0
        val h = heardNow()
        if (h >= to) return 0
        val bar = to - from
        if (h < from || bar <= 0L) return 1
        return (((h - from) * 4 / bar).toInt() + 1).coerceIn(1, 4)
    }

    /** Pattern-Aufnahme nimmt wirklich auf (Transport läuft, Einzähler vorbei). */
    private fun recLive(): Boolean {
        if (!seqRecording || !seqPlaying) return false
        val to = countTo
        return to == Long.MIN_VALUE || heardNow() >= to - seqBar() / 32
    }

    private fun countClicks(out: FloatArray, w: Long, block: Int) {
        val from = countFrom
        val to = countTo
        if (to == Long.MIN_VALUE || from == Long.MIN_VALUE) return
        val bar = to - from
        if (bar > 0L && w < to) {
            var n = max(0L, -Math.floorDiv(-(w - from) * 4, bar))
            while (n < 4) {
                val f = from + n * bar / 4
                if (f >= w + block) break
                if (f >= w) {
                    countClickStart = f
                    countClickHigh = n == 0L
                }
                n++
            }
        }
        val cs = countClickStart
        if (cs == Long.MIN_VALUE) return
        val dur = sampleRate / 25
        val freq = if (countClickHigh) 1760.0 else 1100.0
        for (i in 0 until block) {
            val t = w + i - cs
            if (t < 0 || t >= dur) continue
            val env = kotlin.math.exp(-t / (0.012 * sampleRate))
            out[i] += (kotlin.math.sin(2.0 * Math.PI * freq * t / sampleRate) * env * 0.4).toFloat()
        }
    }

    // ---------------------------------------------------------------- Mute / Solo

    val solo = BooleanArray(PADS)
    @Volatile var soloAny = false
        private set

    fun toggleSolo(p: Int) {
        if (p !in 0 until PADS) return
        solo[p] = !solo[p]
        soloAny = solo.any { it }
    }

    fun clearSolo() {
        java.util.Arrays.fill(solo, false)
        soloAny = false
    }

    private fun audible(p: Int): Boolean = !soloAny || solo[p]

    fun isMuted(p: Int): Boolean = loops.get(p)?.muted ?: false

    // ---------------------------------------------------------------- Note Repeat

    @Volatile var repeatOn = false
    /** Teilungen pro Takt: 1/4, 1/8, 1/16, 1/32, 1/8T, 1/16T. */
    val REPEAT_DIVS = intArrayOf(4, 8, 16, 32, 12, 24)
    val REPEAT_NAMES = arrayOf("1/4", "1/8", "1/16", "1/32", "1/8T", "1/16T")
    @Volatile var repeatIdx = 2
    private val repPad = BooleanArray(PADS)
    private val repPadFrom = LongArray(PADS)
    private val repDrum = IntArray(InstState.DV)
    private val repDrumFrom = LongArray(InstState.DV)
    @Volatile private var repOrigin = 0L
    @Volatile private var repAny = false

    fun repeatName(): String = REPEAT_NAMES[repeatIdx]

    fun cycleRepeat() {
        repeatIdx = (repeatIdx + 1) % REPEAT_DIVS.size
    }

    private fun repInterval(): Long = max(1L, seqBar() / REPEAT_DIVS[repeatIdx])

    private fun repUpdateAny() {
        repAny = repPad.any { it } || repDrum.any { it > 0 }
    }

    /** Pad wird gehalten: wiederholt im Raster (der erste Schlag kam schon beim Antippen). */
    fun repeatPadDown(p: Int) {
        if (p !in 0 until PADS) return
        if (!repAny && !seqPlaying) repOrigin = written
        repPadFrom[p] = written + repInterval() / 2
        repPad[p] = true
        repAny = true
    }

    fun repeatPadUp(p: Int) {
        if (p !in 0 until PADS) return
        repPad[p] = false
        repUpdateAny()
    }

    fun repeatDrumDown(v: Int, accent: Boolean) {
        if (v !in 0 until InstState.DV) return
        if (!repAny && !seqPlaying) repOrigin = written
        repDrumFrom[v] = written + repInterval() / 2
        repDrum[v] = if (accent) 2 else 1
        repAny = true
    }

    fun repeatDrumUp(v: Int) {
        if (v !in 0 until InstState.DV) return
        repDrum[v] = 0
        repUpdateAny()
    }

    fun repeatAllUp() {
        java.util.Arrays.fill(repPad, false)
        java.util.Arrays.fill(repDrum, 0)
        repAny = false
    }

    private fun runRepeat(w: Long, block: Int) {
        if (!repAny) return
        val bar = seqBar()
        if (bar <= 0L) return
        val div = REPEAT_DIVS[repeatIdx]
        val origin = if (seqPlaying) seqStart() else repOrigin
        val sw = if (div == 16) swingOffset(bar) else 0L
        val rec = recLive() && STEPS % div == 0
        var n = -Math.floorDiv(-(w - origin) * div, bar) - 1
        while (true) {
            val base = origin + Math.floorDiv(n * bar, div.toLong())
            if (base >= w + block) break
            val f = if (sw > 0L && Math.floorMod(n, 2L) == 1L) base + sw else base
            if (f >= w && f < w + block) {
                val step = if (rec) Math.floorMod(n * (STEPS / div), STEPS.toLong()).toInt() else -1
                for (p in 0 until PADS) {
                    if (!repPad[p] || f < repPadFrom[p]) continue
                    val l = loops.get(p) ?: continue
                    if (!l.oneShot) continue
                    markPrev(l)
                    l.shotGain = 1f
                    l.shotStart = f
                    if (step >= 0) seq[p][step] = 1f
                }
                val d = drum
                for (v in 0 until InstState.DV) {
                    val a = repDrum[v]
                    if (a == 0 || f < repDrumFrom[v]) continue
                    d?.trigger(v, (f - w).toInt(), a == 2)
                    if (step >= 0) InstState.drumSteps[v][step] = a
                }
            }
            n++
        }
    }

    // ---------------------------------------------------------------- Undo / Redo

    /**
     * Undo-Stand eines Pads. Bei langen Loops (Songs) wird das Audio im Hintergrund auf den Handy-Speicher
     * ausgelagert ([spill]) – Undo hält dann keine ganzen Songs mehr im Arbeitsspeicher.
     */
    private class PadSnap(val p: Int, @Volatile var loop: Loop?, val muted: Boolean, val oneShot: Boolean, val semi: Int) {
        @Volatile var spill: DiskPcm? = null
        var cue = 0
        fun memBytes(): Long = if (spill != null) 0L else (loop?.data?.size ?: 0).toLong() * 4L
    }

    private class UndoEntry(val label: String, val pads: List<PadSnap>, val pat: PatternSnap?, val extras: String? = null) {
        val bytes: Long get() = pads.sumOf { it.memBytes() } + (extras?.length?.toLong() ?: 0L) * 2
    }

    /** Einstellungen der Zusatz-Instrumente (Stand [before], siehe [ExtrasStore.snapshot]) für ↶ merken. */
    fun pushExtrasUndo(label: String, before: String) {
        pushEntry(UndoEntry(label, emptyList(), null, before))
    }

    private val EMPTY_AUDIO = FloatArray(0)
    private val spillExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "Undo-Auslagerung").apply { priority = Thread.MIN_PRIORITY } }

    /** Langen Loop eines Undo-Stands im Hintergrund auslagern. */
    private fun spillSnap(snap: PadSnap) {
        val l = snap.loop ?: return
        if (l.data.size <= SPILL_MIN) return
        spillExec.execute {
            val d = DiskPcm.write(l.data) ?: return@execute
            synchronized(snap) {
                if (snap.loop === l && snap.spill == null) {
                    snap.cue = l.cue
                    snap.loop = cloneLoop(l, EMPTY_AUDIO)
                    snap.spill = d
                }
            }
        }
    }

    /** Loop eines Undo-Stands (ausgelagert → wieder einlesen). */
    private fun snapLoop(s: PadSnap): Loop? = synchronized(s) {
        val sp = s.spill ?: return@synchronized s.loop
        val light = s.loop ?: return@synchronized null
        val c = cloneLoop(light, sp.copy(0, sp.size))
        c.cue = s.cue.coerceIn(0, max(0, c.data.size - 1))
        c
    }

    private val undoStack = ArrayList<UndoEntry>()
    private val redoStack = ArrayList<UndoEntry>()
    private val undoLock = Any()
    private const val UNDO_MAX = 40
    private const val UNDO_BYTES = 140L * 1024L * 1024L

    @Volatile var undoCount = 0
        private set
    @Volatile var redoCount = 0
        private set

    // ---------------------------------------------------------------- Auf die Eins tappen (Phase angleichen)

    /** Abstand eines Zeitpunkts zur nächsten Eins des Master-Rasters in Frames (−½ … +½ Takt), oder null. */
    fun barOffsetAt(nanos: Long): Long? {
        val m = masterLen
        if (m <= 0L) return null
        val heard = outClock.frameAt(nanos, sampleRate)
        var g = Math.floorMod(heard - masterStart, m)
        if (g > m / 2) g -= m
        return g
    }

    // ---------------------------------------------------------------- Pad-Werkzeuge (Auswahl-Ansicht)

    fun padDataId(p: Int): Int = loops.get(p)?.let { System.identityHashCode(it.data) } ?: 0

    /** Spitzenwerte für eine Wellenform-Anzeige ([cols] Spalten), ohne die Daten zu kopieren. */
    /** Startpunkt, ab dem ein ∞ Loop beim Starten einsetzt (bei Slices nicht). */
    private fun cueOf(l: Loop): Long = if (l.slices == null) l.cue.coerceIn(0, max(0, l.data.size - 2)).toLong() else 0L

    fun padCue(p: Int): Int = loops.get(p)?.cue ?: 0

    /** Eigenen Startpunkt setzen (0 = Anfang); rastet auf den nächsten Nulldurchgang (±2 ms). Liefert den gesetzten Frame. */
    fun setPadCue(p: Int, frame: Int): Int {
        val l = loops.get(p) ?: return 0
        val d = l.data
        if (d.size < 4 || frame <= 0) { l.cue = 0; editVersion++; return 0 }
        var f = frame.coerceIn(0, d.size - 2)
        val win = sampleRate / 500
        var best = f
        var bestA = Float.MAX_VALUE
        for (k in max(1, f - win)..min(d.size - 2, f + win)) {
            if ((d[k - 1] <= 0f) != (d[k] <= 0f)) {
                val dist = abs(k - f)
                if (dist < bestA) { bestA = dist.toFloat(); best = k }
            }
        }
        f = best
        l.cue = f
        editVersion++
        return f
    }

    /** Spitzenwerte für einen Ausschnitt [from, to) – für die gezoomte Wellenform. */
    fun padPeaksRange(p: Int, from: Int, to: Int, cols: Int): FloatArray? {
        val d = loops.get(p)?.data ?: return null
        val a0 = from.coerceIn(0, d.size)
        val b0 = to.coerceIn(a0, d.size)
        if (b0 - a0 < 2 || cols <= 0) return null
        val out = FloatArray(cols)
        val span = (b0 - a0).toDouble()
        val per = span / cols
        val stride = max(1, (per / 256).toInt())
        for (c in 0 until cols) {
            val a = a0 + (c * per).toInt()
            val b = min(b0, max(a + 1, a0 + ((c + 1) * per).toInt()))
            var m = 0f
            var i = a
            while (i < b) { val v = abs(d[i]); if (v > m) m = v; i += stride }
            out[c] = m
        }
        return out
    }

    fun padPeaks(p: Int, cols: Int): FloatArray? {
        val d = loops.get(p)?.data ?: return null
        if (d.isEmpty() || cols <= 0) return null
        val out = FloatArray(cols)
        val per = max(1, d.size / cols)
        for (c in 0 until cols) {
            val a = (c.toLong() * d.size / cols).toInt()
            val b = min(d.size, a + per)
            var m = 0f
            var i = a
            while (i < b) { val v = abs(d[i]); if (v > m) m = v; i++ }
            out[c] = m
        }
        return out
    }

    private fun replaceData(p: Int, label: String, op: (FloatArray) -> FloatArray): Boolean {
        val l = loops.get(p) ?: return false
        pushPadUndo(label, p)
        val c = cloneLoop(l, op(l.data.copyOf()))
        c.fade = l.fade
        l.src?.let { c.srcRef = keepSrc(op(it.copyOf())) }
        if (l.slices != null) { buildSliceBufs(c) }
        loops.set(p, c)
        return true
    }

    /** Rückwärts abspielen (Daten umdrehen). */
    fun reversePad(p: Int): Boolean = replaceData(p, "Pad ${p + 1} rückwärts") { d -> d.reverse(); d }

    /** Lautheit auf −1 dB Spitze bringen. */
    fun normalizePad(p: Int): Boolean = replaceData(p, "Pad ${p + 1} normalisiert") { d ->
        var m = 0f
        for (v in d) { val a = abs(v); if (a > m) m = a }
        if (m > 1e-4f) { val g = 0.89f / m; for (i in d.indices) d[i] *= g }
        d
    }

    /**
     * Transponieren um [semi] Halbtöne. ⚡-Pads: Tonhöhe des Pads (verlustfrei).
     * Loops: Tonhöhe ändern, Länge bleibt (Raster bleibt synchron).
     */
    fun transposePad(p: Int, semi: Int): Boolean {
        val l = loops.get(p) ?: return false
        if (l.oneShot) {
            setPadPitch(p, (padSemi[p] + semi).coerceIn(-24, 24))
            return true
        }
        return replaceData(p, "Pad ${p + 1} transponiert") { d ->
            val shifted = pitchProcess(d, semi.toFloat(), false)
            if (shifted.size == d.size) shifted else Warp.stretch(shifted, d.size, sampleRate)
        }
    }

    fun padSemitone(p: Int): Int = padSemi[p]

    fun canShiftPad(p: Int): Boolean = loops.get(p)?.let { !it.oneShot && it.slices == null && it.data.size > 64 } ?: false

    /**
     * Loop-Inhalt um [frames] verschieben (rotieren), Länge und Raster bleiben gleich.
     * Positiv = was bisher später kam, erklingt jetzt früher. Mit Undo.
     */
    fun shiftPad(p: Int, frames: Long, undo: Boolean = true): Boolean {
        val l = loops.get(p) ?: return false
        if (l.oneShot || l.slices != null) return false
        val d = l.data
        val n = d.size
        if (n < 64) return false
        val r = Math.floorMod(frames, n.toLong()).toInt()
        if (r == 0) return true
        if (undo) pushPadUndo("Pad ${p + 1} verschoben", p)
        val out = FloatArray(n)
        System.arraycopy(d, r, out, 0, n - r)
        System.arraycopy(d, 0, out, n - r, r)
        val c = cloneLoop(l, out)
        c.fade = l.fade
        l.src?.let { src ->
            val sn = src.size
            if (sn > 0) {
                val sr = Math.floorMod(Math.round(frames.toDouble() * sn / n), sn.toLong()).toInt()
                val so = FloatArray(sn)
                System.arraycopy(src, sr, so, 0, sn - sr)
                System.arraycopy(src, 0, so, sn - sr, sr)
                c.srcRef = keepSrc(so)
            }
        }
        loops.set(p, c)
        return true
    }

    /**
     * Loop-Naht glätten: springt das Signal vom letzten zum ersten Sample, wird das Ende in ~2 ms sanft
     * auf den Anfang zugeführt – sonst knackt es bei jeder Wiederholung (Klang bleibt sonst unverändert).
     */
    private fun seamFix(d: FloatArray) {
        val n = d.size
        if (n < 512) return
        val jump = d[0] - d[n - 1]
        // erwarteter Schritt: Steigung kurz vor dem Ende fortgesetzt
        val slope = d[n - 1] - d[n - 2]
        val err = jump - slope
        if (abs(err) < 0.004f) return
        val m = min(n / 8, max(32, sampleRate / 500))
        for (i in 0 until m) {
            val g = (i + 1).toFloat() / (m + 1)
            d[n - m + i] += err * g * g
        }
    }

    /** Ab dieser Länge (≈ 20 s) wird das Original ausgelagert. */
    private val SPILL_MIN: Int get() = max(1, sampleRate) * 20

    /** Spätestens beim Start der Engine bzw. der App: Auslagerungs-Ordner. */
    fun initSpill(base: java.io.File) = DiskPcm.init(base)

    private fun spill(a: ArraySource): PcmSource =
        DiskPcm.write(a.a, a.off, min(a.size, a.a.size - a.off), a.size) ?: ArraySource(a.copy(0, a.size))

    /** Original eines Loops merken – große auf dem Handy-Speicher. */
    private fun keepSrc(a: FloatArray): PcmSource = if (a.size > SPILL_MIN) (DiskPcm.write(a) ?: ArraySource(a)) else ArraySource(a)

    private fun cloneLoop(l: Loop, data: FloatArray): Loop {
        val c = Loop(data)
        c.start = l.start
        c.muted = l.muted
        c.oneShot = l.oneShot
        c.semi = l.semi
        c.rate = l.rate
        c.slices = l.slices?.copyOf()
        c.sliceBufs = l.sliceBufs
        c.bars = l.bars
        c.srcRef = l.srcRef
        c.srcBpm = l.srcBpm
        c.warpBars = l.warpBars
        c.srcPre = l.srcPre
        c.gain = l.gain
        c.free = l.free
        c.cue = if (data.size == l.data.size) l.cue else 0
        c.name = l.name
        return c
    }

    private fun snapPad(p: Int, copy: FloatArray? = null): PadSnap {
        val l = loops.get(p)
        val keep = if (copy != null && l != null) cloneLoop(l, copy) else l
        return PadSnap(p, keep, l?.muted ?: false, padOneShot[p], padSemi[p]).also { spillSnap(it) }
    }

    private fun snapPattern(): PatternSnap =
        PatternSnap(Array(PADS) { seq[it].copyOf() }, Array(PADS) { getNotes(it) }, rollBars.copyOf(), InstSnap.capture())

    private fun applyPattern(s: PatternSnap) {
        for (p in 0 until PADS) {
            System.arraycopy(s.seq[p], 0, seq[p], 0, min(STEPS, s.seq[p].size))
            rollBars[p] = s.rollBars[p]
            setNotes(p, s.notes[p])
        }
        s.inst.restore()
    }

    /** Zähler für Änderungen (Undo-Einträge) – für „wurde etwas bearbeitet?“. */
    @Volatile var editVersion = 0L
        private set
    @Volatile var savedSignature = 0L

    /** Kurzer Fingerabdruck des Projekts: Pads, Muster, Noten, Instrumente, Tempo. */
    fun stateSignature(): Long {
        var h = 1125899906842597L
        fun mix(v: Long) { h = 31 * h + v }
        for (p in 0 until PADS) {
            val l = loops.get(p)
            mix(if (l == null) 0L else System.identityHashCode(l.data).toLong())
            mix(if (l?.muted == true) 1L else 0L)
            mix((l?.cue ?: 0).toLong())
            mix(java.util.Arrays.hashCode(seq[p]).toLong())
            mix(noteCount(p).toLong())
        }
        mix(masterLen)
        mix(editVersion)
        mix(try { InstState.toJson().toString().hashCode().toLong() } catch (e: Exception) { 0L })
        return h
    }

    fun markSaved() { savedSignature = stateSignature() }

    /** Gibt es ungespeicherte Änderungen? (Leeres Projekt zählt nie als geändert.) */
    fun isDirty(): Boolean {
        val empty = (0 until PADS).none { loops.get(it) != null } && seq.all { r -> r.all { it <= 0f } } && (0 until PADS).all { noteCount(it) == 0 } &&
            !InstState.acidHasNotes() && !InstState.drumHasNotes() && !InstState.synHasNotes()
        if (empty) return false
        return stateSignature() != savedSignature
    }

    private fun pushEntry(e: UndoEntry) {
        editVersion++
        synchronized(undoLock) {
            undoStack.add(e)
            redoStack.clear()
            var total = 0L
            for (u in undoStack) total += u.bytes
            while (undoStack.size > UNDO_MAX || (total > UNDO_BYTES && undoStack.size > 1)) total -= undoStack.removeAt(0).bytes
            undoCount = undoStack.size
            redoCount = 0
        }
    }

    fun pushPadUndo(label: String, vararg pads: Int) {
        pushEntry(UndoEntry(label, pads.filter { it in 0 until PADS }.distinct().map { snapPad(it) }, null))
    }

    fun pushPatternUndo(label: String) {
        pushEntry(UndoEntry(label, emptyList(), snapPattern()))
    }

    private fun pushUndo(label: String, pads: IntArray, pattern: Boolean) {
        pushEntry(UndoEntry(label, pads.filter { it in 0 until PADS }.map { snapPad(it) }, if (pattern) snapPattern() else null))
    }

    /** Stellt einen Eintrag her und liefert den bisherigen Zustand derselben Teile (für die Gegenrichtung). */
    private fun applyEntry(e: UndoEntry): UndoEntry {
        val back = UndoEntry(e.label, e.pads.map { snapPad(it.p) }, if (e.pat != null) snapPattern() else null, if (e.extras != null) ExtrasStore.snapshot() else null)
        e.extras?.let { ExtrasStore.restoreSnapshot(it) }
        for (s in e.pads) {
            takes.set(s.p, null)
            val l = snapLoop(s)
            val live = loops.get(s.p)
            padOneShot[s.p] = s.oneShot
            padSemi[s.p] = s.semi
            if (l != null) {
                l.muted = s.muted
                l.shotStart = Long.MIN_VALUE
                if (l.oneShot) {
                    l.semi = s.semi
                    l.rate = 2.0.pow(s.semi / 12.0)
                } else {
                    if (masterLen <= 0L) {
                        masterLen = l.data.size.toLong()
                        masterStart = written
                    }
                    // zurückgeholte Loops ins Raster legen: gleiche Länge (Overdub) = gleiche Phase, sonst auf die Eins
                    if (l !== live) {
                        l.start = if (live != null && !live.oneShot && live.data.size == l.data.size) live.start else masterStart
                    }
                }
            }
            loops.set(s.p, l)
        }
        if (e.pads.isNotEmpty() && !anyLooping()) releaseMaster()
        e.pat?.let { applyPattern(it) }
        return back
    }

    /** Macht den letzten Schritt rückgängig. Liefert seine Beschreibung oder null. */
    fun undo(): String? {
        val e = synchronized(undoLock) { if (undoStack.isEmpty()) null else undoStack.removeAt(undoStack.size - 1) } ?: return null
        val back = applyEntry(e)
        synchronized(undoLock) {
            redoStack.add(back)
            undoCount = undoStack.size
            redoCount = redoStack.size
        }
        return e.label
    }

    fun redo(): String? {
        val e = synchronized(undoLock) { if (redoStack.isEmpty()) null else redoStack.removeAt(redoStack.size - 1) } ?: return null
        val back = applyEntry(e)
        synchronized(undoLock) {
            undoStack.add(back)
            undoCount = undoStack.size
            redoCount = redoStack.size
        }
        return e.label
    }

    /**
     * ↶/↷ in den Instrument-Fenstern: nur Instrument-, Muster- und Einstellungs-Schritte – nie geladene oder
     * aufgenommene Pads. Sonst nahm ↶ im Instrument z. B. „Laden Pad 3“ zurück, und das Instrument rückte
     * sofort auf das frei gewordene Pad (sah aus, als hätte es die Datei verdrängt).
     */
    fun undoInst(): String? = undoWhere(true)
    fun redoInst(): String? = undoWhere(false)
    fun instUndoCount(): Int = synchronized(undoLock) { undoStack.count { it.pads.isEmpty() } }
    fun instRedoCount(): Int = synchronized(undoLock) { redoStack.count { it.pads.isEmpty() } }

    private fun undoWhere(undo: Boolean): String? {
        val e = synchronized(undoLock) {
            val st = if (undo) undoStack else redoStack
            val i = st.indexOfLast { it.pads.isEmpty() }
            if (i < 0) null else st.removeAt(i)
        } ?: return null
        val back = applyEntry(e)
        synchronized(undoLock) {
            (if (undo) redoStack else undoStack).add(back)
            undoCount = undoStack.size
            redoCount = redoStack.size
        }
        return e.label
    }

    fun clearUndo() {
        synchronized(undoLock) {
            undoStack.clear()
            redoStack.clear()
            undoCount = 0
            redoCount = 0
        }
    }

    /** Pattern-Schritte gehören zur Szene – beim Szenenwechsel verfallen sie im Undo. */
    /** Nach einem Pattern-Wechsel (A–D) passen alte Pattern-Undo-Schritte nicht mehr. */
    fun forgetPatternUndo() = dropPatternUndo()

    private fun dropPatternUndo() {
        synchronized(undoLock) {
            undoStack.removeAll { it.pat != null }
            redoStack.removeAll { it.pat != null }
            undoCount = undoStack.size
            redoCount = redoStack.size
        }
    }

    // ---------------------------------------------------------------- Pattern-Werkzeuge (ERASE / DUPLICATE)

    fun padHasEvents(p: Int): Boolean = p in 0 until PADS && (seq[p].any { it > 0f } || noteCount(p) > 0)

    /** ERASE + Pad: löscht nur die Pattern-Ereignisse (Schritte und Matrix-Noten) des Pads. */
    fun erasePadEvents(p: Int): Boolean {
        if (!padHasEvents(p)) return false
        pushPatternUndo("Pattern Pad ${p + 1} löschen")
        java.util.Arrays.fill(seq[p], 0f)
        clearNotes(p)
        return true
    }

    /** DUPLICATE: kopiert Sample, Modus, Tonhöhe, Schritte und Noten von [src] auf [dst]. */
    fun duplicatePad(src: Int, dst: Int): Boolean {
        if (src == dst || src !in 0 until PADS || dst !in 0 until PADS) return false
        val l = loops.get(src) ?: return false
        pushUndo("Pad ${src + 1} → Pad ${dst + 1}", intArrayOf(dst), true)
        val c = cloneLoop(l, l.data.copyOf())
        c.muted = false
        c.shotStart = Long.MIN_VALUE
        takes.set(dst, null)
        padOneShot[dst] = l.oneShot
        padSemi[dst] = padSemi[src]
        System.arraycopy(seq[src], 0, seq[dst], 0, STEPS)
        rollBars[dst] = rollBars[src]
        setNotes(dst, getNotes(src))
        padFx[dst] = padFx[src]
        padSource[dst] = padSource[src]
        padSrcMask[dst] = padSrcMask[src]
        padInstMask[dst] = padInstMask[src]
        padChainOn[dst] = padChainOn[src]
        for (k in 0 until 3) {
            setPadFxType(dst, k, pfxType[src][k])
            System.arraycopy(pfxPar[src][k], 0, pfxPar[dst][k], 0, 5)
        }
        loops.set(dst, c)
        return true
    }

    private fun clearPatternLive() {
        for (row in seq) java.util.Arrays.fill(row, 0f)
        for (p in 0 until PADS) clearNotes(p)
        InstState.acidClear()
        InstState.drumClear()
    }

    // ---------------------------------------------------------------- Szenen (wie Maschine: Pattern-Kombinationen, im Takt umschalten)

    const val SCENES = 12
    val scenes = arrayOfNulls<Scene>(SCENES)
    @Volatile var curScene = 0
        private set
    @Volatile var queuedScene = -1
        private set
    /** Kette (Song-Modus): Szenen laufen nacheinander, jede so viele Takte wie eingestellt. */
    @Volatile var sceneChain = false
    @Volatile private var sceneBarCount = 0

    private fun captureScene(bars: Int): Scene =
        Scene(snapPattern(), BooleanArray(PADS) { loops.get(it)?.muted ?: false }, bars)

    private fun applyScene(s: Scene) {
        applyPattern(s.pat)
        for (p in 0 until PADS) loops.get(p)?.muted = s.mutes[p]
    }

    /** Sichert den aktuellen Stand in die laufende Szene. */
    fun storeCurrentScene() {
        scenes[curScene] = captureScene(scenes[curScene]?.bars ?: 4)
    }

    fun sceneExists(i: Int): Boolean = i == curScene || (i in 0 until SCENES && scenes[i] != null)

    fun sceneCount(): Int = (0 until SCENES).count { sceneExists(it) }

    fun sceneBars(i: Int): Int = scenes.getOrNull(i)?.bars ?: 4

    fun setSceneBars(i: Int, bars: Int) {
        if (i !in 0 until SCENES) return
        if (scenes[i] == null && i == curScene) storeCurrentScene()
        scenes[i]?.bars = bars.coerceIn(1, 64)
    }

    /** Takt in der laufenden Szene (für die Ketten-Anzeige). */
    fun sceneBarPos(): Int = sceneBarCount

    private fun switchScene(i: Int) {
        storeCurrentScene()
        val s = scenes[i] ?: return
        applyScene(s)
        curScene = i
        queuedScene = -1
        sceneBarCount = 0
        dropPatternUndo()
    }

    /** Bit 0: wartet auf den nächsten Takt, Bit 1: neu angelegt (Kopie der aktuellen Szene). */
    fun launchScene(i: Int): Int {
        if (i !in 0 until SCENES) return 0
        var created = 0
        if (scenes[i] == null && i != curScene) {
            storeCurrentScene()
            scenes[i] = scenes[curScene]!!.copy()
            created = 2
        }
        if (i == curScene) {
            queuedScene = -1
            return created
        }
        if (!seqPlaying) {
            switchScene(i)
            return created
        }
        queuedScene = i
        return created or 1
    }

    /** ERASE + Szene: andere Szene löschen bzw. die laufende leeren. */
    fun deleteScene(i: Int): Boolean {
        if (i !in 0 until SCENES) return false
        if (i == curScene) {
            pushPatternUndo("Szene ${i + 1} leeren")
            clearPatternLive()
            return true
        }
        if (scenes[i] == null) return false
        scenes[i] = null
        if (queuedScene == i) queuedScene = -1
        return true
    }

    /** DUPLICATE + Szene: Szene [a] nach [b] kopieren. */
    fun copyScene(a: Int, b: Int): Boolean {
        if (a !in 0 until SCENES || b !in 0 until SCENES || a == b) return false
        if (a == curScene) storeCurrentScene()
        val s = scenes[a] ?: return false
        scenes[b] = s.copy()
        if (b == curScene) {
            pushPatternUndo("Szene kopieren")
            applyScene(scenes[b]!!)
        }
        return true
    }

    private fun resetScenes() {
        java.util.Arrays.fill(scenes, null)
        curScene = 0
        queuedScene = -1
        sceneChain = false
        sceneBarCount = 0
    }

    private fun nextScene(): Int {
        for (k in 1..SCENES) {
            val j = (curScene + k) % SCENES
            if (scenes[j] != null) return j
        }
        return curScene
    }

    /** Pro Mischer-Block: auf jeder Eins vorgemerkte Szene starten bzw. die Kette weiterschalten. */
    private fun sceneTick(w: Long, block: Int) {
        if (!seqPlaying) return
        if (arrApplyNow) {
            arrApplyNow = false
            if (songMode && !songRec) applyArr(arrBar)
        }
        val bar = seqBar()
        if (bar <= 0L) return
        val origin = seqStart()
        val k = -Math.floorDiv(-(w - origin), bar)
        if (k <= 0L) return
        val f = origin + k * bar
        if (f >= w + block) return
        val prevBar = arrBar
        arrBar = (arrBar + 1) % max(1, songBars)
        arrBarStart = f
        // Szenen-Launcher: vorgemerkte Zeile auf der Eins starten
        val lq = launchQueued
        if (lq != LAUNCH_NONE && !songMode) applyLaunch(lq)
        if (songMode) {
            if (songRec) {
                // Song-Aufnahme: was im abgelaufenen Takt lief, wird zu diesem Takt im Arrangement
                arrCaptureBar(prevBar, 12)
                recLastBar = max(recLastBar, prevBar)
                if (arrBar == 0) songRecStop()
            } else applyArr(arrBar)
            return
        }
        sceneBarCount++
        if (queuedScene < 0 && sceneChain) {
            val s = scenes[curScene]
            if (s != null && sceneBarCount >= s.bars) {
                val nx = nextScene()
                if (nx != curScene) queuedScene = nx else sceneBarCount = 0
            }
        }
        val q = queuedScene
        if (q >= 0) switchScene(q)
    }

    /** Für Projekte. */
    fun scenesToJson(): org.json.JSONObject {
        storeCurrentScene()
        val j = org.json.JSONObject()
        j.put("cur", curScene)
        j.put("chain", sceneChain)
        val a = org.json.JSONArray()
        for (s in scenes) a.put(s?.toJson() ?: org.json.JSONObject.NULL)
        j.put("list", a)
        return j
    }

    fun scenesFromJson(j: org.json.JSONObject?) {
        resetScenes()
        if (j == null) return
        val a = j.optJSONArray("list") ?: return
        for (i in 0 until min(SCENES, a.length())) {
            val o = a.optJSONObject(i) ?: continue
            scenes[i] = try { Scene.fromJson(o) } catch (e: Exception) { null }
        }
        curScene = j.optInt("cur", 0).coerceIn(0, SCENES - 1)
        sceneChain = j.optBoolean("chain", false)
    }

    // ================================================================ Song-Arrangement (Spuren × Takte, wie Ableton)

    /** 12 Pads + ACID + DRUM + SYNTH-Spuren. */
    const val ARR_ROWS = 12 + InstState.INSTS
    const val ARR_MAX = 64
    /** Erste Instrument-Zeile (danach ACID, DRUM, SYNTH). */
    const val ARR_INST = 12
    val arr = Array(ARR_ROWS) { BooleanArray(ARR_MAX) }
    /** Instrument-Zeilen: 0 = aus, 1..4 = Pattern A..D. */
    val arrPat = Array(InstState.INSTS) { IntArray(ARR_MAX) }

    /** Zelle der Song-Matrix: Pads 0/1, Instrumente 0 (aus) bzw. 1..4 (Pattern A..D). */
    fun arrCell(r: Int, bar: Int): Int = if (bar !in 0 until ARR_MAX) 0 else if (r < ARR_INST) (if (arr[r][bar]) 1 else 0) else arrPat.getOrNull(r - ARR_INST)?.get(bar) ?: 0

    fun setArrCell(r: Int, bar: Int, v: Int) {
        if (bar !in 0 until ARR_MAX) return
        if (r < ARR_INST) arr[r][bar] = v > 0 else arrPat.getOrNull(r - ARR_INST)?.set(bar, v.coerceIn(0, InstState.PATS))
    }
    /** Szene, die ab diesem Takt gilt (-1 = keine Änderung). */
    val arrScene = IntArray(ARR_MAX) { -1 }
    @Volatile var songMode = false
    @Volatile var songBars = 16
    /** ▶ im Song-Modus startet ab diesem Takt. */
    @Volatile var playFromBar = 0
    /** Song-Aufnahme: jeder gespielte Takt wird ins Arrangement geschrieben (Pads, Instrumente, Extras, FX-XY). */
    @Volatile var songRec = false
        private set
    @Volatile private var recLastBar = -1
    /** Zusatz-Spuren im Song: ATMOS, EUKLID, HARMONIZER (an/aus je Takt). */
    const val ARR_X = 10
    val arrX = Array(ARR_X) { BooleanArray(ARR_MAX) }
    val ARR_X_NAMES = arrayOf("ATMOS", "EUKLID", "HARMONIZER", "WOLF", "ARCHITECT", "ORBITS", "TOUCH-LAB", "FX-GEN", "VOCODER", "VOCAL-CHOP")
    /** Block-Grenzen im Song-Editor: hier beginnt ein neuer Block (auch wenn davor dasselbe liegt). Spuren 0 … TRK_AUTO−1. */
    val arrBreak = Array(ARR_ROWS + ARR_X) { BooleanArray(ARR_MAX) }
    /** Abschnitte: ab diesem Takt beginnt Abschnitt k ([SECTION_NAMES]), -1 = keiner. */
    val arrSection = IntArray(ARR_MAX) { -1 }
    val SECTION_NAMES = arrayOf("INTRO", "HAUPTTEIL", "AUFBAU", "DROP", "BREAK", "BRIDGE", "ENDING")

    private fun xOn(k: Int): Boolean = when (k) { 0 -> Atmos.on; 1 -> Euclid.on; 2 -> Harmonizer.on; 3 -> Wolf.on; 4 -> Architect.on; 5 -> Orbits.on; 6 -> TouchLab.specPlay; 7 -> false; 8 -> Vocoder.on; else -> VocalChop.patOn }
    private fun setXOn(k: Int, v: Boolean) { when (k) { 0 -> Atmos.on = v; 1 -> Euclid.on = v; 2 -> Harmonizer.on = v; 3 -> Wolf.switch(v); 4 -> Architect.on = v; 5 -> Orbits.on = v; 6 -> TouchLab.specPlay = v; 7 -> {}; 8 -> Vocoder.on = v; else -> { VocalChop.patOn = v && VocalChop.src != null; if (VocalChop.patOn && VocalChop.patIdx < 0) VocalChop.patIdx = 0; if (!v) VocalChop.allOff() } } }

    /**
     * Song abspielen (aus Baukasten/Editor): Song-Modus nur für diese Wiedergabe – nach ■ sind Pads und Instrumente
     * wieder frei (sonst schaltet das Arrangement z. B. die 909 jeden Takt wieder aus).
     */
    @Volatile var songAuto = false
        private set

    fun songPlay(from: Int) {
        if (seqPlaying) transportStop()
        songMode = true
        songAuto = true
        playFromBar = from.coerceIn(0, max(0, songBars - 1))
        transportPlay(false)
    }

    /** Song-Aufnahme starten: ab Takt [from], Song-Modus an, Transport von vorn. */
    fun songRecStart(from: Int) {
        if (seqPlaying) transportStop()
        songAuto = true
        songMode = true
        playFromBar = from.coerceIn(0, ARR_MAX - 1)
        recLastBar = playFromBar - 1
        songBars = ARR_MAX
        songRec = true
        autoRec = true
        transportPlay(true)
    }

    fun songRecStop() {
        if (!songRec) return
        songRec = false
        autoRec = false
        val last = max(recLastBar, playFromBar)
        songBars = (((last + 1) + 3) / 4 * 4).coerceIn(4, ARR_MAX)
    }

    /** Spur [t] im Song-Editor: 0..11 Pads, 12.. Instrumente, dann Extras, dann Automations-Spuren. */
    val TRK_PADS = 12
    val TRK_INST: Int get() = ARR_INST
    val TRK_X: Int get() = ARR_INST + InstState.INSTS
    val TRK_AUTO: Int get() = TRK_X + ARR_X
    val TRK_COUNT: Int get() = TRK_AUTO + AUTO_LANES

    /** Zellwert einer Spur in einem Takt (Automation: 1, wenn dort Punkte liegen). */
    fun trkCell(t: Int, bar: Int): Int = when {
        bar !in 0 until ARR_MAX -> 0
        t < TRK_X -> arrCell(t, bar)
        t < TRK_AUTO -> if (arrX[t - TRK_X][bar]) 1 else 0
        t < TRK_COUNT -> { val a = auto[t - TRK_AUTO]; if ((0 until AUTO_RES).any { !a[bar * AUTO_RES + it].isNaN() }) 1 else 0 }
        else -> 0
    }

    fun trkSet(t: Int, bar: Int, v: Int) {
        if (bar !in 0 until ARR_MAX) return
        when {
            t < TRK_X -> setArrCell(t, bar, v)
            t < TRK_AUTO -> arrX[t - TRK_X][bar] = v > 0
            t < TRK_COUNT -> if (v <= 0) java.util.Arrays.fill(auto[t - TRK_AUTO], bar * AUTO_RES, (bar + 1) * AUTO_RES, Float.NaN)
        }
    }

    /** Ausschnitt (Spuren × Takte) – für Kopieren/Verschieben im Song-Editor. */
    class Region(val t0: Int, val t1: Int, val bars: Int, val cells: Array<IntArray>, val autoPts: Array<FloatArray?>, val sections: IntArray)

    fun regionCopy(t0: Int, t1: Int, b0: Int, b1: Int): Region {
        val nb = (b1 - b0 + 1).coerceAtLeast(1)
        val cells = Array(t1 - t0 + 1) { i -> IntArray(nb) { trkCell(t0 + i, b0 + it) } }
        val ap = Array(t1 - t0 + 1) { i ->
            val t = t0 + i
            if (t in TRK_AUTO until TRK_COUNT) auto[t - TRK_AUTO].copyOfRange(b0 * AUTO_RES, min(ARR_MAX, b0 + nb) * AUTO_RES) else null
        }
        val sec = IntArray(nb) { arrSection.getOrElse(b0 + it) { -1 } }
        return Region(t0, t1, nb, cells, ap, sec)
    }

    fun regionClear(t0: Int, t1: Int, b0: Int, b1: Int) {
        for (t in t0..t1) for (b in b0..b1) {
            if (t in TRK_AUTO until TRK_COUNT) { if (b in 0 until ARR_MAX) java.util.Arrays.fill(auto[t - TRK_AUTO], b * AUTO_RES, (b + 1) * AUTO_RES, Float.NaN) }
            else trkSet(t, b, 0)
        }
    }

    /** Ausschnitt ab Takt [at] einsetzen (gleiche Spuren). [withSections]: Abschnitts-Marken mitnehmen. */
    fun regionPaste(r: Region, at: Int, withSections: Boolean) {
        for (i in r.cells.indices) {
            val t = r.t0 + i
            for (k in 0 until r.bars) {
                val b = at + k
                if (b !in 0 until ARR_MAX) continue
                if (t in TRK_AUTO until TRK_COUNT) {
                    val src = r.autoPts[i] ?: continue
                    for (q in 0 until AUTO_RES) { val si = k * AUTO_RES + q; if (si < src.size) auto[t - TRK_AUTO][b * AUTO_RES + q] = src[si] }
                } else trkSet(t, b, r.cells[i][k])
            }
        }
        if (withSections) for (k in 0 until r.bars) { val b = at + k; if (b in 0 until ARR_MAX && r.sections[k] >= 0) arrSection[b] = r.sections[k] }
        val end = at + r.bars
        if (end > songBars) songBars = ((end + 3) / 4 * 4).coerceIn(1, ARR_MAX)
    }

    /** Takte einfügen (alles ab [at] rutscht um [n] nach hinten) bzw. löschen (n < 0). */
    fun barsInsert(at: Int, n: Int) {
        if (n == 0 || at !in 0 until ARR_MAX) return
        val all = regionCopy(0, TRK_COUNT - 1, at, ARR_MAX - 1)
        val secs = arrSection.copyOf()
        regionClear(0, TRK_COUNT - 1, at, ARR_MAX - 1)
        for (b in at until ARR_MAX) arrSection[b] = -1
        val dst = if (n > 0) at + n else at
        val skip = if (n < 0) -n else 0
        val r = Region(all.t0, all.t1, all.bars - skip, Array(all.cells.size) { all.cells[it].copyOfRange(skip, all.bars) },
            Array(all.autoPts.size) { all.autoPts[it]?.let { a -> a.copyOfRange(min(a.size, skip * AUTO_RES), a.size) } }, all.sections.copyOfRange(skip, all.bars))
        regionPaste(r, dst, false)
        for (b in at until ARR_MAX) { val sb = b - dst + skip + at; arrSection[b] = if (b >= dst && sb in at until ARR_MAX) secs[sb] else -1 }
        songBars = (songBars + n).coerceIn(1, ARR_MAX)
    }

    /** Länge einer Pad-Aufnahme in Takten (Loops) bzw. der Noten-Spur (One-Shots). */
    fun padBarsLen(p: Int): Float {
        val l = loops.get(p) ?: return 1f
        if (l.oneShot) return rollBars[p].toFloat()
        val m = masterLen
        return if (m > 0L) max(0.25f, l.data.size.toFloat() / m) else max(1f, l.bars)
    }

    /** Sequenzer-Schritt (erster Takt) belegt? */
    fun seqHit(p: Int, step: Int): Boolean = p in 0 until PADS && step in 0 until STEPS && seq[p][step] > 0f
    @Volatile private var arrBar = 0
    @Volatile private var arrBarStart = 0L

    // ================================================================ Szenen-Launcher (Zeilen × Spuren, wie Ableton Session)

    const val LROWS = 8
    private const val LAUNCH_NONE = -99
    private const val LAUNCH_STOP = -2
    /** Zelle: Pads 0 = aus, 1 = an · Instrumente 0 = aus, 1..4 = Pattern A..D. */
    val launch = Array(LROWS) { IntArray(12 + InstState.INSTS) }
    val launchUsed = BooleanArray(LROWS)
    @Volatile var launchCur = -1
        private set
    @Volatile var launchQueued = LAUNCH_NONE
        private set

    fun launchIsQueued(r: Int) = launchQueued == r
    fun launchStopQueued() = launchQueued == LAUNCH_STOP

    /** Aktuelle Lage (was gerade läuft) in Zeile [r] übernehmen. */
    fun launchCapture(r: Int) {
        if (r !in 0 until LROWS) return
        val row = launch[r]
        for (p in 0 until 12) { val l = loops.get(p); row[p] = if (l != null && !l.muted) 1 else 0 }
        for (i in 0 until InstState.INSTS) row[12 + i] = if (InstState.instOn(i) && InstState.instHasNotes(i)) InstState.curPat[i] + 1 else 0
        launchUsed[r] = true
    }

    fun launchClear(r: Int) {
        if (r !in 0 until LROWS) return
        java.util.Arrays.fill(launch[r], 0)
        launchUsed[r] = false
        if (launchCur == r) launchCur = -1
    }

    /** Zeile starten: läuft der Transport, auf der nächsten Eins – sonst sofort. */
    fun launchRow(r: Int) {
        if (r !in 0 until LROWS || !launchUsed[r]) return
        if (!seqPlaying) { applyLaunch(r); transportPlay(false); return }
        launchQueued = if (launchQueued == r) LAUNCH_NONE else r
    }

    fun launchStopAll() {
        if (!seqPlaying) { applyLaunch(LAUNCH_STOP); return }
        launchQueued = LAUNCH_STOP
    }

    private fun applyLaunch(r: Int) {
        launchQueued = LAUNCH_NONE
        if (r == LAUNCH_STOP) {
            for (p in 0 until 12) loops.get(p)?.let { if (!it.oneShot) it.muted = true }
            for (i in 0 until InstState.INSTS) InstState.setInstOn(i, false)
            launchCur = -1
            return
        }
        if (r !in 0 until LROWS) return
        val row = launch[r]
        for (p in 0 until 12) {
            val l = loops.get(p) ?: continue
            if (l.oneShot) { l.muted = row[p] == 0; continue }
            val on = row[p] > 0
            if (on && l.muted) l.fade = 0f
            l.muted = !on
        }
        var switched = false
        for (i in 0 until InstState.INSTS) {
            val v = row[12 + i]
            if (v <= 0) InstState.setInstOn(i, false) else {
                if (InstState.curPat[i] != v - 1) { InstState.selectPat(i, v - 1); switched = true }
                InstState.setInstOn(i, true)
            }
        }
        if (switched) dropPatternUndo()
        launchCur = r
    }

    private fun launchToJson(): org.json.JSONArray = org.json.JSONArray().apply {
        for (r in 0 until LROWS) put(if (!launchUsed[r]) org.json.JSONObject.NULL else org.json.JSONArray().apply { launch[r].forEach { put(it) } })
    }

    private fun launchFromJson(a: org.json.JSONArray?) {
        for (r in 0 until LROWS) { java.util.Arrays.fill(launch[r], 0); launchUsed[r] = false }
        launchCur = -1; launchQueued = LAUNCH_NONE
        if (a == null) return
        for (r in 0 until min(LROWS, a.length())) {
            val row = a.optJSONArray(r) ?: continue
            for (c in 0 until min(launch[r].size, row.length())) launch[r][c] = row.optInt(c)
            launchUsed[r] = true
        }
    }

    // ================================================================ Automation (Song-Modus: Werte über die Zeit)

    const val AUTO_LANES = 17
    /** Auflösung: 16 Punkte je Takt. */
    const val AUTO_RES = 16
    val AUTO_NAMES = arrayOf("FX X", "FX Y", "ACID Cutoff", "ACID Lautst.", "DRUM Lautst.", "SYN 1 Cutoff", "SYN 1 Lautst.",
        "SYN 2 Cutoff", "SYN 2 Lautst.", "SYN 3 Cutoff", "SYN 3 Lautst.", "MASTER Lautst.",
        "KEYS Cutoff", "KEYS Lautst.", "BASS Cutoff", "BASS Lautst.", "SZENEN-MORPH")
    val AUTO_HELP = arrayOf("Effekt-Fläche waagerecht (Effekt ist an, solange die Linie läuft)", "Effekt-Fläche senkrecht", "Filter des ACID-Basses",
        "Lautstärke ACID", "Lautstärke DRUM 909", "Filter SYNTH 1", "Lautstärke SYNTH 1", "Filter SYNTH 2", "Lautstärke SYNTH 2",
        "Filter SYNTH 3", "Lautstärke SYNTH 3", "Gesamtlautstärke (Fade-In / Fade-Out)",
        "Filter KEYS", "Lautstärke KEYS", "Filter BASSLINE", "Lautstärke BASSLINE", "Performance-Szenen: unten = Mix A, oben = Mix B")
    /** Automations-Spuren (Cutoff, Lautstärke) der Synth-Spur [k]: SYNTH 1–3 wie früher, KEYS/BASSLINE hinten angehängt. */
    fun synAutoLanes(k: Int): IntArray = if (k < 3) intArrayOf(5 + 2 * k, 6 + 2 * k) else intArrayOf(12 + 2 * (k - 3), 13 + 2 * (k - 3))
    const val AUTO_MORPH = 16
    /** NaN = keine Automation an dieser Stelle (Regler gilt). */
    val auto = Array(AUTO_LANES) { FloatArray(ARR_MAX * AUTO_RES) { Float.NaN } }
    /** Live: Bewegungen auf der Effekt-Fläche im Song-Modus in FX X/Y schreiben. */
    @Volatile var autoRec = false
    @Volatile var autoFxX = Float.NaN
        private set
    @Volatile var autoFxY = Float.NaN
        private set
    @Volatile var autoMaster = Float.NaN
        private set
    /** Abspielposition im Song in Automationspunkten (für die Anzeige), -1 = steht. */
    @Volatile var autoPos = -1f
        private set

    fun autoLaneUsed(l: Int): Boolean = auto[l].any { !it.isNaN() }

    fun autoClearLane(l: Int) { java.util.Arrays.fill(auto[l], Float.NaN) }

    private fun autoAt(l: Int, pos: Float): Float {
        val a = auto[l]
        val i = pos.toInt().coerceIn(0, a.size - 1)
        val v = a[i]
        if (v.isNaN()) return v
        val n = a[(i + 1) % a.size]
        if (n.isNaN()) return v
        val t = pos - i
        return v + (n - v) * t
    }

    private fun autoReset() {
        autoFxX = Float.NaN; autoFxY = Float.NaN; autoMaster = Float.NaN
        InstState.acidCutAuto = Float.NaN; InstState.acidVolAuto = Float.NaN; InstState.drumVolAuto = Float.NaN
        for (t in InstState.synTracks) { t.cutAuto = Float.NaN; t.volAuto = Float.NaN }
        autoPos = -1f
    }

    /** Pro Mischer-Block: Automationswerte an der Song-Position setzen (bzw. XY live aufnehmen). */
    private fun autoTick(w: Long) {
        if (!songMode || !seqPlaying) { if (autoPos >= 0f || !autoFxX.isNaN()) autoReset(); return }
        val bar = seqBar()
        if (bar <= 0L) return
        val frac = ((w - arrBarStart).coerceAtLeast(0L).toDouble() / bar).coerceIn(0.0, 0.9999)
        val pos = (arrBar + frac).toFloat() * AUTO_RES
        autoPos = pos
        if (autoRec && liveTouch) {
            val i = pos.toInt().coerceIn(0, ARR_MAX * AUTO_RES - 1)
            auto[0][i] = fxX
            auto[1][i] = fxY
        }
        autoFxX = autoAt(0, pos)
        autoFxY = autoAt(1, pos)
        InstState.acidCutAuto = autoAt(2, pos)
        InstState.acidVolAuto = autoAt(3, pos)
        InstState.drumVolAuto = autoAt(4, pos)
        // früher 5 + 2k für alle Spuren → KEYS/BASSLINE lasen über das Ende hinaus (Absturz im Song-Modus)
        for (k in 0 until InstState.SYN_TRACKS) { val t = InstState.synTracks[k]; val ln = synAutoLanes(k); t.cutAuto = autoAt(ln[0], pos); t.volAuto = autoAt(ln[1], pos) }
        autoMaster = autoAt(11, pos)
        val mm = autoAt(AUTO_MORPH, pos)
        if (!mm.isNaN()) MixMorph.fromSong(mm)
    }

    private fun autoToJson(): org.json.JSONArray {
        val a = org.json.JSONArray()
        for (l in 0 until AUTO_LANES) {
            if (!autoLaneUsed(l)) { a.put(org.json.JSONObject.NULL); continue }
            a.put(org.json.JSONArray().apply { auto[l].forEach { put(if (it.isNaN()) -1 else Math.round(it * 1000)) } })
        }
        return a
    }

    private fun autoFromJson(a: org.json.JSONArray?) {
        for (l in 0 until AUTO_LANES) autoClearLane(l)
        if (a == null) return
        for (l in 0 until min(AUTO_LANES, a.length())) {
            val r = a.optJSONArray(l) ?: continue
            for (i in 0 until min(ARR_MAX * AUTO_RES, r.length())) { val v = r.optInt(i, -1); auto[l][i] = if (v < 0) Float.NaN else v / 1000f }
        }
    }
    @Volatile private var arrApplyNow = false

    /** Aktueller Song-Takt (0-basiert). */
    fun songBar(): Int = arrBar

    private fun applyArr(bar: Int) {
        if (bar !in 0 until ARR_MAX) return
        val sc = arrScene[bar]
        if (sc in 0 until SCENES && sc != curScene && scenes[sc] != null) switchScene(sc)
        for (r in 0 until min(12, PADS)) loops.get(r)?.muted = !arr[r][bar]
        // Zusatz-Instrumente nur steuern, wenn ihre Spur im Song benutzt wird
        for (k in 0 until ARR_X) if (arrX[k].any { it }) { val v = arrX[k][bar]; if (xOn(k) != v) setXOn(k, v) }
        var switched = false
        for (i in 0 until InstState.INSTS) {
            val v = arrPat[i][bar]
            if (v <= 0) InstState.setInstOn(i, false)
            else {
                if (InstState.curPat[i] != v - 1) { InstState.selectPat(i, v - 1); switched = true }
                InstState.setInstOn(i, true)
            }
        }
        if (switched) dropPatternUndo()
    }

    /** Aktuelle Lage (was gerade läuft) in einen Takt schreiben. */
    fun arrCaptureBar(bar: Int, pads: Int) {
        if (bar !in 0 until ARR_MAX) return
        for (k in 0 until ARR_X) arrX[k][bar] = xOn(k)
        for (r in 0 until min(12, pads)) {
            val l = loops.get(r)
            arr[r][bar] = l != null && !l.muted
        }
        for (i in 0 until InstState.INSTS) arrPat[i][bar] = if (InstState.instOn(i) && InstState.instHasNotes(i)) InstState.curPat[i] + 1 else 0
    }

    /** Song aus den Szenen bauen: jede Szene so lange wie eingestellt, nacheinander. */
    fun arrFillFromScenes(pads: Int) {
        storeCurrentScene()
        arrClear()
        var bar = 0
        for (i in 0 until SCENES) {
            val s = scenes[i] ?: continue
            if (bar >= ARR_MAX) break
            arrScene[bar] = i
            val has = BooleanArray(InstState.INSTS) { i ->
                when (i) {
                    0 -> s.pat.inst.gate.any { it }
                    1 -> s.pat.inst.drums.any { r -> r.any { it > 0 } }
                    else -> if (i - 2 == s.pat.inst.synTrack) s.pat.inst.synGate.any { it } else InstState.synTracks[i - 2].hasNotes()
                }
            }
            for (b in bar until min(ARR_MAX, bar + s.bars)) {
                for (r in 0 until min(12, pads)) arr[r][b] = loops.get(r) != null && !s.mutes[r]
                for (i in 0 until InstState.INSTS) arrPat[i][b] = if (has[i]) InstState.curPat[i] + 1 else 0
            }
            bar += s.bars
        }
        if (bar > 0) songBars = intArrayOf(4, 8, 16, 32, 64).firstOrNull { it >= bar } ?: 64
    }

    fun arrClear() {
        for (row in arr) java.util.Arrays.fill(row, false)
        for (l in 0 until AUTO_LANES) autoClearLane(l)
        for (row in arrPat) java.util.Arrays.fill(row, 0)
        java.util.Arrays.fill(arrScene, -1)
        for (row in arrX) java.util.Arrays.fill(row, false)
        java.util.Arrays.fill(arrSection, -1)
        for (row in arrBreak) java.util.Arrays.fill(row, false)
    }

    fun arrToJson(): org.json.JSONObject {
        val j = org.json.JSONObject()
        j.put("mode", songMode)
        j.put("bars", songBars)
        val a = org.json.JSONArray()
        for (row in arr) a.put(String(CharArray(ARR_MAX) { if (row[it]) '1' else '0' }))
        j.put("rows", a)
        j.put("scenes", org.json.JSONArray().apply { arrScene.forEach { put(it) } })
        j.put("pats", org.json.JSONArray().apply { for (row in arrPat) put(String(CharArray(ARR_MAX) { '0' + row[it] })) })
        j.put("auto", autoToJson())
        j.put("launch", launchToJson())
        j.put("x", org.json.JSONArray().apply { for (row in arrX) put(String(CharArray(ARR_MAX) { if (row[it]) '1' else '0' })) })
        j.put("sections", org.json.JSONArray().apply { arrSection.forEach { put(it) } })
        j.put("breaks", org.json.JSONArray().apply { for (row in arrBreak) put(String(CharArray(ARR_MAX) { if (row[it]) '1' else '0' })) })
        j.put("insts", InstState.INSTS)
        return j
    }

    fun arrFromJson(j: org.json.JSONObject?) {
        arrClear()
        launchFromJson(null)
        songMode = false
        songBars = 16
        if (j == null) return
        // Song-Modus startet nie von selbst (sonst steuert das Arrangement Pads/Instrumente, ohne dass man es merkt)
        songMode = false
        songBars = j.optInt("bars", 16).coerceIn(1, ARR_MAX)
        j.optJSONArray("rows")?.let { a ->
            for (r in 0 until min(ARR_ROWS, a.length())) {
                val str = a.optString(r)
                for (b in 0 until min(ARR_MAX, str.length)) arr[r][b] = str[b] == '1'
            }
        }
        j.optJSONArray("scenes")?.let { a -> for (b in 0 until min(ARR_MAX, a.length())) arrScene[b] = a.optInt(b, -1) }
        autoFromJson(j.optJSONArray("auto"))
        launchFromJson(j.optJSONArray("launch"))
        j.optJSONArray("x")?.let { a -> for (k in 0 until min(ARR_X, a.length())) { val str = a.optString(k); for (b in 0 until min(ARR_MAX, str.length)) arrX[k][b] = str[b] == '1' } }
        j.optJSONArray("sections")?.let { a -> for (b in 0 until min(ARR_MAX, a.length())) arrSection[b] = a.optInt(b, -1) }
        // ältere Songs hatten weniger Instrument-Spuren: Grenzen der Zusatz-Spuren dahinter verschieben
        val oldInsts = j.optInt("insts", 5)
        j.optJSONArray("breaks")?.let { a -> for (k0 in 0 until a.length()) {
            val k = if (k0 >= ARR_INST + oldInsts) k0 + (InstState.INSTS - oldInsts) else k0
            if (k !in arrBreak.indices || (k0 < ARR_INST + oldInsts && k >= ARR_INST + InstState.INSTS)) continue
            val str = a.optString(k0); for (b in 0 until min(ARR_MAX, str.length)) arrBreak[k][b] = str[b] == '1'
        } }
        val pa = j.optJSONArray("pats")
        if (pa != null) {
            for (i in 0 until min(InstState.INSTS, pa.length())) {
                val str = pa.optString(i)
                for (b in 0 until min(ARR_MAX, str.length)) arrPat[i][b] = (str[b] - '0').coerceIn(0, InstState.PATS)
            }
        } else {
            // ältere Songs: ACID/DRUM nur an/aus → Pattern A
            for (b in 0 until ARR_MAX) { arrPat[0][b] = if (arr[12][b]) 1 else 0; arrPat[1][b] = if (arr[13][b]) 1 else 0 }
        }
    }

    // ================================================================ Effekte je Pad (bis zu 3 pro Pad)

    /** Effekt-Kette des Pads an/aus (kleiner FX-Knopf am Pad). */
    val padChainOn = BooleanArray(CHAINS)
    /** Effekt je Platz (-1 = leer). */
    val pfxType = Array(CHAINS) { IntArray(3) { -1 } }
    /** X, Y, MIX, P1, P2 je Platz. */
    val pfxPar = Array(CHAINS) { Array(3) { floatArrayOf(0.5f, 0.5f, 1f, 0.5f, 0.5f) } }
    private val pfxInst = Array(CHAINS) { arrayOfNulls<Fx>(3) }

    fun padChainActive(p: Int): Boolean = p in 0 until CHAINS && padChainOn[p] && pfxType[p].any { it >= 0 }

    fun padFxCount(p: Int): Int = pfxType[p].count { it >= 0 }

    fun setPadFxType(p: Int, slot: Int, type: Int) {
        if (p !in 0 until CHAINS || slot !in 0 until 3) return
        if (type < 0) {
            pfxType[p][slot] = -1
            pfxInst[p][slot] = null
            return
        }
        val t = type.coerceIn(0, Fx.COUNT - 1)
        if (pfxInst[p][slot] == null) pfxInst[p][slot] = Fx(if (sampleRate > 0) sampleRate else 48000)
        pfxPar[p][slot][3] = Fx.P1_DEFAULT[t]
        pfxPar[p][slot][4] = Fx.P2_DEFAULT[t]
        pfxType[p][slot] = t
    }

    fun padFxToJson(): org.json.JSONArray {
        val a = org.json.JSONArray()
        for (p in 0 until CHAINS) {
            val o = org.json.JSONObject()
            o.put("on", padChainOn[p])
            val sl = org.json.JSONArray()
            for (k in 0 until 3) {
                val so = org.json.JSONObject()
                so.put("type", pfxType[p][k])
                so.put("par", org.json.JSONArray().apply { pfxPar[p][k].forEach { put(it.toDouble()) } })
                sl.put(so)
            }
            o.put("slots", sl)
            a.put(o)
        }
        return a
    }

    fun padFxFromJson(a: org.json.JSONArray?) {
        for (p in 0 until CHAINS) {
            padChainOn[p] = false
            for (k in 0 until 3) setPadFxType(p, k, -1)
        }
        if (a == null) return
        for (p in 0 until min(CHAINS, a.length())) {
            val o = a.optJSONObject(p) ?: continue
            padChainOn[p] = o.optBoolean("on", false)
            val sl = o.optJSONArray("slots") ?: continue
            for (k in 0 until min(3, sl.length())) {
                val so = sl.optJSONObject(k) ?: continue
                val t = so.optInt("type", -1)
                setPadFxType(p, k, t)
                so.optJSONArray("par")?.let { pa -> for (i in 0 until min(5, pa.length())) pfxPar[p][k][i] = pa.optDouble(i).toFloat() }
            }
        }
    }

    // ================================================================ Clip-Launch & Warp (Ableton-Live-Prinzip)

    /** Start-Raster für Loops: aus, 1/4, 1/2, 1, 2, 4 Takte. */
    val LAUNCH_Q = floatArrayOf(0f, 0.25f, 0.5f, 1f, 2f, 4f, 8f)
    val LAUNCH_NAMES = arrayOf("SOFORT", "1/4", "1/2", "1 TAKT", "2 TAKTE", "4 TAKTE", "8 TAKTE")

    /** Abspiel-Modus: 0 = Pads spielen zusammen, 1 = Wechseln (ein Loop zur Zeit), 2 = Wechseln je Reihe. */
    @Volatile var playMode = 0
    val PLAY_NAMES = arrayOf("⇉ ZUSAMMEN", "⇄ WECHSELN", "⇄ JE REIHE")

    /** Andere Loops, die beim Start von Pad [p] im Wechsel-Modus aufhören. */
    private fun exclusiveOthers(p: Int): List<Int> {
        if (playMode == 0) return emptyList()
        return (0 until PADS).filter { q ->
            q != p && (playMode == 1 || q / 4 == p / 4) && loops.get(q)?.let { !it.oneShot } == true
        }
    }

    /** Wechsel-Modus: die anderen Loops der Gruppe sofort bzw. zum Zeitpunkt [at] stoppen. */
    private fun stopOthers(p: Int, at: Long) {
        for (q in exclusiveOthers(p)) {
            val o = loops.get(q) ?: continue
            if (at == Long.MIN_VALUE) {
                o.pendAt = Long.MIN_VALUE
                o.muted = true
            } else if (o.pendAt != Long.MIN_VALUE && o.pendOn) {
                o.pendAt = Long.MIN_VALUE      // vorgemerkter Start entfällt
            } else if (!o.muted) {
                o.pendOn = false
                o.pendAt = at
            }
        }
    }
    @Volatile var launchIdx = 3
    /** Tipp auf einen laufenden Loop: true = Overdub einrasten, false = stoppen. */
    @Volatile var tapOverdub = true

    /** Merkt sich das aktuelle Audio als Original fürs Warpen (Tempo = Master-Tempo). */
    private fun setWarpSource(l: Loop) {
        val m = masterLen
        if (l.oneShot || l.slices != null || m <= 0L) return
        l.src = l.data
        l.srcBpm = (sampleRate * 240.0 / m).toFloat()
        l.warpBars = l.data.size.toFloat() / m
    }

    /** -1 nichts vorgemerkt, 1 startet zur nächsten Rastergrenze, 0 stoppt dann. */
    fun queuedState(p: Int): Int {
        val l = loops.get(p) ?: return -1
        if (l.pendAt == Long.MIN_VALUE) return -1
        return if (l.pendOn) 1 else 0
    }

    /** Pad antippen: Loop starten/stoppen – quantisiert auf das Start-Raster. 1 = vorgemerkt, 0 = sofort, -1 = nichts. */
    fun launchToggle(p: Int): Int {
        val l = loops.get(p) ?: return -1
        if (l.oneShot) {
            l.muted = !l.muted
            return 0
        }
        if (l.pendAt != Long.MIN_VALUE) {
            // nochmal tippen = Vormerkung zurücknehmen
            l.pendAt = Long.MIN_VALUE
            return 0
        }
        val turnOn = l.muted
        if (!seqPlaying) {
            if (turnOn) {
                stopOthers(p, Long.MIN_VALUE)
                l.muted = false
                transportPlay(false)
                val c = cueOf(l)
                if (c > 0) { l.start -= c; l.fade = 0f }
            } else {
                l.muted = true
            }
            return 0
        }
        // DJ-Clips: ohne Start-Raster trotzdem auf den nächsten Schlag – und immer ab dem Startpunkt
        val q = if (padSyncStart[p] && turnOn && LAUNCH_Q[launchIdx] <= 0f) 0.25f else LAUNCH_Q[launchIdx]
        val m = masterLen
        if (q <= 0f || m <= 0L) {
            if (turnOn) stopOthers(p, Long.MIN_VALUE)
            // Original-Tempo-Loops starten beim Antippen von vorne
            if (turnOn && (l.free || cueOf(l) > 0L)) { l.start = written - cueOf(l); l.fade = 0f }
            l.muted = !turnOn
            return 0
        }
        val unit = max(1L, (m * q).toLong())
        val heard = heardNow()
        val ms = masterStart
        var at = ms - Math.floorDiv(-(heard - ms), unit) * unit
        if (at < written + 64) at += unit
        l.pendOn = turnOn
        l.pendAt = at
        // Wechsel-Modus: der bisher laufende Loop hört genau dann auf, wenn der neue einsetzt
        if (turnOn) stopOthers(p, at)
        return 1
    }

    fun setPadGain(p: Int, g: Float) {
        loops.get(p)?.gain = g.coerceIn(0f, 1.5f)
    }

    fun padGain(p: Int): Float = loops.get(p)?.gain ?: 1f
    /** Ausgabe-Frame, an dem Position 0 des Loops erklingt (für den Export im Takt). */
    fun loopStart(p: Int): Long = loops.get(p)?.start ?: 0L
    fun padMuted(p: Int): Boolean = loops.get(p)?.muted ?: false

    /** Bricht eine laufende Aufnahme/Overdub ab (Wischgeste) und stellt den Loop wieder her. */
    fun abortTake(p: Int) {
        val t = takes.get(p) ?: return
        // ein beendeter (eingerasteter) Overdub wird nur noch fertig geschrieben – nicht verwerfen
        if (t.released && t.latched) return
        if (!takes.compareAndSet(p, t, null)) return
        val b = t.before
        val l = loops.get(p)
        if (t.overdub && b != null && l != null && b.size == l.data.size) System.arraycopy(b, 0, l.data, 0, b.size)
    }

    fun isLatched(p: Int): Boolean = takes.get(p)?.let { it.latched && !it.released } ?: false

    /**
     * Datei-Clip laden (Ableton-Stil): Tempo/Länge erkannt, auf das Master-Tempo gewarpt.
     * Der Clip wartet (bereit), bis man das Pad antippt. Liefert eine Beschreibung.
     */
    /** Pads, die beim Antippen immer vom Startpunkt im Takt starten (DJ-Clips). */
    val padSyncStart = BooleanArray(PADS)

    /** Auto-Beatmatch beim Laden von Dateien (aus = Original-Tempo). */
    @Volatile var autoBeatmatch = true

    /** Datei ohne Beatmatch laden: Original-Tempo und -Länge, läuft frei (nicht im Raster). */
    fun importFree(p: Int, src: FloatArray): String {
        padSyncStart[p] = false
        if (src.size < 64) return "Leere Datei"
        if (padOneShot[p]) {
            importLoop(p, src)
            return "⚡ One Shot"
        }
        pushPadUndo("Laden Pad ${p + 1}", p)
        val data = src.copyOf()
        val fade = min(data.size / 4, sampleRate * FADE_MS / 1000)
        for (i in 0 until fade) {
            val g = i.toFloat() / fade
            data[i] *= g
            data[data.size - 1 - i] *= g
        }
        val loop = Loop(data)
        loop.free = true
        loop.start = written
        loop.muted = true
        takes.set(p, null)
        padSemi[p] = 0
        loops.set(p, loop)
        return String.format(java.util.Locale.GERMANY, "Original-Tempo · %.1f s (nicht synchronisiert)", data.size.toFloat() / sampleRate)
    }

    fun isFree(p: Int): Boolean = loops.get(p)?.free ?: false

    fun isSliced(p: Int): Boolean = loops.get(p)?.slices != null

    private var peakMaxData: FloatArray? = null
    private var peakMaxVal = 0f

    /** Höchster Ausschlag eines Pads (für gleichbleibenden Maßstab der gezoomten Wellenform). */
    fun padPeakMax(p: Int): Float {
        val d = loops.get(p)?.data ?: return 0f
        if (d !== peakMaxData) {
            var m = 0f
            for (v in d) { val a = abs(v); if (a > m) m = a }
            peakMaxVal = m
            peakMaxData = d
        }
        return peakMaxVal
    }

    /** Ursprüngliches (ungedehntes) Audio eines gebeatmatchten Pads, falls vorhanden. */
    fun padSource(p: Int): FloatArray? = loops.get(p)?.let { l -> if (l.oneShot) null else (l.src ?: l.data)?.copyOf() }

    fun importClip(p: Int, src: FloatArray, info: Warp.Info, preIn: FloatArray? = null): String {
        padSyncStart[p] = false
        if (src.isEmpty()) return "Leere Datei"
        if (padOneShot[p]) {
            importLoop(p, src)
            return "⚡ One Shot"
        }
        pushPadUndo("Laden Pad ${p + 1}", p)
        var bpmNote = ""
        if (masterLen <= 0L && seqPlaying) {
            // Instrumente/Sequenzer laufen schon: deren Raster bleibt (Tempo und Eins) – der Song wird darauf gewarpt
            masterLen = seqBar()
            masterStart = seqOrigin
            val cur = currentBpm()
            if (abs(cur - info.bpm) > 0.05f) bpmNote = String.format(java.util.Locale.GERMANY, " → gewarpt auf %.0f BPM", cur)
        } else if (masterLen <= 0L) {
            // erster Loop: sein Tempo wird das Master-Tempo
            masterLen = (sampleRate * 240.0 / info.bpm).toLong()
            masterStart = written
        } else {
            val cur = currentBpm()
            if (abs(cur - info.bpm) > 0.05f) bpmNote = String.format(java.util.Locale.GERMANY, " → gewarpt auf %.0f BPM", cur)
        }
        val m = masterLen
        val target = max(64L, (info.bars * m).toLong()).toInt()
        // Song-Ausschnitt: ab dem ersten Schlag genau [bars] Takte im erkannten Tempo – danach exakt aufs Master-Tempo dehnen
        // (als Ausschnitt ohne Kopie – spart bei Songs den doppelten Speicher)
        val body: PcmSource = if (info.cut) {
            // Schnitt genau vor den Anfang der ersten Kick (die Analyse rastet nur auf ~5 ms) – sonst fehlt ihr Anschlag
            val o0 = info.offset.coerceIn(0, max(0, src.size - 2))
            val o = if (o0 > 0) max(0, Warp.onsetStart(src, o0, sampleRate) - sampleRate / 3000) else 0
            val want = (info.bars * 240.0 / info.bpm * sampleRate).toLong().toInt()
            val e = min(src.size, o + max(2, want))
            ArraySource(src, o, max(e - o, want).coerceAtLeast(1))
        } else ArraySource(src)
        // Audio vor dem Schnitt: das Loop-Ende blendet hinein (kein Knacks, keine Lücke auf der Eins)
        val bodyStart = if (info.cut) (info.offset.coerceIn(0, max(0, src.size - 2)).let { if (it > 0) max(0, Warp.onsetStart(src, it, sampleRate) - sampleRate / 3000) else 0 }) else 0
        val pre = preIn ?: if (info.cut && bodyStart > 0) src.copyOfRange(max(0, bodyStart - sampleRate / 20), bodyStart) else null
        // BEATS-Warp: jeder Schlag landet exakt auf seinem 1/16-Platz (vorher WSOLA: bis zu ~20 ms daneben = Holpern)
        padLoadText[p] = "ins Raster"
        LoadProgress.stage(0.7f, 1f)
        val data = Warp.stretchBeatsLong(body, target, sampleRate, info.bars, pre)
        seamFix(data)
        val loop = Loop(data)
        // Original fürs spätere Neu-Dehnen: bei Songs auf den Handy-Speicher (16 Bit), nicht in den Arbeitsspeicher
        loop.srcRef = when {
            body !is ArraySource -> body
            body.size > SPILL_MIN -> spill(body)
            body.whole -> body
            else -> ArraySource(body.copy(0, body.size))
        }
        loop.srcPre = pre
        loop.srcBpm = info.bpm
        loop.warpBars = info.bars
        loop.start = masterStart
        loop.muted = true
        takes.set(p, null)
        padSemi[p] = 0
        loops.set(p, loop)
        val barsTxt = if (info.bars >= 1f && info.bars == info.bars.toInt().toFloat()) "${info.bars.toInt()} Takt" + (if (info.bars > 1f) "e" else "") else "${info.bars} Takt"
        return String.format(java.util.Locale.GERMANY, "%s · %.1f BPM (%s)%s", barsTxt, info.bpm, info.source, bpmNote)
    }

    @Volatile private var warpGen = 0

    /** Nach einem Tempowechsel alle Loops neu dehnen (im Hintergrund, Tonhöhe bleibt). */
    private val rewarpLock = Any()

    private fun scheduleRewarp() {
        val gen = ++warpGen
        Thread {
            try { Thread.sleep(180) } catch (ignored: InterruptedException) {}
            if (gen != warpGen) return@Thread
            // immer nur EIN Dehn-Auftrag gleichzeitig (lange Songs brauchen viel Speicher)
            synchronized(rewarpLock) {
                try { rewarpAll(gen) } catch (ignored: Warp.Cancelled) {
                } catch (e: OutOfMemoryError) {
                    System.gc()
                    onWarn?.invoke("Zu wenig Speicher, um den Song im neuen Tempo zu dehnen – er läuft im alten Tempo weiter. Tipp: kürzeren Ausschnitt laden oder andere Pads leeren.")
                } catch (ignored: Throwable) {}
            }
        }.also { it.priority = Thread.MIN_PRIORITY + 1 }.start()
    }

    private fun rewarpAll(gen: Int) {
        run {
            for (p in 0 until PADS) {
                if (gen != warpGen) return
                val l = loops.get(p) ?: continue
                val src = l.srcRef ?: continue
                if (l.oneShot || l.slices != null || l.warpBars <= 0f) continue
                if (takes.get(p) != null) continue
                val m = masterLen
                if (m <= 0L) return
                val target = max(64L, (l.warpBars * m).toLong()).toInt()
                if (target == l.data.size) continue
                val data = Warp.stretchBeatsLong(src, target, sampleRate, l.warpBars, l.srcPre) { gen != warpGen }
                seamFix(data)
                if (gen != warpGen) return
                val nl = cloneLoop(l, data)
                nl.muted = l.muted
                nl.pendAt = l.pendAt
                nl.pendOn = l.pendOn
                // im Raster weiterlaufen: gleicher Takt innerhalb des Loops
                val heard = heardNow()
                val ms = masterStart
                val oldLen = l.data.size.toLong()
                val f = Math.floorMod(heard - l.start, oldLen).toDouble() / oldLen
                val nb = l.warpBars
                val barIdx = if (nb >= 1f) (f * nb).toInt().coerceIn(0, max(0, nb.toInt() - 1)) else 0
                val curBar = ms + Math.floorDiv(heard - ms, m) * m
                nl.start = curBar - barIdx * m
                if (!loops.compareAndSet(p, l, nl)) continue
            }
        }
    }
}

/** Schritte der Instrumente (ACID/DRUM) als Kopie – für Undo und Szenen. */
class InstSnap(
    val semi: IntArray, val gate: BooleanArray, val acc: BooleanArray, val slide: BooleanArray, val drums: Array<IntArray>,
    val tie: BooleanArray = BooleanArray(InstState.MAX), val acidLen: Int = 16, val drumLen: Int = 16,
    val acidVel: FloatArray = FloatArray(InstState.MAX) { 1f }, val drumVel: Array<FloatArray> = Array(InstState.DV) { FloatArray(InstState.MAX) { 1f } },
    val synSemi: IntArray = IntArray(InstState.MAX), val synGate: BooleanArray = BooleanArray(InstState.MAX),
    val synTie: BooleanArray = BooleanArray(InstState.MAX), val synVel: FloatArray = FloatArray(InstState.MAX) { 1f }, val synLen: Int = 16,
    /** Synth-Spur, zu der die syn*-Daten gehören. */
    val synTrack: Int = 0,
    val synChd: IntArray = IntArray(InstState.MAX)
) {
    fun restore() {
        val st = InstState
        java.util.Arrays.fill(st.acidTie, false)
        java.util.Arrays.fill(st.acidGate, false)
        java.util.Arrays.fill(st.acidAcc, false)
        java.util.Arrays.fill(st.acidSlide, false)
        for (r in st.drumSteps) java.util.Arrays.fill(r, 0)
        System.arraycopy(tie, 0, st.acidTie, 0, min(tie.size, st.acidTie.size))
        System.arraycopy(acidVel, 0, st.acidVel, 0, min(acidVel.size, st.acidVel.size))
        for (v in 0 until min(drumVel.size, InstState.DV)) System.arraycopy(drumVel[v], 0, st.drumVel[v], 0, min(drumVel[v].size, InstState.MAX))
        st.acidLen = acidLen.coerceIn(16, InstState.MAX)
        st.drumLen = drumLen.coerceIn(16, InstState.MAX)
        System.arraycopy(semi, 0, st.acidSemi, 0, min(semi.size, st.acidSemi.size))
        System.arraycopy(gate, 0, st.acidGate, 0, min(gate.size, st.acidGate.size))
        System.arraycopy(acc, 0, st.acidAcc, 0, min(acc.size, st.acidAcc.size))
        System.arraycopy(slide, 0, st.acidSlide, 0, min(slide.size, st.acidSlide.size))
        for (v in 0 until min(drums.size, InstState.DV)) System.arraycopy(drums[v], 0, st.drumSteps[v], 0, min(drums[v].size, InstState.MAX))
        val t = st.synTracks[synTrack.coerceIn(0, InstState.SYN_TRACKS - 1)]
        System.arraycopy(synSemi, 0, t.semi, 0, min(synSemi.size, InstState.MAX))
        System.arraycopy(synGate, 0, t.gate, 0, min(synGate.size, InstState.MAX))
        System.arraycopy(synTie, 0, t.tie, 0, min(synTie.size, InstState.MAX))
        System.arraycopy(synVel, 0, t.vel, 0, min(synVel.size, InstState.MAX))
        System.arraycopy(synChd, 0, t.chd, 0, min(synChd.size, InstState.MAX))
        t.len = synLen.coerceIn(16, InstState.MAX)
    }

    fun copy() = InstSnap(semi.copyOf(), gate.copyOf(), acc.copyOf(), slide.copyOf(), Array(drums.size) { drums[it].copyOf() }, tie.copyOf(), acidLen, drumLen, acidVel.copyOf(), Array(drumVel.size) { drumVel[it].copyOf() },
        synSemi.copyOf(), synGate.copyOf(), synTie.copyOf(), synVel.copyOf(), synLen, synTrack, synChd.copyOf())

    fun toJson(): org.json.JSONObject {
        val j = org.json.JSONObject()
        j.put("semi", org.json.JSONArray().apply { semi.forEach { put(it) } })
        j.put("gate", org.json.JSONArray().apply { gate.forEach { put(it) } })
        j.put("acc", org.json.JSONArray().apply { acc.forEach { put(it) } })
        j.put("slide", org.json.JSONArray().apply { slide.forEach { put(it) } })
        j.put("drums", org.json.JSONArray().apply { drums.forEach { r -> put(org.json.JSONArray().apply { r.forEach { put(it) } }) } })
        j.put("tie", org.json.JSONArray().apply { tie.forEach { put(it) } })
        j.put("acidLen", acidLen)
        j.put("drumLen", drumLen)
        j.put("synSemi", org.json.JSONArray().apply { synSemi.forEach { put(it) } })
        j.put("synGate", org.json.JSONArray().apply { synGate.forEach { put(it) } })
        j.put("synTie", org.json.JSONArray().apply { synTie.forEach { put(it) } })
        j.put("synVel", org.json.JSONArray().apply { synVel.forEach { put(it.toDouble()) } })
        j.put("synLen", synLen)
        j.put("synTrack", synTrack)
        j.put("synChd", org.json.JSONArray().apply { synChd.forEach { put(it) } })
        return j
    }

    companion object {
        fun capture(): InstSnap {
            val st = InstState
            return InstSnap(
                st.acidSemi.copyOf(), st.acidGate.copyOf(), st.acidAcc.copyOf(), st.acidSlide.copyOf(),
                Array(InstState.DV) { st.drumSteps[it].copyOf() }, st.acidTie.copyOf(), st.acidLen, st.drumLen,
                st.acidVel.copyOf(), Array(InstState.DV) { st.drumVel[it].copyOf() },
                st.synSemi.copyOf(), st.synGate.copyOf(), st.synTie.copyOf(), st.synVel.copyOf(), st.synLen, st.synCur, st.synChd.copyOf()
            )
        }

        fun fromJson(j: org.json.JSONObject): InstSnap {
            val n = InstState.MAX
            fun ia(k: String) = IntArray(n).also { a -> j.optJSONArray(k)?.let { for (i in 0 until min(n, it.length())) a[i] = it.optInt(i) } }
            fun ba(k: String) = BooleanArray(n).also { a -> j.optJSONArray(k)?.let { for (i in 0 until min(n, it.length())) a[i] = it.optBoolean(i) } }
            val dr = Array(InstState.DV) { IntArray(n) }
            j.optJSONArray("drums")?.let { d ->
                for (v in 0 until min(InstState.DV, d.length())) d.optJSONArray(v)?.let { r -> for (i in 0 until min(n, r.length())) dr[v][i] = r.optInt(i) }
            }
            val sv = FloatArray(n) { 1f }.also { a -> j.optJSONArray("synVel")?.let { for (i in 0 until min(n, it.length())) a[i] = it.optDouble(i, 1.0).toFloat() } }
            return InstSnap(ia("semi"), ba("gate"), ba("acc"), ba("slide"), dr, ba("tie"), j.optInt("acidLen", 16), j.optInt("drumLen", 16),
                synSemi = ia("synSemi"), synGate = ba("synGate"), synTie = ba("synTie"), synVel = sv, synLen = j.optInt("synLen", 16), synTrack = j.optInt("synTrack", 0), synChd = ia("synChd"))
        }
    }
}

/** Ein komplettes Pattern: Sequenzer-Schritte, Matrix-Noten, Matrix-Längen und Instrument-Schritte. */
class PatternSnap(val seq: Array<FloatArray>, val notes: Array<List<FloatArray>>, val rollBars: IntArray, val inst: InstSnap) {
    fun copy() = PatternSnap(
        Array(seq.size) { seq[it].copyOf() }, Array(notes.size) { p -> notes[p].map { it.copyOf() } },
        rollBars.copyOf(), inst.copy()
    )

    fun toJson(): org.json.JSONObject {
        val j = org.json.JSONObject()
        j.put("seq", org.json.JSONArray().apply { seq.forEach { r -> put(org.json.JSONArray().apply { r.forEach { put(it.toDouble()) } }) } })
        j.put("notes", org.json.JSONArray().apply {
            notes.forEach { list -> put(org.json.JSONArray().apply { list.forEach { ev -> put(org.json.JSONArray().apply { ev.forEach { put(it.toDouble()) } }) } }) }
        })
        j.put("rollBars", org.json.JSONArray().apply { rollBars.forEach { put(it) } })
        j.put("inst", inst.toJson())
        return j
    }

    companion object {
        fun fromJson(j: org.json.JSONObject): PatternSnap {
            val pads = Engine.PADS
            val seq = Array(pads) { FloatArray(Engine.STEPS) }
            j.optJSONArray("seq")?.let { a ->
                for (p in 0 until min(pads, a.length())) a.optJSONArray(p)?.let { r -> for (k in 0 until min(Engine.STEPS, r.length())) seq[p][k] = r.optDouble(k).toFloat() }
            }
            val notes = Array<List<FloatArray>>(pads) { emptyList() }
            j.optJSONArray("notes")?.let { a ->
                for (p in 0 until min(pads, a.length())) {
                    val l = a.optJSONArray(p) ?: continue
                    notes[p] = (0 until l.length()).mapNotNull { q -> l.optJSONArray(q)?.let { e -> FloatArray(e.length()) { e.optDouble(it).toFloat() } } }
                }
            }
            val rb = IntArray(pads) { 1 }
            j.optJSONArray("rollBars")?.let { a -> for (p in 0 until min(pads, a.length())) rb[p] = a.optInt(p, 1) }
            val inst = j.optJSONObject("inst")?.let { InstSnap.fromJson(it) } ?: InstSnap.capture()
            return PatternSnap(seq, notes, rb, inst)
        }
    }
}

/** Eine Szene: Pattern + welche Pads stumm sind + Länge in Takten (für die Kette). */
class Scene(val pat: PatternSnap, val mutes: BooleanArray, @Volatile var bars: Int = 4) {
    fun copy() = Scene(pat.copy(), mutes.copyOf(), bars)

    fun toJson(): org.json.JSONObject {
        val j = pat.toJson()
        j.put("mutes", org.json.JSONArray().apply { mutes.forEach { put(it) } })
        j.put("bars", bars)
        return j
    }

    companion object {
        fun fromJson(j: org.json.JSONObject): Scene {
            val m = BooleanArray(Engine.PADS)
            j.optJSONArray("mutes")?.let { a -> for (p in 0 until min(Engine.PADS, a.length())) m[p] = a.optBoolean(p) }
            return Scene(PatternSnap.fromJson(j), m, j.optInt("bars", 4))
        }
    }
}
