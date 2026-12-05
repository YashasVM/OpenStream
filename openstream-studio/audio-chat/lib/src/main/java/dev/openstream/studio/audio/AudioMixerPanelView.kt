package dev.openstream.studio.audio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.openstream.studio.ui.configureDarkPanel
import dev.openstream.studio.ui.label
import dev.openstream.studio.ui.slider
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
            postDelayed(this, 56)
        }
    }

    init {
        configureDarkPanel()
        val initial = store.load()
        processor.settings = initial
        label("Microphone")
        addView(meter, LayoutParams(LayoutParams.MATCH_PARENT, (22 * resources.displayMetrics.density).toInt()))
        slider("Gain", 200, initial.gainPercent, ::gainLabel) { update(processor.settings.copy(gainPercent = it)) }
        addView(ToggleButton(context).apply {
            textOn = "Mic muted"
            textOff = "Mute mic"
            isChecked = initial.muted
            setOnCheckedChangeListener { _, muted -> update(processor.settings.copy(muted = muted)) }
        })
        addView(CheckBox(context).apply {
            text = "Noise gate"
            setTextColor(Color.WHITE)
            isChecked = initial.gateEnabled
            setOnCheckedChangeListener { _, enabled -> update(processor.settings.copy(gateEnabled = enabled)) }
        })
        slider("Gate threshold", 96, initial.gateThresholdDb + 96, { "${it - 96} dBFS" }) {
            update(processor.settings.copy(gateThresholdDb = it - 96))
        }
        label("Input device")
        val inputs = AudioInputDevices(context).available().toList()
        val labels = listOf("Phone mic") + inputs.map { it.productName.toString() }
        addView(Spinner(context).apply {
            contentDescription = "Microphone input device"
            adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item, labels) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    super.getView(position, convertView, parent).also { (it as? TextView)?.setTextColor(Color.WHITE) }
            }
            setSelection(inputs.indexOfFirst { it.id == initial.inputDeviceId } + 1)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val input = inputs.getOrNull(position - 1)?.id
                    if (input != processor.settings.inputDeviceId) update(processor.settings.copy(inputDeviceId = input))
                }
            }
        })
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
        private val paint = Paint()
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
            paint.color = 0xff343942.toInt()
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            val end = x(shownRms)
            segment(canvas, 0f, minOf(end, x(-18f)), 0xff48b86f.toInt())
            segment(canvas, x(-18f), minOf(end, x(-6f)), 0xffffd05b.toInt())
            segment(canvas, x(-6f), end, 0xffff6565.toInt())
            paint.color = 0xffb5c0ce.toInt()
            if (shownPeak > -60f) canvas.drawLine(x(shownPeak) - 1, height / 2f, x(shownPeak) - 1, height.toFloat(), paint)
            paint.color = Color.WHITE
            if (shownHold > -60f) canvas.drawLine(x(shownHold) - 1, 0f, x(shownHold) - 1, height.toFloat(), paint)
        }

        private fun segment(canvas: Canvas, start: Float, end: Float, color: Int) {
            if (end <= start) return
            paint.color = color
            canvas.drawRect(start, 0f, end, height.toFloat(), paint)
        }
    }
}
