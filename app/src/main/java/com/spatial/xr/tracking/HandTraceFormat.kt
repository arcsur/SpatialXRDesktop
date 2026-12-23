package com.spatial.xr.tracking

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/**
 * Compact JSONL trace schema for recording real VITURE hand/pose frames on device
 * and replaying them deterministically in headless JVM tests.
 */
object HandTraceFormat {

    data class HandTraceRecord(
        val timestampMs: Long,
        val frameSeq: Int = 0,
        val leftJoints63: FloatArray? = null,
        val rightJoints63: FloatArray? = null,
        val leftConfidence: Float = 0f,
        val rightConfidence: Float = 0f,
        val leftStereoDepth: Float = 0f,
        val rightStereoDepth: Float = 0f,
        val headPose7: FloatArray? = null // [px, py, pz, qw, qx, qy, qz]
    )

    fun serialize(record: HandTraceRecord): String {
        val obj = JSONObject()
        obj.put("t", record.timestampMs)
        obj.put("seq", record.frameSeq)
        if (record.leftJoints63 != null) {
            obj.put("l", floatArrayToJson(record.leftJoints63))
            obj.put("lc", round3(record.leftConfidence))
            obj.put("lsd", round3(record.leftStereoDepth))
        }
        if (record.rightJoints63 != null) {
            obj.put("r", floatArrayToJson(record.rightJoints63))
            obj.put("rc", round3(record.rightConfidence))
            obj.put("rsd", round3(record.rightStereoDepth))
        }
        if (record.headPose7 != null) {
            obj.put("hp", floatArrayToJson(record.headPose7))
        }
        return obj.toString()
    }

    fun deserialize(line: String): HandTraceRecord {
        val obj = JSONObject(line)
        return HandTraceRecord(
            timestampMs = obj.getLong("t"),
            frameSeq = obj.optInt("seq", 0),
            leftJoints63 = obj.optJSONArray("l")?.let { jsonToFloatArray(it) },
            rightJoints63 = obj.optJSONArray("r")?.let { jsonToFloatArray(it) },
            leftConfidence = obj.optDouble("lc", 0.0).toFloat(),
            rightConfidence = obj.optDouble("rc", 0.0).toFloat(),
            leftStereoDepth = obj.optDouble("lsd", 0.0).toFloat(),
            rightStereoDepth = obj.optDouble("rsd", 0.0).toFloat(),
            headPose7 = obj.optJSONArray("hp")?.let { jsonToFloatArray(it) }
        )
    }

    private fun round3(v: Float): Double = Math.round(v * 1000.0) / 1000.0

    private fun floatArrayToJson(arr: FloatArray): JSONArray {
        val out = JSONArray()
        for (v in arr) {
            out.put(Math.round(v * 10000.0) / 10000.0)
        }
        return out
    }

    private fun jsonToFloatArray(arr: JSONArray): FloatArray {
        return FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
    }
}

class TraceRecorder {
    private var writer: BufferedWriter? = null
    private var currentPath: String? = null
    private var frameCount: Int = 0

    @Synchronized
    fun isRecording(): Boolean = writer != null

    @Synchronized
    fun start(outputFile: File): String {
        stop()
        outputFile.parentFile?.mkdirs()
        writer = BufferedWriter(FileWriter(outputFile, false))
        currentPath = outputFile.absolutePath
        frameCount = 0
        return outputFile.absolutePath
    }

    @Synchronized
    fun record(entry: HandTraceFormat.HandTraceRecord) {
        val w = writer ?: return
        try {
            w.write(HandTraceFormat.serialize(entry))
            w.newLine()
            frameCount++
        } catch (_: Exception) {
            // Keep tracking uninterrupted on I/O failure
        }
    }

    @Synchronized
    fun stop(): Pair<String?, Int> {
        val path = currentPath
        val count = frameCount
        try {
            writer?.flush()
            writer?.close()
        } catch (_: Exception) {}
        writer = null
        currentPath = null
        frameCount = 0
        return Pair(path, count)
    }
}
