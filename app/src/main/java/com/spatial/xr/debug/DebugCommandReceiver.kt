package com.spatial.xr.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug-only BroadcastReceiver controlled via ADB:
 *   adb shell am broadcast -a com.spatial.xr.DEBUG_CMD --es cmd reset_scene --ei windows 1
 *   adb shell am broadcast -a com.spatial.xr.DEBUG_CMD --es cmd set_options --es mode ar --es visuals minimal --es preview on
 *   adb shell am broadcast -a com.spatial.xr.DEBUG_CMD --es cmd dump_state
 *   adb shell am broadcast -a com.spatial.xr.DEBUG_CMD --es cmd capture_frame --es path /sdcard/...
 *   adb shell am broadcast -a com.spatial.xr.DEBUG_CMD --es cmd start_record --es name test1
 *   adb shell am broadcast -a com.spatial.xr.DEBUG_CMD --es cmd stop_record
 */
class DebugCommandReceiver(
    private val handler: DebugCommandHandler
) : BroadcastReceiver() {

    companion object {
        const val ACTION_DEBUG_CMD = "com.spatial.xr.DEBUG_CMD"
        const val EXTRA_CMD = "cmd"
    }

    interface DebugCommandHandler {
        fun onResetScene(windowCount: Int)
        fun onSetOptions(
            mode: String?,
            visuals: String?,
            stereo: String?,
            preview: String?,
            poseMode: String?
        )
        fun onDumpState()
        fun onCaptureFrame(outputPath: String?)
        fun onStartRecord(traceName: String?) {}
        fun onStopRecord() {}
        fun onTuneTracking(params: Map<String, String>) {}
        fun onRecenter() {}
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null || intent.action != ACTION_DEBUG_CMD) return
        val cmd = intent.getStringExtra(EXTRA_CMD) ?: return
        val extras = mutableMapOf<String, String>()
        intent.extras?.keySet()?.forEach { key ->
            val v = intent.extras?.get(key)
            if (v != null) {
                extras[key] = v.toString()
            }
        }
        dispatch(cmd, extras)
    }

    fun dispatch(cmd: String, extras: Map<String, String> = emptyMap()): Boolean {
        when (cmd.lowercase()) {
            "reset_scene" -> {
                val count = extras["windows"]?.toIntOrNull()?.coerceIn(0, 6) ?: 1
                handler.onResetScene(count)
                return true
            }
            "set_options" -> {
                handler.onSetOptions(
                    mode = extras["mode"],
                    visuals = extras["visuals"],
                    stereo = extras["stereo"],
                    preview = extras["preview"],
                    poseMode = extras["pose"]
                )
                return true
            }
            "dump_state" -> {
                handler.onDumpState()
                return true
            }
            "capture_frame" -> {
                handler.onCaptureFrame(extras["path"])
                return true
            }
            "start_record" -> {
                handler.onStartRecord(extras["name"])
                return true
            }
            "stop_record" -> {
                handler.onStopRecord()
                return true
            }
            "tune_tracking" -> {
                handler.onTuneTracking(extras.filterKeys { it != EXTRA_CMD })
                return true
            }
            "recenter" -> {
                handler.onRecenter()
                return true
            }
            else -> return false
        }
    }
}
