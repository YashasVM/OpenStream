package dev.openstream.studio.audio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.openstream.studio.ui.configureDarkPanel
import dev.openstream.studio.ui.dp
import dev.openstream.studio.ui.label
import dev.openstream.studio.ui.roundedBox
import dev.openstream.studio.ui.sectionCard
import dev.openstream.studio.ui.slider
import dev.openstream.studio.ui.toggleRow
import java.util.Locale
import kotlin.math.log10

/** Attach on the main thread. This panel owns the processor's meter subscription while attached. */
class AudioMixerPanelView(
    context: Context,
    private val processor: StudioAudioProcessor,
    private val store: AudioMixerSettingsStore = AudioMixerSettingsStore(context),
) : LinearLayout(context) {
    private val meter = Meter(context)
    @Volatile private var rms = -96f
    @Volatile private var peak = -96f
    @Volatile private var hold = -96f
    private val meterListener = StudioAudioProcessor.MeterListener { rmsDb, peakDb, holdDb ->
        rms = rmsDb
        peak = peakDb
        hold = holdDb
    }
    private val refresh = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            meter.refresh()
            postDelayed(this, 50)
        }
    }

    init {
        configureDarkPanel()
        val initial = store.load()
        processor.settings = initial

        sectionCard {
            label("LIVE LEVEL")
            addView(meter, LayoutParams(LayoutParams.MATCH_PARENT, dp(16)).apply { bottomMargin = dp(12) })
            slider("Mic Gain", 200, initial.gainPercent, ::gainLabel) { update(processor.settings.copy(gainPercent = it)) }
            toggleRow(
                title = "Mute Microphone",
                subtitle = "Clickless silent feed",
                checked = initial.muted,
                activeColor = 0xFFEF4444.toInt(),
            ) { muted -> update(processor.settings.copy(muted = muted)) }
        }

        sectionCard {
            label("DYNAMICS")
            toggleRow(
                title = "Noise Gate",
                subtitle = "Reduces wind & background noise",
                checked = initial.gateEnabled,
            ) { enabled -> update(processor.settings.copy(gateEnabled = enabled)) }
            slider("Gate Threshold", 96, initial.gateThresholdDb + 96, { "${it - 96} dBFS" }) {
                update(processor.settings.copy(gateThresholdDb = it - 96))
            }
        }

        sectionCard {
            label("INPUT SOURCE")
            val inputs = AudioInputDevices(context).available().toList()
            val labels = listOf("Phone Mic (Default)") + inputs.map { it.productName.toString() }
            addView(Spinner(context).apply {
                contentDescription = "Microphone input device"
                background = roundedBox(0xFF10131A.toInt(), 10, 0x22FFFFFF)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item, labels) {
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                        super.getView(position, convertView, parent).also {
                            (it as? TextView)?.apply {
                                setTextColor(Color.WHITE)
                                textSize = 13f
                            }
                        }
                }
                setSelection(inputs.indexOfFirst { it.id == initial.inputDeviceId } + 1)
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        val input = inputs.getOrNull(position - 1)?.id
                        if (input != processor.settings.inputDeviceId) update(processor.settings.copy(inputDeviceId = input))
                    }
                }
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        processor.onMeter = meterListener
        post(refresh)
    }

    override fun onDetachedFromWindow() {
        if (processor.onMeter === meterListener) processor.onMeter = null
        removeCallbacks(refresh)
        super.onDetachedFromWindow()
    }

    private fun update(settings: AudioMixerSettings) {
        processor.settings = settings
        store.save(settings)
    }

    private fun gainLabel(percent: Int): String = if (percent == 0) "0% (−∞ dB)" else
        String.format(Locale.ROOT, "%d%% (%+.1f dB)", percent, 20 * log10(percent / 100.0))

    private inner class Meter(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var shownRms = -96f
        private var shownPeak = -96f
        private var shownHold = -96f

        fun refresh() {
            val nextRms = rms
            val nextPeak = peak
            val nextHold = hold
            if (shownRms == nextRms && shownPeak == nextPeak && shownHold == nextHold) return
            shownRms = nextRms
            shownPeak = nextPeak
            shownHold = nextHold
            invalidate()
        }

        private fun x(db: Float) = width * ((db + 60f) / 60f).coerceIn(0f, 1f)

        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            paint.color = 0xFF262C38.toInt()
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawRoundRect(rect, r, r, paint)
            val end = x(shownRms)
            segment(canvas, 0f, minOf(end, x(-18f)), 0xFF22C55E.toInt(), r)
            segment(canvas, x(-18f), minOf(end, x(-6f)), 0xFFFACC15.toInt(), 0f)
            segment(canvas, x(-6f), end, 0xFFEF4444.toInt(), 0f)
            paint.color = 0xCCFFFFFF.toInt()
            if (shownPeak > -60f) {
                val px = x(shownPeak)
                canvas.drawRect(px - 2f, height * 0.2f, px, height * 0.8f, paint)
            }
            paint.color = Color.WHITE
            if (shownHold > -60f) {
                val hx = x(shownHold)
                canvas.drawRect(hx - 2.5f, 0f, hx, height.toFloat(), paint)
            }
        }

        private fun segment(canvas: Canvas, start: Float, end: Float, color: Int, radius: Float) {
            if (end <= start) return
            paint.color = color
            rect.set(start, 0f, end, height.toFloat())
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
