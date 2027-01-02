package com.purestereo.eq.service

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

@Immutable
data class HardwareTelemetrySnapshot(
    val cpuPercent: Int? = null,
    val liveFps: Int? = null,
    val ramPercent: Int? = null,
    val batteryTempCelsius: Float? = null
)

/**
 * Fast real-time Android Hardware Monitor (CPU %, Device FPS, RAM %, Battery Temperature).
 *
 * - **CPU**: `/proc/stat` kernel delta -> async ADB `dumpsys cpuinfo` (non-blocking) ->
 *   per-core `cpufreq/scaling_cur_freq` load -> app process CPU delta.
 * - **FPS**: Real device frame rate via `Choreographer.FrameCallback` using a zero-allocation
 *   500 ms sliding timestamp window so 60/90/120 Hz and drops update smoothly in real time.
 * - **RAM**: Official `ActivityManager.MemoryInfo` (100% accurate everywhere).
 * - **Temperature**: Strictly from official `BatteryManager.EXTRA_TEMPERATURE` (live broadcast +
 *   sticky read, fallback `/sys/class/power_supply/battery/temp`) so thermal throttling checks
 *   reflect true battery temperature rather than spiky CPU die sensors.
 *
 * Runs on `Dispatchers.IO` at ~350 ms cadence ONLY while the Equalizer tab is visible & enabled.
 */
class SystemHardwareMonitor(
    private val appContext: Context,
    private val adbTracker: AdbAudioFlingerTracker
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    private val _snapshot = MutableStateFlow(HardwareTelemetrySnapshot())
    val snapshot: StateFlow<HardwareTelemetrySnapshot> = _snapshot.asStateFlow()

    private var pollJob: Job? = null
    private var adbCpuJob: Job? = null
    private val running = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)

    // Previous /proc/stat & process CPU readings for delta calculation
    private var prevProcTotal: Long = -1L
    private var prevProcIdle: Long = -1L
    private var prevAppCpuMs: Long = -1L
    private var prevWallMs: Long = -1L
    @Volatile
    private var procStatReadable: Boolean = true

    // Async ADB cpuinfo cache (updated off the fast 350 ms loop so FPS/RAM/Temp never stall)
    private val cachedAdbCpuPct = AtomicReference<Int?>(null)

    // Live battery temperature updated immediately via ACTION_BATTERY_CHANGED broadcast
    private val latestBatteryTempC = AtomicReference<Float?>(null)
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: return
            normalizeBatteryTempTenths(tenths)?.let { latestBatteryTempC.set(it) }
        }
    }

    // Zero-allocation rolling 500 ms VSYNC timestamp ring buffer for snappy, rock-solid device FPS
    private val latestFps = AtomicInteger(0)
    private val fpsRing = LongArray(FPS_RING_CAPACITY)
    private var fpsRingHead = 0
    private var fpsRingCount = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val choreographerCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running.get()) return
            // Insert newest frame timestamp into circular buffer
            val writeIdx = (fpsRingHead + fpsRingCount) % FPS_RING_CAPACITY
            if (fpsRingCount < FPS_RING_CAPACITY) {
                fpsRing[writeIdx] = frameTimeNanos
                fpsRingCount++
            } else {
                fpsRing[fpsRingHead] = frameTimeNanos
                fpsRingHead = (fpsRingHead + 1) % FPS_RING_CAPACITY
            }
            // Evict timestamps older than 500 ms window
            val cutoffNs = frameTimeNanos - FPS_WINDOW_NS
            while (fpsRingCount > 2 && fpsRing[fpsRingHead] < cutoffNs) {
                fpsRingHead = (fpsRingHead + 1) % FPS_RING_CAPACITY
                fpsRingCount--
            }
            if (fpsRingCount >= 2) {
                val oldestNs = fpsRing[fpsRingHead]
                val spanNs = frameTimeNanos - oldestNs
                if (spanNs >= FPS_MIN_SPAN_NS) {
                    val fps = (((fpsRingCount - 1) * 1_000_000_000.0) / spanNs.toDouble())
                        .roundToInt()
                        .coerceIn(1, 240)
                    latestFps.set(fps)
                }
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        // Register live battery temperature receiver + prime initial sticky reading immediately
        try {
            val sticky = appContext.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            receiverRegistered.set(true)
            val tenths = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            normalizeBatteryTempTenths(tenths)?.let { latestBatteryTempC.set(it) }
        } catch (_: Throwable) {
            readBatteryTempStickyFallback()?.let { latestBatteryTempC.set(it) }
        }

        // Start real-time Choreographer device FPS tracker on Main Looper
        mainHandler.post {
            try {
                fpsRingHead = 0
                fpsRingCount = 0
                Choreographer.getInstance().postFrameCallback(choreographerCallback)
            } catch (_: Throwable) {
            }
        }

        // Fast non-blocking 350 ms real-time telemetry loop
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && running.get()) {
                _snapshot.value = collectFastSample()
                delay(FAST_POLL_INTERVAL_MS)
            }
        }

        // Independent async ADB cpuinfo sampler (only active when /proc/stat is SELinux-blocked & ADB granted)
        adbCpuJob?.cancel()
        adbCpuJob = scope.launch {
            while (isActive && running.get()) {
                if (!procStatReadable && adbTracker.isDumpPermissionGranted()) {
                    runQuickDumpsys("cpuinfo", 1200L)?.let { dump ->
                        parseDumpsysCpuInfoPercent(dump)?.let { cachedAdbCpuPct.set(it) }
                    }
                }
                delay(ADB_CPU_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        pollJob?.cancel()
        pollJob = null
        adbCpuJob?.cancel()
        adbCpuJob = null
        if (receiverRegistered.compareAndSet(true, false)) {
            try {
                appContext.unregisterReceiver(batteryReceiver)
            } catch (_: Throwable) {
            }
        }
        mainHandler.post {
            try {
                Choreographer.getInstance().removeFrameCallback(choreographerCallback)
            } catch (_: Throwable) {
            }
        }
    }

    private fun collectFastSample(): HardwareTelemetrySnapshot {
        val nowMs = SystemClock.elapsedRealtime()

        // 1. RAM (official ActivityManager.MemoryInfo — < 0.1 ms, 100% accurate)
        var ramPct: Int? = null
        try {
            val memInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memInfo)
            if (memInfo.totalMem > 0L) {
                val usedBytes = (memInfo.totalMem - memInfo.availMem).coerceAtLeast(0L)
                ramPct = ((usedBytes.toDouble() / memInfo.totalMem.toDouble()) * 100.0)
                    .roundToInt()
                    .coerceIn(0, 100)
            }
        } catch (_: Throwable) {
        }

        // 2. CPU (non-blocking fast path)
        val procCpu = readProcStatCpuPercent()
        val clockCpuPct = if (procCpu == null) readCpuFreqUtilization() else null
        val appCpuPct = if (procCpu == null) readAppProcessCpuPercent(nowMs) else null
        val adbCpu = if (procCpu == null && adbTracker.isDumpPermissionGranted()) cachedAdbCpuPct.get() else null

        val finalCpuPct = when {
            procCpu != null -> procCpu
            adbCpu != null -> adbCpu
            clockCpuPct != null -> maxOf(clockCpuPct, appCpuPct ?: 0).coerceIn(1, 100)
            appCpuPct != null -> appCpuPct
            else -> null
        }

        // 3. Real device FPS (rolling 500 ms VSYNC measurement)
        val fpsVal = latestFps.get().takeIf { it > 0 }

        // 4. Battery-ONLY temperature (never CPU die sensor!)
        val battTemp = latestBatteryTempC.get()
            ?: readBatteryTempStickyFallback()?.also { latestBatteryTempC.set(it) }
            ?: readBatterySysfsFallback()

        return HardwareTelemetrySnapshot(
            cpuPercent = finalCpuPct,
            liveFps = fpsVal,
            ramPercent = ramPct,
            batteryTempCelsius = battTemp
        )
    }

    private fun readProcStatCpuPercent(): Int? {
        return try {
            val firstLine = File("/proc/stat").bufferedReader().use { it.readLine() }
            if (firstLine == null) {
                procStatReadable = false
                return null
            }
            procStatReadable = true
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
            procStatReadable = false
            null
        }
    }

    private fun readCpuFreqUtilization(): Int? {
        var sumRatio = 0.0
        var ratioCores = 0

        for (i in 0 until coreCount) {
            val cur = readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq") ?: continue
            if (cur <= 0L) continue

            val maxFreq = readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                ?: readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_max_freq")
                ?: continue
            val minFreq = readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_min_freq")
                ?: readFirstLong("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_min_freq")
                ?: 0L

            if (maxFreq > minFreq && maxFreq > 0L) {
                val span = (maxFreq - minFreq).toDouble()
                val rawNorm = ((cur - minFreq).toDouble() / span).coerceIn(0.0, 1.0)
                val effective = (0.04 + 0.96 * rawNorm).coerceIn(0.0, 1.0)
                sumRatio += effective
                ratioCores++
            }
        }
        return if (ratioCores > 0) {
            ((sumRatio / ratioCores.toDouble()) * 100.0).roundToInt().coerceIn(1, 100)
        } else null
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

    private fun readBatteryTempStickyFallback(): Float? {
        return try {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return null
            val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            normalizeBatteryTempTenths(tenths)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readBatterySysfsFallback(): Float? {
        val raw = readFirstLong("/sys/class/power_supply/battery/temp") ?: return null
        return normalizeThermalValueCelsius(raw)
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

    companion object {
        private const val FAST_POLL_INTERVAL_MS = 350L
        private const val ADB_CPU_INTERVAL_MS = 1400L
        private const val FPS_RING_CAPACITY = 256
        private const val FPS_WINDOW_NS = 500_000_000L
        private const val FPS_MIN_SPAN_NS = 120_000_000L

        private val dumpsysCpuTotalRegex = Regex(
            """(\d+(?:\.\d+)?)%\s*TOTAL\s*:""",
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

        fun normalizeBatteryTempTenths(tenthsCelsius: Int): Float? {
            if (tenthsCelsius == Int.MIN_VALUE || tenthsCelsius <= 0) return null
            val c = tenthsCelsius / 10.0f
            return if (c in 10.0f..90.0f) c else null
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

        fun computeRollingFps(timestampsNs: LongArray, count: Int): Int? {
            if (count < 2 || count > timestampsNs.size) return null
            val spanNs = timestampsNs[count - 1] - timestampsNs[0]
            if (spanNs < FPS_MIN_SPAN_NS) return null
            return (((count - 1) * 1_000_000_000.0) / spanNs.toDouble())
                .roundToInt()
                .coerceIn(1, 240)
        }
    }
}
