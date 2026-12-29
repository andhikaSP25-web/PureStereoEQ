package com.purestereo.eq.data

import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.FilterType
import com.purestereo.eq.model.GraphicBandCount
import kotlin.math.abs

/**
 * Parses AutoEQ / EqualizerAPO / Squig.link `.txt` parametric and graphic EQ files.
 * Supports applying imported calibration curves independently to Left, Right, or Both channels.
 */
object AutoEqParser {

    data class ParseResult(
        val profile: ChannelProfile,
        val detectedMode: EqMode,
        val summary: String
    )

    private val preampRegex = Regex(
        """^\s*Preamp\s*:\s*([+-]?\d+(?:\.\d+)?)\s*dB""",
        RegexOption.IGNORE_CASE
    )

    private val filterRegex = Regex(
        """^\s*Filter\s+\d+\s*:\s*(ON|OFF)\s+([A-Z0-9_]+)\s+Fc\s+(\d+(?:\.\d+)?)\s*Hz(?:\s+Gain\s+([+-]?\d+(?:\.\d+)?)\s*dB)?(?:\s+Q\s+(\d+(?:\.\d+)?))?""",
        RegexOption.IGNORE_CASE
    )

    fun parse(text: String, baseChannel: ChannelProfile = ChannelProfile()): ParseResult? {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        if (lines.isEmpty()) return null

        var preampDb: Double? = null
        val parametricBands = mutableListOf<EqBand>()
        var graphicPoints: List<Pair<Double, Double>>? = null

        for (line in lines) {
            preampRegex.find(line)?.let { match ->
                preampDb = match.groupValues[1].toDoubleOrNull()
                return@let
            }

            if (line.startsWith("GraphicEQ:", ignoreCase = true)) {
                val raw = line.substringAfter(':').trim()
                val pts = raw.split(';')
                    .mapNotNull { token ->
                        val parts = token.trim().split(Regex("""\s+"""))
                        if (parts.size >= 2) {
                            val f = parts[0].toDoubleOrNull()
                            val g = parts[1].toDoubleOrNull()
                            if (f != null && g != null) f to g else null
                        } else null
                    }
                    .sortedBy { it.first }
                if (pts.isNotEmpty()) {
                    graphicPoints = pts
                }
            }

            filterRegex.find(line)?.let { match ->
                val enabled = match.groupValues[1].equals("ON", ignoreCase = true)
                val typeToken = match.groupValues[2].uppercase()
                val freq = match.groupValues[3].toDoubleOrNull() ?: return@let
                val gain = match.groupValues[4].toDoubleOrNull() ?: 0.0
                val qVal = match.groupValues[5].toDoubleOrNull() ?: 0.707

                val filterType = when (typeToken) {
                    "PK", "PEQ", "BELL" -> FilterType.PEAKING
                    "LSC", "LS", "LOW_SHELF" -> FilterType.LOW_SHELF
                    "HSC", "HS", "HIGH_SHELF" -> FilterType.HIGH_SHELF
                    "LP", "LPQ" -> FilterType.LOW_PASS
                    "HP", "HPQ" -> FilterType.HIGH_PASS
                    "NO", "NOTCH" -> FilterType.NOTCH
                    "BP" -> FilterType.BAND_PASS
                    else -> FilterType.PEAKING
                }

                parametricBands.add(
                    EqBand(
                        id = parametricBands.size,
                        frequencyHz = freq.coerceIn(20.0, 20000.0),
                        gainDb = gain.coerceIn(-24.0, 24.0),
                        q = qVal.coerceIn(0.1, 12.0),
                        filterType = filterType,
                        enabled = enabled
                    )
                )
            }
        }

        if (parametricBands.isNotEmpty()) {
            val capped = parametricBands.take(16)
            val resolvedPreamp = preampDb ?: -(capped.maxOfOrNull { it.gainDb }?.coerceAtLeast(0.0) ?: 0.0)
            return ParseResult(
                profile = baseChannel.copy(
                    preampDb = resolvedPreamp.coerceIn(-24.0, 12.0),
                    parametricBands = capped
                ),
                detectedMode = EqMode.PARAMETRIC,
                summary = "${capped.size} band Parametric PEQ (Preamp ${String.format(java.util.Locale.US, "%.1f", resolvedPreamp)} dB)"
            )
        }

        val gPts = graphicPoints
        if (!gPts.isNullOrEmpty()) {
            val mapped31 = GraphicBandCount.BANDS_31.frequencies().mapIndexed { index, targetFreq ->
                val gain = interpolateLogGain(gPts, targetFreq)
                EqBand(
                    id = index,
                    frequencyHz = targetFreq,
                    gainDb = gain.coerceIn(-24.0, 24.0),
                    q = GraphicBandCount.BANDS_31.baseQ,
                    filterType = FilterType.PEAKING,
                    enabled = true
                )
            }
            val resolvedPreamp = preampDb ?: -(mapped31.maxOfOrNull { it.gainDb }?.coerceAtLeast(0.0) ?: 0.0)
            return ParseResult(
                profile = baseChannel.copy(
                    preampDb = resolvedPreamp.coerceIn(-24.0, 12.0),
                    graphicBands = mapped31
                ),
                detectedMode = EqMode.GRAPHIC,
                summary = "GraphicEQ (${gPts.size} titik dipetakan ke 31-Band ISO)"
            )
        }

        return null
    }

    private fun interpolateLogGain(points: List<Pair<Double, Double>>, freq: Double): Double {
        if (points.size == 1) return points[0].second
        if (freq <= points.first().first) return points.first().second
        if (freq >= points.last().first) return points.last().second

        for (i in 0 until points.size - 1) {
            val (f1, g1) = points[i]
            val (f2, g2) = points[i + 1]
            if (freq in f1..f2) {
                val denom = kotlin.math.ln(f2) - kotlin.math.ln(f1)
                if (abs(denom) < 1e-9) return g1
                val t = (kotlin.math.ln(freq) - kotlin.math.ln(f1)) / denom
                return g1 + t * (g2 - g1)
            }
        }
        return 0.0
    }
}
