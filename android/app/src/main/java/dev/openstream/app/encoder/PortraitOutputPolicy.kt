package dev.openstream.app.encoder

import dev.openstream.app.camera.OrientationLock

/** True when the user explicitly locked the stream to a quarter-turn portrait angle. */
val OrientationLock.wantsNativePortrait: Boolean
    get() = this == OrientationLock.Right || this == OrientationLock.Left

data class PortraitOutputDecision(
    val encodeWidth: Int,
    val encodeHeight: Int,
    val nativePortrait: Boolean,
    val fallbackReason: String? = null,
)

/**
 * Resolves the encoder output dimensions for the current orientation lock.
 *
 * Auto, 0°, and 180° always keep the landscape capture dimensions.
 * Locked 90° and 270° request swapped portrait dimensions (e.g. 1080x1920)
 * when the GL transform path, receiver, and hardware encoder VideoCapabilities
 * support the swapped size, frame rate, and bitrate; otherwise they fall back
 * to letterboxed landscape output with a user-facing reason.
 */
fun resolvePortraitOutput(
    captureWidth: Int,
    captureHeight: Int,
    fps: Int,
    bitrate: Int,
    orientation: OrientationLock,
    screenCaptureActive: Boolean,
    micOnlyMode: Boolean,
    hdr: Boolean,
    transformsAvailable: Boolean,
    receiverSupportsPortrait: Boolean = true,
    supportsEncodedSize: (width: Int, height: Int, fps: Int, bitrate: Int) -> Boolean,
): PortraitOutputDecision {
    if (!orientation.wantsNativePortrait ||
        screenCaptureActive ||
        micOnlyMode ||
        captureWidth <= captureHeight
    ) {
        return PortraitOutputDecision(
            encodeWidth = captureWidth,
            encodeHeight = captureHeight,
            nativePortrait = false,
            fallbackReason = null,
        )
    }

    val portraitWidth = captureHeight
    val portraitHeight = captureWidth
    val encoderSupportsPortrait = supportsEncodedSize(portraitWidth, portraitHeight, fps, bitrate)

    if (hdr) {
        if (!encoderSupportsPortrait) {
            return PortraitOutputDecision(
                encodeWidth = captureWidth,
                encodeHeight = captureHeight,
                nativePortrait = false,
                fallbackReason = "Hardware HDR encoder does not support ${portraitWidth}×${portraitHeight}@${fps}fps; using letterboxed output",
            )
        }
        if (!transformsAvailable) {
            return PortraitOutputDecision(
                encodeWidth = captureWidth,
                encodeHeight = captureHeight,
                nativePortrait = false,
                fallbackReason = "Native portrait is unavailable in direct HDR mode; using letterboxed output",
            )
        }
        if (!receiverSupportsPortrait) {
            return PortraitOutputDecision(
                encodeWidth = captureWidth,
                encodeHeight = captureHeight,
                nativePortrait = false,
                fallbackReason = "Connected OBS plugin does not advertise portrait HDR support; using letterboxed output",
            )
        }
        return PortraitOutputDecision(
            encodeWidth = portraitWidth,
            encodeHeight = portraitHeight,
            nativePortrait = true,
            fallbackReason = null,
        )
    }

    if (!transformsAvailable) {
        return PortraitOutputDecision(
            encodeWidth = captureWidth,
            encodeHeight = captureHeight,
            nativePortrait = false,
            fallbackReason = "GL frame transform unavailable; using letterboxed output",
        )
    }

    if (captureWidth > 1920 && !receiverSupportsPortrait) {
        return PortraitOutputDecision(
            encodeWidth = captureWidth,
            encodeHeight = captureHeight,
            nativePortrait = false,
            fallbackReason = "Connected OBS plugin does not advertise portrait 4K support; using letterboxed output",
        )
    }

    if (!encoderSupportsPortrait) {
        return PortraitOutputDecision(
            encodeWidth = captureWidth,
            encodeHeight = captureHeight,
            nativePortrait = false,
            fallbackReason = "Hardware encoder does not support ${portraitWidth}×${portraitHeight}@${fps}fps; using letterboxed output",
        )
    }

    return PortraitOutputDecision(
        encodeWidth = portraitWidth,
        encodeHeight = portraitHeight,
        nativePortrait = true,
        fallbackReason = null,
    )
}

/** Returns ABR downscale resolution candidates matching the active landscape or portrait aspect. */
fun portraitAwareResolutionCandidates(encodeWidth: Int, encodeHeight: Int): List<Pair<Int, Int>> =
    if (encodeHeight > encodeWidth) {
        listOf(1080 to 1920, 720 to 1280, 480 to 848, 360 to 640)
    } else {
        listOf(1920 to 1080, 1280 to 720, 848 to 480, 640 to 360)
    }
