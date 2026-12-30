package dev.openstream.app.deck

import dev.openstream.app.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeckTest {
    private fun labels(scale: DialScale) = scale.ticks.filter { it.major }.map { it.label }

    @Test fun nearestPicksTheCloserTickAndStopsAtTheEnds() {
        val scale = DialScale(listOf(DialTick("a", 0f), DialTick("b", 10f), DialTick("c", 14f)))
        assertEquals(listOf(0, 0, 1, 1, 2, 2), listOf(-50f, 4f, 6f, 11f, 13f, 99f).map(scale::nearest))
    }

    @Test fun zoomMarksEveryDoublingAndReachesBothEnds() {
        val ultrawide = DialScales.zoom(0.5f, 8f)
        assertEquals(listOf("0.5×", "1×", "2×", "4×", "8×"), labels(ultrawide.dial))
        assertEquals(0.5f, ultrawide.values.first(), 0.001f)
        assertEquals(8f, ultrawide.values.last(), 0.001f)

        val odd = DialScales.zoom(0.6f, 10f)
        assertEquals(0.6f, odd.values.first(), 0.001f)
        assertEquals(10f, odd.values.last(), 0.001f)
        assertEquals("0.6×", labels(odd.dial).first())
        assertTrue(odd.values.zipWithNext().all { (a, b) -> a < b })
    }

    @Test fun zoomSurvivesCamerasWithoutZoom() {
        assertEquals(listOf(1f), DialScales.zoom(1f, 1f).values)
        assertEquals(listOf(1f), DialScales.zoom(Float.NaN, 0f).values)
    }

    @Test fun exposureCountsCameraStepsFromZero() {
        val ev = DialScales.exposure(-12, 12, 1 / 6f)
        assertEquals(0, ev.values[ev.dial.origin])
        assertEquals("0.0", ev.dial.ticks[ev.dial.origin].value)
        assertEquals(listOf("−2.0", "−1.0", "0.0", "+1.0", "+2.0"), labels(ev.dial))
        assertEquals(1, DialScales.exposure(0, 0, 0f).values.size)
    }

    @Test fun focusStaysWithinTheLens() {
        val focus = DialScales.focus(8f, lock = true)
        val distances = focus.values.filterIsInstance<DialScales.Focus.At>().map { it.diopters }
        assertEquals(listOf(DialScales.Focus.Auto, DialScales.Focus.Lock), focus.values.take(2))
        assertEquals(0f, distances.first(), 0f)
        assertEquals(8f, distances.last(), 0f)
        assertEquals(distances.sorted().distinct(), distances)
        assertEquals("∞", focus.dial.ticks[2].value)
        // A fixed-focus camera only has automatic.
        assertEquals(1, DialScales.focus(0f, lock = false).values.size)
    }

    @Test fun manualExposureOnlyOffersWhatTheSensorAccepts() {
        val iso = DialScales.iso(100, 1600)
        assertNull(iso.values.first())
        assertEquals(100, iso.values[1])
        assertEquals(1600, iso.values.last())
        assertEquals(listOf("Auto", "100", "200", "400", "800", "1600"), labels(iso.dial))

        val shutter = DialScales.shutter(1_000_000L, 33_333_333L)
        assertEquals(listOf("Auto", "1/30", "1/50", "1/60", "1/100", "1/120", "1/250", "1/500", "1/1000"), labels(shutter.dial))
        assertEquals(1, DialScales.iso(0, -1).values.size)
        assertEquals(1, DialScales.shutter(1L, 0L).values.size)
    }

    @Test fun theSessionDecidesThePageAndSheetsSitOnTop() {
        fun page(
            lost: Boolean = false, connected: Boolean = false, connecting: Boolean = false,
            mic: Boolean = false, computer: Boolean = false, sheet: DeckSheet = DeckSheet.None,
        ) = deckPage(lost, connected, connecting, mic, computer, sheet)

        assertEquals(DeckPage.Empty, page())
        assertEquals(DeckPage.Ready, page(computer = true))
        // OBS can start the connection before this phone has discovered it.
        assertEquals(DeckPage.Ready, page(connecting = true))
        assertEquals(DeckPage.Live, page(connected = true))
        assertEquals(DeckPage.Live, page(computer = true, sheet = DeckSheet.Adjust))
        assertEquals(DeckPage.Mic, page(connected = true, mic = true))
        assertEquals(DeckPage.Tools, page(sheet = DeckSheet.Tools))
        assertEquals(DeckPage.View, page(connected = true, sheet = DeckSheet.View))
        assertEquals(DeckPage.Sound, page(connected = true, mic = true, sheet = DeckSheet.Sound))
        assertEquals(DeckPage.Lost, page(lost = true, mic = true, sheet = DeckSheet.Tools))
    }

    @Test fun onlyPagesWithTheBarCanEndTheStream() {
        assertFalse(DeckPage.Lost.bar)
        assertTrue(listOf(DeckPage.Empty, DeckPage.Live, DeckPage.Tools, DeckPage.View, DeckPage.Sound, DeckPage.Mic).all { it.bar })
    }

    @Test fun levelsReadAsWholeDecibels() {
        assertEquals("−18 dB", ControlDeck.levelText(-17.8))
        assertEquals("0 dB", ControlDeck.levelText(-0.2))
        assertEquals("−∞ dB", ControlDeck.levelText(null))
        assertEquals("−∞ dB", ControlDeck.levelText(-96.0))
    }

    @Test fun hiddenDialNeverRunsAmbientFrames() {
        assertFalse(DialView.shouldRunAmbient(shown = false, motion = true, scanning = true, nowMs = 500, burstStartMs = 400, hasLoud = true, lastHeardMs = 450))
        assertFalse(DialView.shouldRunAmbient(shown = true, motion = false, scanning = true, nowMs = 500, burstStartMs = 400, hasLoud = true, lastHeardMs = 450))
        assertTrue(DialView.shouldRunAmbient(shown = true, motion = true, scanning = true, nowMs = 500, burstStartMs = 0, hasLoud = false, lastHeardMs = 0))
        assertTrue(DialView.shouldRunAmbient(shown = true, motion = true, scanning = false, nowMs = 500, burstStartMs = 200, hasLoud = false, lastHeardMs = 0))
        assertFalse(DialView.shouldRunAmbient(shown = true, motion = true, scanning = false, nowMs = 1_500, burstStartMs = 200, hasLoud = false, lastHeardMs = 0))
        assertTrue(DialView.shouldRunAmbient(shown = true, motion = true, scanning = false, nowMs = 1_000, burstStartMs = 0, hasLoud = true, lastHeardMs = 500))
        assertFalse(DialView.shouldRunAmbient(shown = true, motion = true, scanning = false, nowMs = 2_000, burstStartMs = 0, hasLoud = true, lastHeardMs = 500))
    }

    @Test fun silentWaveSkipsAnimationOnlyOnceBarsClear() {
        assertTrue(WaveView.isIdleSilence(floatArrayOf(0f, 0f, 0f), 0f))
        assertFalse(WaveView.isIdleSilence(floatArrayOf(0f, 0f, 0f), 0.25f))
        assertFalse(WaveView.isIdleSilence(floatArrayOf(0.1f, 0f, 0f), 0f))
    }

    @Test fun liveClockWidthTemplatesCoverEachFormatLength() {
        assertEquals("88:88", MainActivity.clockWidthTemplate(5))
        assertEquals("8:88:88", MainActivity.clockWidthTemplate(7))
        assertEquals("88:88:88", MainActivity.clockWidthTemplate(8))
    }
}
