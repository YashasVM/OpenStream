package dev.openstream.app.deck

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** One stop on the dial. [value] shows under the needle, [label] rides on the dial itself. */
internal data class DialTick(val value: String, val angle: Float, val label: String = "") {
    val major get() = label.isNotEmpty()
}

/**
 * The marks of one dial, ordered by angle. [origin] is the tick a signed value grows from.
 * [clearance] keeps labels away from the value in the middle.
 */
internal class DialScale(val ticks: List<DialTick>, val origin: Int = -1, val clearance: Float = 6f) {
    init {
        require(ticks.isNotEmpty())
        require(ticks.zipWithNext().all { (a, b) -> a.angle < b.angle })
    }

    val last get() = ticks.lastIndex
    fun angleOf(index: Int) = ticks[index.coerceIn(0, last)].angle

    fun nearest(angle: Float): Int {
        val found = ticks.binarySearch { it.angle.compareTo(angle) }
        if (found >= 0) return found
        val after = -found - 1
        if (after == 0) return 0
        if (after > last) return last
        return if (angle - ticks[after - 1].angle <= ticks[after].angle - angle) after - 1 else after
    }
}

/** A dial whose every stop stands for a camera value. A null value means automatic. */
internal class ValueScale<T>(val dial: DialScale, val values: List<T>) {
    init { require(dial.ticks.size == values.size) }
}

/** Builds the dials from what the open camera really supports. */
internal object DialScales {
    private const val ZOOM_GAP = 2.8f

    fun zoom(min: Float, max: Float): ValueScale<Float> {
        val low = min.takeIf { it.isFinite() && it > 0 } ?: 1f
        val high = max.takeIf { it.isFinite() && it >= low } ?: low
        val from = ceil(10 * log2(low) - 0.01f).toInt()
        val to = floor(10 * log2(high) + 0.01f).toInt()
        val values = (from..to).map { 2f.pow(it / 10f).coerceIn(low, high) }.toMutableList()
        val whole = (from..to).map { it % 10 == 0 }.toMutableList()
        // The ends of the range are real stops even when they fall between steps.
        if (values.isEmpty() || values.first() / low > 1.01f) { values.add(0, low); whole.add(0, whole.take(3).none { it }) }
        if (high / values.last() > 1.01f) { values.add(high); whole.add(whole.takeLast(3).none { it }) }
        val ticks = values.mapIndexed { i, zoom ->
            DialTick(zoomLabel(zoom), i * ZOOM_GAP, if (whole[i]) zoomLabel(zoom) else "")
        }
        return ValueScale(DialScale(ticks, clearance = 13f), values)
    }

    fun zoomLabel(zoom: Float): String {
        val tenths = (zoom * 10).roundToInt()
        return if (tenths % 10 == 0) "${tenths / 10}×" else String.format(Locale.ROOT, "%.1f×", tenths / 10f)
    }

    /** Values are Camera2 compensation steps. */
    fun exposure(min: Int, max: Int, step: Float): ValueScale<Int> {
        val steps = (minOf(min, 0)..maxOf(max, 0)).toList()
        val whole = if (step > 0) (1 / step).roundToInt().coerceAtLeast(1) else 1
        val ticks = steps.mapIndexed { i, value ->
            DialTick(signed(value * step), i * 4f, if (value % whole == 0) signed(value * step) else "")
        }
        return ValueScale(DialScale(ticks, origin = steps.indexOf(0), clearance = 13f), steps)
    }

    private fun signed(value: Float): String {
        val text = String.format(Locale.ROOT, "%.1f", abs(value))
        return if (text == "0.0") text else if (value > 0) "+$text" else "−$text"
    }

    sealed interface Focus {
        data object Auto : Focus
        data object Lock : Focus
        data class At(val diopters: Float) : Focus
    }

    fun focus(maxDiopters: Float, lock: Boolean): ValueScale<Focus> {
        val build = Builder<Focus>()
        build.add("Auto", Focus.Auto)
        if (lock) build.add("Lock", Focus.Lock, 13f)
        if (maxDiopters > 0f) {
            val marks = listOf(0f, 0.2f, 1 / 3f, 0.5f, 1f, 2f, 5f, 10f).filter { it <= maxDiopters + 0.001f }
            marks.forEachIndexed { i, mark ->
                // Three finer stops between the marked distances.
                if (i > 0) for (part in 1..3) {
                    val between = marks[i - 1] + (mark - marks[i - 1]) * part / 4
                    build.add(distance(between), Focus.At(between), 2.75f, labelled = false)
                }
                build.add(distance(mark), Focus.At(mark.coerceAtMost(maxDiopters)), if (i == 0) 13f else 2.75f)
            }
            if (maxDiopters - marks.last() > 0.1f) {
                build.add(distance(maxDiopters), Focus.At(maxDiopters), 5.5f, labelled = false)
            }
        }
        return build.done()
    }

    private fun distance(diopters: Float): String {
        if (diopters <= 0f) return "∞"
        val metres = 1 / diopters
        if (metres < 0.995f) return "${(metres * 100).roundToInt()} cm"
        val tenths = (metres * 10).roundToInt()
        return if (tenths % 10 == 0 || tenths > 100) "${(metres).roundToInt()} m" else String.format(Locale.ROOT, "%.1f m", tenths / 10f)
    }

    /** Third stops. Null is automatic. */
    fun iso(min: Int, max: Int): ValueScale<Int?> {
        val build = Builder<Int?>()
        build.add("Auto", null)
        val thirds = listOf(25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600,
            2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800)
        thirds.withIndex().filter { it.value in min..max }.forEachIndexed { i, (stop, value) ->
            build.add("$value", value, if (i == 0) 13f else 4f, labelled = stop % 3 == 0)
        }
        return build.done()
    }

    /** 1/50 and 1/100 stop flicker under 50 Hz mains, 1/60 and 1/120 under 60 Hz. */
    fun shutter(minNs: Long, maxNs: Long): ValueScale<Long?> {
        val build = Builder<Long?>()
        build.add("Auto", null)
        listOf(30, 50, 60, 100, 120, 250, 500, 1000, 2000).forEach { part ->
            val ns = 1_000_000_000L / part
            if (ns in minNs..maxNs) build.add("1/$part", ns, 15f)
        }
        return build.done()
    }

    fun <T> named(options: List<Pair<String, T>>, gap: Float): ValueScale<T> {
        val build = Builder<T>()
        options.forEach { (name, value) -> build.add(name, value, gap) }
        return build.done()
    }

    /** Computers sit wide apart, so only the neighbours peek in. */
    fun computers(names: List<String>): DialScale =
        DialScale(names.mapIndexed { i, name -> DialTick(name, i * 24f, if (name.length > 12) name.take(11) + "…" else name) }, clearance = 14f)

    private class Builder<T> {
        private val ticks = mutableListOf<DialTick>()
        private val values = mutableListOf<T>()
        fun add(name: String, value: T, gap: Float = 0f, labelled: Boolean = true) {
            ticks += DialTick(name, (ticks.lastOrNull()?.angle ?: 0f) + if (ticks.isEmpty()) 0f else gap, if (labelled) name else "")
            values += value
        }
        fun done() = ValueScale(DialScale(ticks), values)
    }
}
