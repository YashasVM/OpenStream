package dev.openstream.app

import android.animation.ValueAnimator
import android.app.Activity
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.openstream.app.deck.DeckStyle
import kotlin.math.abs

class OnboardingActivity : Activity() {

    private lateinit var stepCounter: TextView
    private lateinit var slideContainer: LinearLayout
    private lateinit var dotsRow: LinearLayout
    private lateinit var btnSkip: TextView
    private lateinit var btnBack: ImageButton
    private lateinit var btnNext: Button

    private var currentPage = 0
    private val totalPages = 4
    private val dotViews = mutableListOf<View>()
    private val easeOutExpo = PathInterpolator(0.16f, 1f, 0.3f, 1f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)

        stepCounter = findViewById(R.id.onboardingStepCounter)
        slideContainer = findViewById(R.id.onboardingSlideContainer)
        dotsRow = findViewById(R.id.onboardingDotsRow)
        btnSkip = findViewById(R.id.btnSkipOnboarding)
        btnBack = findViewById(R.id.btnOnboardingBack)
        btnNext = findViewById(R.id.btnOnboardingNext)

        listOf(btnSkip, btnBack, btnNext).forEach(::attachPressSpring)
        initDots()
        setupSwipeNavigation()

        btnSkip.setOnClickListener { completeOnboarding() }
        btnBack.setOnClickListener { goToPage(currentPage - 1, forward = false) }
        btnNext.setOnClickListener {
            if (currentPage < totalPages - 1) {
                goToPage(currentPage + 1, forward = true)
            } else {
                completeOnboarding()
            }
        }

        renderPage(forward = true, animate = true)
    }

    private fun attachPressSpring(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80L)
                        .setInterpolator(DecelerateInterpolator()).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f).setDuration(220L)
                        .setInterpolator(OvershootInterpolator(1.5f)).start()
                }
            }
            false
        }
    }

    private fun setupSwipeNavigation() {
        val flingMin = 600f * resources.displayMetrics.density
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null || abs(velocityX) <= abs(velocityY) || abs(velocityX) < flingMin) return false
                if (velocityX < 0 && currentPage < totalPages - 1) {
                    goToPage(currentPage + 1, forward = true)
                    return true
                }
                if (velocityX > 0 && currentPage > 0) {
                    goToPage(currentPage - 1, forward = false)
                    return true
                }
                return false
            }
        })
        slideContainer.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            true
        }
    }

    private fun goToPage(nextPage: Int, forward: Boolean) {
        if (nextPage !in 0 until totalPages || nextPage == currentPage) return
        val exitShift = (if (forward) -18f else 18f) * resources.displayMetrics.density
        slideContainer.animate().cancel()
        slideContainer.animate()
            .alpha(0f)
            .translationX(exitShift)
            .setDuration(120L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                currentPage = nextPage
                renderPage(forward = forward, animate = true)
            }
            .start()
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
            slideContainer.alpha = 1f
            slideContainer.translationX = 0f
            val enterShiftX = (if (forward) 16f else -16f) * resources.displayMetrics.density
            val enterShiftY = 12f * resources.displayMetrics.density
            for (i in 0 until slideContainer.childCount) {
                val child = slideContainer.getChildAt(i)
                child.alpha = 0f
                child.translationX = enterShiftX
                child.translationY = enterShiftY
                child.scaleX = 0.97f
                child.scaleY = 0.97f
                child.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setStartDelay(i * 42L)
                    .setDuration(300L)
                    .setInterpolator(easeOutExpo)
                    .start()
            }
        }
    }

    private fun initDots() {
        dotsRow.removeAllViews()
        dotViews.clear()
        for (i in 0 until totalPages) {
            val dot = View(this).apply {
                setBackgroundResource(R.drawable.status_dot)
            }
            dotsRow.addView(
                dot,
                LinearLayout.LayoutParams(dp(7), dp(6)).apply {
                    marginEnd = if (i < totalPages - 1) dp(6) else 0
                },
            )
            dotViews += dot
        }
    }

    private fun renderDots() {
        dotViews.forEachIndexed { i, dot ->
            val active = (i == currentPage)
            dot.backgroundTintList = getColorStateList(
                if (active) R.color.os_brand_orange else R.color.os_glass_border_strong,
            )
            val lp = dot.layoutParams as LinearLayout.LayoutParams
            val targetWidth = dp(if (active) 24 else 7)
            if (lp.width != targetWidth) {
                ValueAnimator.ofInt(lp.width, targetWidth).apply {
                    duration = 240L
                    interpolator = easeOutExpo
                    addUpdateListener { anim ->
                        lp.width = anim.animatedValue as Int
                        dot.layoutParams = lp
                    }
                    start()
                }
            }
        }
    }

    private fun addEyebrow(text: String) {
        slideContainer.addView(
            TextView(this).apply {
                this.text = text
                textSize = 10.5f
                letterSpacing = 0.12f
                typeface = DeckStyle.face(this@OnboardingActivity, 600)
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
                typeface = DeckStyle.face(this@OnboardingActivity, 600)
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
                typeface = DeckStyle.face(this@OnboardingActivity, 400)
                setTextColor(getColor(R.color.os_text_secondary))
                setLineSpacing(dp(4).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(20) },
        )
    }

    private fun addInfoCard(badge: String, title: String, desc: String) {
        val monoFont = DeckStyle.face(this@OnboardingActivity, 600)
        val sansFont = DeckStyle.face(this@OnboardingActivity, 400)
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
        val monoFont = DeckStyle.face(this@OnboardingActivity, 600)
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
