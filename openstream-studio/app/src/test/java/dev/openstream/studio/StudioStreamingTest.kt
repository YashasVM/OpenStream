package dev.openstream.studio

import android.media.MediaCodecInfo.CodecProfileLevel
import dev.openstream.studio.encoder.videoEncoderTuningAttempts
import dev.openstream.studio.irl.AdaptiveBitratePolicy
import dev.openstream.studio.irl.LiveAudioParams
import dev.openstream.studio.irl.LiveHud
import dev.openstream.studio.irl.LivePlatform
import dev.openstream.studio.irl.LiveQuality
import dev.openstream.studio.irl.LiveStatus
import dev.openstream.studio.irl.SenderHealth
import dev.openstream.studio.irl.rtmpQueueThreshold
import dev.openstream.studio.irl.senderHealth
import org.junit.Assert.assertEquals
import org.junit.Test

class StudioStreamingTest {
    @Test fun isolatedJitterAndDropsLeaveBitrateAlone() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(8_000_000) { now }
        policy.sample(true, 20, 1) { error("Isolated pressure must not change bitrate") }
        now += 1_000
        policy.sample(false, 0, 0) { error("Queue has drained") }
        now += 1_000
        assertEquals(8_000_000, policy.sample(true, 20, 0) { error("New isolated sample") })
    }

    @Test fun sustainedPressureStepsDownAndDrainedQueueRecoversPromptly() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(8_000_000) { now }
        policy.sample(true, 20, 0) { true }
        now = 1_000
        assertEquals(6_800_000, policy.sample(true, 20, 0) { true })
        now = 2_000
        assertEquals(6_800_000, policy.sample(true, 20, 0) { error("Cooldown") })
        now = 3_000
        policy.sample(false, 0, 0) { true }
        now = 8_000
        assertEquals(7_600_000, policy.sample(false, 0, 0) { true })
        now = 11_000
        assertEquals(8_000_000, policy.sample(false, 0, 0) { true })
    }

    @Test fun rejectedCodecChangeKeepsAppliedRateAndReconnectClearsPressure() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(8_000_000) { now }
        policy.sample(true, 20, 0) { true }
        now = 1_000
        assertEquals(8_000_000, policy.sample(true, 20, 0) { false })
        policy.resetObservations()
        now = 5_000
        assertEquals(8_000_000, policy.sample(true, 20, 0) { error("First sample since reconnect") })
    }

    @Test fun persistentCongestionDoesNotCollapseBitrate() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(8_000_000) { now }
        repeat(12) {
            policy.sample(true, 20, 1) { true }
            now += 3_000
        }
        assertEquals(4_000_000, policy.current)
    }

    @Test fun queueThresholdAccountsForVideoCadenceAndAac() {
        assertEquals(20, rtmpQueueThreshold(30, LiveAudioParams()))
        assertEquals(27, rtmpQueueThreshold(60, LiveAudioParams()))
        assertEquals(8, rtmpQueueThreshold(30, LiveAudioParams(enabled = false)))
    }

    @Test fun senderHealthUsesFreshDropsAndDetectsEncoderLag() {
        val hud = LiveHud(
            status = LiveStatus.Live(0), fps = 30, targetFps = 30,
            targetBitrate = 8_000_000, currentBitrate = 8_000_000, sentBitrate = 8_128_000,
            statsSampled = true, droppedFrames = 5,
        )
        assertEquals(SenderHealth.OK, hud.senderHealth())
        assertEquals(SenderHealth.WAITING, hud.copy(statsSampled = false).senderHealth())
        assertEquals(SenderHealth.WAITING, hud.copy(status = LiveStatus.Reconnecting(1, "Network")).senderHealth())
        assertEquals(SenderHealth.CONGESTED, hud.copy(congested = true).senderHealth())
        assertEquals(SenderHealth.CONGESTED, hud.copy(currentBitrate = 6_800_000).senderHealth())
        assertEquals(SenderHealth.LAGGING, hud.copy(droppedThisSample = 1).senderHealth())
        assertEquals(SenderHealth.LAGGING, hud.copy(fps = 15).senderHealth())
    }

    @Test fun framePacerKeepsTimestampsOnGridThroughJitterAndSkipsMissedSlots() {
        val pacer = StudioFramePacer()
        val start = 1_000_000_000L
        assertEquals(start, pacer.frameAt(start, 30))
        assertEquals(34L, pacer.delayMillis(start))
        assertEquals(start + 33_333_333, pacer.frameAt(start + 35_000_000, 30))
        assertEquals(start + 133_333_333, pacer.frameAt(start + 150_000_000, 30))
        assertEquals(start + 175_000_000, pacer.frameAt(start + 175_000_000, 15))
    }

    @Test fun avcFallbackAndThermalPolicyPreserveQuality() {
        assertEquals(6_000_000, LiveQuality.P1080.bitrate(LivePlatform.TWITCH))
        val high = CodecProfileLevel.AVCProfileHigh
        val main = CodecProfileLevel.AVCProfileMain
        assertEquals(listOf(high to true, high to false, main to false, null to false),
            videoEncoderTuningAttempts(high))
        assertEquals(1080, ThermalPolicy.at(2).primaryHeight)
        assertEquals(720, ThermalPolicy.at(3).primaryHeight)
    }
}
