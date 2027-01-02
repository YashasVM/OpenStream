package dev.openstream.app.screen

import android.annotation.TargetApi
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build

/**
 * Central SDK-version gates for MediaProjection features.
 * Pure helpers take [sdkInt] so JVM tests can verify behaviour across Android 10–15.
 */
internal object ScreenCaptureSdk {
    const val API_APP_AUDIO_CAPTURE = Build.VERSION_CODES.Q // API 29 (Android 10)
    const val API_FGS_MICROPHONE = Build.VERSION_CODES.R // API 30 (Android 11)
    const val API_SINGLE_APP_SCREEN_SHARE = Build.VERSION_CODES.UPSIDE_DOWN_CAKE // API 34 (Android 14)

    fun supportsAppAudioPlaybackCapture(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= API_APP_AUDIO_CAPTURE

    fun supportsSingleAppChoice(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= API_SINGLE_APP_SCREEN_SHARE

    fun supportsCapturedContentCallbacks(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= API_SINGLE_APP_SCREEN_SHARE

    fun foregroundServiceTypes(
        includeMicrophone: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Int {
        val baseType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        return if (includeMicrophone && sdkInt >= API_FGS_MICROPHONE) {
            baseType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            baseType
        }
    }

    fun createConsentIntent(manager: MediaProjectionManager): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            createUserChoiceIntentApi34(manager)
        } else {
            manager.createScreenCaptureIntent()
        }

    fun createProjectionCallback(
        onStop: () -> Unit,
        onResize: (width: Int, height: Int) -> Unit,
        onVisibilityChanged: (isVisible: Boolean) -> Unit,
    ): MediaProjection.Callback =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            createProjectionCallbackApi34(onStop, onResize, onVisibilityChanged)
        } else {
            object : MediaProjection.Callback() {
                override fun onStop() = onStop()
            }
        }

    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun createUserChoiceIntentApi34(manager: MediaProjectionManager): Intent =
        manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())

    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun createProjectionCallbackApi34(
        onStop: () -> Unit,
        onResize: (width: Int, height: Int) -> Unit,
        onVisibilityChanged: (isVisible: Boolean) -> Unit,
    ): MediaProjection.Callback = object : MediaProjection.Callback() {
        override fun onStop() = onStop()

        override fun onCapturedContentResize(width: Int, height: Int) {
            onResize(width, height)
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            onVisibilityChanged(isVisible)
        }
    }
}
