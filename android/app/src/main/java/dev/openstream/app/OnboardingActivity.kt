package dev.openstream.app

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

class OnboardingActivity : Activity() {

    private lateinit var stepCounter: TextView
    private lateinit var slideContainer: LinearLayout
    private lateinit var dotsRow: LinearLayout
    private lateinit var btnSkip: TextView
    private lateinit var btnBack: ImageButton
    private lateinit var btnNext: Button

    private var currentPage = 0
    private val totalPages = 4

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)

        stepCounter = findViewById(R.id.onboardingStepCounter)
        slideContainer = findViewById(R.id.onboardingSlideContainer)
        dotsRow = findViewById(R.id.onboardingDotsRow)
        btnSkip = findViewById(R.id.btnSkipOnboarding)
        btnBack = findViewById(R.id.btnOnboardingBack)
        btnNext = findViewById(R.id.btnOnboardingNext)

        btnSkip.setOnClickListener { completeOnboarding() }
        btnBack.setOnClickListener {
            if (currentPage > 0) {
                currentPage -= 1
                renderPage(forward = false)
            }
        }
        btnNext.setOnClickListener {
            if (currentPage < totalPages - 1) {
                currentPage += 1
                renderPage(forward = true)
            } else {
                completeOnboarding()
            }
        }

        renderPage(forward = true, animate = false)
    }

    private fun completeOnboarding() {
        getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(KEY_ONBOARDING_COMPLETED, true)
            .apply()
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun renderPage(forward: Boolean, animate: Boolean = true) {
        stepCounter.text = "0${currentPage + 1} / 0$totalPages"
        btnBack.visibility = if (currentPage > 0) View.VISIBLE else View.GONE
        btnSkip.visibility = if (currentPage < totalPages - 1) View.VISIBLE else View.INVISIBLE
        btnNext.text = if (currentPage < totalPages - 1) "Continue" else "Get Started"

        renderDots()
        slideContainer.removeAllViews()
        when (currentPage) {
            0 -> buildWelcomeSlide()
            1 -> buildConnectSlide()
            2 -> buildFeaturesSlide()
            else -> buildGesturesSlide()
        }

        if (animate) {
            val shift = (if (forward) 24 else -24) * resources.displayMetrics.density
            slideContainer.alpha = 0f
            slideContainer.translationX = shift
            slideContainer.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(240L)
                .setInterpolator(PathInterpolator(0.16f, 1f, 0.3f, 1f))
                .start()
        }
    }

    private fun renderDots() {
        dotsRow.removeAllViews()
        for (i in 0 until totalPages) {
            val active = (i == currentPage)
            val dot = View(this).apply {
                setBackgroundResource(R.drawable.status_dot)
                backgroundTintList = getColorStateList(
                    if (active) R.color.os_brand_orange else R.color.os_glass_border_strong,
                )
            }
            dotsRow.addView(
                dot,
                LinearLayout.LayoutParams(dp(if (active) 22 else 7), dp(6)).apply {
                    marginEnd = if (i < totalPages - 1) dp(6) else 0
                },
            )
        }
    }

    private fun addEyebrow(text: String) {
        slideContainer.addView(
            TextView(this).apply {
                this.text = text
                textSize = 10.5f
                letterSpacing = 0.12f
                typeface = resources.getFont(R.font.geist_mono)
                setTextColor(getColor(R.color.os_brand_orange_hi))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) },
        )
    }

    private fun addTitle(text: String) {
        slideContainer.addView(
            TextView(this).apply {
                this.text = text
                textSize = 28f
                letterSpacing = -0.025f
                typeface = resources.getFont(R.font.geist_pixel)
                setTextColor(getColor(R.color.os_text_primary))
                setLineSpacing(dp(4).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) },
        )
    }

    private fun addLead(text: String) {
        slideContainer.addView(
            TextView(this).apply {
                this.text = text
                textSize = 14f
                typeface = resources.getFont(R.font.geist_sans)
                setTextColor(getColor(R.color.os_text_secondary))
                setLineSpacing(dp(4).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(20) },
        )
    }

    private fun addInfoCard(badge: String, title: String, desc: String) {
        val monoFont = resources.getFont(R.font.geist_mono)
        val sansFont = resources.getFont(R.font.geist_sans)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setBackgroundResource(R.drawable.bg_settings_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val badgeView = TextView(this).apply {
            text = badge
            textSize = 11f
            typeface = monoFont
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.os_brand_orange_hi))
            setBackgroundResource(R.drawable.bg_live_pill)
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        card.addView(badgeView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(12) })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = title
            textSize = 14f
            typeface = sansFont
            setTextColor(getColor(R.color.os_text_primary))
        })
        col.addView(
            TextView(this).apply {
                text = desc
                textSize = 12f
                typeface = sansFont
                setTextColor(getColor(R.color.os_text_secondary))
                setLineSpacing(dp(2).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(3) },
        )
        card.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        slideContainer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
    }

    private fun buildWelcomeSlide() {
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_openstream_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        slideContainer.addView(
            logo,
            LinearLayout.LayoutParams(dp(72), dp(72)).apply { bottomMargin = dp(20) },
        )
        addEyebrow("OPENSTREAM STUDIO CAMERA")
        addTitle("Your phone is already a studio camera.")
        addLead("Stream low-latency video and studio microphone audio directly into OBS Studio over Wi-Fi or USB — no accounts, no cloud, no watermarks.")

        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val monoFont = resources.getFont(R.font.geist_mono)
        listOf("SRT 1.5.7", "4K · HLG HDR", "WI-FI & USB").forEachIndexed { idx, label ->
            val chip = TextView(this).apply {
                text = label
                textSize = 10.5f
                letterSpacing = 0.05f
                typeface = monoFont
                setTextColor(getColor(R.color.os_text_primary))
                setBackgroundResource(R.drawable.bg_minimal_pill)
                setPadding(dp(10), dp(6), dp(10), dp(6))
            }
            chips.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (idx > 0) marginStart = dp(8)
            })
        }
        slideContainer.addView(chips)
    }

    private fun buildConnectSlide() {
        addEyebrow("QUICK SETUP")
        addTitle("Connect to OBS in 3 steps")
        addLead("OpenStream auto-discovers your phone on the local network — no manual IP entry required.")
        addInfoCard("01", "Same network or USB", "Connect your phone and PC to the same Wi-Fi, or plug in a USB data cable and turn on USB tethering.")
        addInfoCard("02", "Open the OBS Dock", "In OBS Studio, open Docks → OpenStream Camera Control and add an OpenStream source.")
        addInfoCard("03", "Select this phone", "Pick your phone in the OBS dock. Your live video and audio start streaming automatically.")
    }

    private fun buildFeaturesSlide() {
        addEyebrow("KEY FEATURES")
        addTitle("Built for live creators")
        addLead("Everything you need for pro camera, screen, or wireless microphone workflows.")
        addInfoCard("MIC", "Mic-Only Background Mode", "Turn off the camera and use your phone as a wireless OBS mic. Runs in the background with a Disconnect button in the notification — toggle from OBS or Settings.")
        addInfoCard("PRO", "Live Pro Camera Controls", "Adjust EV, Focus, White Balance, ISO, and Shutter right over the live viewfinder with real-time preview.")
        addInfoCard("SCR", "Screen Share, Screen Off & Stay On", "Share your phone screen into OBS, black out the OLED screen to save battery, or prevent display sleep.")
    }

    private fun buildGesturesSlide() {
        addEyebrow("VIEWFINDER GUIDE")
        addTitle("Fast camera gestures")
        addLead("Keep your viewfinder clean and focus in one tap.")
        addInfoCard("TAP", "Tap to Focus", "Tap anywhere on the camera feed to lock focus (orange → emerald AF brackets). Pinch anywhere to zoom.")
        addInfoCard("HUD", "Hide Controls Anytime", "Tap the eye icon or swipe down to hide all controls. Tap anywhere on screen to bring them back.")
        addInfoCard("SET", "Profiles, Grid & Diagnostics", "Tap the Settings gear or quality pill to switch profiles (including Mic-Only), toggle the 3×3 framing grid, or check your local IP.")
    }

    companion object {
        const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
    }
}
