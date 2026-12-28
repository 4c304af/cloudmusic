package app.yunting.expressive

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

internal val STANDARD_EQ_FREQUENCIES = listOf(
    31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f,
)

internal enum class EqFilterType(val code: String, val label: String) {
    PK("PK", "峰值"),
    LS("LS", "低架"),
    HS("HS", "高架"),
    LP("LP", "低通"),
    HP("HP", "高通");

    companion object {
        fun fromCode(raw: String): EqFilterType {
            val key = raw.trim().uppercase(Locale.US)
            return when {
                key == "PK" || key == "PEQ" || key == "PEAKING" -> PK
                key.startsWith("LS") || key == "LOWSHELF" -> LS
                key.startsWith("HS") || key == "HIGHSHELF" -> HS
                key.startsWith("LP") || key == "LOWPASS" -> LP
                key.startsWith("HP") || key == "HIGHPASS" -> HP
                else -> PK
            }
        }
    }
}

internal data class EqBand(
    val frequency: Float,
    val gainDb: Float,
    val q: Float = 1.41f,
    val type: EqFilterType = EqFilterType.PK,
    val enabled: Boolean = true,
)

internal data class EqPreset(
    val id: String,
    val name: String,
    val preampDb: Float,
    val bands: List<EqBand>,
    val builtIn: Boolean = false,
    val sourceFormat: String = "",
)

internal data class EqState(
    val enabled: Boolean = false,
    val preampDb: Float = 0f,
    val activePresetId: String? = "flat",
    val bands: List<EqBand> = flatEqBands(),
    val importedPresets: List<EqPreset> = emptyList(),
) {
    val activePresetName: String
        get() = (BUILT_IN_EQ_PRESETS + importedPresets)
            .firstOrNull { it.id == activePresetId }?.name ?: "自定义"

    val hasEffect: Boolean
        get() = enabled && (abs(preampDb) > 0.05f || bands.any { it.enabled && abs(it.gainDb) > 0.05f })
}

internal fun flatEqBands(): List<EqBand> =
    STANDARD_EQ_FREQUENCIES.map { EqBand(frequency = it, gainDb = 0f, q = 1.41f, type = EqFilterType.PK) }

internal val BUILT_IN_EQ_PRESETS: List<EqPreset> = listOf(
    preset("flat", "平直", 0f, listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
    preset("pop", "流行", -1.5f, listOf(-1f, 1.5f, 3f, 3.5f, 2f, 0f, -1f, 1f, 2.5f, 2f)),
    preset("rock", "摇滚", -2.5f, listOf(4f, 3f, 1f, -1f, -1.5f, 0.5f, 2.5f, 3.5f, 4f, 3.5f)),
    preset("classical", "古典", -1.5f, listOf(3f, 2.5f, 1.5f, 0.5f, -0.5f, -0.5f, 0f, 1.5f, 2.5f, 3f)),
    preset("jazz", "爵士", -1.5f, listOf(2.5f, 2f, 1f, 1.5f, -1f, -0.5f, 0.5f, 1.5f, 2.5f, 3f)),
    preset("vocal", "人声", -1.5f, listOf(-2f, -1.5f, -0.5f, 1f, 3f, 3.5f, 2.5f, 1f, -0.5f, -1.5f)),
    preset("bass", "低音增强", -4f, listOf(6f, 5.5f, 4f, 2f, 0.5f, 0f, 0f, 0f, 0f, 0f)),
    preset("treble", "高音增强", -2.5f, listOf(0f, 0f, 0f, 0f, 0.5f, 1.5f, 3f, 4.5f, 5f, 4.5f)),
    preset("cinema", "影院", -3f, listOf(4.5f, 3.5f, 1.5f, 0f, 1f, 2f, 1.5f, 2.5f, 3.5f, 2f)),
)

private fun preset(id: String, name: String, preampDb: Float, gains: List<Float>): EqPreset = EqPreset(
    id = id,
    name = name,
    preampDb = preampDb,
    bands = STANDARD_EQ_FREQUENCIES.zip(gains) { freq, gain ->
        EqBand(frequency = freq, gainDb = gain, q = 1.41f, type = EqFilterType.PK)
    },
    builtIn = true,
    sourceFormat = "内置预设",
)

internal fun formatEqFrequency(freqHz: Float): String = when {
    freqHz >= 1000f -> {
        val khz = freqHz / 1000f
        if (abs(khz - khz.toInt()) < 0.05f) "${khz.toInt()} kHz"
        else String.format(Locale.US, "%.1f kHz", khz)
    }
    abs(freqHz - freqHz.toInt()) < 0.1f -> "${freqHz.toInt()} Hz"
    else -> String.format(Locale.US, "%.1f Hz", freqHz)
}

internal fun formatDb(db: Float): String =
    if (abs(db) < 0.05f) "0.0 dB" else String.format(Locale.US, "%+.1f dB", db)

/**
 * RBJ Audio EQ Cookbook biquad coefficients (normalized so a0 == 1.0).
 */
internal data class BiquadCoeffs(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
) {
    companion object {
        val IDENTITY = BiquadCoeffs(1.0, 0.0, 0.0, 0.0, 0.0)
    }
}

internal fun computeBiquadCoeffs(band: EqBand, sampleRate: Float): BiquadCoeffs {
    if (!band.enabled) return BiquadCoeffs.IDENTITY
    val nyquist = sampleRate * 0.5
    val fc = band.frequency.toDouble().coerceIn(10.0, nyquist * 0.96)
    val q = band.q.toDouble().coerceIn(0.1, 18.0)
    val gainDb = band.gainDb.toDouble().coerceIn(-24.0, 24.0)
    if (band.type in setOf(EqFilterType.PK, EqFilterType.LS, EqFilterType.HS) && abs(gainDb) < 0.01) {
        return BiquadCoeffs.IDENTITY
    }
    val w0 = 2.0 * PI * fc / sampleRate.toDouble()
    val cosW0 = cos(w0)
    val sinW0 = sin(w0)
    val alpha = sinW0 / (2.0 * q)
    val amp = 10.0.pow(gainDb / 40.0)

    val b0: Double
    val b1: Double
    val b2: Double
    val a0: Double
    val a1: Double
    val a2: Double

    when (band.type) {
        EqFilterType.PK -> {
            b0 = 1.0 + alpha * amp
            b1 = -2.0 * cosW0
            b2 = 1.0 - alpha * amp
            a0 = 1.0 + alpha / amp
            a1 = -2.0 * cosW0
            a2 = 1.0 - alpha / amp
        }
        EqFilterType.LS -> {
            val sqrtA = sqrt(amp)
            val twoSqrtAAlpha = 2.0 * sqrtA * alpha
            b0 = amp * ((amp + 1.0) - (amp - 1.0) * cosW0 + twoSqrtAAlpha)
            b1 = 2.0 * amp * ((amp - 1.0) - (amp + 1.0) * cosW0)
            b2 = amp * ((amp + 1.0) - (amp - 1.0) * cosW0 - twoSqrtAAlpha)
            a0 = (amp + 1.0) + (amp - 1.0) * cosW0 + twoSqrtAAlpha
            a1 = -2.0 * ((amp - 1.0) + (amp + 1.0) * cosW0)
            a2 = (amp + 1.0) + (amp - 1.0) * cosW0 - twoSqrtAAlpha
        }
        EqFilterType.HS -> {
            val sqrtA = sqrt(amp)
            val twoSqrtAAlpha = 2.0 * sqrtA * alpha
            b0 = amp * ((amp + 1.0) + (amp - 1.0) * cosW0 + twoSqrtAAlpha)
            b1 = -2.0 * amp * ((amp - 1.0) + (amp + 1.0) * cosW0)
            b2 = amp * ((amp + 1.0) + (amp - 1.0) * cosW0 - twoSqrtAAlpha)
            a0 = (amp + 1.0) - (amp - 1.0) * cosW0 + twoSqrtAAlpha
            a1 = 2.0 * ((amp - 1.0) - (amp + 1.0) * cosW0)
            a2 = (amp + 1.0) - (amp - 1.0) * cosW0 - twoSqrtAAlpha
        }
        EqFilterType.LP -> {
            b0 = (1.0 - cosW0) * 0.5
            b1 = 1.0 - cosW0
            b2 = (1.0 - cosW0) * 0.5
            a0 = 1.0 + alpha
            a1 = -2.0 * cosW0
            a2 = 1.0 - alpha
        }
        EqFilterType.HP -> {
            b0 = (1.0 + cosW0) * 0.5
            b1 = -(1.0 + cosW0)
            b2 = (1.0 + cosW0) * 0.5
            a0 = 1.0 + alpha
            a1 = -2.0 * cosW0
            a2 = 1.0 - alpha
        }
    }

    if (abs(a0) < 1e-12) return BiquadCoeffs.IDENTITY
    return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
}

internal fun computeResponseDb(
    preampDb: Float,
    bands: List<EqBand>,
    freqHz: Float,
    sampleRate: Float = 48_000f,
): Float {
    val w = 2.0 * PI * freqHz / sampleRate
    val cosW = cos(w)
    val cos2W = cos(2.0 * w)
    val sinW = sin(w)
    val sin2W = sin(2.0 * w)

    var totalDb = preampDb.toDouble()
    for (band in bands) {
        if (!band.enabled) continue
        val c = computeBiquadCoeffs(band, sampleRate)
        if (c === BiquadCoeffs.IDENTITY) continue
        val numRe = c.b0 + c.b1 * cosW + c.b2 * cos2W
        val numIm = -(c.b1 * sinW + c.b2 * sin2W)
        val denRe = 1.0 + c.a1 * cosW + c.a2 * cos2W
        val denIm = -(c.a1 * sinW + c.a2 * sin2W)
        val magSq = (numRe * numRe + numIm * numIm) / (denRe * denRe + denIm * denIm).coerceAtLeast(1e-24)
        totalDb += 10.0 * log10(magSq.coerceAtLeast(1e-12))
    }
    return totalDb.toFloat().coerceIn(-24f, 24f)
}

internal object EqConfigParser {
    private val preampRegex = Regex("""(?i)preamp\s*:\s*([+-]?\d+(?:\.\d+)?)\s*db""")
    private val filterRegex = Regex(
        """(?i)filter\s*\d*\s*:\s*(ON|OFF)\s+([A-Z]{2,3})\s+Fc\s+(\d+(?:\.\d+)?)\s*Hz(?:\s+Gain\s+([+-]?\d+(?:\.\d+)?)\s*dB)?(?:\s+Q\s+(\d+(?:\.\d+)?))?""",
    )
    private val graphicEqRegex = Regex("""(?i)graphiceq\s*:\s*(.+)""")

    fun parse(fileName: String, content: String): Result<EqPreset> {
        val trimmed = content.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("配置文件为空"))
        val defaultName = fileName
            .substringBeforeLast('.')
            .replace('_', ' ')
            .trim()
            .ifBlank { "导入配置" }
            .take(48)

        if (trimmed.startsWith("{")) {
            return parseJson(defaultName, trimmed)
        }
        val graphicMatch = graphicEqRegex.find(trimmed)
        if (graphicMatch != null) {
            return parseGraphicEq(defaultName, graphicMatch.groupValues[1])
        }
        return parseEqualizerApo(defaultName, trimmed)
    }

    private fun parseEqualizerApo(name: String, content: String): Result<EqPreset> {
        var preamp = 0f
        val bands = mutableListOf<EqBand>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            preampRegex.find(line)?.let { match ->
                preamp = match.groupValues[1].toFloatOrNull()?.coerceIn(-24f, 24f) ?: preamp
                continue
            }
            filterRegex.find(line)?.let { match ->
                val enabled = match.groupValues[1].equals("ON", ignoreCase = true)
                val type = EqFilterType.fromCode(match.groupValues[2])
                val freq = match.groupValues[3].toFloatOrNull() ?: return@let
                val gain = match.groupValues[4].toFloatOrNull() ?: 0f
                val q = match.groupValues[5].toFloatOrNull() ?: if (type == EqFilterType.LS || type == EqFilterType.HS) 0.707f else 1.41f
                if (freq in 10f..24_000f) {
                    bands += EqBand(
                        frequency = freq,
                        gainDb = gain.coerceIn(-24f, 24f),
                        q = q.coerceIn(0.1f, 18f),
                        type = type,
                        enabled = enabled,
                    )
                }
            }
        }
        if (bands.isEmpty()) {
            return Result.failure(IllegalArgumentException("未识别到有效的 EqualizerAPO / AutoEQ / GraphicEQ 或 JSON 滤波器配置"))
        }
        return Result.success(
            EqPreset(
                id = "imp-${UUID.randomUUID()}",
                name = name,
                preampDb = preamp,
                bands = bands.take(32),
                builtIn = false,
                sourceFormat = "EqualizerAPO",
            ),
        )
    }

    private fun parseGraphicEq(name: String, body: String): Result<EqPreset> {
        val points = body.split(';')
            .mapNotNull { entry ->
                val parts = entry.trim().split(Regex("""\s+"""))
                if (parts.size < 2) return@mapNotNull null
                val f = parts[0].toFloatOrNull() ?: return@mapNotNull null
                val g = parts[1].toFloatOrNull() ?: return@mapNotNull null
                if (f in 10f..24_000f) f to g.coerceIn(-24f, 24f) else null
            }
            .sortedBy { it.first }
        if (points.isEmpty()) {
            return Result.failure(IllegalArgumentException("GraphicEQ 配置中没有有效的频点数据"))
        }
        // Sample cleanly onto the 10 standard octave bands using log-frequency interpolation.
        val bands = STANDARD_EQ_FREQUENCIES.map { targetFreq ->
            val gain = interpolateLogFreq(points, targetFreq)
            EqBand(frequency = targetFreq, gainDb = gain, q = 1.41f, type = EqFilterType.PK, enabled = true)
        }
        val maxBoost = bands.maxOfOrNull { it.gainDb }?.coerceAtLeast(0f) ?: 0f
        val preamp = (-maxBoost).coerceIn(-12f, 0f)
        return Result.success(
            EqPreset(
                id = "imp-${UUID.randomUUID()}",
                name = name,
                preampDb = preamp,
                bands = bands,
                builtIn = false,
                sourceFormat = "GraphicEQ",
            ),
        )
    }

    private fun interpolateLogFreq(points: List<Pair<Float, Float>>, targetFreq: Float): Float {
        if (targetFreq <= points.first().first) return points.first().second
        if (targetFreq >= points.last().first) return points.last().second
        for (i in 0 until points.lastIndex) {
            val (f0, g0) = points[i]
            val (f1, g1) = points[i + 1]
            if (targetFreq in f0..f1) {
                val t = ((ln(targetFreq) - ln(f0)) / (ln(f1) - ln(f0)).coerceAtLeast(1e-6f)).coerceIn(0f, 1f)
                return (g0 + (g1 - g0) * t).coerceIn(-24f, 24f)
            }
        }
        return 0f
    }

    private fun parseJson(defaultName: String, content: String): Result<EqPreset> = runCatching {
        val json = JSONObject(content)
        val name = json.optString("name").trim().ifBlank { defaultName }.take(48)
        val preamp = when {
            json.has("preampDb") -> json.optDouble("preampDb", 0.0)
            json.has("preamp") -> json.optDouble("preamp", 0.0)
            else -> 0.0
        }.toFloat().coerceIn(-24f, 24f)
        val array = json.optJSONArray("bands") ?: json.optJSONArray("filters")
            ?: throw IllegalArgumentException("JSON 缺少 bands 或 filters 数组")
        val bands = mutableListOf<EqBand>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val freq = when {
                item.has("frequency") -> item.optDouble("frequency", 0.0)
                item.has("freq") -> item.optDouble("freq", 0.0)
                item.has("fc") -> item.optDouble("fc", 0.0)
                else -> 0.0
            }.toFloat()
            val gain = when {
                item.has("gainDb") -> item.optDouble("gainDb", 0.0)
                item.has("gain") -> item.optDouble("gain", 0.0)
                else -> 0.0
            }.toFloat().coerceIn(-24f, 24f)
            val q = item.optDouble("q", 1.41).toFloat().coerceIn(0.1f, 18f)
            val type = EqFilterType.fromCode(item.optString("type", "PK"))
            val enabled = item.optBoolean("enabled", true)
            if (freq in 10f..24_000f) {
                bands += EqBand(frequency = freq, gainDb = gain, q = q, type = type, enabled = enabled)
            }
        }
        require(bands.isNotEmpty()) { "JSON 中没有有效的频段" }
        EqPreset(
            id = "imp-${UUID.randomUUID()}",
            name = name,
            preampDb = preamp,
            bands = bands.take(32),
            builtIn = false,
            sourceFormat = "JSON",
        )
    }

    fun exportEqualizerApo(name: String, preampDb: Float, bands: List<EqBand>): String = buildString {
        appendLine("# Yunting EQ Export: $name")
        appendLine(String.format(Locale.US, "Preamp: %.1f dB", preampDb))
        bands.forEachIndexed { index, band ->
            val state = if (band.enabled) "ON" else "OFF"
            val line = when (band.type) {
                EqFilterType.LP, EqFilterType.HP ->
                    String.format(Locale.US, "Filter %d: %s %s Fc %.1f Hz Q %.2f", index + 1, state, band.type.code, band.frequency, band.q)
                else ->
                    String.format(Locale.US, "Filter %d: %s %s Fc %.1f Hz Gain %.1f dB Q %.2f", index + 1, state, band.type.code, band.frequency, band.gainDb, band.q)
            }
            appendLine(line)
        }
    }
}

internal object EqualizerStore {
    private const val PREFS_NAME = "equalizer"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PREAMP = "preampDb"
    private const val KEY_PRESET_ID = "activePresetId"
    private const val KEY_BANDS = "bands"
    private const val KEY_IMPORTED = "importedPresets"

    @Volatile private var initialized = false
    private lateinit var prefs: SharedPreferences
    private val _state = MutableStateFlow(EqState())
    val state: StateFlow<EqState> = _state.asStateFlow()

    fun initialize(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val bands = decodeBands(prefs.getString(KEY_BANDS, null)).ifEmpty { flatEqBands() }
            val imported = decodePresets(prefs.getString(KEY_IMPORTED, null))
            _state.value = EqState(
                enabled = prefs.getBoolean(KEY_ENABLED, false),
                preampDb = prefs.getFloat(KEY_PREAMP, 0f).coerceIn(-12f, 12f),
                activePresetId = prefs.getString(KEY_PRESET_ID, "flat"),
                bands = bands,
                importedPresets = imported,
            )
            initialized = true
        }
    }

    fun setEnabled(enabled: Boolean) {
        update { it.copy(enabled = enabled) }
    }

    fun setPreamp(preampDb: Float) {
        update { it.copy(preampDb = preampDb.coerceIn(-12f, 12f), activePresetId = null) }
    }

    fun setBandGain(index: Int, gainDb: Float) {
        update { current ->
            if (index !in current.bands.indices) return@update current
            val next = current.bands.toMutableList()
            next[index] = next[index].copy(gainDb = gainDb.coerceIn(-12f, 12f))
            current.copy(bands = next, activePresetId = null)
        }
    }

    fun setBandEnabled(index: Int, enabled: Boolean) {
        update { current ->
            if (index !in current.bands.indices) return@update current
            val next = current.bands.toMutableList()
            next[index] = next[index].copy(enabled = enabled)
            current.copy(bands = next, activePresetId = null)
        }
    }

    fun setBandParams(
        index: Int,
        frequency: Float,
        gainDb: Float,
        q: Float,
        type: EqFilterType,
        enabled: Boolean,
    ) {
        update { current ->
            if (index !in current.bands.indices) return@update current
            val next = current.bands.toMutableList()
            next[index] = EqBand(
                frequency = frequency.coerceIn(10f, 24_000f),
                gainDb = gainDb.coerceIn(-24f, 24f),
                q = q.coerceIn(0.1f, 18f),
                type = type,
                enabled = enabled,
            )
            current.copy(bands = next, activePresetId = null)
        }
    }

    fun applyPreset(preset: EqPreset) {
        update {
            it.copy(
                enabled = if (preset.id == "flat") it.enabled else true,
                preampDb = preset.preampDb.coerceIn(-12f, 12f),
                bands = preset.bands,
                activePresetId = preset.id,
            )
        }
    }

    fun resetFlat() {
        update {
            it.copy(preampDb = 0f, bands = flatEqBands(), activePresetId = "flat")
        }
    }

    fun saveImportedPreset(preset: EqPreset) {
        update { current ->
            val updated = (listOf(preset) + current.importedPresets.filterNot { it.name == preset.name }).take(30)
            current.copy(
                enabled = true,
                preampDb = preset.preampDb.coerceIn(-12f, 12f),
                bands = preset.bands,
                activePresetId = preset.id,
                importedPresets = updated,
            )
        }
    }

    fun deleteImportedPreset(presetId: String) {
        update { current ->
            val remaining = current.importedPresets.filterNot { it.id == presetId }
            current.copy(
                importedPresets = remaining,
                activePresetId = if (current.activePresetId == presetId) null else current.activePresetId,
            )
        }
    }

    private fun update(transform: (EqState) -> EqState) {
        val next = transform(_state.value)
        _state.value = next
        if (!initialized) return
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putFloat(KEY_PREAMP, next.preampDb)
            .putString(KEY_PRESET_ID, next.activePresetId)
            .putString(KEY_BANDS, encodeBands(next.bands))
            .putString(KEY_IMPORTED, encodePresets(next.importedPresets))
            .apply()
    }

    private fun encodeBands(bands: List<EqBand>): String = JSONArray().apply {
        for (band in bands) {
            put(
                JSONObject()
                    .put("f", band.frequency.toDouble())
                    .put("g", band.gainDb.toDouble())
                    .put("q", band.q.toDouble())
                    .put("t", band.type.code)
                    .put("e", band.enabled),
            )
        }
    }.toString()

    private fun decodeBands(raw: String?): List<EqBand> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            List(array.length()) { index ->
                val obj = array.getJSONObject(index)
                EqBand(
                    frequency = obj.optDouble("f", 1000.0).toFloat(),
                    gainDb = obj.optDouble("g", 0.0).toFloat().coerceIn(-24f, 24f),
                    q = obj.optDouble("q", 1.41).toFloat().coerceIn(0.1f, 18f),
                    type = EqFilterType.fromCode(obj.optString("t", "PK")),
                    enabled = obj.optBoolean("e", true),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun encodePresets(presets: List<EqPreset>): String = JSONArray().apply {
        for (preset in presets) {
            put(
                JSONObject()
                    .put("id", preset.id)
                    .put("name", preset.name)
                    .put("preamp", preset.preampDb.toDouble())
                    .put("format", preset.sourceFormat)
                    .put("bands", JSONArray(encodeBands(preset.bands))),
            )
        }
    }.toString()

    private fun decodePresets(raw: String?): List<EqPreset> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            List(array.length()) { index ->
                val obj = array.getJSONObject(index)
                EqPreset(
                    id = obj.optString("id", "imp-$index"),
                    name = obj.optString("name", "导入预设"),
                    preampDb = obj.optDouble("preamp", 0.0).toFloat().coerceIn(-24f, 24f),
                    bands = decodeBands(obj.optJSONArray("bands")?.toString()),
                    builtIn = false,
                    sourceFormat = obj.optString("format", "导入"),
                )
            }.filter { it.bands.isNotEmpty() }
        }.getOrDefault(emptyList())
    }
}
