package com.purestereo.eq.service

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

@Immutable
data class HardwareTelemetrySnapshot(
    val cpuPercent: Int? = null,
    val cpuSource: String = "",
    val cpuClockMhz: Int? = null,
    val cpuCoreCount: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
    val gpuPercent: Int? = null,
    val gpuSource: String = "",
    val liveFps: Int? = null,
    val tempCelsius: Float? = null,
    val tempSource: String = "",
    val ramPercent: Int? = null,
    val ramUsedMb: Long = 0L,
    val ramTotalMb: Long = 0L,
    val adbEnhanced: Boolean = false
)

/**
 * Multi-tier high-accuracy Android Hardware Monitor (CPU, GPU/FPS, Temperature, RAM).
 *
 * Accuracy strategy across Android 9–16 (non-root):
 * - **RAM**: Official `ActivityManager.MemoryInfo` (100% accurate on all devices).
 * - **Temperature**: Priority 1: SoC/CPU sysfs thermal zones -> Priority 2: ADB `dumpsys thermalservice`
 *   -> Priority 3: Official `BatteryManager.EXTRA_TEMPERATURE` sensor (100% universal fallback).
 * - **CPU**: Priority 1: `/proc/stat` kernel jiffies delta -> Priority 2: ADB `dumpsys cpuinfo` kernel TOTAL%
 *   -> Priority 3: Real per-core `cpufreq/scaling_cur_freq` weighted load -> Priority 4: App process CPU delta.
 * - **GPU**: Priority 1: Qualcomm Adreno `kgsl-3d0/gpu_busy_percentage` & `gpubusy` -> Priority 2: MediaTek GED
 *   `gpu_loading` / ARM Mali `utilization` / Samsung Exynos `gpu_busy` -> Priority 3: GPU devfreq clock ratio
 *   -> Priority 4: ADB `dumpsys gpu` -> Fallback display: real live UI render FPS via `Choreographer`.
 *
 * Runs strictly on `Dispatchers.IO` ONLY while the Equalizer screen is visible & enabled (zero audio impact).
 */
class SystemHardwareMonitor(
    private val appContext: Context,
    private val adbTracker: AdbAudioFlingerTracker
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    private val _snapshot = MutableStateFlow(HardwareTelemetrySnapshot(cpuCoreCount = coreCount))
    val snapshot: StateFlow<HardwareTelemetrySnapshot> = _snapshot.asStateFlow()

    private var pollJob: Job? = null
    private val running = AtomicBoolean(false)

    // Previous /proc/stat jiffies for accurate delta computation
    private var prevProcTotal: Long = -1L
    private var prevProcIdle: Long = -1L
    private var prevAppCpuMs: Long = -1L
    private var prevWallMs: Long = -1L

    // Cached ADB cpuinfo / thermal readings (queried at lighter cadence to keep overhead tiny)
    private var cachedAdbCpuPct: Int? = null
    private var cachedAdbTempC: Float? = null
    private var cachedAdbTempSource: String = ""
    private var cachedAdbGpuPct: Int? = null
    private var lastAdbSampleElapsedMs: Long = 0L

    // Real live FPS counter via Choreographer (fallback when OS blocks GPU busy sysfs)
    private val latestFps = AtomicInteger(0)
    private var fpsWindowStartNs: Long = 0L
    private var fpsFrameCount: Int = 0
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val choreographerCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running.get()) return
            if (fpsWindowStartNs == 0L) {
                fpsWindowStartNs = frameTimeNanos
                fpsFrameCount = 0
            } else {
                fpsFrameCount++
                val elapsedNs = frameTimeNanos - fpsWindowStartNs
                if (elapsedNs >= 1_000_000_000L) {
                    val fps = ((fpsFrameCount * 1_000_000_000.0) / elapsedNs.toDouble())
                        .roundToInt()
                        .coerceIn(1, 240)
                    latestFps.set(fps)
                    fpsWindowStartNs = frameTimeNanos
                    fpsFrameCount = 0
                }
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        mainHandler.post {
            try {
                fpsWindowStartNs = 0L
                fpsFrameCount = 0
                Choreographer.getInstance().postFrameCallback(choreographerCallback)
            } catch (_: Throwable) {
            }
        }
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && running.get()) {
                val sample = collectSample()
                _snapshot.value = sample
                delay(1800L)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        pollJob?.cancel()
        pollJob = null
        mainHandler.post {
            try {
                Choreographer.getInstance().removeFrameCallback(choreographerCallback)
            } catch (_: Throwable) {
            }
        }
    }

    private fun collectSample(): HardwareTelemetrySnapshot {
        val dumpGranted = adbTracker.isDumpPermissionGranted()
        val nowMs = SystemClock.elapsedRealtime()

        // 1. RAM (official ActivityManager.MemoryInfo — 100% accurate everywhere)
        val memInfo = ActivityManager.MemoryInfo()
        var ramPct: Int? = null
        var ramUsedMb = 0L
        var ramTotalMb = 0L
        try {
            activityManager.getMemoryInfo(memInfo)
            if (memInfo.totalMem > 0L) {
                val usedBytes = (memInfo.totalMem - memInfo.availMem).coerceAtLeast(0L)
                ramTotalMb = memInfo.totalMem / (1024L * 1024L)
                ramUsedMb = usedBytes / (1024L * 1024L)
                ramPct = ((usedBytes.toDouble() / memInfo.totalMem.toDouble()) * 100.0)
                    .roundToInt()
                    .coerceIn(0, 100)
            }
        } catch (_: Throwable) {
        }

        // 2. Try fast direct sysfs / proc sensors first
        val procCpu = readProcStatCpuPercent()
        val (clockCpuPct, avgClockMhz) = readCpuFreqUtilizationAndClock()
        val appCpuPct = readAppProcessCpuPercent(nowMs)
        val sysfsGpu = readSysfsGpuPercent()
        val sysfsTemp = readSysfsThermalCelsius()

        // 3. When ADB DUMP is granted, supplement blocked sensors every 3.5 seconds
        val needAdbCpu = procCpu == null
        val needAdbTemp = sysfsTemp == null
        val needAdbGpu = sysfsGpu == null
        if (dumpGranted && (needAdbCpu || needAdbTemp || needAdbGpu) &&
            (lastAdbSampleElapsedMs == 0L || nowMs - lastAdbSampleElapsedMs >= 3500L)
        ) {
            lastAdbSampleElapsedMs = nowMs
            if (needAdbCpu) {
                runQuickDumpsys("cpuinfo", 1400L)?.let { dump ->
                    cachedAdbCpuPct = parseDumpsysCpuInfoPercent(dump)
                }
            }
            if (needAdbTemp) {
                runQuickDumpsys("thermalservice", 1200L)?.let { dump ->
                    val parsed = parseDumpsysThermalCelsius(dump)
                    if (parsed != null) {
                        cachedAdbTempC = parsed.first
                        cachedAdbTempSource = parsed.second
                    }
                }
            }
            if (needAdbGpu) {
                runQuickDumpsys("gpu", 1000L)?.let { dump ->
                    cachedAdbGpuPct = parseDumpsysGpuPercent(dump)
                }
            }
        }

        // Resolve best CPU metric
        val (finalCpuPct, cpuSrc) = when {
            procCpu != null -> procCpu to "Kernel"
            dumpGranted && cachedAdbCpuPct != null -> cachedAdbCpuPct to "ADB"
            clockCpuPct != null -> maxOf(clockCpuPct, appCpuPct ?: 0).coerceIn(1, 100) to "Clock"
            appCpuPct != null -> appCpuPct to "App"
            else -> null to ""
        }

        // Resolve best GPU metric
        val (finalGpuPct, gpuSrc) = when {
            sysfsGpu != null -> sysfsGpu.first to sysfsGpu.second
            dumpGranted && cachedAdbGpuPct != null -> cachedAdbGpuPct to "ADB"
            else -> null to ""
        }

        // Resolve best Temperature metric
        val batteryTemp = readBatteryTempCelsius()
        val (finalTempC, tempSrc) = when {
            sysfsTemp != null -> sysfsTemp.first to sysfsTemp.second
            dumpGranted && cachedAdbTempC != null -> cachedAdbTempC to cachedAdbTempSource
            batteryTemp != null -> batteryTemp to "Baterai"
            else -> null to ""
        }

        val fpsVal = latestFps.get().takeIf { it > 0 }
        val adbUsed = dumpGranted && (
            cpuSrc == "ADB" || gpuSrc == "ADB" || (sysfsTemp == null && cachedAdbTempC != null)
        )

        return HardwareTelemetrySnapshot(
            cpuPercent = finalCpuPct,
            cpuSource = cpuSrc,
            cpuClockMhz = avgClockMhz,
            cpuCoreCount = coreCount,
            gpuPercent = finalGpuPct,
            gpuSource = gpuSrc,
            liveFps = fpsVal,
            tempCelsius = finalTempC,
            tempSource = tempSrc,
            ramPercent = ramPct,
            ramUsedMb = ramUsedMb,
            ramTotalMb = ramTotalMb,
            adbEnhanced = adbUsed
        )
    }

    private fun readProcStatCpuPercent(): Int? {
        return try {
            val firstLine = File("/proc/stat").bufferedReader().use { it.readLine() } ?: return null
            val parsed = parseProcStatLine(firstLine) ?: return null
            val (total, idle) = parsed
            val prevT = prevProcTotal
            val prevI = prevProcIdle
            prevProcTotal = total
            prevProcIdle = idle
            if (prevT < 0L || total <= prevT) return null
            val dTotal = total - prevT
            val dIdle = (idle - prevI).coerceAtLeast(0L)
            (((dTotal - dIdle).toDouble() / dTotal.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readCpuFreqUtilizationAndClock(): Pair<Int?, Int?> {
        var sumRatio = 0.0
        var sumCurKhz = 0L
        var validCores = 0
        var ratioCores = 0

        for (i in 0 until coreCount) {
            val cur = readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq") ?: continue
            if (cur <= 0L) continue
            sumCurKhz += cur
            validCores++

            val maxFreq = readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                ?: readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_max_freq")
                ?: continue
            val minFreq = readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_min_freq")
                ?: readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_min_freq")
                ?: 0L

            if (maxFreq > minFreq && maxFreq > 0L) {
                val span = (maxFreq - minFreq).toDouble()
                val rawNorm = ((cur - minFreq).toDouble() / span).coerceIn(0.0, 1.0)
                // Add slight baseline floor for active OS scheduler tick when at min clock
                val effective = (0.04 + 0.96 * rawNorm).coerceIn(0.0, 1.0)
                sumRatio += effective
                ratioCores++
            }
        }
        val avgMhz = if (validCores > 0) ((sumCurKhz / validCores) / 1000L).toInt().takeIf { it > 0 } else null
        val pct = if (ratioCores > 0) {
            ((sumRatio / ratioCores.toDouble()) * 100.0).roundToInt().coerceIn(1, 100)
        } else null
        return pct to avgMhz
    }

    private fun readAppProcessCpuPercent(nowMs: Long): Int? {
        return try {
            val curCpu = Process.getElapsedCpuTime()
            val prevCpu = prevAppCpuMs
            val prevWall = prevWallMs
            prevAppCpuMs = curCpu
            prevWallMs = nowMs
            if (prevCpu < 0L || prevWall <= 0L || nowMs <= prevWall) return null
            val dCpu = (curCpu - prevCpu).coerceAtLeast(0L)
            val dWall = (nowMs - prevWall).coerceAtLeast(1L)
            ((dCpu.toDouble() / (dWall.toDouble() * coreCount.toDouble())) * 100.0)
                .roundToInt()
                .coerceIn(1, 100)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readSysfsGpuPercent(): Pair<Int, String>? {
        // 1. Qualcomm Adreno busy percentage
        readFirstLine("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage")?.let { raw ->
            parseSinglePercentToken(raw)?.let { return it to "Adreno" }
        }
        // 2. Qualcomm Adreno busy/total pair
        readFirstLine("/sys/class/kgsl/kgsl-3d0/gpubusy")?.let { raw ->
            parseBusyTotalPairPercent(raw)?.let { return it to "Adreno" }
        }
        // 3. MediaTek GED / Helio / Dimensity GPU loading
        readFirstLine("/sys/module/ged/parameters/gpu_loading")?.let { raw ->
            parseSinglePercentToken(raw)?.let { return it to "Mali/MTK" }
        }
        // 4. ARM Mali / Samsung Exynos GPU utilization
        val maliPaths = listOf(
            "/sys/class/misc/mali0/device/utilization" to "Mali",
            "/sys/devices/platform/mali/utilization" to "Mali",
            "/sys/kernel/gpu/gpu_busy" to "GPU",
            "/sys/devices/platform/18500000.mali/utilization" to "Mali"
        )
        for ((path, label) in maliPaths) {
            readFirstLine(path)?.let { raw ->
                parseSinglePercentToken(raw)?.let { return it to label }
            }
        }
        // 5. GPU devfreq clock scaling ratio fallback
        val devfreqPairs = listOf(
            "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq" to "/sys/class/kgsl/kgsl-3d0/devfreq/max_freq",
            "/sys/class/devfreq/gpufreq/cur_freq" to "/sys/class/devfreq/gpufreq/max_freq"
        )
        for ((curP, maxP) in devfreqPairs) {
            val cur = readFirstLong(curP) ?: continue
            val max = readFirstLong(maxP) ?: continue
            if (cur > 0L && max > 0L) {
                val pct = ((cur.toDouble() / max.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
                return pct to "GPU Clock"
            }
        }
        return null
    }

    private fun readSysfsThermalCelsius(): Pair<Float, String>? {
        return try {
            val thermalRoot = File("/sys/class/thermal")
            val zones = thermalRoot.listFiles { f -> f.isDirectory && f.name.startsWith("thermal_zone") }
                ?: return null

            var bestPriority = Int.MAX_VALUE
            var bestTemp: Float? = null
            var bestLabel = ""

            for (zone in zones) {
                val typeRaw = readFirstLine(File(zone, "type").path)?.lowercase() ?: continue
                val tempRaw = readFirstLong(File(zone, "temp").path) ?: continue
                val tempC = normalizeThermalValueCelsius(tempRaw) ?: continue

                val candidate = when {
                    typeRaw.contains("cpu") || typeRaw.contains("soc") || typeRaw.contains("tsens") ||
                        typeRaw.contains("mtktscpu") || typeRaw.contains("ap_ntc") -> 1 to "CPU"
                    typeRaw.contains("skin") || typeRaw.contains("quiet") || typeRaw.contains("xo-therm") -> 2 to "Perangkat"
                    typeRaw.contains("gpu") -> 3 to "GPU"
                    typeRaw.contains("battery") || typeRaw.contains("batt") -> 4 to "Baterai"
                    else -> null
                } ?: continue

                if (candidate.first < bestPriority) {
                    bestPriority = candidate.first
                    bestTemp = tempC
                    bestLabel = candidate.second
                }
            }
            if (bestTemp != null) bestTemp to bestLabel else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun readBatteryTempCelsius(): Float? {
        return try {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return null
            val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (tenths == Int.MIN_VALUE || tenths <= 0) return null
            val c = tenths / 10.0f
            if (c in 10.0f..95.0f) c else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFirstLine(path: String): String? {
        return try {
            val f = File(path)
            if (!f.canRead()) return null
            f.bufferedReader().use { it.readLine()?.trim() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFirstLong(path: String): Long? {
        val line = readFirstLine(path) ?: return null
        return line.split(Regex("""\s+""")).firstOrNull()?.toLongOrNull()
    }

    private fun runQuickDumpsys(serviceName: String, timeoutMs: Long): String? {
        var process: java.lang.Process? = null
        var killerThread: Thread? = null
        return try {
            val proc = ProcessBuilder("dumpsys", serviceName)
                .redirectErrorStream(true)
                .start()
            process = proc
            val finished = AtomicBoolean(false)
            killerThread = Thread {
                try {
                    Thread.sleep(timeoutMs)
                    if (!finished.get()) proc.destroyForcibly()
                } catch (_: InterruptedException) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            val sb = StringBuilder(8192)
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                var line: String?
                var linesRead = 0
                while (reader.readLine().also { line = it } != null && linesRead < 4000) {
                    sb.append(line).append('\n')
                    linesRead++
                }
            }
            finished.set(true)
            killerThread.interrupt()
            proc.waitFor(250L, TimeUnit.MILLISECONDS)
            proc.destroy()
            sb.toString()
        } catch (_: Throwable) {
            null
        } finally {
            killerThread?.interrupt()
            try {
                process?.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    fun getThermalStatusHint(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ""
        return try {
            when (powerManager.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "Normal"
                PowerManager.THERMAL_STATUS_LIGHT -> "Hangat"
                PowerManager.THERMAL_STATUS_MODERATE -> "Cukup Panas"
                PowerManager.THERMAL_STATUS_SEVERE,
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "Panas"
                else -> ""
            }
        } catch (_: Throwable) {
            ""
        }
    }

    companion object {
        private val dumpsysCpuTotalRegex = Regex(
            """(\d+(?:\.\d+)?)%\s*TOTAL\s*:""",
            RegexOption.IGNORE_CASE
        )
        private val dumpsysThermalEntryRegex = Regex(
            """Temperature\{[^}]*mValue\s*=\s*([+-]?\d+(?:\.\d+)?)[^}]*mType\s*=\s*(\d+)[^}]*mName\s*=\s*([^,}]+)""",
            RegexOption.IGNORE_CASE
        )
        private val dumpsysGpuBusyRegex = Regex(
            """(?:gpu[_\s-]?busy|gpu[_\s-]?load(?:ing)?|utilization)\s*[:=]\s*(\d+(?:\.\d+)?)\s*%?""",
            RegexOption.IGNORE_CASE
        )

        fun parseProcStatLine(line: String): Pair<Long, Long>? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("cpu ")) return null
            val nums = trimmed.split(Regex("""\s+""")).drop(1).mapNotNull { it.toLongOrNull() }
            if (nums.size < 4) return null
            val idle = nums[3] + (nums.getOrNull(4) ?: 0L)
            val total = nums.sum()
            return if (total > 0L) total to idle else null
        }

        fun parseDumpsysCpuInfoPercent(dumpText: String): Int? {
            if (dumpText.isBlank()) return null
            val match = dumpsysCpuTotalRegex.findAll(dumpText).lastOrNull() ?: return null
            val v = match.groupValues[1].toDoubleOrNull() ?: return null
            return v.roundToInt().coerceIn(0, 100)
        }

        fun parseDumpsysThermalCelsius(dumpText: String): Pair<Float, String>? {
            if (dumpText.isBlank()) return null
            var bestPriority = Int.MAX_VALUE
            var bestVal: Float? = null
            var bestLabel = ""

            for (m in dumpsysThermalEntryRegex.findAll(dumpText)) {
                val rawVal = m.groupValues[1].toFloatOrNull() ?: continue
                if (rawVal !in 10.0f..105.0f) continue
                val typeInt = m.groupValues[2].toIntOrNull() ?: -1
                val nameLower = m.groupValues[3].trim().lowercase()
                val (prio, lbl) = when {
                    typeInt == 0 || nameLower.contains("cpu") -> 1 to "CPU"
                    typeInt == 3 || nameLower.contains("skin") -> 2 to "Perangkat"
                    typeInt == 1 || nameLower.contains("gpu") -> 3 to "GPU"
                    typeInt == 2 || nameLower.contains("bat") -> 4 to "Baterai"
                    else -> continue
                }
                if (prio < bestPriority) {
                    bestPriority = prio
                    bestVal = rawVal
                    bestLabel = lbl
                }
            }
            return if (bestVal != null) bestVal to bestLabel else null
        }

        fun parseDumpsysGpuPercent(dumpText: String): Int? {
            if (dumpText.isBlank()) return null
            val match = dumpsysGpuBusyRegex.find(dumpText) ?: return null
            val v = match.groupValues[1].toDoubleOrNull() ?: return null
            return v.roundToInt().coerceIn(0, 100)
        }

        fun parseSinglePercentToken(raw: String): Int? {
            val cleaned = raw.replace("%", "").trim().split(Regex("""\s+""")).firstOrNull() ?: return null
            val num = cleaned.toDoubleOrNull() ?: return null
            return num.roundToInt().takeIf { it in 0..100 }
        }

        fun parseBusyTotalPairPercent(raw: String): Int? {
            val parts = raw.trim().split(Regex("""\s+""")).mapNotNull { it.toLongOrNull() }
            if (parts.size < 2 || parts[1] <= 0L) return null
            return ((parts[0].toDouble() / parts[1].toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        }

        fun normalizeThermalValueCelsius(raw: Long): Float? {
            val c = when {
                raw in 10000L..120000L -> raw / 1000.0f
                raw in 100L..1200L -> raw / 10.0f
                raw in 10L..105L -> raw.toFloat()
                else -> return null
            }
            return if (c in 10.0f..105.0f) c else null
        }
    }
}
