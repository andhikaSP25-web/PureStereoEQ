package com.purestereo.eq.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class DumpedAudioSession(
    val sessionId: Int,
    val uid: Int,
    val packageName: String,
    val sampleRateHz: Int,
    val isActive: Boolean
)

/**
 * Poweramp-style Advanced Player Session Tracker powered by ADB `android.permission.DUMP`.
 *
 * Granted once via ADB (PC or LADB / Shizuku / Brevent):
 *   adb shell pm grant com.purestereo.eq android.permission.DUMP
 *
 * Reads active playback AudioSessionIds and exact hardware stream sample rates directly
 * from `dumpsys media.audio_flinger` and `dumpsys media.audio_policy` — without requiring
 * sensitive NotificationListener or Accessibility permissions (100% Google Play Protect safe).
 */
class AdbAudioFlingerTracker(
    private val appContext: Context
) {
    private val tag = "AdbAudioFlingerTracker"

    fun isDumpPermissionGranted(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.DUMP
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Queries AudioFlinger and AudioPolicy for currently active media playback sessions.
     * Returns empty list gracefully if DUMP permission is not yet granted.
     */
    fun pollActivePlaybackSessions(): List<DumpedAudioSession> {
        if (!isDumpPermissionGranted()) return emptyList()

        val found = LinkedHashMap<Int, DumpedAudioSession>()

        // 1. Parse `dumpsys media.audio_flinger` (most accurate: live tracks + exact sample rates + UIDs)
        runDumpsys("media.audio_flinger")?.let { text ->
            for (s in parseAudioFlingerDump(text)) {
                if (s.sessionId > 0 && s.packageName != appContext.packageName) {
                    found[s.sessionId] = s
                }
            }
        }

        // 2. Supplement with `dumpsys media.audio_policy` (Android 12-16 clean structured active clients)
        runDumpsys("media.audio_policy")?.let { text ->
            for (s in parseAudioPolicyDump(text)) {
                if (s.sessionId > 0 && s.packageName != appContext.packageName) {
                    val existing = found[s.sessionId]
                    if (existing == null) {
                        found[s.sessionId] = s
                    } else if (existing.packageName.startsWith("uid.") && !s.packageName.startsWith("uid.")) {
                        found[s.sessionId] = existing.copy(packageName = s.packageName)
                    }
                }
            }
        }

        return found.values.toList()
    }

    private fun runDumpsys(serviceName: String): String? {
        return try {
            val process = ProcessBuilder("dumpsys", serviceName)
                .redirectErrorStream(true)
                .start()
            val sb = StringBuilder(16384)
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                var linesRead = 0
                while (reader.readLine().also { line = it } != null && linesRead < 4000) {
                    sb.append(line).append('\n')
                    linesRead++
                }
            }
            process.waitFor(1200L, TimeUnit.MILLISECONDS)
            process.destroy()
            sb.toString()
        } catch (t: Throwable) {
            Log.w(tag, "dumpsys $serviceName unavailable: ${t.message}")
            null
        }
    }

    /**
     * Parses active tracks and session UID map from `dumpsys media.audio_flinger`.
     * Pure parser helper (internal for JUnit testing across Android 11-16 dump outputs).
     */
    internal fun parseAudioFlingerDump(dumpText: String): List<DumpedAudioSession> {
        val lines = dumpText.lines()
        val sessionToUid = HashMap<Int, Int>()
        val results = LinkedHashMap<Int, DumpedAudioSession>()

        // Pass 1: Extract "Global session refs:" table (`session cnt pid uid name`)
        var inSessionRefs = false
        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("Global session refs", ignoreCase = true) ||
                (line.contains("session") && line.contains("pid") && line.contains("uid"))
            ) {
                inSessionRefs = true
                continue
            }
            if (inSessionRefs) {
                if (line.isEmpty() || line.startsWith("Output thread") || line.startsWith("Input thread")) {
                    inSessionRefs = false
                    continue
                }
                val parts = line.split(Regex("""\s+"""))
                if (parts.size >= 4) {
                    val sid = parts[0].toIntOrNull()
                    val uid = parts[3].toIntOrNull()
                    if (sid != null && sid > 0 && uid != null && uid >= 10000) {
                        sessionToUid[sid] = uid
                    }
                }
            }
        }

        // Pass 2: Parse dynamic Output Thread Tracks tables (handles column variations across Android 10-16)
        var colActive = -1
        var colClient = -1
        var colSession = -1
        var colSampleRate = -1
        var colStreamType = -1
        var inTracksTable = false

        for (raw in lines) {
            val line = raw.trim()
            if (line.contains("Active") && line.contains("Session") &&
                (line.contains("SR") || line.contains("SmpRate") || line.contains("SampleRate"))
            ) {
                // Tokenize header (normalize multi-word headers like "Port Id", "Chn mask", "Active Client")
                val normalized = line
                    .replace("Port Id", "PortId", ignoreCase = true)
                    .replace("Chn mask", "ChnMask", ignoreCase = true)
                    .replace("Frame Cnt", "FrameCnt", ignoreCase = true)
                    .replace("Loop count", "LoopCount", ignoreCase = true)
                val headers = normalized.split(Regex("""\s+"""))
                colActive = headers.indexOfFirst { it.equals("Active", ignoreCase = true) }
                colClient = headers.indexOfFirst { it.equals("Client", ignoreCase = true) || it.equals("Uid", ignoreCase = true) }
                colSession = headers.indexOfFirst { it.equals("Session", ignoreCase = true) }
                colSampleRate = headers.indexOfFirst {
                    it.equals("SR", ignoreCase = true) ||
                        it.equals("SmpRate", ignoreCase = true) ||
                        it.equals("SampleRate", ignoreCase = true)
                }
                colStreamType = headers.indexOfFirst { it.equals("Type", ignoreCase = true) || it.equals("Stream", ignoreCase = true) }
                inTracksTable = colActive >= 0 && colSession >= 0
                continue
            }

            if (!inTracksTable) continue
            if (line.isEmpty() || line.startsWith("Output thread") || line.startsWith("Effect Chains") || line.startsWith("Normal mixer")) {
                inTracksTable = false
                continue
            }

            val tokens = line.split(Regex("""\s+"""))
            val neededMax = maxOf(colActive, colSession, colClient, colSampleRate)
            if (tokens.size <= neededMax) continue

            val activeToken = tokens[colActive]
            val isActive = activeToken.equals("yes", ignoreCase = true) || activeToken.equals("true", ignoreCase = true)
            if (!isActive) continue

            val sessionId = tokens[colSession].toIntOrNull() ?: continue
            if (sessionId <= 0) continue

            // Filter out non-media streams (e.g., system clicks/ringtones) when Type column is present
            if (colStreamType in tokens.indices) {
                val t = tokens[colStreamType]
                val isMediaLike = t.equals("MUSIC", ignoreCase = true) ||
                    t.equals("3", ignoreCase = true) ||
                    t.equals("A", ignoreCase = true) ||
                    t.equals("F", ignoreCase = true) ||
                    t.equals("T", ignoreCase = true) ||
                    t.equals("M", ignoreCase = true) ||
                    t.equals("O", ignoreCase = true) ||
                    t.equals("D", ignoreCase = true)
                if (!isMediaLike) continue
            }

            val clientRaw = if (colClient in tokens.indices) tokens[colClient] else ""
            val parsedUid = clientRaw.substringAfter('/').toIntOrNull()
                ?: clientRaw.toIntOrNull()
                ?: sessionToUid[sessionId]
                ?: 0

            val sampleRate = if (colSampleRate in tokens.indices) {
                tokens[colSampleRate].toIntOrNull()?.takeIf { it in 8000..384000 } ?: 48000
            } else {
                48000
            }

            // Skip system UI / audioserver internal sounds (UID < 10000) unless mapped
            if (parsedUid in 1..9999) continue

            val pkg = resolvePackageFromUid(parsedUid)
            results[sessionId] = DumpedAudioSession(
                sessionId = sessionId,
                uid = parsedUid,
                packageName = pkg,
                sampleRateHz = sampleRate,
                isActive = true
            )
        }

        return results.values.toList()
    }

    /**
     * Parses structured active clients from `dumpsys media.audio_policy` (Android 12-16):
     * e.g. `Port ID: 1050; Session ID: 1481; uid 10114; State: Active AUDIO_FORMAT_PCM_16_BIT; 48000; ...`
     */
    internal fun parseAudioPolicyDump(dumpText: String): List<DumpedAudioSession> {
        val results = LinkedHashMap<Int, DumpedAudioSession>()
        val clientRegex = Regex(
            """Session ID:\s*(\d+);\s*uid\s+(\d+);\s*State:\s*Active[^;\n]*;\s*(\d+)""",
            RegexOption.IGNORE_CASE
        )

        for (match in clientRegex.findAll(dumpText)) {
            val sid = match.groupValues[1].toIntOrNull() ?: continue
            val uid = match.groupValues[2].toIntOrNull() ?: continue
            val sr = match.groupValues[3].toIntOrNull()?.takeIf { it in 8000..384000 } ?: 48000
            if (sid <= 0 || uid < 10000) continue

            // Check nearby context for media/game usage (skip notification/system sounds if clearly marked)
            val startIdx = (match.range.first - 220).coerceAtLeast(0)
            val endIdx = (match.range.last + 220).coerceAtMost(dumpText.length)
            val ctx = dumpText.substring(startIdx, endIdx)
            val isNonMediaUsage = ctx.contains("USAGE_NOTIFICATION", ignoreCase = true) ||
                ctx.contains("USAGE_ASSISTANCE_SONIFICATION", ignoreCase = true) ||
                ctx.contains("USAGE_VOICE_COMMUNICATION", ignoreCase = true)
            if (isNonMediaUsage) continue

            results[sid] = DumpedAudioSession(
                sessionId = sid,
                uid = uid,
                packageName = resolvePackageFromUid(uid),
                sampleRateHz = sr,
                isActive = true
            )
        }
        return results.values.toList()
    }

    private fun resolvePackageFromUid(uid: Int): String {
        if (uid < 10000) return ""
        return try {
            val pkgs = appContext.packageManager.getPackagesForUid(uid)
            pkgs?.firstOrNull().orEmpty().ifBlank { "uid.$uid" }
        } catch (_: Throwable) {
            "uid.$uid"
        }
    }

    companion object {
        const val BREVENT_GRANT_DUMP_CMD = "pm grant com.purestereo.eq android.permission.DUMP"
        const val BREVENT_DISABLE_BT_ABS_VOL_CMD = "settings put secure bluetooth_disable_absolute_volume 1"
        const val ADB_GRANT_DUMP_CMD = "adb shell pm grant com.purestereo.eq android.permission.DUMP"
        const val ADB_DISABLE_BT_ABS_VOL_CMD = "adb shell settings put secure bluetooth_disable_absolute_volume 1"
    }
}
