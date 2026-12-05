package dev.openstream.studio

import org.junit.Assert.*
import org.junit.Test

class StudioPolicyTest {
    @Test fun starterLayoutsIdentifySourcesAndCoverTheSplitCanvas() {
        assertEquals(listOf(SourceId.Back, SourceId.Front), starterScene(Scene.Pip).map { it.id })
        val split = starterScene(Scene.Split)
        assertEquals(split[0].rect.x + split[0].rect.w, split[1].rect.x, 0f)
        assertEquals(1f, split.sumOf { it.rect.w.toDouble() }.toFloat(), 0f)
        assertEquals(SourceId.Slate, starterScene(Scene.Pause).single().id)
    }

    @Test fun dragAndResizeClampAndSnapWithoutChangingTheSourceSizeOnDrag() {
        val rect = SourceRect(.6f, .6f, .25f, .25f)
        assertEquals(SourceRect(0f, .75f, .25f, .25f), rect.place(-1f, 1f))
        assertEquals(.04f, rect.place(.047f, .5f).x, 0f)
        assertEquals(.71f, rect.place(.702f, .5f).x, .00001f)
        assertEquals(SourceRect(0f, .88f, 1f, .12f), rect.place(.5f, 1f, 2f, .01f))
        assertTrue(rect.contains(.7f, .7f))
        assertFalse(rect.contains(.5f, .7f))
    }

    @Test fun moveMatchesSourceIdentityAndInterpolatesEveryProperty() {
        val from = Source(SourceId.Back)
        val to = Source(SourceId.Back, SourceRect(.5f, .2f, .5f, .8f),
            SourceRect(.2f, .1f, .8f, .9f), .05f, .5f)
        val start = listOf(from)
        val finish = listOf(to, Source(SourceId.Front))
        val eased = easeOut(.25f)
        assertTrue(eased > .25f && eased < 1f)
        assertEquals(0f, easeOut(-1f), 0f)
        assertEquals(1f, easeOut(2f), 0f)
        assertTrue(easeOut(.2f) < easeOut(.3f))
        val mid = smoothMove(start, finish, .25f)
        assertEquals(.5f * eased, mid[0].rect.x, .00001f)
        assertEquals(1 - .5f * eased, mid[0].rect.w, .00001f)
        assertEquals(.2f * eased, mid[0].crop.x, .00001f)
        assertEquals(.05f * eased, mid[0].radius, .00001f)
        assertEquals(1 - .5f * eased, mid[0].alpha, .00001f)
        assertEquals(eased, mid[1].alpha, .00001f)
        assertEquals(0f, smoothMove(finish, start, 1f).first { it.id == SourceId.Front }.alpha, 0f)
    }

    @Test fun stingerCutsOnceAndCompletesAtConfiguredDuration() {
        val timeline = StingerTiming.parse(1_200, "37.5%")
        assertEquals(StingerTiming(1_200, 450), timeline)
        assertEquals(StingerPhase.BeforeCut, timeline.at(449))
        assertEquals(StingerPhase.AfterCut, timeline.at(450))
        assertEquals(StingerPhase.AfterCut, timeline.at(1_199))
        assertEquals(StingerPhase.Complete, timeline.at(1_200))
        assertEquals(StingerPhase.Complete, timeline.at(9_000))
        assertEquals(StingerPhase.AfterCut, StingerTiming.parse(1000, "0").at(0))
        assertEquals(StingerPhase.BeforeCut, StingerTiming.parse(1000, "100%").at(999))
        assertThrows(IllegalArgumentException::class.java) { StingerTiming.parse(1000, "110%") }
    }

    @Test fun pairMustBelongToAnAdvertisedConcurrentGroup() {
        val groups = setOf(setOf("0", "2"), setOf("3", "1"))
        assertEquals(CameraPair("3", "1"), concurrentPair(groups, listOf("0", "3"), listOf("1")))
        assertNull(concurrentPair(groups, listOf("0"), listOf("1")))
        assertNull(concurrentPair(emptySet(), listOf("0"), listOf("1")))
        assertNull(concurrentPair(groups, listOf("0"), listOf("0")))
    }

    @Test fun thermalPolicyWarnsBeforeDroppingTheSecondaryAndStepsDownFramePacing() {
        assertEquals(ThermalPolicy(480, 30, false), ThermalPolicy.at(0))
        assertEquals(ThermalPolicy(480, 30, true), ThermalPolicy.at(2))
        assertEquals(ThermalPolicy(null, 24, true), ThermalPolicy.at(3))
        assertEquals(ThermalPolicy(null, 15, true), ThermalPolicy.at(4))
        assertEquals(ThermalPolicy(null, 15, true), ThermalPolicy.at(6))
    }

    @Test fun mixerControlsClipPcmAndKeepTheBufferShape() {
        val pcm = byteArrayOf(0, 0x40, 0, -0x40, 7)
        AudioControls(gain = 2f).applyToPcm16(pcm, 4)
        assertArrayEquals(byteArrayOf(-1, 0x7f, 0, -0x80, 7), pcm)
        AudioControls(muted = true).applyToPcm16(pcm, 4)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 7), pcm)
    }
}
