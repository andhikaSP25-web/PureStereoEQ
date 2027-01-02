package com.purestereo.eq.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.purestereo.eq.audio.BiquadDspMath
import com.purestereo.eq.audio.DualChannelDynamicsEngine
import com.purestereo.eq.model.ChannelPassFilterMode
import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.EqTopology
import com.purestereo.eq.model.FilterType
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.OutputDeviceProfile
import com.purestereo.eq.model.OutputRouteCategory
import com.purestereo.eq.model.StageResolutionMode
import com.purestereo.eq.model.StereoChannelMode
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.model.ThemeColorTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private val Context.eqDataStore: DataStore<Preferences> by preferencesDataStore(name = "pure_stereo_eq_store")

enum class TargetChannel {
    FOLLOW_MODE,
    LEFT,
    RIGHT,
    BOTH
}

class EqRepository(
    private val appContext: Context,
    private val engine: DualChannelDynamicsEngine
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val keyEqState = stringPreferencesKey("stereo_eq_state_v1")
    private val keyCustomPresets = stringPreferencesKey("custom_presets_v1")
    private val keyDeletedBuiltInIds = stringPreferencesKey("deleted_builtin_preset_ids_v1")
    private val keyPresetOrder = stringPreferencesKey("preset_order_v1")
    private val keyDeviceBindings = stringPreferencesKey("device_preset_bindings_v1")
    private val keyKnownBluetoothDevices = stringPreferencesKey("known_bluetooth_devices_v1")

    private val _state = MutableStateFlow(StereoEqState())
    val state: StateFlow<StereoEqState> = _state.asStateFlow()

    private val _customPresets = MutableStateFlow<List<StereoPreset>>(emptyList())
    val customPresets: StateFlow<List<StereoPreset>> = _customPresets.asStateFlow()

    private val _deletedBuiltInIds = MutableStateFlow<Set<String>>(emptySet())
    val deletedBuiltInIds: StateFlow<Set<String>> = _deletedBuiltInIds.asStateFlow()

    private val _presetOrderIds = MutableStateFlow<List<String>>(emptyList())
    val presetOrderIds: StateFlow<List<String>> = _presetOrderIds.asStateFlow()

    private val _deviceBindings = MutableStateFlow<Map<String, String>>(emptyMap())
    val deviceBindings: StateFlow<Map<String, String>> = _deviceBindings.asStateFlow()

    private val _knownBluetoothDevices = MutableStateFlow<Map<String, String>>(emptyMap())
    val knownBluetoothDevices: StateFlow<Map<String, String>> = _knownBluetoothDevices.asStateFlow()

    private val initialLoadComplete = CompletableDeferred<Unit>()
    private val hasUserCommitted = AtomicBoolean(false)
    private var saveDebounceJob: Job? = null

    @Volatile
    private var lastObservedRouteKey: String = ""

    @Volatile
    private var lastObservedDeviceKey: String = ""

    init {
        scope.launch {
            loadPersistedData()
            observeOutputDeviceAutoSwitch()
        }
    }

    suspend fun awaitInitialLoad() {
        initialLoadComplete.await()
    }

    private fun sanitizeProfile(profile: ChannelProfile): ChannelProfile {
        val canonicalQ = when (profile.graphicBands.size) {
            GraphicBandCount.BANDS_10.count -> GraphicBandCount.BANDS_10.baseQ
            GraphicBandCount.BANDS_15.count -> GraphicBandCount.BANDS_15.baseQ
            GraphicBandCount.BANDS_31.count -> GraphicBandCount.BANDS_31.baseQ
            else -> null
        }
        val upgradedBands = if (canonicalQ != null) {
            profile.graphicBands.map { b -> if (b.q == canonicalQ) b else b.copy(q = canonicalQ) }
        } else {
            profile.graphicBands
        }
        return profile.copy(
            trimDb = (kotlin.math.round(profile.trimDb * 10.0) / 10.0).coerceIn(ChannelProfile.VOL_MIN_DB, 0.0),
            bassToneDb = (kotlin.math.round(profile.bassToneDb * 10.0) / 10.0).coerceIn(0.0, 12.0),
            bassFreqHz = kotlin.math.round(profile.bassFreqHz).coerceIn(30.0, 250.0),
            trebleToneDb = 0.0,
            graphicBands = upgradedBands
        )
    }

    private fun migrateLegacyDeviceBindings(rawMap: Map<String, String>): Map<String, String> {
        if (rawMap.isEmpty()) return rawMap
        val migrated = LinkedHashMap<String, String>(rawMap.size + 4)
        migrated.putAll(rawMap)
        for ((k, presetId) in rawMap) {
            val lower = k.lowercase()
            val mappedRoute = when {
                lower == "builtin_speaker" || lower == "speaker" -> OutputRouteCategory.SPEAKER.routeKey
                lower.startsWith("wired_jack") -> OutputRouteCategory.WIRED.routeKey
                lower.startsWith("bluetooth_") -> OutputRouteCategory.BLUETOOTH.routeKey
                lower.startsWith("usb_dac") -> OutputRouteCategory.USB.routeKey
                else -> null
            }
            if (mappedRoute != null && !migrated.containsKey(mappedRoute)) {
                migrated[mappedRoute] = presetId
            }
        }
        return migrated
    }

    private fun recordBluetoothDeviceIfNamed(device: OutputDeviceProfile) {
        if (device.routeCategory != OutputRouteCategory.BLUETOOTH) return
        if (device.deviceKey == OutputRouteCategory.BLUETOOTH.routeKey || device.deviceKey.isBlank()) return
        val cleanName = device.displayName
            .removePrefix("${device.routeType} • ")
            .removePrefix("Bluetooth • ")
            .trim()
            .ifBlank { device.displayName }
        val current = _knownBluetoothDevices.value
        if (current[device.deviceKey] == cleanName) return

        val updated = LinkedHashMap<String, String>(current.size + 1)
        updated[device.deviceKey] = cleanName
        for ((k, v) in current) {
            if (k != device.deviceKey && updated.size < 20) {
                updated[k] = v
            }
        }
        _knownBluetoothDevices.value = updated
        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyKnownBluetoothDevices] = json.encodeToString(updated)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun loadPersistedData() {
        try {
            val prefs = appContext.eqDataStore.data.first()

            prefs[keyCustomPresets]?.let { raw ->
                _customPresets.value = json.decodeFromString<List<StereoPreset>>(raw)
            }

            prefs[keyDeletedBuiltInIds]?.let { raw ->
                _deletedBuiltInIds.value = json.decodeFromString<List<String>>(raw).toSet()
            }

            prefs[keyPresetOrder]?.let { raw ->
                _presetOrderIds.value = json.decodeFromString<List<String>>(raw)
            }

            var loadedBindings: Map<String, String> = emptyMap()
            prefs[keyDeviceBindings]?.let { raw ->
                loadedBindings = migrateLegacyDeviceBindings(json.decodeFromString<Map<String, String>>(raw))
                _deviceBindings.value = loadedBindings
            }

            prefs[keyKnownBluetoothDevices]?.let { raw ->
                _knownBluetoothDevices.value = json.decodeFromString<Map<String, String>>(raw)
            }

            prefs[keyEqState]?.let { raw ->
                val decodedRaw = json.decodeFromString<StereoEqState>(raw)
                val cleanName = if (decodedRaw.activePresetName.startsWith("Flat Reference")) {
                    "Flat"
                } else {
                    decodedRaw.activePresetName
                }
                val hadExplicitAutoFlag = raw.contains("\"autoDevicePresetEnabled\"")
                val autoDeviceEnabled = if (hadExplicitAutoFlag) {
                    decodedRaw.autoDevicePresetEnabled
                } else {
                    loadedBindings.isNotEmpty()
                }
                val decoded = decodedRaw.copy(
                    eqMode = EqMode.GRAPHIC,
                    activePresetName = cleanName,
                    leftChannel = sanitizeProfile(decodedRaw.leftChannel),
                    rightChannel = sanitizeProfile(decodedRaw.rightChannel),
                    eqScalePercent = decodedRaw.eqScalePercent.coerceIn(50, 200),
                    subsonicFreqHz = decodedRaw.subsonicFreqHz.coerceIn(20, 35),
                    autoDevicePresetEnabled = autoDeviceEnabled,
                    eqFaderColorIndex = decodedRaw.eqFaderColorIndex.coerceIn(0, 35),
                    leftChannelColorIndex = decodedRaw.leftChannelColorIndex.coerceIn(0, 35),
                    rightChannelColorIndex = decodedRaw.rightChannelColorIndex.coerceIn(0, 35),
                    curveAndMainRtaColorIndex = decodedRaw.curveAndMainRtaColorIndex.coerceIn(0, 35),
                    uiAccentColorIndex = decodedRaw.uiAccentColorIndex.coerceIn(0, 35)
                )
                if (!hasUserCommitted.get()) {
                    _state.value = decoded
                    engine.updateState(decoded, immediate = true)
                }
            } ?: run {
                engine.updateState(_state.value, immediate = true)
            }
        } catch (_: Throwable) {
            engine.updateState(_state.value, immediate = true)
        } finally {
            // Seed active device baseline BEFORE starting auto-switch observer so cold-start never overwrites unsaved tweaks
            val curDev = engine.telemetry.value.outputDevice
            recordBluetoothDeviceIfNamed(curDev)
            lastObservedRouteKey = curDev.routeCategory.routeKey
            lastObservedDeviceKey = curDev.deviceKey
            initialLoadComplete.complete(Unit)
        }
    }

    private fun resolveBoundPresetId(device: OutputDeviceProfile, bindings: Map<String, String>): String? {
        return resolveBoundPresetIdForDevice(device, bindings)
    }

    private fun observeOutputDeviceAutoSwitch() {
        scope.launch {
            engine.outputDeviceChanged.collect { device ->
                if (device == null) return@collect
                recordBluetoothDeviceIfNamed(device)
                val routeKey = device.routeCategory.routeKey
                if (routeKey == lastObservedRouteKey && device.deviceKey == lastObservedDeviceKey) {
                    return@collect
                }
                lastObservedRouteKey = routeKey
                lastObservedDeviceKey = device.deviceKey

                if (!_state.value.autoDevicePresetEnabled) return@collect
                val boundPresetId = resolveBoundPresetId(device, _deviceBindings.value) ?: return@collect
                if (boundPresetId == DEVICE_BINDING_MANUAL) return@collect

                val visibleBuiltIns = BuiltInPresets.all.filterNot { it.id in _deletedBuiltInIds.value }
                val preset = (_customPresets.value + visibleBuiltIns)
                    .firstOrNull { it.id == boundPresetId } ?: return@collect
                applyPresetInternal(preset, rememberForActiveDevice = false)
            }
        }
    }

    private fun commitState(transform: (StereoEqState) -> StereoEqState) {
        hasUserCommitted.set(true)
        val updated = _state.updateAndGet(transform)
        engine.updateState(updated)
        schedulePersist(updated)
    }

    private fun schedulePersist(snapshot: StereoEqState) {
        saveDebounceJob?.cancel()
        saveDebounceJob = scope.launch {
            delay(250L)
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyEqState] = json.encodeToString(snapshot)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun resolveEditTargets(current: StereoEqState, target: TargetChannel): Pair<Boolean, Boolean> {
        return when (target) {
            TargetChannel.BOTH -> true to true
            TargetChannel.LEFT -> true to false
            TargetChannel.RIGHT -> false to true
            TargetChannel.FOLLOW_MODE -> when (current.channelMode) {
                StereoChannelMode.LINKED, StereoChannelMode.SPLIT_VIEW -> true to true
                StereoChannelMode.LEFT_ONLY -> true to false
                StereoChannelMode.RIGHT_ONLY -> false to true
            }
        }
    }

    fun setMasterEnabled(enabled: Boolean) {
        commitState { it.copy(masterEnabled = enabled) }
        com.purestereo.eq.service.EqualizerQuickTileService.requestTileSync(appContext)
    }

    fun setChannelMode(mode: StereoChannelMode) {
        commitState { it.copy(channelMode = mode) }
    }

    fun setEqMode(mode: EqMode) {
        commitState { it.copy(eqMode = mode) }
    }

    fun setGraphicBandCount(newCount: GraphicBandCount) {
        commitState { current ->
            if (current.graphicBandCount == newCount &&
                current.leftChannel.graphicBands.size == newCount.count &&
                current.rightChannel.graphicBands.size == newCount.count
            ) {
                return@commitState current
            }

            val sr = engine.telemetry.value.sampleRateHz.toDouble()
            val remappedL = remapGraphicBands(current.leftChannel, newCount, current.smoothnessQMultiplier, sr)
            val remappedR = remapGraphicBands(current.rightChannel, newCount, current.smoothnessQMultiplier, sr)
            val nextLeftBase = current.leftChannel.copy(graphicBands = remappedL)
            val nextRightBase = current.rightChannel.copy(graphicBands = remappedR)
            val nextLeft = if (nextLeftBase.passFilterMode != ChannelPassFilterMode.NONE) {
                nextLeftBase.withPassFilterApplied(nextLeftBase.passFilterMode, -current.maxGainRangeDb)
            } else nextLeftBase
            val nextRight = if (nextRightBase.passFilterMode != ChannelPassFilterMode.NONE) {
                nextRightBase.withPassFilterApplied(nextRightBase.passFilterMode, -current.maxGainRangeDb)
            } else nextRightBase
            current.copy(
                graphicBandCount = newCount,
                leftChannel = nextLeft,
                rightChannel = nextRight
            )
        }
    }

    private fun remapGraphicBands(
        profile: ChannelProfile,
        newCount: GraphicBandCount,
        smoothness: Double,
        sampleRateHz: Double
    ): List<EqBand> {
        // Strip active LPF/HPF stopband pinning while remapping so the crossover rolloff never
        // gets baked into passband sliders when switching 10 / 15 / 31 bands.
        val cleanSourceBands = if (profile.passFilterMode == ChannelPassFilterMode.NONE) {
            profile.graphicBands
        } else {
            profile.graphicBands.map { b ->
                val inCut = when (profile.passFilterMode) {
                    ChannelPassFilterMode.LOW_PASS -> ChannelProfile.isInLowPassCutRange(b.frequencyHz)
                    ChannelPassFilterMode.HIGH_PASS -> ChannelProfile.isInHighPassCutRange(b.frequencyHz)
                    ChannelPassFilterMode.NONE -> false
                }
                if (inCut) b.copy(gainDb = 0.0) else b
            }
        }
        val evaluator = BiquadDspMath.createChannelEvaluator(
            channel = profile.copy(
                bassToneDb = 0.0,
                trebleToneDb = 0.0,
                graphicBands = cleanSourceBands,
                passFilterMode = ChannelPassFilterMode.NONE
            ),
            mode = EqMode.GRAPHIC,
            topology = _state.value.eqTopology,
            sampleRateHz = sampleRateHz,
            smoothnessQMultiplier = smoothness
        )
        return newCount.frequencies().mapIndexed { index, freq ->
            val sampledGain = evaluator(freq)
            val rounded = kotlin.math.round(sampledGain * 10.0) / 10.0
            EqBand(
                id = index,
                frequencyHz = freq,
                gainDb = rounded.coerceIn(-24.0, 24.0),
                q = newCount.baseQ,
                filterType = FilterType.PEAKING,
                enabled = true
            )
        }
    }

    fun updatePreamp(db: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) {
        val clamped = (kotlin.math.round(db * 10.0) / 10.0).coerceIn(-24.0, 12.0)
        commitState { current ->
            val (editL, editR) = resolveEditTargets(current, target)
            current.copy(
                leftChannel = if (editL) current.leftChannel.copy(preampDb = clamped) else current.leftChannel,
                rightChannel = if (editR) current.rightChannel.copy(preampDb = clamped) else current.rightChannel
            )
        }
    }

    fun updateChannelTrims(leftTrimDb: Double, rightTrimDb: Double) {
        val l = (kotlin.math.round(leftTrimDb * 10.0) / 10.0).coerceIn(ChannelProfile.VOL_MIN_DB, 0.0)
        val r = (kotlin.math.round(rightTrimDb * 10.0) / 10.0).coerceIn(ChannelProfile.VOL_MIN_DB, 0.0)
        commitState { current ->
            current.copy(
                leftChannel = current.leftChannel.copy(trimDb = l),
                rightChannel = current.rightChannel.copy(trimDb = r)
            )
        }
    }

    fun updateBassTone(
        gainDb: Double,
        freqHz: Double? = null,
        target: TargetChannel = TargetChannel.FOLLOW_MODE
    ) {
        val g = (kotlin.math.round(gainDb * 10.0) / 10.0).coerceIn(0.0, 12.0)
        commitState { current ->
            val (editL, editR) = resolveEditTargets(current, target)
            current.copy(
                leftChannel = if (editL) {
                    current.leftChannel.copy(
                        bassToneDb = g,
                        bassFreqHz = freqHz?.coerceIn(30.0, 250.0) ?: current.leftChannel.bassFreqHz
                    )
                } else current.leftChannel,
                rightChannel = if (editR) {
                    current.rightChannel.copy(
                        bassToneDb = g,
                        bassFreqHz = freqHz?.coerceIn(30.0, 250.0) ?: current.rightChannel.bassFreqHz
                    )
                } else current.rightChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    fun updateBassFreqHz(
        freqHz: Double,
        target: TargetChannel = TargetChannel.FOLLOW_MODE
    ) {
        val clampedHz = kotlin.math.round(freqHz).coerceIn(30.0, 250.0)
        commitState { current ->
            val (editL, editR) = resolveEditTargets(current, target)
            current.copy(
                leftChannel = if (editL) current.leftChannel.copy(bassFreqHz = clampedHz) else current.leftChannel,
                rightChannel = if (editR) current.rightChannel.copy(bassFreqHz = clampedHz) else current.rightChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    fun updateTrebleTone(
        gainDb: Double,
        freqHz: Double? = null,
        target: TargetChannel = TargetChannel.FOLLOW_MODE
    ) {
        val g = (kotlin.math.round(gainDb * 10.0) / 10.0).coerceIn(0.0, 12.0)
        commitState { current ->
            val (editL, editR) = resolveEditTargets(current, target)
            current.copy(
                leftChannel = if (editL) {
                    current.leftChannel.copy(
                        trebleToneDb = g,
                        trebleFreqHz = freqHz?.coerceIn(2500.0, 16000.0) ?: current.leftChannel.trebleFreqHz
                    )
                } else current.leftChannel,
                rightChannel = if (editR) {
                    current.rightChannel.copy(
                        trebleToneDb = g,
                        trebleFreqHz = freqHz?.coerceIn(2500.0, 16000.0) ?: current.rightChannel.trebleFreqHz
                    )
                } else current.rightChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    fun updateBandGain(
        bandIndex: Int,
        gainDb: Double,
        target: TargetChannel = TargetChannel.FOLLOW_MODE
    ) {
        commitState { current ->
            val limit = current.maxGainRangeDb
            val clamped = (kotlin.math.round(gainDb * 10.0) / 10.0).coerceIn(-limit, limit)
            val (editL, editR) = resolveEditTargets(current, target)

            fun updateProfile(profile: ChannelProfile): ChannelProfile {
                return when (current.eqMode) {
                    EqMode.GRAPHIC -> {
                        if (bandIndex !in profile.graphicBands.indices) return profile
                        val copy = profile.graphicBands.toMutableList()
                        val editedBand = copy[bandIndex]
                        copy[bandIndex] = editedBand.copy(gainDb = clamped)
                        val nextFilterMode = when (profile.passFilterMode) {
                            ChannelPassFilterMode.LOW_PASS ->
                                if (ChannelProfile.isInLowPassCutRange(editedBand.frequencyHz) && clamped > -limit + 0.05) {
                                    ChannelPassFilterMode.NONE
                                } else profile.passFilterMode
                            ChannelPassFilterMode.HIGH_PASS ->
                                if (ChannelProfile.isInHighPassCutRange(editedBand.frequencyHz) && clamped > -limit + 0.05) {
                                    ChannelPassFilterMode.NONE
                                } else profile.passFilterMode
                            ChannelPassFilterMode.NONE -> ChannelPassFilterMode.NONE
                        }
                        profile.copy(graphicBands = copy, passFilterMode = nextFilterMode)
                    }
                    EqMode.PARAMETRIC -> {
                        if (bandIndex !in profile.parametricBands.indices) return profile
                        val copy = profile.parametricBands.toMutableList()
                        copy[bandIndex] = copy[bandIndex].copy(gainDb = clamped)
                        profile.copy(parametricBands = copy)
                    }
                }
            }

            current.copy(
                leftChannel = if (editL) updateProfile(current.leftChannel) else current.leftChannel,
                rightChannel = if (editR) updateProfile(current.rightChannel) else current.rightChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    /**
     * Applies separate Left or Right channel Low-Pass (250Hz–20kHz all the way down)
     * or High-Pass (20Hz–200Hz all the way down) filter exclusively for LEFT / RIGHT mode.
     */
    fun applyChannelPassFilter(
        filterMode: ChannelPassFilterMode,
        target: TargetChannel = TargetChannel.FOLLOW_MODE
    ) {
        commitState { current ->
            val editLeftOnly = when (target) {
                TargetChannel.LEFT -> true
                TargetChannel.RIGHT -> false
                TargetChannel.FOLLOW_MODE -> when (current.channelMode) {
                    StereoChannelMode.LEFT_ONLY -> true
                    StereoChannelMode.RIGHT_ONLY -> false
                    else -> return@commitState current
                }
                TargetChannel.BOTH -> return@commitState current
            }
            val minSliderDb = -current.maxGainRangeDb
            if (editLeftOnly) {
                current.copy(
                    leftChannel = current.leftChannel.withPassFilterApplied(filterMode, minSliderDb),
                    activePresetName = markModifiedName(current.activePresetName)
                )
            } else {
                current.copy(
                    rightChannel = current.rightChannel.withPassFilterApplied(filterMode, minSliderDb),
                    activePresetName = markModifiedName(current.activePresetName)
                )
            }
        }
    }

    fun updateParametricBand(
        bandIndex: Int,
        updatedBand: EqBand,
        target: TargetChannel = TargetChannel.FOLLOW_MODE
    ) {
        commitState { current ->
            val (editL, editR) = resolveEditTargets(current, target)
            val sanitized = updatedBand.copy(
                frequencyHz = updatedBand.frequencyHz.coerceIn(20.0, 20000.0),
                gainDb = (kotlin.math.round(updatedBand.gainDb * 10.0) / 10.0)
                    .coerceIn(-current.maxGainRangeDb, current.maxGainRangeDb),
                q = (kotlin.math.round(updatedBand.q * 100.0) / 100.0).coerceIn(0.1, 12.0)
            )

            fun applyTo(profile: ChannelProfile): ChannelProfile {
                if (bandIndex !in profile.parametricBands.indices) return profile
                val list = profile.parametricBands.toMutableList()
                list[bandIndex] = sanitized.copy(id = bandIndex)
                return profile.copy(parametricBands = list)
            }

            current.copy(
                leftChannel = if (editL) applyTo(current.leftChannel) else current.leftChannel,
                rightChannel = if (editR) applyTo(current.rightChannel) else current.rightChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    fun addParametricBand() {
        commitState { current ->
            fun appendBand(profile: ChannelProfile): ChannelProfile {
                if (profile.parametricBands.size >= 16) return profile
                val nextId = profile.parametricBands.size
                val list = profile.parametricBands + EqBand(
                    id = nextId,
                    frequencyHz = 1000.0,
                    gainDb = 0.0,
                    q = 1.41,
                    filterType = FilterType.PEAKING,
                    enabled = true
                )
                return profile.copy(parametricBands = list)
            }
            current.copy(
                eqMode = EqMode.PARAMETRIC,
                leftChannel = appendBand(current.leftChannel),
                rightChannel = appendBand(current.rightChannel)
            )
        }
    }

    fun removeParametricBand(bandIndex: Int) {
        commitState { current ->
            fun removeAt(profile: ChannelProfile): ChannelProfile {
                if (profile.parametricBands.size <= 2 || bandIndex !in profile.parametricBands.indices) return profile
                val list = profile.parametricBands.toMutableList().apply { removeAt(bandIndex) }
                    .mapIndexed { idx, band -> band.copy(id = idx) }
                return profile.copy(parametricBands = list)
            }
            current.copy(
                leftChannel = removeAt(current.leftChannel),
                rightChannel = removeAt(current.rightChannel)
            )
        }
    }

    fun setAutoPreampHeadroom(enabled: Boolean) {
        commitState { it.copy(autoPreampHeadroom = enabled) }
    }

    fun setSafetyCeilingLimiter(enabled: Boolean) {
        commitState { it.copy(safetyCeilingLimiter = enabled) }
    }

    fun setSmoothnessQMultiplier(multiplier: Double) {
        commitState { it.copy(smoothnessQMultiplier = multiplier.coerceIn(0.55, 1.50)) }
    }

    fun setGlobalMixFallback(enabled: Boolean) {
        hasUserCommitted.set(true)
        val updated = _state.updateAndGet { it.copy(globalMixFallback = enabled) }
        engine.updateState(updated, immediate = true)
        schedulePersist(updated)
    }

    fun setMaxGainRangeDb(rangeDb: Double) {
        val valid = if (rangeDb > 18.0) 24.0 else 15.0
        commitState { cur ->
            fun syncRange(profile: ChannelProfile): ChannelProfile {
                val clampedBands = profile.graphicBands.map { b ->
                    b.copy(gainDb = b.gainDb.coerceIn(-valid, valid))
                }
                val base = profile.copy(graphicBands = clampedBands)
                return if (base.passFilterMode != ChannelPassFilterMode.NONE) {
                    base.withPassFilterApplied(base.passFilterMode, -valid)
                } else {
                    base
                }
            }
            cur.copy(
                maxGainRangeDb = valid,
                leftChannel = syncRange(cur.leftChannel),
                rightChannel = syncRange(cur.rightChannel)
            )
        }
    }

    fun setStartOnBoot(enabled: Boolean) {
        commitState { it.copy(startOnBoot = enabled) }
    }

    fun setKeepScreenOn(enabled: Boolean) {
        commitState { it.copy(keepScreenOn = enabled) }
    }

    fun setFftBlockSize(blockSize: FftBlockSize) {
        commitState { it.copy(fftBlockSize = blockSize) }
    }

    fun setEqTopology(topology: EqTopology) {
        commitState { it.copy(eqTopology = topology) }
    }

    fun setStageResolutionMode(mode: StageResolutionMode) {
        commitState {
            it.copy(
                stageResolutionMode = mode,
                dualStageStaggeredEq = mode != StageResolutionMode.SINGLE_32
            )
        }
    }

    fun setDualStageStaggeredEq(enabled: Boolean) {
        setStageResolutionMode(if (enabled) StageResolutionMode.TRIPLE_94 else StageResolutionMode.SINGLE_32)
    }

    fun setCombinedRtaEnabled(enabled: Boolean) {
        commitState { it.copy(combinedRtaEnabled = enabled) }
    }

    fun setLiveSpectrumEnabled(enabled: Boolean) {
        commitState { it.copy(liveSpectrumEnabled = enabled) }
    }

    fun setOutputPeakMeterEnabled(enabled: Boolean) {
        commitState { it.copy(outputPeakMeterEnabled = enabled) }
    }

    fun setSlidersLocked(locked: Boolean) {
        commitState { it.copy(slidersLocked = locked) }
    }

    fun setEqScalePercent(percent: Int) {
        val clamped = percent.coerceIn(50, 200)
        commitState { it.copy(eqScalePercent = clamped) }
    }

    fun setSubsonicEnabled(enabled: Boolean) {
        commitState { it.copy(subsonicEnabled = enabled) }
    }

    fun setSubsonicFreqHz(freqHz: Int) {
        val clamped = freqHz.coerceIn(20, 35)
        commitState { it.copy(subsonicFreqHz = clamped) }
    }

    fun setAutoDevicePresetEnabled(enabled: Boolean) {
        commitState { it.copy(autoDevicePresetEnabled = enabled) }
        if (enabled) {
            val activeRouteKey = engine.telemetry.value.outputDevice.routeCategory.routeKey
            if (!_deviceBindings.value.containsKey(activeRouteKey)) {
                val activeBaseName = _state.value.activePresetName.removeSuffix(" *")
                findPresetByNameIgnoreCase(activeBaseName)?.let { matched ->
                    rememberPresetForActiveRouteIfAuto(matched.id)
                }
            }
        }
    }

    fun setThemeColorIndex(target: ThemeColorTarget, colorIndex: Int) {
        val idx = colorIndex.coerceIn(0, 35)
        commitState { cur ->
            when (target) {
                ThemeColorTarget.EQ_FADERS -> cur.copy(eqFaderColorIndex = idx)
                ThemeColorTarget.LEFT_CHANNEL -> cur.copy(leftChannelColorIndex = idx)
                ThemeColorTarget.RIGHT_CHANNEL -> cur.copy(rightChannelColorIndex = idx)
                ThemeColorTarget.CURVE_MAIN_RTA -> cur.copy(curveAndMainRtaColorIndex = idx)
                ThemeColorTarget.UI_ACCENT -> cur.copy(uiAccentColorIndex = idx)
            }
        }
    }

    fun resetThemeColors() {
        commitState {
            it.copy(
                eqFaderColorIndex = StereoEqState.DEFAULT_FADER_COLOR_INDEX,
                leftChannelColorIndex = StereoEqState.DEFAULT_LEFT_COLOR_INDEX,
                rightChannelColorIndex = StereoEqState.DEFAULT_RIGHT_COLOR_INDEX,
                curveAndMainRtaColorIndex = StereoEqState.DEFAULT_CURVE_COLOR_INDEX,
                uiAccentColorIndex = StereoEqState.DEFAULT_UI_ACCENT_COLOR_INDEX
            )
        }
    }

    /**
     * Restores all app settings, audio quality options, and theme colors back to fresh-install
     * defaults without deleting any saved user presets.
     */
    fun resetAppSettingsToDefaults() {
        hasUserCommitted.set(true)
        val defaults = StereoEqState(appLanguage = _state.value.appLanguage)
        _state.value = defaults
        engine.updateState(defaults, immediate = true)
        schedulePersist(defaults)
    }

    fun setAdbDumpTrackingEnabled(enabled: Boolean) {
        commitState { it.copy(adbDumpTrackingEnabled = enabled) }
    }

    fun setHardwareMonitorEnabled(enabled: Boolean) {
        commitState { it.copy(hardwareMonitorEnabled = enabled) }
    }

    fun setAppLanguage(language: com.purestereo.eq.model.AppLanguage) {
        commitState { it.copy(appLanguage = language) }
        com.purestereo.eq.service.EqualizerQuickTileService.requestTileSync(appContext)
    }

    fun setHeadroomMarginDb(marginDb: Double) {
        val clamped = (kotlin.math.round(marginDb * 10.0) / 10.0).coerceIn(-6.0, 0.0)
        commitState { it.copy(headroomMarginDb = clamped) }
    }

    /**
     * One-tap studio alignment: sets manual Preamp so the composite Cascade EQ peak
     * sits cleanly at exact 0.0 dB (respecting eqScalePercent, Sub-Sonic HPF, and relative L/R trim balance).
     */
    fun snapPreampToZeroDb(targetCeilingDb: Double = 0.0) {
        commitState { current ->
            val sr = engine.telemetry.value.sampleRateHz.toDouble()
            val (specL, specR) = BiquadDspMath.computeStereoDynamicsSpecs(
                left = current.leftChannel.scaledForDsp(current.eqScalePercent).copy(preampDb = 0.0),
                right = current.rightChannel.scaledForDsp(current.eqScalePercent).copy(preampDb = 0.0),
                mode = current.eqMode,
                topology = current.eqTopology,
                smoothnessQMultiplier = current.smoothnessQMultiplier,
                autoPreampHeadroom = false,
                headroomMarginDb = 0.0,
                sampleRateHz = sr,
                stageMode = current.stageResolutionMode,
                subsonicEnabled = current.subsonicEnabled,
                subsonicFreqHz = current.subsonicFreqHz.toDouble(),
                fftBlockSize = engine.telemetry.value.activeFftBlockSize
            )
            val leftRawPeak = if (current.leftChannel.isChannelMuted) Double.NEGATIVE_INFINITY
            else specL.rawPeakDb + current.leftChannel.trimDb
            val rightRawPeak = if (current.rightChannel.isChannelMuted) Double.NEGATIVE_INFINITY
            else specR.rawPeakDb + current.rightChannel.trimDb
            val worstRawPeak = kotlin.math.max(leftRawPeak, rightRawPeak)
            if (!worstRawPeak.isFinite()) return@commitState current

            val exactPreamp = (kotlin.math.round((targetCeilingDb - worstRawPeak) * 10.0) / 10.0)
                .coerceIn(-24.0, 12.0)
            current.copy(
                leftChannel = current.leftChannel.copy(preampDb = exactPreamp),
                rightChannel = current.rightChannel.copy(preampDb = exactPreamp)
            )
        }
    }

    // --- Dual-Channel Stereo Operations ---

    fun copyLeftToRight() {
        commitState { current ->
            current.copy(
                rightChannel = current.leftChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    fun copyRightToLeft() {
        commitState { current ->
            current.copy(
                leftChannel = current.rightChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    fun swapLeftAndRight() {
        commitState { current ->
            current.copy(
                leftChannel = current.rightChannel,
                rightChannel = current.leftChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    fun smoothActiveChannelCurve(target: TargetChannel = TargetChannel.FOLLOW_MODE) {
        commitState { current ->
            val (editL, editR) = resolveEditTargets(current, target)
            fun smooth(profile: ChannelProfile): ChannelProfile {
                if (current.eqMode != EqMode.GRAPHIC) return profile
                val bands = profile.graphicBands
                if (bands.size < 3) return profile
                val smoothed = bands.mapIndexed { i, band ->
                    val prev = bands[(i - 1).coerceAtLeast(0)].gainDb
                    val curr = band.gainDb
                    val next = bands[(i + 1).coerceAtMost(bands.lastIndex)].gainDb
                    val avg = kotlin.math.round(((prev + 2.0 * curr + next) / 4.0) * 10.0) / 10.0
                    band.copy(gainDb = avg)
                }
                return profile.copy(graphicBands = smoothed)
            }
            current.copy(
                leftChannel = if (editL) smooth(current.leftChannel) else current.leftChannel,
                rightChannel = if (editR) smooth(current.rightChannel) else current.rightChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    fun invertActiveChannelGains(target: TargetChannel = TargetChannel.FOLLOW_MODE) {
        commitState { current ->
            val (editL, editR) = resolveEditTargets(current, target)
            fun invert(profile: ChannelProfile): ChannelProfile {
                return profile.copy(
                    bassToneDb = profile.bassToneDb.coerceIn(0.0, 12.0),
                    trebleToneDb = profile.trebleToneDb.coerceIn(0.0, 12.0),
                    graphicBands = profile.graphicBands.map { it.copy(gainDb = -it.gainDb) },
                    parametricBands = profile.parametricBands.map { it.copy(gainDb = -it.gainDb) }
                )
            }
            current.copy(
                leftChannel = if (editL) invert(current.leftChannel) else current.leftChannel,
                rightChannel = if (editR) invert(current.rightChannel) else current.rightChannel,
                activePresetName = markModifiedName(current.activePresetName)
            )
        }
    }

    fun resetFlat(target: TargetChannel = TargetChannel.BOTH) {
        commitState { current ->
            val (editL, editR) = resolveEditTargets(current, target)
            val clean = ChannelProfile(
                graphicBands = ChannelProfile.createDefaultGraphicBands(current.graphicBandCount),
                parametricBands = ChannelProfile.createDefaultParametricBands()
            )
            current.copy(
                eqMode = EqMode.GRAPHIC,
                leftChannel = if (editL) clean else current.leftChannel,
                rightChannel = if (editR) clean else current.rightChannel,
                activePresetName = if (editL && editR) "Flat" else markModifiedName(current.activePresetName)
            )
        }
    }

    // --- Presets ---

    fun applyPreset(preset: StereoPreset) {
        applyPresetInternal(preset, rememberForActiveDevice = true)
    }

    private fun applyPresetInternal(preset: StereoPreset, rememberForActiveDevice: Boolean) {
        val safeLeft = sanitizeProfile(preset.leftChannel)
        val safeRight = sanitizeProfile(preset.rightChannel)
        commitState { current ->
            current.copy(
                eqMode = EqMode.GRAPHIC,
                graphicBandCount = preset.graphicBandCount,
                channelMode = StereoChannelMode.LINKED,
                leftChannel = safeLeft,
                rightChannel = safeRight,
                // Preserve global Lebar Filter (Q) across preset switches just like eqScalePercent & eqTopology
                activePresetName = preset.name
            )
        }
        com.purestereo.eq.service.EqualizerQuickTileService.requestTileSync(appContext)
        if (rememberForActiveDevice) {
            rememberPresetForActiveRouteIfAuto(preset.id)
        }
    }

    private fun isAutoBindingLockedManual(device: OutputDeviceProfile, bindings: Map<String, String>): Boolean {
        val key = resolveAutoRememberKey(device)
        val direct = bindings[key]
        if (direct == DEVICE_BINDING_MANUAL) return true
        if (direct == null && key != device.routeCategory.routeKey &&
            bindings[device.routeCategory.routeKey] == DEVICE_BINDING_MANUAL
        ) {
            return true
        }
        return false
    }

    private fun rememberPresetForActiveRouteIfAuto(presetId: String) {
        if (!_state.value.autoDevicePresetEnabled) return
        val activeDevice = engine.telemetry.value.outputDevice
        recordBluetoothDeviceIfNamed(activeDevice)
        val bindingKey = resolveAutoRememberKey(activeDevice)
        val currentBindings = _deviceBindings.value
        if (isAutoBindingLockedManual(activeDevice, currentBindings)) return
        if (currentBindings[bindingKey] == presetId) return
        val updated = currentBindings.toMutableMap()
        updated[bindingKey] = presetId
        _deviceBindings.value = updated
        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyDeviceBindings] = json.encodeToString(updated)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun findPresetByNameIgnoreCase(name: String): StereoPreset? {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return null
        val visibleBuiltIns = BuiltInPresets.all.filterNot { it.id in _deletedBuiltInIds.value }
        return (_customPresets.value + visibleBuiltIns)
            .firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
    }

    fun saveCustomPreset(name: String, replaceExisting: Boolean = false): StereoPreset {
        val snap = _state.value
        val trimmed = name.trim().ifBlank { "Custom Stereo EQ" }
        val sanitizedL = sanitizeProfile(snap.leftChannel)
        val sanitizedR = sanitizeProfile(snap.rightChannel)
        val category = if (sanitizedL != sanitizedR) "Dual L/R Custom" else "Custom"

        val existingCustom = _customPresets.value.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
        val visibleBuiltIns = BuiltInPresets.all.filterNot { it.id in _deletedBuiltInIds.value }
        val existingBuiltIn = visibleBuiltIns.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }

        val targetId = if (replaceExisting && existingCustom != null) {
            existingCustom.id
        } else {
            "custom_${UUID.randomUUID()}"
        }

        val preset = StereoPreset(
            id = targetId,
            name = trimmed,
            category = category,
            isBuiltIn = false,
            eqMode = snap.eqMode,
            graphicBandCount = snap.graphicBandCount,
            leftChannel = sanitizedL,
            rightChannel = sanitizedR,
            smoothnessQMultiplier = snap.smoothnessQMultiplier
        )

        var updatedDeleted = _deletedBuiltInIds.value
        var updatedBindings = _deviceBindings.value
        val removedDuplicateCustomIds = mutableSetOf<String>()

        val remainingCustom = if (replaceExisting) {
            _customPresets.value.filter { item ->
                val isMatch = item.name.equals(trimmed, ignoreCase = true)
                if (isMatch && item.id != targetId) {
                    removedDuplicateCustomIds.add(item.id)
                }
                !isMatch
            }
        } else {
            _customPresets.value
        }

        if (replaceExisting && existingBuiltIn != null) {
            updatedDeleted = updatedDeleted + existingBuiltIn.id
            updatedBindings = updatedBindings.mapValues { (_, boundId) ->
                if (boundId == existingBuiltIn.id) targetId else boundId
            }
        }
        if (removedDuplicateCustomIds.isNotEmpty()) {
            updatedBindings = updatedBindings.mapValues { (_, boundId) ->
                if (boundId in removedDuplicateCustomIds) targetId else boundId
            }
        }
        if (snap.autoDevicePresetEnabled) {
            val activeDevice = engine.telemetry.value.outputDevice
            recordBluetoothDeviceIfNamed(activeDevice)
            val bindingKey = resolveAutoRememberKey(activeDevice)
            if (!isAutoBindingLockedManual(activeDevice, updatedBindings)) {
                updatedBindings = updatedBindings.toMutableMap().apply {
                    put(bindingKey, targetId)
                }
            }
        }

        // Newest / replaced preset ALWAYS moves to the very top (index 0)
        val updatedCustom = listOf(preset) + remainingCustom
        val prunedOrder = _presetOrderIds.value.filterNot { id ->
            id == targetId ||
                id in removedDuplicateCustomIds ||
                (replaceExisting && existingBuiltIn != null && id == existingBuiltIn.id)
        }
        val updatedOrder = listOf(targetId) + prunedOrder

        _customPresets.value = updatedCustom
        _deletedBuiltInIds.value = updatedDeleted
        _deviceBindings.value = updatedBindings
        _presetOrderIds.value = updatedOrder

        commitState { it.copy(activePresetName = preset.name) }
        com.purestereo.eq.service.EqualizerQuickTileService.requestTileSync(appContext)
        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyCustomPresets] = json.encodeToString(updatedCustom)
                    prefs[keyDeletedBuiltInIds] = json.encodeToString(updatedDeleted.toList())
                    prefs[keyDeviceBindings] = json.encodeToString(updatedBindings)
                    prefs[keyPresetOrder] = json.encodeToString(updatedOrder)
                }
            } catch (_: Throwable) {
            }
        }
        return preset
    }

    /**
     * Immediately saves current EQ settings directly into the active preset without asking
     * for a new name, preserving its list order and clearing the unsaved ("*") marker.
     */
    fun quickSaveCurrentPreset(): StereoPreset? {
        val snap = _state.value
        val baseName = snap.activePresetName.removeSuffix(" *").trim()
        if (baseName.isBlank()) return null

        val existingCustom = _customPresets.value.firstOrNull { it.name.equals(baseName, ignoreCase = true) }
        val visibleBuiltIns = BuiltInPresets.all.filterNot { it.id in _deletedBuiltInIds.value }
        val existingBuiltIn = visibleBuiltIns.firstOrNull { it.name.equals(baseName, ignoreCase = true) }

        if (existingCustom == null && existingBuiltIn == null) {
            return saveCustomPreset(baseName, replaceExisting = true)
        }

        val sanitizedL = sanitizeProfile(snap.leftChannel)
        val sanitizedR = sanitizeProfile(snap.rightChannel)
        val category = if (sanitizedL != sanitizedR) "Dual L/R Custom" else "Custom"
        val canonicalName = existingCustom?.name ?: existingBuiltIn!!.name
        val targetId = existingCustom?.id ?: "custom_${UUID.randomUUID()}"

        val preset = StereoPreset(
            id = targetId,
            name = canonicalName,
            category = category,
            isBuiltIn = false,
            eqMode = snap.eqMode,
            graphicBandCount = snap.graphicBandCount,
            leftChannel = sanitizedL,
            rightChannel = sanitizedR,
            smoothnessQMultiplier = snap.smoothnessQMultiplier
        )

        val updatedCustom = if (existingCustom != null) {
            _customPresets.value.map { if (it.id == targetId) preset else it }
        } else {
            listOf(preset) + _customPresets.value
        }

        val updatedDeleted = if (existingBuiltIn != null) {
            _deletedBuiltInIds.value + existingBuiltIn.id
        } else {
            _deletedBuiltInIds.value
        }

        var updatedBindings = _deviceBindings.value
        if (existingBuiltIn != null) {
            updatedBindings = updatedBindings.mapValues { (_, boundId) ->
                if (boundId == existingBuiltIn.id) targetId else boundId
            }
        }
        if (snap.autoDevicePresetEnabled) {
            val activeDevice = engine.telemetry.value.outputDevice
            recordBluetoothDeviceIfNamed(activeDevice)
            val bindingKey = resolveAutoRememberKey(activeDevice)
            if (!isAutoBindingLockedManual(activeDevice, updatedBindings)) {
                updatedBindings = updatedBindings.toMutableMap().apply {
                    put(bindingKey, targetId)
                }
            }
        }

        val oldIdToReplace = existingBuiltIn?.id
        val currentOrder = _presetOrderIds.value
        val updatedOrder = when {
            oldIdToReplace != null && oldIdToReplace in currentOrder ->
                currentOrder.map { if (it == oldIdToReplace) targetId else it }.distinct()
            targetId in currentOrder ->
                currentOrder
            oldIdToReplace != null -> {
                val baseVisibleIds = (_customPresets.value + visibleBuiltIns).map { it.id }
                baseVisibleIds.map { if (it == oldIdToReplace) targetId else it }.distinct()
            }
            else ->
                listOf(targetId) + currentOrder
        }

        _customPresets.value = updatedCustom
        _deletedBuiltInIds.value = updatedDeleted
        _deviceBindings.value = updatedBindings
        _presetOrderIds.value = updatedOrder

        commitState { it.copy(activePresetName = preset.name) }
        com.purestereo.eq.service.EqualizerQuickTileService.requestTileSync(appContext)
        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyCustomPresets] = json.encodeToString(updatedCustom)
                    prefs[keyDeletedBuiltInIds] = json.encodeToString(updatedDeleted.toList())
                    prefs[keyDeviceBindings] = json.encodeToString(updatedBindings)
                    prefs[keyPresetOrder] = json.encodeToString(updatedOrder)
                }
            } catch (_: Throwable) {
            }
        }
        return preset
    }

    fun savePresetOrder(orderedIds: List<String>) {
        val clean = orderedIds.distinct()
        _presetOrderIds.value = clean
        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyPresetOrder] = json.encodeToString(clean)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun deletePreset(presetId: String) {
        val isBuiltIn = BuiltInPresets.all.any { it.id == presetId }
        val updatedDeleted = if (isBuiltIn) _deletedBuiltInIds.value + presetId else _deletedBuiltInIds.value
        val updatedCustom = _customPresets.value.filterNot { it.id == presetId }
        val updatedBindings = _deviceBindings.value.filterValues { it != presetId }
        val updatedOrder = _presetOrderIds.value.filterNot { it == presetId }

        _deletedBuiltInIds.value = updatedDeleted
        _customPresets.value = updatedCustom
        _deviceBindings.value = updatedBindings
        _presetOrderIds.value = updatedOrder

        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyDeletedBuiltInIds] = json.encodeToString(updatedDeleted.toList())
                    prefs[keyCustomPresets] = json.encodeToString(updatedCustom)
                    prefs[keyDeviceBindings] = json.encodeToString(updatedBindings)
                    prefs[keyPresetOrder] = json.encodeToString(updatedOrder)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun deleteAllBuiltInPresets() {
        val allBuiltInIds = BuiltInPresets.all.map { it.id }.toSet()
        val updatedDeleted = _deletedBuiltInIds.value + allBuiltInIds
        val updatedBindings = _deviceBindings.value.filterValues { it !in allBuiltInIds }
        val updatedOrder = _presetOrderIds.value.filterNot { it in allBuiltInIds }

        _deletedBuiltInIds.value = updatedDeleted
        _deviceBindings.value = updatedBindings
        _presetOrderIds.value = updatedOrder

        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyDeletedBuiltInIds] = json.encodeToString(updatedDeleted.toList())
                    prefs[keyDeviceBindings] = json.encodeToString(updatedBindings)
                    prefs[keyPresetOrder] = json.encodeToString(updatedOrder)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun deleteCustomPreset(presetId: String) = deletePreset(presetId)

    fun bindPresetToRoute(routeKey: String, presetId: String?) {
        val updated = _deviceBindings.value.toMutableMap()
        if (presetId == null) updated.remove(routeKey) else updated[routeKey] = presetId
        _deviceBindings.value = updated

        val activeDevice = engine.telemetry.value.outputDevice
        val activeRouteKey = activeDevice.routeCategory.routeKey
        val matchesCurrentSpecific = routeKey == activeDevice.deviceKey
        val matchesCurrentCategoryFallback = routeKey == activeRouteKey && updated[activeDevice.deviceKey] == null

        if (presetId != null && presetId != DEVICE_BINDING_MANUAL) {
            if (!_state.value.autoDevicePresetEnabled) {
                commitState { it.copy(autoDevicePresetEnabled = true) }
            }
            if (matchesCurrentSpecific || matchesCurrentCategoryFallback) {
                val visibleBuiltIns = BuiltInPresets.all.filterNot { it.id in _deletedBuiltInIds.value }
                val targetPreset = (_customPresets.value + visibleBuiltIns).firstOrNull { it.id == presetId }
                if (targetPreset != null) {
                    applyPresetInternal(targetPreset, rememberForActiveDevice = false)
                }
            }
        } else if (presetId == null && matchesCurrentSpecific && _state.value.autoDevicePresetEnabled) {
            val fallbackId = updated[activeRouteKey]
            if (fallbackId != null && fallbackId != DEVICE_BINDING_MANUAL) {
                val visibleBuiltIns = BuiltInPresets.all.filterNot { it.id in _deletedBuiltInIds.value }
                val fallbackPreset = (_customPresets.value + visibleBuiltIns).firstOrNull { it.id == fallbackId }
                if (fallbackPreset != null) {
                    applyPresetInternal(fallbackPreset, rememberForActiveDevice = false)
                }
            }
        }

        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyDeviceBindings] = json.encodeToString(updated)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun bindPresetToDevice(deviceKey: String, presetId: String?) = bindPresetToRoute(deviceKey, presetId)

    fun removeKnownBluetoothDevice(deviceKey: String) {
        val updatedKnown = _knownBluetoothDevices.value.toMutableMap().apply { remove(deviceKey) }
        val updatedBindings = _deviceBindings.value.toMutableMap().apply { remove(deviceKey) }
        _knownBluetoothDevices.value = updatedKnown
        _deviceBindings.value = updatedBindings
        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyKnownBluetoothDevices] = json.encodeToString(updatedKnown)
                    prefs[keyDeviceBindings] = json.encodeToString(updatedBindings)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun importAutoEq(
        rawText: String,
        target: TargetChannel,
        presetLabel: String = "AutoEQ Import"
    ): String? {
        val current = _state.value
        val (applyL, applyR) = resolveEditTargets(current, target)
        val baseProfile = if (applyL) current.leftChannel else current.rightChannel
        val parsed = AutoEqParser.parse(rawText, baseProfile) ?: return null

        val nextChannelMode = if (applyL xor applyR) {
            if (applyL) StereoChannelMode.LEFT_ONLY else StereoChannelMode.RIGHT_ONLY
        } else {
            current.channelMode
        }

        commitState { s ->
            s.copy(
                eqMode = parsed.detectedMode,
                graphicBandCount = if (parsed.detectedMode == EqMode.GRAPHIC) GraphicBandCount.BANDS_31 else s.graphicBandCount,
                channelMode = nextChannelMode,
                leftChannel = if (applyL) parsed.profile else s.leftChannel,
                rightChannel = if (applyR) parsed.profile else s.rightChannel,
                activePresetName = presetLabel
            )
        }
        return parsed.summary
    }

    fun exportPresetJson(preset: StereoPreset): String {
        val clean = preset.copy(
            isBuiltIn = false,
            leftChannel = sanitizeProfile(preset.leftChannel),
            rightChannel = sanitizeProfile(preset.rightChannel)
        )
        return compactShareJson.encodeToString(clean)
    }

    fun exportCurrentPresetJson(): String {
        val snap = _state.value
        val exportObj = StereoPreset(
            id = "export_${System.currentTimeMillis()}",
            name = snap.activePresetName.removeSuffix(" *"),
            category = if (snap.isChannelsIdentical) "Custom" else "Dual L/R Custom",
            isBuiltIn = false,
            eqMode = snap.eqMode,
            graphicBandCount = snap.graphicBandCount,
            leftChannel = sanitizeProfile(snap.leftChannel),
            rightChannel = sanitizeProfile(snap.rightChannel),
            smoothnessQMultiplier = snap.smoothnessQMultiplier
        )
        return compactShareJson.encodeToString(exportObj)
    }

    fun importPresetJson(rawInput: String): StereoPreset? {
        return try {
            val trimmed = rawInput.trim()
            val startIdx = trimmed.indexOf('{')
            val endIdx = trimmed.lastIndexOf('}')
            if (startIdx < 0 || endIdx <= startIdx) return null
            val jsonPayload = trimmed.substring(startIdx, endIdx + 1)

            val decoded = json.decodeFromString<StereoPreset>(jsonPayload)
            val safeLeft = sanitizeProfile(decoded.leftChannel)
            val safeRight = sanitizeProfile(decoded.rightChannel)
            if (safeLeft.graphicBands.isEmpty() || safeRight.graphicBands.isEmpty()) return null

            val inferredCount = when (safeLeft.graphicBands.size) {
                GraphicBandCount.BANDS_10.count -> GraphicBandCount.BANDS_10
                GraphicBandCount.BANDS_15.count -> GraphicBandCount.BANDS_15
                GraphicBandCount.BANDS_31.count -> GraphicBandCount.BANDS_31
                else -> decoded.graphicBandCount
            }

            val baseName = decoded.name.removeSuffix(" *").trim().ifBlank { "Preset Impor" }
            var uniqueName = baseName
            if (findPresetByNameIgnoreCase(uniqueName) != null) {
                uniqueName = "$baseName (Impor)"
                var suffix = 2
                while (findPresetByNameIgnoreCase(uniqueName) != null && suffix <= 99) {
                    uniqueName = "$baseName (Impor $suffix)"
                    suffix++
                }
            }

            val imported = StereoPreset(
                id = "custom_${UUID.randomUUID()}",
                name = uniqueName,
                category = if (safeLeft != safeRight) "Dual L/R Impor" else "Impor",
                isBuiltIn = false,
                eqMode = EqMode.GRAPHIC,
                graphicBandCount = inferredCount,
                leftChannel = safeLeft,
                rightChannel = safeRight,
                smoothnessQMultiplier = decoded.smoothnessQMultiplier.coerceIn(0.55, 1.50)
            )

            val maxAbsBandGain = (safeLeft.graphicBands + safeRight.graphicBands)
                .maxOfOrNull { kotlin.math.abs(it.gainDb) } ?: 0.0
            if (maxAbsBandGain > 15.05 && _state.value.maxGainRangeDb < 24.0) {
                commitState { it.copy(maxGainRangeDb = 24.0) }
            }

            val updatedList = listOf(imported) + _customPresets.value
            val updatedOrder = listOf(imported.id) + _presetOrderIds.value.filterNot { it == imported.id }
            _customPresets.value = updatedList
            _presetOrderIds.value = updatedOrder
            scope.launch {
                try {
                    appContext.eqDataStore.edit { prefs ->
                        prefs[keyCustomPresets] = json.encodeToString(updatedList)
                        prefs[keyPresetOrder] = json.encodeToString(updatedOrder)
                    }
                } catch (_: Throwable) {
                }
            }
            applyPreset(imported)
            imported
        } catch (_: Throwable) {
            null
        }
    }

    fun importStereoPresetJson(rawJson: String): Boolean = importPresetJson(rawJson) != null

    /**
     * Unified preset importer for the existing `Impor Preset` dialog:
     * tries EqualizerSP JSON first, then falls back seamlessly to AutoEQ `.txt`
     * (both GraphicEQ and ParametricEQ, fitted accurately to 31-Band ISO Cascade).
     */
    fun importPresetOrAutoEq(rawInput: String, suggestedFileName: String? = null): StereoPreset? {
        importPresetJson(rawInput)?.let { return it }

        val sr = engine.telemetry.value.sampleRateHz.toDouble().coerceIn(8000.0, 384000.0)
        val parsed = AutoEqParser.parseToGraphic31Profile(rawInput, sampleRateHz = sr) ?: return null
        val safeProfile = sanitizeProfile(parsed.profile)

        val baseName = AutoEqParser.extractSuggestedName(rawInput, suggestedFileName)
        var uniqueName = baseName
        if (findPresetByNameIgnoreCase(uniqueName) != null) {
            uniqueName = "$baseName (AutoEQ)"
            var suffix = 2
            while (findPresetByNameIgnoreCase(uniqueName) != null && suffix <= 99) {
                uniqueName = "$baseName (AutoEQ $suffix)"
                suffix++
            }
        }

        val imported = StereoPreset(
            id = "custom_${UUID.randomUUID()}",
            name = uniqueName,
            category = "AutoEQ",
            isBuiltIn = false,
            eqMode = EqMode.GRAPHIC,
            graphicBandCount = GraphicBandCount.BANDS_31,
            leftChannel = safeProfile,
            rightChannel = safeProfile,
            smoothnessQMultiplier = _state.value.smoothnessQMultiplier
        )

        val maxAbsBandGain = safeProfile.graphicBands.maxOfOrNull { kotlin.math.abs(it.gainDb) } ?: 0.0
        if (maxAbsBandGain > 15.05 && _state.value.maxGainRangeDb < 24.0) {
            commitState { it.copy(maxGainRangeDb = 24.0) }
        }

        val updatedList = listOf(imported) + _customPresets.value
        val updatedOrder = listOf(imported.id) + _presetOrderIds.value.filterNot { it == imported.id }
        _customPresets.value = updatedList
        _presetOrderIds.value = updatedOrder
        scope.launch {
            try {
                appContext.eqDataStore.edit { prefs ->
                    prefs[keyCustomPresets] = json.encodeToString(updatedList)
                    prefs[keyPresetOrder] = json.encodeToString(updatedOrder)
                }
            } catch (_: Throwable) {
            }
        }
        applyPreset(imported)
        return imported
    }

    /**
     * Exports all user custom presets into a single `.json` backup bundle preserving drag order.
     * Returns `null` when no custom presets exist yet.
     */
    fun exportAllCustomPresetsBackupJson(): String? {
        return PresetBackupCodec.encodeCustomBackup(
            customPresets = _customPresets.value,
            presetOrderIds = _presetOrderIds.value
        )
    }

    /**
     * Parses and analyzes a bulk backup (or raw array / single preset) `.json` payload without
     * mutating state, so the UI can confirm before overwriting conflicting custom preset names.
     */
    fun previewPresetBackupImport(rawInput: String): BulkPresetImportPreview? {
        val decoded = PresetBackupCodec.decodeBackupOrSinglePresets(rawInput) ?: return null
        return PresetBackupCodec.previewBulkImport(decoded, _customPresets.value)
    }

    /**
     * Restores custom presets from a bulk backup `.json` file (or raw preset array / single preset),
     * preserving backup order, device bindings, and optional conflict replacement.
     */
    fun importPresetBackupJson(
        rawInput: String,
        replaceConflicts: Boolean = false
    ): BulkPresetImportResult? {
        val decoded = PresetBackupCodec.decodeBackupOrSinglePresets(rawInput) ?: return null
        val visibleBuiltIns = BuiltInPresets.all.filterNot { it.id in _deletedBuiltInIds.value }
        val outcome = PresetBackupCodec.mergeBulkImport(
            incoming = decoded.presets,
            existingCustom = _customPresets.value,
            existingDeletedBuiltInIds = _deletedBuiltInIds.value,
            existingOrderIds = _presetOrderIds.value,
            existingBindings = _deviceBindings.value,
            visibleBuiltIns = visibleBuiltIns,
            replaceConflicts = replaceConflicts
        )

        if (outcome.result.addedCount > 0 || outcome.result.replacedCount > 0) {
            if (outcome.needs24DbRange && _state.value.maxGainRangeDb < 24.0) {
                commitState { it.copy(maxGainRangeDb = 24.0) }
            }
            _customPresets.value = outcome.updatedCustomPresets
            _deletedBuiltInIds.value = outcome.updatedDeletedBuiltInIds
            _presetOrderIds.value = outcome.updatedPresetOrderIds
            _deviceBindings.value = outcome.updatedDeviceBindings

            scope.launch {
                try {
                    appContext.eqDataStore.edit { prefs ->
                        prefs[keyCustomPresets] = json.encodeToString(outcome.updatedCustomPresets)
                        prefs[keyDeletedBuiltInIds] = json.encodeToString(outcome.updatedDeletedBuiltInIds.toList())
                        prefs[keyPresetOrder] = json.encodeToString(outcome.updatedPresetOrderIds)
                        prefs[keyDeviceBindings] = json.encodeToString(outcome.updatedDeviceBindings)
                    }
                } catch (_: Throwable) {
                }
            }
        }
        return outcome.result
    }

    private fun markModifiedName(name: String): String {
        return if (name.endsWith(" *")) name else "$name *"
    }

    private val compactShareJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    companion object {
        const val DEVICE_BINDING_MANUAL = "__MANUAL__"

        fun resolveBoundPresetIdForDevice(
            device: OutputDeviceProfile,
            bindings: Map<String, String>
        ): String? {
            return bindings[device.deviceKey] ?: bindings[device.routeCategory.routeKey]
        }

        fun resolveAutoRememberKey(device: OutputDeviceProfile): String {
            return if (device.routeCategory == OutputRouteCategory.BLUETOOTH &&
                device.deviceKey != OutputRouteCategory.BLUETOOTH.routeKey &&
                device.deviceKey.isNotBlank()
            ) {
                device.deviceKey
            } else {
                device.routeCategory.routeKey
            }
        }
    }
}
