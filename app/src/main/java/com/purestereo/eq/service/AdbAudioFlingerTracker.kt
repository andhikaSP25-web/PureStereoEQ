package com.purestereo.eq.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.compose.runtime.Immutable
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

@Immutable
data class AudioPipelineDiagnostics(
    val dumpPermissionGranted: Boolean = false,
    val conflictingOemEffects: List<String> = emptyList(),
    val bluetoothCodec: String? = null,
    val outputFormat: String? = null,
    val mixerType: String? = null,
    val lastUpdatedMillis: Long = 0L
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
     * Queries AudioPolicy, AudioFlinger, and AudioService for active media playback sessions.
     */
    fun pollActivePlaybackSessions(): List<DumpedAudioSession> {
        if (!isDumpPermissionGranted()) return emptyList()

        val found = LinkedHashMap<Int, DumpedAudioSession>()

        // 1. Parse `dumpsys media.audio_policy` (Android 11-16 structured active clients + exact UIDs & sample rates)
        runDumpsys("media.audio_policy")?.let { text ->
            for (s in parseAudioPolicyDump(text)) {
                if (s.sessionId > 0 && s.packageName != appContext.packageName) {
                    found[s.sessionId] = s
                }
            }
        }

        // 2. Parse `dumpsys media.audio_flinger` (live mixer/offload/direct output tracks across Android 9-16)
        runDumpsys("media.audio_flinger")?.let { text ->
            for (s in parseAudioFlingerDump(text)) {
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
            for (s in parseAudioServiceDump(text)) {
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
    internal fun parseAudioFlingerDump(dumpText: String): List<DumpedAudioSession> {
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
                val isNonMediaSystem = t.equals("1", ignoreCase = true) || // SYSTEM
                    t.equals("2", ignoreCase = true) || // RING
                    t.equals("4", ignoreCase = true) || // ALARM
                    t.equals("5", ignoreCase = true) || // NOTIFICATION
                    t.equals("0", ignoreCase = true)    // VOICE_CALL
                if (isNonMediaSystem) continue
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
    internal fun parseAudioPolicyDump(dumpText: String): List<DumpedAudioSession> {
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

    /**
     * Parses active `AudioPlaybackConfiguration` lines from `dumpsys audio` (`state:started` + `sessionId:` + `u/pid:`).
     */
    internal fun parseAudioServiceDump(dumpText: String): List<DumpedAudioSession> {
        val results = LinkedHashMap<Int, DumpedAudioSession>()
        for (raw in dumpText.lines()) {
            if (!raw.contains("state:started", ignoreCase = true)) continue
            if (raw.contains("USAGE_NOTIFICATION", ignoreCase = true) ||
                raw.contains("USAGE_VOICE_COMMUNICATION", ignoreCase = true)
            ) continue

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

    /**
     * Collects live ADB diagnostics from `media.audio_flinger` and `bluetooth_manager`:
     * - A2: Active conflicting OEM audio effects (Dolby Atmos, Dirac, Mi Sound, SoundAlive, etc.)
     * - A3: Native AudioFlinger PCM output format, mixer type, and active Bluetooth A2DP/LE codec
     */
    fun pollAudioPipelineDiagnostics(isBluetoothRouteActive: Boolean): AudioPipelineDiagnostics {
        val granted = isDumpPermissionGranted()
        if (!granted) {
            return AudioPipelineDiagnostics(dumpPermissionGranted = false)
        }

        val afDump = runDumpsys("media.audio_flinger")
        val btDump = if (isBluetoothRouteActive) runDumpsys("bluetooth_manager") else null

        val conflictingEffects = afDump?.let { parseConflictingOemEffects(it) }.orEmpty()
        val (outputFormat, mixerType) = afDump?.let { parseAudioPipelineFormatAndMixer(it) } ?: (null to null)
        val btCodec = if (isBluetoothRouteActive) {
            parseBluetoothCodecFromDump(btDump.orEmpty(), afDump)
        } else {
            null
        }

        return AudioPipelineDiagnostics(
            dumpPermissionGranted = true,
            conflictingOemEffects = conflictingEffects,
            bluetoothCodec = btCodec,
            outputFormat = outputFormat,
            mixerType = mixerType,
            lastUpdatedMillis = System.currentTimeMillis()
        )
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
        const val BREVENT_ANTI_KILL_CMD =
            "dumpsys deviceidle whitelist +com.purestereo.eq; cmd appops set com.purestereo.eq RUN_ANY_IN_BACKGROUND allow; am set-standby-bucket com.purestereo.eq active"

        private val effectHeaderRegex = Regex("""^\s*Effect\s+\d+\s*:""", RegexOption.IGNORE_CASE)
        private val effectNameLineRegex = Regex("""^\s*(?:Name|Effect\s+Name|Descriptor)\s*[:=]\s*(.+)$""", RegexOption.IGNORE_CASE)
        private val effectStateActiveRegex = Regex(
            """(?:^|\s)(?:State|Engine\s+state)\s*[:=]\s*(?:\d+\s*\()?(ACTIVE|ENABLED)\b|(?:^|\s)(?:Enabled|Active)\s*[:=]\s*(YES|TRUE|1|ON)\b""",
            RegexOption.IGNORE_CASE
        )
        private val effectStateInactiveRegex = Regex(
            """(?:^|\s)(?:State|Engine\s+state)\s*[:=]\s*(?:\d+\s*\()?(INACTIVE|IDLE|DISABLED|DESTROYED|STOPPED)\b|(?:^|\s)(?:Enabled|Active)\s*[:=]\s*(NO|FALSE|0|OFF)\b""",
            RegexOption.IGNORE_CASE
        )
        private val outputThreadTypeRegex = Regex("""type\s+\d+\s*\(([^)]+)\)""", RegexOption.IGNORE_CASE)
        private val formatLineRegex = Regex("""^\s*(?:HAL\s+|Mixer\s+)?Format\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
        private val codecNameRegex = Regex(
            """(?:codecName|mCodecType|codecType|Active\s+codec|Selected\s+codec|Codec)\s*[:=]\s*(?:\d+\s*\()?\s*(LDAC|LHDC(?:_V\d+)?|LLAC|APTX[_\s-]?ADAPTIVE|APTX[_\s-]?HD|APTX[_\s-]?TWS|APTX|LC3|OPUS|AAC|SBC)\b""",
            RegexOption.IGNORE_CASE
        )
        private val bitsPerSampleRegex = Regex(
            """(?:mBitsPerSample|bitsPerSample)\s*[:=]\s*(?:0x[0-9a-f]+\s*\()?(\d{2})""",
            RegexOption.IGNORE_CASE
        )
        private val ldacQualityRegex = Regex("""codecSpecific1\s*[:=]\s*(1000|1001|1002|1003)\b""", RegexOption.IGNORE_CASE)

        /**
         * Parses `dumpsys media.audio_flinger` Effect Chains to detect active OEM / third-party
         * audio effects that conflict with EqualizerSP (Dolby Atmos, Dirac, Mi Sound, SoundAlive, etc.).
         * Ignores inactive/disabled effects and EqualizerSP's own DynamicsProcessing / Visualizer.
         */
        fun parseConflictingOemEffects(audioFlingerDump: String): List<String> {
            if (audioFlingerDump.isBlank()) return emptyList()
            val found = LinkedHashSet<String>()
            var currentName: String? = null
            var currentActive: Boolean? = null

            fun flushCurrent() {
                val name = currentName
                if (name != null && currentActive == true) {
                    classifyConflictingEffectName(name)?.let { found.add(it) }
                }
                currentName = null
                currentActive = null
            }

            for (raw in audioFlingerDump.lines()) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) {
                    flushCurrent()
                    continue
                }
                if (trimmed.startsWith("Output thread", ignoreCase = true) ||
                    trimmed.startsWith("Input thread", ignoreCase = true) ||
                    trimmed.startsWith("Global session", ignoreCase = true) ||
                    trimmed.startsWith("Effect Chains", ignoreCase = true) ||
                    trimmed.startsWith("- Session", ignoreCase = true) ||
                    effectHeaderRegex.containsMatchIn(trimmed)
                ) {
                    flushCurrent()
                    continue
                }

                // Block-format effect name line
                effectNameLineRegex.find(trimmed)?.let { m ->
                    currentName = m.groupValues[1].trim()
                    return@let
                }

                // Block-format active/enabled state line
                if (currentName != null) {
                    when {
                        effectStateInactiveRegex.containsMatchIn(trimmed) -> currentActive = false
                        effectStateActiveRegex.containsMatchIn(trimmed) -> currentActive = true
                    }
                }

                // Single-line compact table format (e.g. `12  Dolby Atmos  ...  YES` or `ACTIVE`)
                if (currentName == null &&
                    (trimmed.contains(" YES", ignoreCase = true) || trimmed.contains(" ACTIVE", ignoreCase = true)) &&
                    !trimmed.contains(" NO", ignoreCase = true) &&
                    !trimmed.contains("INACTIVE", ignoreCase = true) &&
                    !trimmed.contains("DISABLED", ignoreCase = true)
                ) {
                    classifyConflictingEffectName(trimmed)?.let { found.add(it) }
                }
            }
            flushCurrent()
            return found.toList()
        }

        private fun classifyConflictingEffectName(rawName: String): String? {
            val lower = rawName.lowercase()
            // Never flag EqualizerSP's own effects or Android core mixer/voice plumbing
            if (lower.contains("dynamics processing") ||
                lower.contains("dynamicsprocessing") ||
                lower.contains("visualizer") ||
                lower.contains("downmix") ||
                lower.contains("haptic") ||
                lower.contains("acoustic echo") ||
                lower.contains("noise suppression") ||
                lower.contains("automatic gain") ||
                lower == "volume" ||
                lower.startsWith("volume ")
            ) {
                return null
            }

            return when {
                lower.contains("dolby") || Regex("""\b(dax\d*|dap)\b""").containsMatchIn(lower) -> "Dolby Atmos"
                lower.contains("dirac") -> "Dirac Audio"
                lower.contains("misound") || lower.contains("mi sound") ||
                    (lower.contains("xiaomi") && (lower.contains("sound") || lower.contains("audio"))) -> "Mi Sound"
                lower.contains("soundalive") || lower.contains("sound alive") ||
                    lower.contains("adaptsound") || lower.contains("adapt sound") -> "Samsung SoundAlive"
                lower.contains("dts:x") || lower.contains("dtsx") ||
                    lower.contains("dts audio") || lower.contains("dts sound") ||
                    Regex("""\bdts\b""").containsMatchIn(lower) -> "DTS Audio"
                lower.contains("oreality") || lower.contains("real sound") ||
                    lower.contains("realsound") || lower.contains("holo audio") ||
                    (lower.contains("oplus") && (lower.contains("audio") || lower.contains("sound") || lower.contains("effect"))) -> "Real Sound / OReality"
                lower.contains("histen") -> "Huawei Histen"
                lower.contains("maxxaudio") || lower.contains("waves") -> "Waves MaxxAudio"
                lower.contains("trubass") || lower.contains("wowhd") || Regex("""\bsrs\b""").containsMatchIn(lower) -> "SRS Audio"
                lower.contains("spatializer") || lower.contains("spatial audio") -> "Spatial Audio"
                lower.contains("viper") || lower.contains("jamesdsp") || lower.contains("musicfx") -> "Equalizer Lain Aktif"
                lower.contains("bass boost") || lower.contains("bassboost") ||
                    lower.contains("virtualizer") || lower.contains("reverb") -> "Efek Bass/Virtualizer HP"
                lower.contains("equalizer") -> "Equalizer Bawaan HP"
                else -> null
            }
        }

        /**
         * Parses active output thread PCM bit-depth format and mixer type from `dumpsys media.audio_flinger`.
         * Returns `outputFormat to mixerType` (e.g. `"PCM Float 32-bit" to "Fast Mixer"`).
         */
        fun parseAudioPipelineFormatAndMixer(audioFlingerDump: String): Pair<String?, String?> {
            if (audioFlingerDump.isBlank()) return null to null
            val sections = audioFlingerDump.split(Regex("""(?=Output thread\s+0x)""", RegexOption.IGNORE_CASE))
                .filter { it.trimStart().startsWith("Output thread", ignoreCase = true) }
            if (sections.isEmpty()) return null to null

            var bestScore = Int.MIN_VALUE
            var bestFormat: String? = null
            var bestMixer: String? = null

            for (section in sections) {
                val lines = section.lines()
                val header = lines.firstOrNull().orEmpty()
                val headerLower = header.lowercase()
                if (headerLower.contains("telephony") || headerLower.contains("voice_call")) continue

                val typeToken = outputThreadTypeRegex.find(header)?.groupValues?.getOrNull(1)?.uppercase().orEmpty()
                var standby = true
                var activeTrackCount = 0
                var hasFastMixerHot = false
                var hasFastMixer = false
                var formatLabel: String? = null

                for (line in lines) {
                    val t = line.trim()
                    if (t.startsWith("Standby:", ignoreCase = true)) {
                        val v = t.substringAfter(':').trim().lowercase()
                        standby = !(v == "no" || v == "false" || v == "0")
                    } else if (t.contains("Active tracks", ignoreCase = true)) {
                        val n = Regex("""(\d+)""").find(t.substringAfter("tracks", ""))?.groupValues?.getOrNull(1)?.toIntOrNull()
                        if (n != null && n > activeTrackCount) activeTrackCount = n
                    } else if (t.contains("FastMixer", ignoreCase = true)) {
                        hasFastMixer = true
                        if (t.contains("HOT", ignoreCase = true) || t.contains("ACTIVE", ignoreCase = true)) {
                            hasFastMixerHot = true
                        }
                    } else if (t.contains("Fast track", ignoreCase = true) && !t.contains("none", ignoreCase = true)) {
                        hasFastMixer = true
                    } else if (formatLabel == null) {
                        formatLineRegex.find(t)?.let { m ->
                            formatLabel = normalizeAudioFormat(m.groupValues[1])
                        }
                    }
                }

                val mixerLabel = when {
                    typeToken.contains("OFFLOAD") -> "Offload"
                    typeToken.contains("DIRECT") -> "Direct PCM"
                    typeToken.contains("MMAP") -> "AAudio MMAP"
                    typeToken.contains("MIXER") -> if (hasFastMixerHot || hasFastMixer) "Fast Mixer" else "Normal Mixer"
                    typeToken.isNotBlank() -> typeToken.lowercase().replaceFirstChar { it.uppercase() }
                    else -> null
                }

                if (formatLabel == null && mixerLabel == null) continue

                var score = 0
                if (!standby) score += 100
                if (activeTrackCount > 0) score += 50
                if (typeToken.contains("OFFLOAD") || typeToken.contains("DIRECT")) score += 20
                if (hasFastMixerHot) score += 15
                if (formatLabel != null) score += 10
                if (mixerLabel != null) score += 5

                if (score > bestScore) {
                    bestScore = score
                    bestFormat = formatLabel
                    bestMixer = mixerLabel
                }
            }
            return bestFormat to bestMixer
        }

        private fun normalizeAudioFormat(rawFormat: String): String? {
            val f = rawFormat.lowercase()
            return when {
                f.contains("float") || f.contains("0x5") -> "PCM Float 32-bit"
                f.contains("pcm32") || f.contains("pcm_32") || f.contains("0x3") -> "PCM 32-bit"
                f.contains("pcm24") || f.contains("pcm_24") || f.contains("8_24") || f.contains("0x4") || f.contains("0x6") -> "PCM 24-bit"
                f.contains("pcm16") || f.contains("pcm_16") || f.contains("0x1") -> "PCM 16-bit"
                else -> null
            }
        }

        /**
         * Parses the active Bluetooth A2DP / LE Audio codec (e.g. `LDAC 990kbps • 24-bit`,
         * `AAC • 16-bit`, `aptX HD`, `SBC`) from `dumpsys bluetooth_manager` (with optional
         * `media.audio_flinger` fallback). Skips selectable/supported capability lists.
         */
        fun parseBluetoothCodecFromDump(
            btManagerDump: String,
            audioFlingerDump: String? = null
        ): String? {
            fun extractFromLine(line: String): String? {
                val codecMatch = codecNameRegex.find(line) ?: return null
                val rawCodec = codecMatch.groupValues[1].uppercase().replace('-', '_').replace(' ', '_')
                val baseName = when {
                    rawCodec == "LDAC" -> {
                        val quality = ldacQualityRegex.find(line)?.groupValues?.getOrNull(1)
                        when (quality) {
                            "1000" -> "LDAC 990kbps"
                            "1001" -> "LDAC 660kbps"
                            "1002" -> "LDAC 330kbps"
                            else -> "LDAC"
                        }
                    }
                    rawCodec.startsWith("LHDC") || rawCodec == "LLAC" -> "LHDC"
                    rawCodec == "APTX_ADAPTIVE" -> "aptX Adaptive"
                    rawCodec == "APTX_HD" -> "aptX HD"
                    rawCodec.startsWith("APTX") -> "aptX"
                    rawCodec == "LC3" -> "LE Audio (LC3)"
                    rawCodec == "OPUS" -> "Opus"
                    rawCodec == "AAC" -> "AAC"
                    rawCodec == "SBC" -> "SBC"
                    else -> rawCodec
                }
                val bits = bitsPerSampleRegex.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.takeIf { it == 16 || it == 24 || it == 32 }
                return if (bits != null) "$baseName • ${bits}-bit" else baseName
            }

            if (btManagerDump.isNotBlank()) {
                val lines = btManagerDump.lines()
                // Pass 1: Explicit active/current codec config lines
                for (i in lines.indices) {
                    val line = lines[i].trim()
                    val lower = line.lowercase()
                    if (lower.contains("selectable") || lower.contains("localcapabilities") || lower.contains("defaultcodec")) {
                        continue
                    }
                    if (lower.contains("mcurrentcodecconfig") ||
                        lower.contains("current codec") ||
                        lower.contains("active codec") ||
                        lower.contains("selected codec")
                    ) {
                        val window = (i..minOf(i + 5, lines.lastIndex))
                            .joinToString(" ") { lines[it].trim() }
                        extractFromLine(window)?.let { return it }
                    }
                }
                // Pass 2: Active mCodecConfig line outside selectable lists
                for (line in lines) {
                    val t = line.trim()
                    val lower = t.lowercase()
                    if (lower.contains("selectable") || lower.contains("capabilities") || lower.contains("default")) continue
                    if (lower.contains("mcodecconfig") || lower.contains("codecname:")) {
                        extractFromLine(t)?.let { return it }
                    }
                }
            }

            // Pass 3: Fallback scan in media.audio_flinger for A2DP codec tags
            if (!audioFlingerDump.isNullOrBlank()) {
                for (line in audioFlingerDump.lines()) {
                    val lower = line.lowercase()
                    if (lower.contains("a2dp") || lower.contains("bt_codec")) {
                        extractFromLine(line)?.let { return it }
                    }
                }
            }
            return null
        }
    }
}
