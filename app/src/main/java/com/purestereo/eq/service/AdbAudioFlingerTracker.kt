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
 * AudioFlinger & AudioPolicy active playback session tracker powered by ADB `android.permission.DUMP`.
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
     * Queries AudioPolicy, AudioFlinger, and AudioService for active playback sessions.
     * When [includeNonCallSystemApps] is true (Output Global fallback if Session 0 is OEM-blocked),
     * captures all non-voice-call app & notification streams while always excluding phone calls.
     */
    fun pollActivePlaybackSessions(includeNonCallSystemApps: Boolean = false): List<DumpedAudioSession> {
        if (!isDumpPermissionGranted()) return emptyList()

        val found = LinkedHashMap<Int, DumpedAudioSession>()

        // 1. Parse `dumpsys media.audio_policy` (Android 11-16 structured active clients + exact UIDs & sample rates)
        runDumpsys("media.audio_policy")?.let { text ->
            for (s in parseAudioPolicyDump(text, includeNonCallSystemApps)) {
                if (s.sessionId > 0 && s.packageName != appContext.packageName) {
                    found[s.sessionId] = s
                }
            }
        }

        // 2. Parse `dumpsys media.audio_flinger` (live mixer/offload/direct output tracks across Android 9-16)
        runDumpsys("media.audio_flinger")?.let { text ->
            for (s in parseAudioFlingerDump(text, includeNonCallSystemApps)) {
                if (s.sessionId > 0 && s.packageName != appContext.packageName) {
                    val existing = found[s.sessionId]
                    if (existing == null) {
                        found[s.sessionId] = s
                    } else {
                        val bestPkg = if (existing.packageName.isBlank() || existing.packageName.startsWith("uid.")) {
                            s.packageName.ifBlank { existing.packageName }
                        } else {
                            existing.packageName
                        }
                        val bestSr = if (s.sampleRateHz in 8000..384000) s.sampleRateHz else existing.sampleRateHz
                        found[s.sessionId] = existing.copy(packageName = bestPkg, sampleRateHz = bestSr)
                    }
                }
            }
        }

        // 3. Supplement with `dumpsys audio` AudioPlaybackConfiguration entries (catches OEM offload players)
        runDumpsys("audio")?.let { text ->
            for (s in parseAudioServiceDump(text, includeNonCallSystemApps)) {
                if (s.sessionId > 0 && s.packageName != appContext.packageName && !found.containsKey(s.sessionId)) {
                    found[s.sessionId] = s
                }
            }
        }

        return found.values.toList()
    }

    private fun runDumpsys(serviceName: String): String? {
        var process: Process? = null
        var killerThread: Thread? = null
        return try {
            val proc = ProcessBuilder("dumpsys", serviceName)
                .redirectErrorStream(true)
                .start()
            process = proc

            // Guarantee readLine() never blocks indefinitely if an OEM audio HAL hangs
            val finished = java.util.concurrent.atomic.AtomicBoolean(false)
            killerThread = Thread {
                try {
                    Thread.sleep(1800L)
                    if (!finished.get()) {
                        proc.destroyForcibly()
                    }
                } catch (_: InterruptedException) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            val sb = StringBuilder(32768)
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                var line: String?
                var linesRead = 0
                while (reader.readLine().also { line = it } != null && linesRead < 25000) {
                    sb.append(line).append('\n')
                    linesRead++
                }
            }
            finished.set(true)
            killerThread.interrupt()
            proc.waitFor(400L, TimeUnit.MILLISECONDS)
            proc.destroy()
            sb.toString()
        } catch (t: Throwable) {
            Log.w(tag, "dumpsys $serviceName unavailable: ${t.message}")
            null
        } finally {
            killerThread?.interrupt()
            try {
                process?.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Parses active tracks and session UID map from `dumpsys media.audio_flinger`.
     * Handles column variations across Android 9-16 (`SR`, `SRate`, `SmpRate`, `SampleRate`,
     * dynamic `Global session refs:` column order, and PID vs UID in Tracks table).
     */
    internal fun parseAudioFlingerDump(
        dumpText: String,
        includeNonCallSystemApps: Boolean = false
    ): List<DumpedAudioSession> {
        val lines = dumpText.lines()
        val sessionToUid = HashMap<Int, Int>()
        val results = LinkedHashMap<Int, DumpedAudioSession>()

        // Pass 1: Extract "Global session refs:" table (e.g. `session pid uid` or `session cnt pid uid name`)
        var inSessionRefs = false
        var refSessionCol = 0
        var refUidCol = -1
        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("Global session refs", ignoreCase = true)) {
                inSessionRefs = true
                refSessionCol = 0
                refUidCol = -1
                continue
            }
            if (line.contains("session", ignoreCase = true) && line.contains("uid", ignoreCase = true)) {
                val cols = line.split(Regex("""\s+"""))
                val sIdx = cols.indexOfFirst { it.equals("session", ignoreCase = true) }
                val uIdx = cols.indexOfFirst { it.equals("uid", ignoreCase = true) }
                if (sIdx >= 0 && uIdx >= 0) {
                    inSessionRefs = true
                    refSessionCol = sIdx
                    refUidCol = uIdx
                    continue
                }
            }
            if (inSessionRefs) {
                if (line.isEmpty() || line.startsWith("Output thread") || line.startsWith("Input thread") || line.startsWith("Hardware")) {
                    inSessionRefs = false
                    continue
                }
                val parts = line.split(Regex("""\s+"""))
                val sid = parts.getOrNull(refSessionCol)?.toIntOrNull()
                val uid = if (refUidCol in parts.indices) {
                    parts[refUidCol].toIntOrNull()
                } else {
                    // Fallback: pick first integer >= 10000 after session column
                    parts.drop(1).firstNotNullOfOrNull { tok -> tok.toIntOrNull()?.takeIf { it >= 10000 } }
                }
                if (sid != null && sid > 0 && uid != null && uid > 0) {
                    sessionToUid[sid] = uid
                }
            }
        }

        // Pass 2: Parse Output Thread Tracks tables across Android 9-16
        var colActive = -1
        var colClient = -1
        var colSession = -1
        var colSampleRate = -1
        var colStreamType = -1
        var inTracksTable = false

        for (raw in lines) {
            val line = raw.trim()
            if (line.contains("Active", ignoreCase = true) &&
                line.contains("Session", ignoreCase = true) &&
                (line.contains("SR", ignoreCase = true) || line.contains("SmpRate", ignoreCase = true) || line.contains("SampleRate", ignoreCase = true))
            ) {
                val normalized = line
                    .replace("Port Id", "PortId", ignoreCase = true)
                    .replace("Chn mask", "ChnMask", ignoreCase = true)
                    .replace("Frame Cnt", "FrameCnt", ignoreCase = true)
                    .replace("Loop count", "LoopCount", ignoreCase = true)
                    .replace("L dB", "LdB", ignoreCase = true)
                    .replace("R dB", "RdB", ignoreCase = true)
                    .replace("VS dB", "VSdB", ignoreCase = true)
                    .replace("Main buf", "MainBuf", ignoreCase = true)
                    .replace("Aux buf", "AuxBuf", ignoreCase = true)
                val headers = normalized.split(Regex("""\s+"""))
                colActive = headers.indexOfFirst { it.equals("Active", ignoreCase = true) }
                colClient = headers.indexOfFirst { it.equals("Client", ignoreCase = true) || it.equals("Uid", ignoreCase = true) }
                colSession = headers.indexOfFirst { it.equals("Session", ignoreCase = true) }
                colSampleRate = headers.indexOfFirst {
                    it.equals("SR", ignoreCase = true) ||
                        it.equals("SRate", ignoreCase = true) ||
                        it.equals("SmpRate", ignoreCase = true) ||
                        it.equals("SampleRate", ignoreCase = true)
                }
                colStreamType = headers.indexOfFirst { it.equals("Type", ignoreCase = true) || it.equals("Stream", ignoreCase = true) }
                inTracksTable = colActive >= 0 && colSession >= 0
                continue
            }

            if (!inTracksTable) continue
            if (line.isEmpty() || line.startsWith("Output thread") || line.startsWith("Effect Chains") || line.startsWith("Normal mixer") || line.startsWith("Fast mixer")) {
                inTracksTable = false
                continue
            }

            val tokens = line.split(Regex("""\s+"""))
            val neededMax = maxOf(colActive, colSession)
            if (tokens.size <= neededMax) continue

            val activeToken = tokens[colActive]
            val isActive = activeToken.equals("yes", ignoreCase = true) || activeToken.equals("true", ignoreCase = true)
            if (!isActive) continue

            val sessionId = tokens[colSession].toIntOrNull() ?: continue
            if (sessionId <= 0) continue

            if (colStreamType in tokens.indices) {
                val t = tokens[colStreamType]
                val isVoiceCall = t.equals("0", ignoreCase = true) // VOICE_CALL: never disturb phone calls
                val isNonMediaSystem = t.equals("1", ignoreCase = true) || // SYSTEM
                    t.equals("2", ignoreCase = true) || // RING
                    t.equals("4", ignoreCase = true) || // ALARM
                    t.equals("5", ignoreCase = true)    // NOTIFICATION
                if (isVoiceCall || (!includeNonCallSystemApps && isNonMediaSystem)) continue
            }

            // Map sessionId -> UID first (in AudioFlinger Tracks table, `Client` is PID, not UID!)
            val mappedUid = sessionToUid[sessionId]
            val clientRaw = if (colClient in tokens.indices) tokens[colClient] else ""
            val clientNum = clientRaw.substringAfter('/').toIntOrNull() ?: clientRaw.toIntOrNull()
            val resolvedUid = when {
                mappedUid != null -> mappedUid
                clientNum != null && clientNum >= 10000 -> clientNum
                else -> 0
            }

            // Skip known system UIDs (1..9999) ONLY when sessionToUid explicitly identified a system UID
            if (mappedUid != null && mappedUid in 1..9999) continue

            val sampleRate = if (colSampleRate in tokens.indices) {
                tokens[colSampleRate].toIntOrNull()?.takeIf { it in 8000..384000 } ?: 48000
            } else {
                48000
            }

            val pkg = resolvePackageFromUid(resolvedUid)
            results[sessionId] = DumpedAudioSession(
                sessionId = sessionId,
                uid = resolvedUid,
                packageName = pkg,
                sampleRateHz = sampleRate,
                isActive = true
            )
        }

        return results.values.toList()
    }

    /**
     * Parses active clients from `dumpsys media.audio_policy` (Android 11-16).
     */
    internal fun parseAudioPolicyDump(
        dumpText: String,
        includeNonCallSystemApps: Boolean = false
    ): List<DumpedAudioSession> {
        val results = LinkedHashMap<Int, DumpedAudioSession>()
        val clientRegex = Regex(
            """Session ID:\s*(\d+);\s*uid\s+(\d+);\s*State:\s*Active(?:[^;\n]*;\s*(\d+))?""",
            RegexOption.IGNORE_CASE
        )

        for (match in clientRegex.findAll(dumpText)) {
            val sid = match.groupValues[1].toIntOrNull() ?: continue
            val uid = match.groupValues[2].toIntOrNull() ?: continue
            val sr = match.groupValues.getOrNull(3)?.toIntOrNull()?.takeIf { it in 8000..384000 } ?: 48000
            if (sid <= 0 || uid < 10000) continue

            val startIdx = (match.range.first - 220).coerceAtLeast(0)
            val endIdx = (match.range.last + 220).coerceAtMost(dumpText.length)
            val ctx = dumpText.substring(startIdx, endIdx)
            val isVoiceCall = ctx.contains("USAGE_VOICE_COMMUNICATION", ignoreCase = true)
            val isNonMediaUsage = ctx.contains("USAGE_NOTIFICATION", ignoreCase = true) ||
                ctx.contains("USAGE_ASSISTANCE_SONIFICATION", ignoreCase = true)
            if (isVoiceCall || (!includeNonCallSystemApps && isNonMediaUsage)) continue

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

    /**
     * Parses active `AudioPlaybackConfiguration` lines from `dumpsys audio` (`state:started` + `sessionId:` + `u/pid:`).
     */
    internal fun parseAudioServiceDump(
        dumpText: String,
        includeNonCallSystemApps: Boolean = false
    ): List<DumpedAudioSession> {
        val results = LinkedHashMap<Int, DumpedAudioSession>()
        for (raw in dumpText.lines()) {
            if (!raw.contains("state:started", ignoreCase = true)) continue
            if (raw.contains("USAGE_VOICE_COMMUNICATION", ignoreCase = true)) continue
            if (!includeNonCallSystemApps && raw.contains("USAGE_NOTIFICATION", ignoreCase = true)) continue

            val sidMatch = Regex("""sessionId:\s*(\d+)""", RegexOption.IGNORE_CASE).find(raw) ?: continue
            val sid = sidMatch.groupValues[1].toIntOrNull() ?: continue
            if (sid <= 0) continue

            val uidMatch = Regex("""u/pid:\s*(\d+)/\d+""", RegexOption.IGNORE_CASE).find(raw)
                ?: Regex("""uid:\s*(\d+)""", RegexOption.IGNORE_CASE).find(raw)
            val uid = uidMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            if (uid in 1..9999) continue

            results[sid] = DumpedAudioSession(
                sessionId = sid,
                uid = uid,
                packageName = resolvePackageFromUid(uid),
                sampleRateHz = 48000,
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
    }
}
