package com.purestereo.eq.data

import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.PresetBackupBundle
import com.purestereo.eq.model.StereoPreset
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.util.UUID
import kotlin.math.abs
import kotlin.math.round

data class DecodedPresetPayload(
    val presets: List<StereoPreset>,
    val isBulkBundle: Boolean
)

data class BulkPresetImportPreview(
    val totalInFile: Int,
    val newCount: Int,
    val identicalCount: Int,
    val conflictNames: List<String>,
    val isBulkBundle: Boolean
)

data class BulkPresetImportResult(
    val addedCount: Int,
    val replacedCount: Int,
    val skippedCount: Int,
    val totalInFile: Int
)

data class BulkPresetMergeOutcome(
    val updatedCustomPresets: List<StereoPreset>,
    val updatedDeletedBuiltInIds: Set<String>,
    val updatedPresetOrderIds: List<String>,
    val updatedDeviceBindings: Map<String, String>,
    val result: BulkPresetImportResult,
    val needs24DbRange: Boolean
)

/**
 * Pure JSON encoder, decoder, conflict analyzer, and lossless merger for bulk custom preset
 * backups (`PresetBackupBundle` `.json` files) with graceful support for raw arrays and single presets.
 */
object PresetBackupCodec {

    private val prettyJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun sanitizeChannelProfile(profile: ChannelProfile): ChannelProfile {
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
            trimDb = (round(profile.trimDb * 10.0) / 10.0).coerceIn(ChannelProfile.VOL_MIN_DB, 0.0),
            bassToneDb = (round(profile.bassToneDb * 10.0) / 10.0).coerceIn(0.0, 12.0),
            bassFreqHz = round(profile.bassFreqHz).coerceIn(30.0, 250.0),
            trebleToneDb = 0.0,
            graphicBands = upgradedBands
        )
    }

    fun sanitizePreset(raw: StereoPreset, fallbackName: String = "Preset Backup"): StereoPreset? {
        val safeLeft = sanitizeChannelProfile(raw.leftChannel)
        val safeRight = sanitizeChannelProfile(raw.rightChannel)
        if (safeLeft.graphicBands.isEmpty() || safeRight.graphicBands.isEmpty()) return null

        val inferredCount = when (safeLeft.graphicBands.size) {
            GraphicBandCount.BANDS_10.count -> GraphicBandCount.BANDS_10
            GraphicBandCount.BANDS_15.count -> GraphicBandCount.BANDS_15
            GraphicBandCount.BANDS_31.count -> GraphicBandCount.BANDS_31
            else -> raw.graphicBandCount
        }
        val cleanName = raw.name.removeSuffix(" *").trim().ifBlank { fallbackName }
        return StereoPreset(
            id = raw.id.ifBlank { "custom_${UUID.randomUUID()}" },
            name = cleanName,
            category = if (safeLeft != safeRight) "Dual L/R Custom" else "Custom",
            isBuiltIn = false,
            eqMode = EqMode.GRAPHIC,
            graphicBandCount = inferredCount,
            leftChannel = safeLeft,
            rightChannel = safeRight,
            smoothnessQMultiplier = raw.smoothnessQMultiplier.coerceIn(0.55, 1.50)
        )
    }

    /**
     * Serializes all custom presets into a single pretty-printed [PresetBackupBundle] JSON document,
     * preserving the user's drag-and-drop list order. Returns `null` if there are no custom presets.
     */
    fun encodeCustomBackup(
        customPresets: List<StereoPreset>,
        presetOrderIds: List<String>,
        exportedAtMillis: Long = System.currentTimeMillis()
    ): String? {
        if (customPresets.isEmpty()) return null
        val byId = customPresets.associateBy { it.id }
        val ordered = ArrayList<StereoPreset>(customPresets.size)
        val seen = HashSet<String>(customPresets.size * 2)

        for (id in presetOrderIds) {
            val preset = byId[id]
            if (preset != null && seen.add(id)) {
                sanitizePreset(preset)?.let { ordered.add(it) }
            }
        }
        for (preset in customPresets) {
            if (seen.add(preset.id)) {
                sanitizePreset(preset)?.let { ordered.add(it) }
            }
        }
        if (ordered.isEmpty()) return null

        val bundle = PresetBackupBundle(
            app = "EqualizerSP",
            formatVersion = 1,
            exportedAtMillis = exportedAtMillis,
            presets = ordered
        )
        return prettyJson.encodeToString(bundle)
    }

    /**
     * Decodes a bulk [PresetBackupBundle], raw JSON array of [StereoPreset], or single [StereoPreset].
     * Deduplicates duplicate names within the same file (case-insensitive, keeping first occurrence).
     */
    fun decodeBackupOrSinglePresets(rawInput: String): DecodedPresetPayload? {
        return try {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty()) return null

            val firstObj = trimmed.indexOf('{')
            val firstArr = trimmed.indexOf('[')
            val payload = when {
                firstArr >= 0 && (firstObj < 0 || firstArr < firstObj) -> {
                    val lastArr = trimmed.lastIndexOf(']')
                    if (lastArr <= firstArr) return null
                    trimmed.substring(firstArr, lastArr + 1)
                }
                firstObj >= 0 -> {
                    val lastObj = trimmed.lastIndexOf('}')
                    if (lastObj <= firstObj) return null
                    trimmed.substring(firstObj, lastObj + 1)
                }
                else -> return null
            }

            val root = prettyJson.parseToJsonElement(payload)
            val (rawList, isBulk) = when {
                root is JsonArray -> {
                    prettyJson.decodeFromJsonElement<List<StereoPreset>>(root) to true
                }
                root is JsonObject && root["presets"] is JsonArray -> {
                    val bundle = prettyJson.decodeFromJsonElement<PresetBackupBundle>(root)
                    bundle.presets to true
                }
                root is JsonObject -> {
                    val single = prettyJson.decodeFromJsonElement<StereoPreset>(root)
                    listOf(single) to false
                }
                else -> return null
            }

            if (rawList.isEmpty()) return null
            val seenNamesLower = HashSet<String>(rawList.size * 2)
            val cleanList = ArrayList<StereoPreset>(rawList.size)
            rawList.forEachIndexed { idx, item ->
                val clean = sanitizePreset(item, fallbackName = "Preset Backup ${idx + 1}")
                if (clean != null && seenNamesLower.add(clean.name.lowercase())) {
                    cleanList.add(clean)
                }
            }
            if (cleanList.isEmpty()) null else DecodedPresetPayload(cleanList, isBulk)
        } catch (_: Throwable) {
            null
        }
    }

    fun samePresetContent(a: StereoPreset, b: StereoPreset): Boolean {
        return a.graphicBandCount == b.graphicBandCount &&
            sanitizeChannelProfile(a.leftChannel) == sanitizeChannelProfile(b.leftChannel) &&
            sanitizeChannelProfile(a.rightChannel) == sanitizeChannelProfile(b.rightChannel)
    }

    fun previewBulkImport(
        payload: DecodedPresetPayload,
        existingCustom: List<StereoPreset>
    ): BulkPresetImportPreview {
        val existingByLower = existingCustom.associateBy { it.name.lowercase() }
        var newCount = 0
        var identicalCount = 0
        val conflicts = mutableListOf<String>()

        for (inc in payload.presets) {
            val match = existingByLower[inc.name.lowercase()]
            when {
                match == null -> newCount++
                samePresetContent(match, inc) -> identicalCount++
                else -> conflicts.add(inc.name)
            }
        }
        return BulkPresetImportPreview(
            totalInFile = payload.presets.size,
            newCount = newCount,
            identicalCount = identicalCount,
            conflictNames = conflicts,
            isBulkBundle = payload.isBulkBundle
        )
    }

    fun mergeBulkImport(
        incoming: List<StereoPreset>,
        existingCustom: List<StereoPreset>,
        existingDeletedBuiltInIds: Set<String>,
        existingOrderIds: List<String>,
        existingBindings: Map<String, String>,
        visibleBuiltIns: List<StereoPreset>,
        replaceConflicts: Boolean,
        idGenerator: () -> String = { "custom_${UUID.randomUUID()}" }
    ): BulkPresetMergeOutcome {
        val mutableCustom = existingCustom.toMutableList()
        var updatedDeleted = existingDeletedBuiltInIds
        var updatedBindings = existingBindings
        var updatedOrder = existingOrderIds.toMutableList()

        val newlyAddedPresets = mutableListOf<StereoPreset>()
        val newlyAddedIds = mutableListOf<String>()
        var addedCount = 0
        var replacedCount = 0
        var skippedCount = 0
        var needs24DbRange = false

        val builtInByLower = visibleBuiltIns.associateBy { it.name.lowercase() }

        for (inc in incoming) {
            val lower = inc.name.lowercase()
            val existingIdx = mutableCustom.indexOfFirst { it.name.equals(inc.name, ignoreCase = true) }

            if (existingIdx >= 0) {
                val existing = mutableCustom[existingIdx]
                if (samePresetContent(existing, inc)) {
                    skippedCount++
                } else if (replaceConflicts) {
                    val replaced = inc.copy(id = existing.id, isBuiltIn = false)
                    mutableCustom[existingIdx] = replaced
                    replacedCount++
                    if (requires24DbRange(replaced)) needs24DbRange = true
                } else {
                    skippedCount++
                }
            } else {
                val freshId = idGenerator()
                val added = inc.copy(id = freshId, isBuiltIn = false)
                newlyAddedPresets.add(added)
                newlyAddedIds.add(freshId)
                addedCount++
                if (requires24DbRange(added)) needs24DbRange = true

                val matchingBuiltIn = builtInByLower[lower]
                if (matchingBuiltIn != null) {
                    updatedDeleted = updatedDeleted + matchingBuiltIn.id
                    updatedBindings = updatedBindings.mapValues { (_, boundId) ->
                        if (boundId == matchingBuiltIn.id) freshId else boundId
                    }
                    updatedOrder.removeAll { it == matchingBuiltIn.id }
                }
            }
        }

        // Newly imported presets sit cleanly at the top in their exact backup order
        val finalCustom = newlyAddedPresets + mutableCustom
        val cleanedExistingOrder = updatedOrder.filterNot { it in newlyAddedIds }
        val finalOrder = (newlyAddedIds + cleanedExistingOrder).distinct()

        return BulkPresetMergeOutcome(
            updatedCustomPresets = finalCustom,
            updatedDeletedBuiltInIds = updatedDeleted,
            updatedPresetOrderIds = finalOrder,
            updatedDeviceBindings = updatedBindings,
            result = BulkPresetImportResult(
                addedCount = addedCount,
                replacedCount = replacedCount,
                skippedCount = skippedCount,
                totalInFile = incoming.size
            ),
            needs24DbRange = needs24DbRange
        )
    }

    private fun requires24DbRange(preset: StereoPreset): Boolean {
        val maxAbs = (preset.leftChannel.graphicBands + preset.rightChannel.graphicBands)
            .maxOfOrNull { abs(it.gainDb) } ?: 0.0
        return maxAbs > 15.05
    }
}
