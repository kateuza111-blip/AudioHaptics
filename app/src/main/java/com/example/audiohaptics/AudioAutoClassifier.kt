package com.example.audiohaptics

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

enum class EngineArchetype(val label: String, val desc: String) {
    DUAL_PUNCH("打击双频", "低频瞬态重击 + 高频脆击 + 持续轰鸣衰减"),
    SMOOTH_PAD("柔和铺底", "低强度连续包络共振 + 定音鼓类瞬态"),
    PITCH_ENGINE("声浪变频", "按引擎主频质心动态变频 + 换挡顿挫"),
    SILENT("静默屏蔽", "识别到此类型时保持安静不震动")
}

data class HapticProfile(
    val id: String,
    val name: String,
    val desc: String,
    val archetype: EngineArchetype,
    val isBuiltIn: Boolean,
    val gain: Float,
    val threshold: Float,
    val voiceReject: Float,
    val cooldownMs: Float,
    val curve: Float,
    val maxCap: Float,
    val baseFreq: Int,
    val crispFreq: Int,
    val enableCrisp: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("desc", desc)
        put("archetype", archetype.name)
        put("isBuiltIn", isBuiltIn)
        put("gain", gain.toDouble())
        put("threshold", threshold.toDouble())
        put("voiceReject", voiceReject.toDouble())
        put("cooldownMs", cooldownMs.toDouble())
        put("curve", curve.toDouble())
        put("maxCap", maxCap.toDouble())
        put("baseFreq", baseFreq)
        put("crispFreq", crispFreq)
        put("enableCrisp", enableCrisp)
    }

    companion object {
        fun fromJson(obj: JSONObject): HapticProfile? {
            val id = obj.optString("id", "").trim()
            val name = obj.optString("name", "").trim()
            if (id.isEmpty() || name.isEmpty()) return null
            val archName = obj.optString("archetype", EngineArchetype.DUAL_PUNCH.name)
            val arch = EngineArchetype.entries.firstOrNull { it.name == archName } ?: EngineArchetype.DUAL_PUNCH
            return HapticProfile(
                id = id,
                name = name,
                desc = obj.optString("desc", arch.desc),
                archetype = arch,
                isBuiltIn = obj.optBoolean("isBuiltIn", false),
                gain = obj.optDouble("gain", 3.6).toFloat().coerceIn(0.5f, 10.0f),
                threshold = obj.optDouble("threshold", 0.022).toFloat().coerceIn(0.005f, 0.12f),
                voiceReject = obj.optDouble("voiceReject", 0.0).toFloat().coerceIn(0.0f, 1.5f),
                cooldownMs = obj.optDouble("cooldownMs", 90.0).toFloat().coerceIn(55f, 220f),
                curve = obj.optDouble("curve", 1.15).toFloat().coerceIn(0.5f, 2.5f),
                maxCap = obj.optDouble("maxCap", 85.0).toFloat().coerceIn(25f, 100f),
                baseFreq = obj.optInt("baseFreq", 26).coerceIn(10, 90),
                crispFreq = obj.optInt("crispFreq", 86).coerceIn(40, 100),
                enableCrisp = obj.optBoolean("enableCrisp", true)
            )
        }
    }
}

data class PredictionResult(
    val bestProfile: HapticProfile,
    val bestProb: Float,
    val secondProfile: HapticProfile?,
    val secondProb: Float,
    val probMap: Map<String, Float>
)

/**
 * 12 维音量无关声学特征提取器（512 点 FFT，16kHz 采样率）
 */
class SpectralFeatureTracker(private val sampleRate: Int = 16000) {
    companion object {
        const val FFT_SIZE = 512
        const val FEATURE_DIM = 12
        private const val WINDOW_FRAMES = 20 // 20 * 80ms = 1.6 秒滑窗
    }

    private val ring = DoubleArray(FFT_SIZE)
    private var ringPos = 0
    private var samplesFilled = 0
    private var hopCounter = 0

    private val hann = DoubleArray(FFT_SIZE) { i ->
        0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))
    }
    private val real = DoubleArray(FFT_SIZE)
    private val imag = DoubleArray(FFT_SIZE)
    private val prevNormMag = DoubleArray(FFT_SIZE / 2)

    private val frameFeatures = Array(WINDOW_FRAMES) { DoubleArray(FEATURE_DIM) }
    private val frameRmsHistory = DoubleArray(WINDOW_FRAMES)
    private val bassRmsHistory = DoubleArray(WINDOW_FRAMES)
    private var historyIdx = 0
    private var historyCount = 0

    fun reset() {
        ringPos = 0
        samplesFilled = 0
        hopCounter = 0
        historyIdx = 0
        historyCount = 0
        prevNormMag.fill(0.0)
    }

    fun pushFrame(pcm: ShortArray, count: Int): FloatArray? {
        for (i in 0 until count) {
            ring[ringPos] = pcm[i] / 32768.0
            ringPos = (ringPos + 1) % FFT_SIZE
            if (samplesFilled < FFT_SIZE) samplesFilled++
        }
        hopCounter++
        if (samplesFilled < FFT_SIZE || hopCounter < 4) return null
        hopCounter = 0

        extractOneFftFrame()
        if (historyCount < 4) return null
        return buildWindowSummary()
    }

    private fun extractOneFftFrame() {
        var sumSq = 0.0
        var zc = 0
        var prevSample = 0.0

        for (i in 0 until FFT_SIZE) {
            val idx = (ringPos + i) % FFT_SIZE
            val s = ring[idx]
            sumSq += s * s
            if (i > 0 && ((s >= 0.0 && prevSample < 0.0) || (s < 0.0 && prevSample >= 0.0))) {
                zc++
            }
            prevSample = s
            real[i] = s * hann[i]
            imag[i] = 0.0
        }

        val frameRms = sqrt(sumSq / FFT_SIZE)
        fftInPlace(real, imag)

        val half = FFT_SIZE / 2
        var totalPower = 1e-12
        var magSum = 1e-12
        var weightedBinSum = 0.0
        var logPowerSum = 0.0

        var pSubBass = 0.0
        var pBass = 0.0
        var pLowMid = 0.0
        var pVoice = 0.0
        var pHighMid = 0.0
        var pHigh = 0.0

        val mags = DoubleArray(half)
        for (k in 1 until half) {
            val p = real[k] * real[k] + imag[k] * imag[k]
            val m = sqrt(p)
            mags[k] = m
            totalPower += p
            magSum += m
            weightedBinSum += k * m
            logPowerSum += ln(p + 1e-12)

            when (k) {
                in 1..2 -> pSubBass += p
                in 3..6 -> pBass += p
                in 7..16 -> pLowMid += p
                in 17..64 -> pVoice += p
                in 65..144 -> pHighMid += p
                else -> pHigh += p
            }
        }

        val normFactor = sqrt(totalPower)
        var flux = 0.0
        for (k in 1 until half) {
            val nm = mags[k] / normFactor
            val diff = nm - prevNormMag[k]
            if (diff > 0.0) flux += diff
            prevNormMag[k] = nm
        }

        val centroid = ((weightedBinSum / magSum) / 96.0).coerceIn(0.0, 1.0)
        val geomMean = exp(logPowerSum / (half - 1))
        val arithMean = totalPower / (half - 1)
        val flatness = (geomMean / (arithMean + 1e-12)).coerceIn(0.0, 1.0).pow(0.35)
        val zcr = ((zc.toDouble() / FFT_SIZE) * 3.5).coerceIn(0.0, 1.0)

        val f = frameFeatures[historyIdx]
        f[0] = sqrt(pSubBass / totalPower).coerceIn(0.0, 1.0)
        f[1] = sqrt(pBass / totalPower).coerceIn(0.0, 1.0)
        f[2] = sqrt(pLowMid / totalPower).coerceIn(0.0, 1.0)
        f[3] = sqrt(pVoice / totalPower).coerceIn(0.0, 1.0)
        f[4] = sqrt(pHighMid / totalPower).coerceIn(0.0, 1.0)
        f[5] = sqrt(pHigh / totalPower).coerceIn(0.0, 1.0)
        f[6] = centroid
        f[7] = flatness
        f[8] = (flux * 0.28).coerceIn(0.0, 1.0)
        f[9] = 0.0
        f[10] = 0.0
        f[11] = zcr

        frameRmsHistory[historyIdx] = frameRms
        bassRmsHistory[historyIdx] = sqrt((pSubBass + pBass) / (FFT_SIZE * FFT_SIZE))

        historyIdx = (historyIdx + 1) % WINDOW_FRAMES
        if (historyCount < WINDOW_FRAMES) historyCount++
    }

    private fun buildWindowSummary(): FloatArray {
        val out = FloatArray(FEATURE_DIM)
        val n = historyCount

        for (d in 0 until FEATURE_DIM) {
            var sum = 0.0
            for (i in 0 until n) sum += frameFeatures[i][d]
            out[d] = (sum / n).toFloat()
        }

        var rmsSum = 0.0
        for (i in 0 until n) rmsSum += frameRmsHistory[i]
        val rmsMean = rmsSum / n + 1e-6
        var rmsVarSum = 0.0
        for (i in 0 until n) {
            val d = frameRmsHistory[i] - rmsMean
            rmsVarSum += d * d
        }
        val rmsCv = (sqrt(rmsVarSum / n) / rmsMean).coerceIn(0.0, 1.0)

        var bassMean = 1e-6
        var bassPosFlux = 0.0
        for (i in 0 until n) bassMean += bassRmsHistory[i]
        bassMean /= n
        for (i in 1 until n) {
            val idxCur = (historyIdx - n + i + WINDOW_FRAMES) % WINDOW_FRAMES
            val idxPrev = (idxCur - 1 + WINDOW_FRAMES) % WINDOW_FRAMES
            val diff = bassRmsHistory[idxCur] - bassRmsHistory[idxPrev]
            if (diff > 0.0) bassPosFlux += diff
        }
        val bassPunch = ((bassPosFlux / max(1, n - 1)) / bassMean * 2.2).coerceIn(0.0, 1.0)

        out[9] = rmsCv.toFloat()
        out[10] = bassPunch.toFloat()
        return out
    }

    private fun fftInPlace(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenR = cos(ang)
            val wLenI = sin(ang)
            var i = 0
            while (i < n) {
                var wr = 1.0
                var wi = 0.0
                val half = len shr 1
                for (k in 0 until half) {
                    val uR = re[i + k]
                    val uI = im[i + k]
                    val vR = re[i + k + half] * wr - im[i + k + half] * wi
                    val vI = re[i + k + half] * wi + im[i + k + half] * wr
                    re[i + k] = uR + vR
                    im[i + k] = uI + vI
                    re[i + k + half] = uR - vR
                    im[i + k + half] = uI - vI
                    val nextWr = wr * wLenR - wi * wLenI
                    wi = wr * wLenI + wi * wLenR
                    wr = nextWr
                }
                i += len
            }
            len = len shl 1
        }
    }
}

/**
 * 动态风格配置库 + 带先验锚点的在线自学习分类器 + 开放 JSON 导出导入
 */
object AudioAutoClassifier {
    private const val DIM = SpectralFeatureTracker.FEATURE_DIM
    private const val MAX_PER_PROFILE = 80
    private const val SCHEMA_VERSION = 1
    private const val PREF_KEY_PROFILES = "profiles_json_v7"
    private const val PREF_KEY_SAMPLES = "samples_json_v7"

    private data class Sample(val profileId: String, val features: FloatArray)

    private var prefs: SharedPreferences? = null
    private val profiles = mutableListOf<HapticProfile>()
    private val samples = mutableListOf<Sample>()

    private var weights: Array<DoubleArray> = emptyArray()
    private var bias: DoubleArray = DoubleArray(0)
    private var classSampleCounts: IntArray = IntArray(0)

    // 校准后的 6 个内置声学先验（平衡了各档起跑线）
    private val builtInPriorW = mapOf(
        "pop_anime" to doubleArrayOf(0.4, 0.8, 0.2, 1.2, 1.3, 1.2, 0.5, -0.3, 0.9, -0.2, 0.7, 0.4),
        "edm_beat" to doubleArrayOf(2.3, 1.5, -0.2, -1.1, 0.5, 0.6, 0.1, 0.2, 1.3, 0.4, 2.0, 0.1),
        "symphony" to doubleArrayOf(0.2, 1.1, 1.9, 0.3, -0.6, -1.2, -0.7, -2.0, -0.9, -0.2, -1.4, -0.9),
        "movie_action" to doubleArrayOf(1.5, 0.6, 0.1, -0.2, 1.3, 0.6, 0.3, 1.4, 0.8, 1.8, 0.9, 0.3),
        "racing_engine" to doubleArrayOf(0.4, 1.5, 2.0, -0.9, 0.2, -0.6, -0.3, 1.8, -1.1, -1.9, -1.3, -0.8),
        "speech_quiet" to doubleArrayOf(-2.0, -1.3, 0.2, 2.4, 0.1, -0.4, 0.2, -0.6, -0.2, 1.5, -1.6, 0.9)
    )
    private val builtInPriorB = mapOf(
        "pop_anime" to -1.25,
        "edm_beat" to -1.35,
        "symphony" to 0.95,
        "movie_action" to -1.85,
        "racing_engine" to -0.30,
        "speech_quiet" to -0.35
    )

    fun defaultBuiltInProfiles(): List<HapticProfile> = listOf(
        HapticProfile(
            id = "pop_anime",
            name = "流行",
            desc = "关闭人声屏蔽，低鼓+高频脆击全开，适合带人声歌曲与MV",
            archetype = EngineArchetype.DUAL_PUNCH,
            isBuiltIn = true,
            gain = 3.6f, threshold = 0.020f, voiceReject = 0.0f, cooldownMs = 85f,
            curve = 1.15f, maxCap = 85f, baseFreq = 26, crispFreq = 85, enableCrisp = true
        ),
        HapticProfile(
            id = "edm_beat",
            name = "电音",
            desc = "高门限+短冷却，专注强低频底鼓与快节奏打击",
            archetype = EngineArchetype.DUAL_PUNCH,
            isBuiltIn = true,
            gain = 4.2f, threshold = 0.028f, voiceReject = 0.15f, cooldownMs = 75f,
            curve = 1.30f, maxCap = 90f, baseFreq = 20, crispFreq = 88, enableCrisp = true
        ),
        HapticProfile(
            id = "symphony",
            name = "交响",
            desc = "低强度柔和连续包络铺底+定音鼓瞬态，避开马达饱和发糊",
            archetype = EngineArchetype.SMOOTH_PAD,
            isBuiltIn = true,
            gain = 3.4f, threshold = 0.014f, voiceReject = 0.0f, cooldownMs = 135f,
            curve = 0.95f, maxCap = 55f, baseFreq = 22, crispFreq = 75, enableCrisp = false
        ),
        HapticProfile(
            id = "movie_action",
            name = "电影",
            desc = "强力过滤对白，突出枪声脆击与爆炸长尾衰减",
            archetype = EngineArchetype.DUAL_PUNCH,
            isBuiltIn = true,
            gain = 4.0f, threshold = 0.024f, voiceReject = 0.55f, cooldownMs = 100f,
            curve = 1.25f, maxCap = 90f, baseFreq = 24, crispFreq = 92, enableCrisp = true
        ),
        HapticProfile(
            id = "racing_engine",
            name = "赛车",
            desc = "追踪引擎转速主频动态变频，换挡与路肩冲击叠顿挫",
            archetype = EngineArchetype.PITCH_ENGINE,
            isBuiltIn = true,
            gain = 3.5f, threshold = 0.016f, voiceReject = 0.35f, cooldownMs = 115f,
            curve = 1.05f, maxCap = 70f, baseFreq = 25, crispFreq = 80, enableCrisp = false
        ),
        HapticProfile(
            id = "speech_quiet",
            name = "口播",
            desc = "纯人声说话、播客或解说场景保持安静不误震",
            archetype = EngineArchetype.SILENT,
            isBuiltIn = true,
            gain = 1.0f, threshold = 0.10f, voiceReject = 1.5f, cooldownMs = 150f,
            curve = 1.5f, maxCap = 30f, baseFreq = 25, crispFreq = 80, enableCrisp = false
        )
    )

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences("audio_haptics_ml_v7", Context.MODE_PRIVATE)
        loadProfiles()
        loadSamples()
        refit()
    }

    @Synchronized
    fun getProfiles(): List<HapticProfile> = profiles.toList()

    @Synchronized
    fun getProfileById(id: String): HapticProfile {
        return profiles.firstOrNull { it.id == id } ?: profiles.first()
    }

    @Synchronized
    fun nextProfileId(currentId: String): String {
        val idx = profiles.indexOfFirst { it.id == currentId }
        return if (idx < 0) profiles.first().id else profiles[(idx + 1) % profiles.size].id
    }

    @Synchronized
    fun addCustomProfile(name: String, archetype: EngineArchetype): HapticProfile {
        val cleanName = name.trim().take(8).ifEmpty { "自定义" }
        val newId = "custom_${System.currentTimeMillis()}"
        val template = when (archetype) {
            EngineArchetype.DUAL_PUNCH -> HapticProfile(
                newId, cleanName, "自定义打击双频配置", archetype, false,
                3.8f, 0.022f, 0.15f, 90f, 1.2f, 85f, 24, 88, true
            )
            EngineArchetype.SMOOTH_PAD -> HapticProfile(
                newId, cleanName, "自定义柔和铺底配置", archetype, false,
                3.4f, 0.015f, 0.0f, 130f, 0.95f, 55f, 24, 75, false
            )
            EngineArchetype.PITCH_ENGINE -> HapticProfile(
                newId, cleanName, "自定义声浪变频配置", archetype, false,
                3.5f, 0.016f, 0.30f, 115f, 1.05f, 70f, 25, 80, false
            )
            EngineArchetype.SILENT -> HapticProfile(
                newId, cleanName, "自定义静默屏蔽配置", archetype, false,
                1.0f, 0.10f, 1.5f, 150f, 1.5f, 30f, 25, 80, false
            )
        }
        profiles.add(template)
        saveProfiles()
        refit()
        return template
    }

    @Synchronized
    fun updateProfile(updated: HapticProfile) {
        val idx = profiles.indexOfFirst { it.id == updated.id }
        if (idx >= 0) {
            profiles[idx] = updated
            saveProfiles()
        }
    }

    @Synchronized
    fun deleteCustomProfile(id: String): Boolean {
        val target = profiles.firstOrNull { it.id == id } ?: return false
        if (target.isBuiltIn || profiles.size <= 1) return false
        profiles.removeAll { it.id == id }
        samples.removeAll { it.profileId == id }
        saveProfiles()
        saveSamples()
        refit()
        return true
    }

    @Synchronized
    fun sampleCount(): Int = samples.size

    @Synchronized
    fun sampleSummaryByProfile(): String {
        if (samples.isEmpty()) return "尚未录入个人纠偏，当前使用初始声学先验"
        val map = linkedMapOf<String, Int>()
        samples.forEach { s -> map[s.profileId] = (map[s.profileId] ?: 0) + 1 }
        return profiles.mapNotNull { p ->
            val cnt = map[p.id] ?: 0
            if (cnt > 0) "${p.name}:$cnt" else null
        }.joinToString("  ").ifEmpty { "尚未录入有效样本" }
    }

    @Synchronized
    fun predict(features: FloatArray): PredictionResult {
        val n = profiles.size
        val logits = DoubleArray(n)
        var maxLogit = Double.NEGATIVE_INFINITY
        for (c in 0 until n) {
            val p = profiles[c]
            // 未训练过的自定义分类强制休眠，避免干扰正常识别
            if (!p.isBuiltIn && classSampleCounts[c] == 0) {
                logits[c] = -1e9
                continue
            }
            var s = bias[c]
            val wc = weights[c]
            for (d in 0 until DIM) s += wc[d] * features[d]
            logits[c] = s
            if (s > maxLogit) maxLogit = s
        }

        var sumExp = 0.0
        val probs = FloatArray(n)
        for (c in 0 until n) {
            val e = if (logits[c] < -1e8) 0.0 else exp(logits[c] - maxLogit)
            probs[c] = e.toFloat()
            sumExp += e
        }
        val safeSum = if (sumExp <= 0.0) 1.0 else sumExp
        val probMap = LinkedHashMap<String, Float>(n)
        var bestIdx = 0
        var secondIdx = -1

        for (c in 0 until n) {
            probs[c] = (probs[c] / safeSum).toFloat()
            probMap[profiles[c].id] = probs[c]
            if (c > 0) {
                if (probs[c] > probs[bestIdx]) {
                    secondIdx = bestIdx
                    bestIdx = c
                } else if (secondIdx < 0 || probs[c] > probs[secondIdx]) {
                    secondIdx = c
                }
            }
        }

        return PredictionResult(
            bestProfile = profiles[bestIdx],
            bestProb = probs[bestIdx],
            secondProfile = if (secondIdx >= 0) profiles[secondIdx] else null,
            secondProb = if (secondIdx >= 0) probs[secondIdx] else 0f,
            probMap = probMap
        )
    }

    @Synchronized
    fun learn(features: FloatArray, profileId: String): Int {
        if (profiles.none { it.id == profileId }) return samples.size
        val sameCount = samples.count { it.profileId == profileId }
        if (sameCount >= MAX_PER_PROFILE) {
            val oldest = samples.indexOfFirst { it.profileId == profileId }
            if (oldest >= 0) samples.removeAt(oldest)
        }
        samples.add(Sample(profileId, features.copyOf()))
        refit()
        saveSamples()
        return samples.size
    }

    @Synchronized
    fun resetLearning() {
        samples.clear()
        refit()
        saveSamples()
    }

    @Synchronized
    fun exportBackupJson(): String {
        val root = JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("app", "AudioHaptics")
            put("exportedAt", System.currentTimeMillis())
            put("featureDim", DIM)
            val pArr = JSONArray()
            profiles.forEach { pArr.put(it.toJson()) }
            put("profiles", pArr)

            val sArr = JSONArray()
            samples.forEach { s ->
                val fArr = JSONArray()
                s.features.forEach { fArr.put(it.toDouble()) }
                sArr.put(JSONObject().apply {
                    put("profileId", s.profileId)
                    put("f", fArr)
                })
            }
            put("samples", sArr)
        }
        return root.toString(2)
    }

    @Synchronized
    fun importBackupJson(rawJson: String, merge: Boolean): String {
        val root = JSONObject(rawJson)
        val pArr = root.optJSONArray("profiles")
        val sArr = root.optJSONArray("samples")

        val parsedProfiles = mutableListOf<HapticProfile>()
        if (pArr != null) {
            for (i in 0 until pArr.length()) {
                val obj = pArr.optJSONObject(i) ?: continue
                HapticProfile.fromJson(obj)?.let { parsedProfiles.add(it) }
            }
        }

        val parsedSamples = mutableListOf<Sample>()
        if (sArr != null) {
            for (i in 0 until sArr.length()) {
                val obj = sArr.optJSONObject(i) ?: continue
                val pid = obj.optString("profileId", "")
                val fArr = obj.optJSONArray("f") ?: continue
                if (pid.isNotEmpty() && fArr.length() == DIM) {
                    val vec = FloatArray(DIM) { idx -> fArr.optDouble(idx, 0.0).toFloat() }
                    parsedSamples.add(Sample(pid, vec))
                }
            }
        }

        if (parsedProfiles.isEmpty() && parsedSamples.isEmpty()) {
            return "导入失败：文件内未检测到有效的风格配置或样本数据"
        }

        var addedProfiles = 0
        var addedSamples = 0

        if (!merge) {
            if (parsedProfiles.isNotEmpty()) {
                profiles.clear()
                profiles.addAll(parsedProfiles)
                addedProfiles = parsedProfiles.size
            }
            samples.clear()
            parsedSamples.forEach { s ->
                if (profiles.any { it.id == s.profileId }) {
                    samples.add(s)
                    addedSamples++
                }
            }
        } else {
            parsedProfiles.forEach { incoming ->
                val idx = profiles.indexOfFirst { it.id == incoming.id }
                if (idx < 0) {
                    profiles.add(incoming)
                    addedProfiles++
                } else if (!incoming.isBuiltIn) {
                    profiles[idx] = incoming
                }
            }
            parsedSamples.forEach { incoming ->
                if (profiles.any { it.id == incoming.profileId }) {
                    val isDup = samples.any {
                        it.profileId == incoming.profileId && featureDistance(it.features, incoming.features) < 0.015f
                    }
                    if (!isDup) {
                        val sameCount = samples.count { it.profileId == incoming.profileId }
                        if (sameCount >= MAX_PER_PROFILE) {
                            val oldest = samples.indexOfFirst { it.profileId == incoming.profileId }
                            if (oldest >= 0) samples.removeAt(oldest)
                        }
                        samples.add(incoming)
                        addedSamples++
                    }
                }
            }
        }

        if (profiles.isEmpty()) {
            profiles.addAll(defaultBuiltInProfiles())
        }
        saveProfiles()
        saveSamples()
        refit()

        val modeLabel = if (merge) "合并" else "覆盖"
        return "${modeLabel}导入成功：处理风格 $addedProfiles 项，入库样本 $addedSamples 条（当前总计 ${samples.size} 条）"
    }

    fun featureDistance(a: FloatArray, b: FloatArray): Float {
        var sumSq = 0.0
        for (i in 0 until DIM) {
            val d = a[i] - b[i]
            sumSq += d * d
        }
        return sqrt(sumSq).toFloat()
    }

    private fun refit() {
        val nClasses = profiles.size
        val idToIdx = HashMap<String, Int>(nClasses)
        val priorW = Array(nClasses) { c ->
            val p = profiles[c]
            idToIdx[p.id] = c
            builtInPriorW[p.id]?.copyOf() ?: DoubleArray(DIM)
        }
        val priorB = DoubleArray(nClasses) { c ->
            val p = profiles[c]
            builtInPriorB[p.id] ?: -0.50
        }

        weights = Array(nClasses) { c -> priorW[c].copyOf() }
        bias = priorB.copyOf()
        classSampleCounts = IntArray(nClasses)

        val validSamples = samples.mapNotNull { s ->
            val idx = idToIdx[s.profileId] ?: return@mapNotNull null
            classSampleCounts[idx]++
            idx to s.features
        }
        if (validSamples.isEmpty()) return

        val lambdaW = 0.50
        val lambdaB = 0.25
        val lr = 0.09 / (1.0 + validSamples.size / 20.0)
        val epochs = 70

        val gradW = Array(nClasses) { DoubleArray(DIM) }
        val gradB = DoubleArray(nClasses)
        val logits = DoubleArray(nClasses)
        val probs = DoubleArray(nClasses)

        for (ep in 0 until epochs) {
            for (c in 0 until nClasses) {
                gradW[c].fill(0.0)
                gradB[c] = 0.0
            }

            for ((labelIdx, feat) in validSamples) {
                var maxL = Double.NEGATIVE_INFINITY
                for (c in 0 until nClasses) {
                    if (!profiles[c].isBuiltIn && classSampleCounts[c] == 0) {
                        logits[c] = -1e9
                        continue
                    }
                    var v = bias[c]
                    val wc = weights[c]
                    for (d in 0 until DIM) v += wc[d] * feat[d]
                    logits[c] = v
                    if (v > maxL) maxL = v
                }
                var sumE = 0.0
                for (c in 0 until nClasses) {
                    val e = if (logits[c] < -1e8) 0.0 else exp(logits[c] - maxL)
                    probs[c] = e
                    sumE += e
                }
                val safeSum = if (sumE <= 0.0) 1.0 else sumE
                for (c in 0 until nClasses) {
                    if (!profiles[c].isBuiltIn && classSampleCounts[c] == 0) continue
                    val p = probs[c] / safeSum
                    val err = p - (if (c == labelIdx) 1.0 else 0.0)
                    gradB[c] += err
                    val gwc = gradW[c]
                    for (d in 0 until DIM) gwc[d] += err * feat[d]
                }
            }

            for (c in 0 until nClasses) {
                if (!profiles[c].isBuiltIn && classSampleCounts[c] == 0) continue
                val wc = weights[c]
                val pwc = priorW[c]
                val gwc = gradW[c]
                for (d in 0 until DIM) {
                    wc[d] -= lr * (gwc[d] + lambdaW * (wc[d] - pwc[d]))
                }
                bias[c] -= lr * (gradB[c] + lambdaB * (bias[c] - priorB[c]))
            }
        }
    }

    private fun saveProfiles() {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        prefs?.edit()?.putString(PREF_KEY_PROFILES, arr.toString())?.apply()
    }

    private fun loadProfiles() {
        profiles.clear()
        val raw = prefs?.getString(PREF_KEY_PROFILES, "") ?: ""
        if (raw.isNotBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { obj ->
                        HapticProfile.fromJson(obj)?.let { profiles.add(it) }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        if (profiles.isEmpty()) {
            profiles.addAll(defaultBuiltInProfiles())
            saveProfiles()
        }
    }

    private fun saveSamples() {
        val arr = JSONArray()
        samples.forEach { s ->
            val fArr = JSONArray()
            s.features.forEach { fArr.put(it.toDouble()) }
            arr.put(JSONObject().apply {
                put("profileId", s.profileId)
                put("f", fArr)
            })
        }
        prefs?.edit()?.putString(PREF_KEY_SAMPLES, arr.toString())?.apply()
    }

    private fun loadSamples() {
        samples.clear()
        val raw = prefs?.getString(PREF_KEY_SAMPLES, "") ?: ""
        if (raw.isBlank()) return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pid = obj.optString("profileId", "")
                val fArr = obj.optJSONArray("f") ?: continue
                if (pid.isNotEmpty() && fArr.length() == DIM) {
                    val vec = FloatArray(DIM) { idx -> fArr.optDouble(idx, 0.0).toFloat() }
                    samples.add(Sample(pid, vec))
                }
            }
        } catch (_: Throwable) {
        }
    }
}