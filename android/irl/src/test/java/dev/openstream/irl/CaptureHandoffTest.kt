package dev.openstream.irl

import org.junit.Assert.*
import org.junit.Test

class CaptureHandoffTest {
    @Test fun replacementPreviewWaitsForFinalSegmentAndOldCameraClosure() {
        val events = mutableListOf<String>()
        var finishStop: (() -> Unit)? = null
        val handoff = CaptureHandoff({ done -> events.add("finalize"); finishStop = done }, { events.add("preview") })

        handoff.attach()
        handoff.detach()
        handoff.stop { events.add("stopped") }
        handoff.attach()
        assertFalse(handoff.canStart)
        assertEquals(listOf("preview", "finalize"), events)

        events.add("segment committed; camera closed")
        finishStop!!()
        assertTrue(handoff.canStart)
        assertEquals(listOf("preview", "finalize", "segment committed; camera closed", "stopped", "preview"), events)
    }

    @Test fun leavingDuringFinalizationDoesNotRestartTheCamera() {
        var previews = 0
        var finishStop: (() -> Unit)? = null
        val handoff = CaptureHandoff({ finishStop = it }, { previews++ })
        handoff.attach()
        handoff.detach()
        handoff.attach()
        handoff.detach()
        finishStop!!()
        assertFalse(handoff.canStart)
        assertEquals(1, previews)
    }
}
