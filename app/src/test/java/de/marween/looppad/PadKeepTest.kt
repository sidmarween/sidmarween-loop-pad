package de.marween.looppad

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Bleiben geladene Dateien auf ihren Pads, wenn Instrumente geladen/geöffnet/gestartet werden? */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PadKeepTest {
    private val ctx: android.content.Context get() = org.robolectric.RuntimeEnvironment.getApplication()
    private val log = ArrayList<String>()
    private val W = 1080; private val H = 2340

    private fun draw(v: View) {
        v.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, W, H)
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        try { v.draw(Canvas(bmp)) } catch (t: Throwable) { log.add("Zeichenfehler: $t") }
    }

    private fun state() = (0 until 6).joinToString(" ") { p -> "P${p + 1}:" + (if (Engine.hasLoop(p)) "Datei" else "-") + (if (Engine.padInst[p] >= 0) "/I${Engine.padInst[p]}" else "") }

    private fun step(pv: PadView, name: String, act: () -> Unit) {
        try { act() } catch (t: Throwable) { log.add("[$name] Fehler: $t") }
        repeat(3) { draw(pv) }
        val ok = (0 until 3).all { Engine.hasLoop(it) }
        log.add((if (ok) "ok   " else "VERLUST ") + name + " → " + state())
    }

    @Test
    fun filesStayOnPads() {
        val pv = PadView(ctx)
        draw(pv)
        val rate = Engine.sampleRate
        for (p in 0 until 3) {
            val d = FloatArray(rate * 2) { (Math.sin(it * 0.05 * (p + 1)) * 0.3).toFloat() }
            Engine.importLoop(p, d)
        }
        log.add("Start → " + state())
        step(pv, "Zeichnen") {}
        step(pv, "303-Vorlage") { InstPresets.applyAcid(InstPresets.ACIDS[0]) }
        step(pv, "909-Vorlage") { InstPresets.applyDrum(InstPresets.DRUMS[0]) }
        step(pv, "Synth-Vorlage") { InstPresets.applySynth(InstPresets.SYNTHS[0]) }
        step(pv, "M1-Vorlage") { InstPresets.applySynth(InstPresets.SYNTHS.first { it.genre == "M1 (90er)" }) }
        step(pv, "Groove-Generator") { GrooveGen.generate(0, 7) }
        step(pv, "Ladder-Vorlage") { Ladder.applyPreset(0) }
        for (code in 0..19) step(pv, "Instrument $code an") { Engine.setInstCodeOn(code, true) }
        step(pv, "303 öffnen") { pv.openInstEditor(1) }
        step(pv, "909 öffnen") { pv.openInstEditor(2) }
        step(pv, "Synth öffnen") { pv.openSynthEditor() }
        for (k in 0..5) step(pv, "Perf $k öffnen") { pv.openPerf(k) }
        step(pv, "Atmos öffnen") { pv.openAtmos() }
        step(pv, "Architect öffnen") { pv.openArchitect() }
        step(pv, "Orbits öffnen") { pv.openOrbits() }
        step(pv, "BassLab öffnen") { pv.openBassLab(0) }
        step(pv, "Vibe öffnen") { pv.openVibe() }
        step(pv, "Euklid öffnen") { pv.openEuclid() }
        step(pv, "Vocal-Chop Demo") { VocalChop.loadDemo(0) }
        step(pv, "Sequenzer Start") { Engine.seqPlay() }
        step(pv, "Sequenzer Stop") { Engine.seqStop() }
        // Was würde ↶ jetzt rückgängig machen?
        step(pv, "↶ einmal") { log.add("   ↶ nimmt zurück: " + Engine.undo()) }
        fail("PAD-PROTOKOLL\n" + log.joinToString("\n"))
    }
}
