package com.parallelc.micts.ui.activity

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.parallelc.micts.BuildConfig
import com.parallelc.micts.R
import com.parallelc.micts.config.AppConfig.CONFIG_NAME
import com.parallelc.micts.config.AppConfig.DEFAULT_CONFIG
import com.parallelc.micts.config.AppConfig.DEFAULT_GOOGLE_HANDOFF_DELAY_MS
import com.parallelc.micts.config.AppConfig.MAX_GOOGLE_HANDOFF_DELAY_MS
import com.parallelc.micts.config.AppConfig.KEY_ASYNC_TRIGGER
import com.parallelc.micts.config.AppConfig.KEY_DEFAULT_DELAY
import com.parallelc.micts.config.AppConfig.KEY_GOOGLE_HANDOFF
import com.parallelc.micts.config.AppConfig.KEY_GOOGLE_HANDOFF_DELAY
import com.parallelc.micts.config.AppConfig.KEY_TILE_DELAY
import com.parallelc.micts.config.AppConfig.KEY_VIBRATE
import com.parallelc.micts.module
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.lsposed.hiddenapibypass.HiddenApiBypass

const val LOG_TAG = BuildConfig.APP_NAME

@SuppressLint("PrivateApi")
fun triggerCircleToSearch(entryPoint: Int, context: Context?, vibrate: Boolean): Boolean {
    val result =  runCatching {
        val bundle = Bundle()
        if (BuildConfig.APP_NAME == "MiCTS") {
            bundle.putLong("invocation_time_ms", SystemClock.elapsedRealtime())
            bundle.putInt("omni.entry_point", entryPoint)
            bundle.putBoolean("micts_trigger", true)
        }
        val iVimsClass = Class.forName("com.android.internal.app.IVoiceInteractionManagerService")
        val vis = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "voiceinteraction")
        val vims = Class.forName("com.android.internal.app.IVoiceInteractionManagerService\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, vis)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HiddenApiBypass.invoke(iVimsClass, vims, "showSessionFromSession", null, bundle, 7, "hyperOS_home") as Boolean
        } else {
            HiddenApiBypass.invoke(iVimsClass, vims, "showSessionFromSession", null, bundle, 7) as Boolean
        }
    }.onFailure { e ->
        val errMsg = "triggerCircleToSearch invoke omni failed: " + e.stackTraceToString()
        module?.log(Log.ERROR, LOG_TAG, errMsg) ?: Log.e(LOG_TAG, errMsg)
    }.getOrDefault(false)
    if (result && vibrate && context != null) {
        runCatching {
            (context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).run {
                val attr = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setFlags(128)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK), attr)
                } else {
                    vibrate(longArrayOf(0, 1, 75, 76), -1, attr)
                }
            }
        }.onFailure { e ->
            val errMsg = "triggerCircleToSearch vibrate failed: " + e.stackTraceToString()
            module?.log(Log.ERROR, LOG_TAG, errMsg) ?: Log.e(LOG_TAG, errMsg)
        }
    }
    return result
}

class MainActivity : ComponentActivity() {
    private val requestId = SystemClock.elapsedRealtimeNanos()
    private var handoffInProgress = false

    private val needsForegroundHandoff: Boolean
        get() = Build.VERSION.SDK_INT >= 37

    private fun trace(event: String, error: Exception? = null) {
        val message = "v=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) req=$requestId " +
            "t=${SystemClock.elapsedRealtime()} $event"
        if (error == null) Log.i("MiCTS-Handoff", message)
        else Log.w("MiCTS-Handoff", message, error)
    }

    @Suppress("DEPRECATION")
    private fun launchGoogleHandoff(): Boolean {
        val component = ComponentName(
            "com.google.android.googlequicksearchbox",
            "com.google.android.apps.gsa.assistant.handoff.AssistantHandoffActivity"
        )
        return try {
            val info = packageManager.getActivityInfo(component, 0)
            if (!info.enabled || !info.exported || !info.applicationInfo.enabled) {
                trace("handoff_unavailable disabled_or_not_exported fallback=original")
                false
            } else {
                // Set before startActivity: this Activity may stop as Google takes the foreground.
                handoffInProgress = true
                val googleVersion = packageManager.getPackageInfo(component.packageName, 0).versionName
                trace("handoff_launch_request google=$googleVersion")
                startActivity(Intent().setComponent(component).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
                ))
                // Acceptance is logged separately; it does not assert that Google's UI is ready.
                trace("handoff_launch_accepted")
                true
            }
        } catch (e: Exception) {
            handoffInProgress = false
            trace("handoff_unavailable fallback=original", e)
            false
        }
    }

    suspend fun delayAndTrigger(
        delayMs: Long,
        vibrate: Boolean,
        useGoogleHandoff: Boolean = false,
        handoffDelayMs: Long = DEFAULT_GOOGLE_HANDOFF_DELAY_MS
    ) {
        if (delayMs > 0) {
            delay(delayMs)
        }
        val handoffStarted = useGoogleHandoff && lifecycle.withResumed { launchGoogleHandoff() }
        if (handoffStarted) {
            // Give Google's launch transaction a main-loop turn before invoking CTS.
            // Keep this coroutine running when this Activity stops behind Google.
            val settleMs = handoffDelayMs.coerceIn(0L, MAX_GOOGLE_HANDOFF_DELAY_MS)
            trace("handoff_settle_begin ms=$settleMs")
            delay(settleMs)
        }
        fun invokeTrigger(): Boolean {
            trace("trigger_request handoff=$handoffStarted")
            return triggerCircleToSearch(1, this, vibrate).also {
                trace("trigger_return accepted=$it")
            }
        }
        val triggered = if (needsForegroundHandoff && !handoffStarted) {
            // A zero-delay launch from onCreate must still let the Activity resume first.
            lifecycle.withResumed { invokeTrigger() }
        } else {
            invokeTrigger()
        }
        if (!triggered) {
            Toast.makeText(this, getString(R.string.trigger_failed), Toast.LENGTH_SHORT).show()
        } else if (needsForegroundHandoff && !handoffStarted) {
            // Keep the previous path available when acceleration is disabled or unavailable.
            delay(500L)
        }
        trace("finish reason=${if (triggered) "trigger_dispatched" else "trigger_failed"}")
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        trace("activity_created intent_flags=0x${intent.flags.toString(16)}")
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        val prefs = getSharedPreferences(CONFIG_NAME, MODE_PRIVATE)
        val key = if (intent.getBooleanExtra("from_tile", false)) KEY_TILE_DELAY else KEY_DEFAULT_DELAY
        val delayMs = prefs.getLong(key, DEFAULT_CONFIG[key] as Long)
        val vibrate = prefs.getBoolean(KEY_VIBRATE, DEFAULT_CONFIG[KEY_VIBRATE] as Boolean)
        val useGoogleHandoff = BuildConfig.APP_NAME == "MiCTS" &&
            prefs.getBoolean(KEY_GOOGLE_HANDOFF, DEFAULT_CONFIG[KEY_GOOGLE_HANDOFF] as Boolean)
        val handoffDelayMs = prefs.getLong(KEY_GOOGLE_HANDOFF_DELAY, DEFAULT_GOOGLE_HANDOFF_DELAY_MS)
            .coerceIn(0L, MAX_GOOGLE_HANDOFF_DELAY_MS)
        trace("flow_begin handoff_enabled=$useGoogleHandoff configured_delay_ms=$delayMs handoff_delay_ms=$handoffDelayMs")

        // Android 17 needs the main looper free to deliver resume and session callbacks.
        if (useGoogleHandoff || needsForegroundHandoff || prefs.getBoolean(KEY_ASYNC_TRIGGER, DEFAULT_CONFIG[KEY_ASYNC_TRIGGER] as Boolean)) {
            lifecycleScope.launch {
                delayAndTrigger(delayMs, vibrate, useGoogleHandoff, handoffDelayMs)
            }
        } else {
            runBlocking {
                delayAndTrigger(delayMs, vibrate)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        trace("activity_paused handoff_in_progress=$handoffInProgress")
    }

    override fun onStop() {
        super.onStop()
        trace("activity_stopped handoff_in_progress=$handoffInProgress")
        // Preserve the old no-history cleanup except during the short Google handoff.
        if (!handoffInProgress && !isFinishing && !isChangingConfigurations) {
            trace("finish reason=left_before_handoff")
            finish()
        }
    }

    override fun onDestroy() {
        trace("activity_destroyed")
        super.onDestroy()
    }
}
