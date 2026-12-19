package dev.openstream.studio

import kotlin.math.abs
import kotlin.math.max

data class SourceRect(val x: Float, val y: Float, val w: Float, val h: Float) {
    fun contains(x: Float, y: Float) = x in this.x..this.x + w && y in this.y..this.y + h

    fun place(x: Float, y: Float, w: Float = this.w, h: Float = this.h): SourceRect {
        val width = w.coerceIn(.12f, 1f)
        val height = h.coerceIn(.12f, 1f)
        return SourceRect(snap(x, width), snap(y, height), width, height)
    }

    private fun snap(value: Float, size: Float): Float {
        val end = 1f - size
        val clamped = value.coerceIn(0f, end)
        return listOf(0f, .04f, end - .04f, end)
            .filter { it in 0f..end }.minBy { abs(it - clamped) }
            .takeIf { abs(it - clamped) < .016f } ?: clamped
    }

    companion object { val Full = SourceRect(0f, 0f, 1f, 1f) }
}

enum class SourceId { Back, Front, Slate, Chat }
enum class Scene(val label: String) {
    Main("Main Cam"), Front("Front Cam"), Pip("Dual PiP"), Split("Dual Split"), Pause("BRB / Pause");
    val dual get() = this == Pip || this == Split
}
enum class Effect(val label: String) {
    Cut("Cut"), Fade("Cross-Fade"), Wipe("Slide / Wipe"), Move("Smooth Move")
}

data class Source(
    val id: SourceId,
    val rect: SourceRect = SourceRect.Full,
    val crop: SourceRect = SourceRect.Full,
    val radius: Float = 0f,
    val alpha: Float = 1f,
)

fun starterScene(scene: Scene): List<Source> = when (scene) {
    Scene.Main -> listOf(Source(SourceId.Back))
    Scene.Front -> listOf(Source(SourceId.Front))
    Scene.Pip -> listOf(Source(SourceId.Back), Source(SourceId.Front, SourceRect(.66f, .63f, .30f, .33f), radius = .05f))
    Scene.Split -> listOf(Source(SourceId.Back, SourceRect(0f, 0f, .5f, 1f)),
        Source(SourceId.Front, SourceRect(.5f, 0f, .5f, 1f)))
    Scene.Pause -> listOf(Source(SourceId.Slate))
}

fun easeOut(progress: Float): Float {
    val x = progress.coerceIn(0f, 1f)
    if (x == 0f || x == 1f) return x
    // CSS cubic-bezier(0.16, 1, 0.3, 1), inverted along the x axis.
    var low = 0f
    var high = 1f
    repeat(14) {
        val t = (low + high) / 2
        val u = 1 - t
        val curveX = 3 * u * u * t * .16f + 3 * u * t * t * .30f + t * t * t
        if (curveX < x) low = t else high = t
    }
    val u = 1 - (low + high) / 2
    return 1 - u * u * u
}

fun smoothMove(from: List<Source>, to: List<Source>, progress: Float): List<Source> {
    val t = easeOut(progress)
    fun mix(a: Float, b: Float) = a + (b - a) * t
    fun mix(a: SourceRect, b: SourceRect) =
        SourceRect(mix(a.x, b.x), mix(a.y, b.y), mix(a.w, b.w), mix(a.h, b.h))
    return ((from.map { it.id } - to.map { it.id }.toSet()) + to.map { it.id }).map { id ->
        val old = from.find { it.id == id }
        val new = to.find { it.id == id }
        val a = old ?: checkNotNull(new).copy(alpha = 0f)
        val b = new ?: a.copy(alpha = 0f)
        Source(id, mix(a.rect, b.rect), mix(a.crop, b.crop), mix(a.radius, b.radius), mix(a.alpha, b.alpha))
    }
}

enum class Matte(val label: String) {
    Luma("Luma matte"), Chroma("Green chroma key"), Alpha("Alpha"), SideBySide("Side-by-side matte")
}
data class StingerTiming(val durationMs: Long, val cutMs: Long) {
    init { require(durationMs in 1..60_000 && cutMs in 0..durationMs) }
    fun at(elapsedMs: Long): StingerPhase = when {
        elapsedMs >= durationMs -> StingerPhase.Complete
        elapsedMs >= cutMs -> StingerPhase.AfterCut
        else -> StingerPhase.BeforeCut
    }
    companion object {
        fun parse(duration: Long, cut: String): StingerTiming {
            val value = cut.trim()
            if (!value.endsWith("%")) return StingerTiming(duration, value.toLong())
            val percent = value.dropLast(1).toDouble()
            require(percent in 0.0..100.0)
            return StingerTiming(duration, (duration * percent / 100).toLong())
        }
    }
}
enum class StingerPhase { BeforeCut, AfterCut, Complete }

data class CameraPair(val back: String, val front: String)
fun concurrentPair(groups: Set<Set<String>>, backs: List<String>, fronts: List<String>): CameraPair? =
    backs.firstNotNullOfOrNull { back ->
        fronts.firstOrNull { front -> back != front && groups.any { back in it && front in it } }
            ?.let { CameraPair(back, it) }
    }

data class ThermalPolicy(val secondaryHeight: Int?, val renderFps: Int, val warning: Boolean) {
    val primaryHeight get() = when {
        secondaryHeight != null -> STUDIO_HEIGHT
        renderFps == 15 -> 480
        else -> 720
    }

    fun frameRate(requested: Int) = if (warning) minOf(renderFps, requested) else requested

    companion object {
        fun at(status: Int): ThermalPolicy = when {
            status >= 4 -> ThermalPolicy(null, 15, true)
            status >= 3 -> ThermalPolicy(null, 24, true)
            status == 2 -> ThermalPolicy(480, 30, true)
            else -> ThermalPolicy(480, 30, false)
        }
    }
}
