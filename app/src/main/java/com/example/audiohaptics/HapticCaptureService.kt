package com.example.audiohaptics

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object HapticState {
    private var prefs: SharedPreferences? = null

    var isRunning by mutableStateOf(false)
    var isPaused by mutableStateOf(false)
    var autoModeEnabled by mutableStateOf(true)
    var isTempOverride by mutableStateOf(false)
    var enableAgc by mutableStateOf(true)
    var masterScale by mutableFloatStateOf(1.0f)

    var profileList by mutableStateOf<List<HapticProfile>>(emptyList())
    var currentProfile by mutableStateOf(AudioAutoClassifier.defaultBuiltInProfiles().first())

    var editArchetype by mutableStateOf(EngineArchetype.DUAL_PUNCH)
    var gain by mutableFloatStateOf(3.6f)
    var threshold by mutableFloatStateOf(0.020f)
    var voiceReject by mutableFloatStateOf(0.0f)
    var cooldownMs by mutableFloatStateOf(85f)
    var curve by mutableFloatStateOf(1.15f)
    var maxCap by mutableFloatStateOf(85f)
    var baseFreq by mutableFloatStateOf(26f)
    var crispFreq by mutableFloatStateOf(85f)
    var enableCrisp by mutableStateOf(true)

    var liveBass by mutableFloatStateOf(0f)
    var liveHigh by mutableFloatStateOf(0f)
    var liveVoice by mutableFloatStateOf(0f)
    var liveAgcScale by mutableFloatStateOf(1f)
    var liveAmplitude by mutableIntStateOf(0)
    var liveEvent by mutableStateOf("静默")
    var liveAutoHint by mutableStateOf("等待音频输入...")
    var learnFeedback by mutableStateOf("自动模式下点选任意风格 = 临时接管并教模型记住当前音色")
    var learnedSampleCount by mutableIntStateOf(0)
    var learnedSampleDetail by mutableStateOf("")
    var statusMessage by mutableStateOf("未启动")

    @Volatile
    var latestFeatures: FloatArray? = null
    @Volatile
    var latestFeatureTimeMs: Long = 0L
    @Volatile
    var overrideStartMs: Long = 0L
    @Volatile
    var overrideAnchorFeatures: FloatArray? = null

    fun init(context: Context) {
        AudioAutoClassifier.init(context)
        refreshProfilesAndStats()
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences("audio_haptics_v7", Context.MODE_PRIVATE)
        prefs = sp
        autoModeEnabled = sp.getBoolean("autoModeEnabled", true)
        enableAgc = sp.getBoolean("enableAgc", true)
        masterScale = sp.getFloat("masterScale", 1.0f)
        val savedId = sp.getString("profileId", "pop_anime") ?: "pop_anime"
        applyProfile(AudioAutoClassifier.getProfileById(savedId))
    }

    fun refreshProfilesAndStats() {
        profileList = AudioAutoClassifier.getProfiles()
        learnedSampleCount = AudioAutoClassifier.sampleCount()
        learnedSampleDetail = AudioAutoClassifier.sampleSummaryByProfile()
        val refreshedCurrent = AudioAutoClassifier.getProfileById(currentProfile.id)
        if (refreshedCurrent.id != currentProfile.id) {
            applyProfile(refreshedCurrent)
        }
    }

    fun applyProfile(profile: HapticProfile) {
        currentProfile = profile
        editArchetype = profile.archetype
        gain = profile.gain
        threshold = profile.threshold
        voiceReject = profile.voiceReject
        cooldownMs = profile.cooldownMs
        curve = profile.curve
        maxCap = profile.maxCap
        baseFreq = profile.baseFreq.toFloat()
        crispFreq = profile.crispFreq.toFloat()
        enableCrisp = profile.enableCrisp
    }

    fun saveEditsToCurrentProfile() {
        val updated = currentProfile.copy(
            archetype = editArchetype,
            gain = gain,
            threshold = threshold,
            voiceReject = voiceReject,
            cooldownMs = cooldownMs,
            curve = curve,
            maxCap = maxCap,
            baseFreq = baseFreq.roundToInt(),
            crispFreq = crispFreq.roundToInt(),
            enableCrisp = enableCrisp
        )
        AudioAutoClassifier.updateProfile(updated)
        currentProfile = updated
        refreshProfilesAndStats()
        learnFeedback = "已将当前参数保存到「${updated.name}」配置（导出 JSON 时会一并保存）"
    }

    fun onUserSelectProfile(profile: HapticProfile, learnFromCurrent: Boolean) {
        applyProfile(profile)
        if (autoModeEnabled) {
            val now = SystemClock.elapsedRealtime()
            isTempOverride = true
            overrideStartMs = now
            val snap = latestFeatures
            val freshSnap = if (snap != null && (now - latestFeatureTimeMs) < 3500L) snap else null
            overrideAnchorFeatures = freshSnap?.copyOf()

            if (learnFromCurrent && freshSnap != null) {
                val total = AudioAutoClassifier.learn(freshSnap, profile.id)
                refreshProfilesAndStats()
                learnFeedback = "已临时切至「${profile.name}」并记录当前音色（累计 $total 条）"
            } else if (learnFromCurrent) {
                learnFeedback = "已临时切至「${profile.name}」（当前无音频输入，未录入样本）"
            } else {
                learnFeedback = "已通过通知栏切至「${profile.name}」，静音 2.5 秒后自动回弹"
            }
        } else {
            isTempOverride = false
            overrideAnchorFeatures = null
            savePrefs()
        }
    }

    fun releaseTempOverride(reason: String) {
        isTempOverride = false
        overrideAnchorFeatures = null
        learnFeedback = reason
    }

    fun setAutoEnabled(enabled: Boolean) {
        autoModeEnabled = enabled
        isTempOverride = false
        overrideAnchorFeatures = null
        learnFeedback = if (enabled) "已开启自动识别" else "已切换为手动锁定模式"
        savePrefs()
    }

    fun savePrefs() {
        prefs?.edit()?.apply {
            putBoolean("autoModeEnabled", autoModeEnabled)
            putBoolean("enableAgc", enableAgc)
            putFloat("masterScale", masterScale)
            putString("profileId", currentProfile.id)
            apply()
        }
    }
}

@SuppressLint("PrivateApi")
object RichHapticEngine {
    private var initialized = false
    var isReady = false
        private set

    private var createEffectMethod: Method? = null
    private var playerCtor: Constructor<*>? = null
    private var startMethod: Method? = null
    private var startArgCount: Int = -1
    private var stopMethod: Method? = null

    private val effectCache = ConcurrentHashMap<String, Any>()
    @Volatile
    private var activePlayer: Any? = null

    @Synchronized
    fun init(): Boolean {
        if (initialized) return isReady
        initialized = true
        try {
            val effectClazz = Class.forName("android.os.DynamicEffect")
            val playerClazz = Class.forName("android.os.HapticPlayer")
            val avail = playerClazz.getMethod("isAvailable").invoke(null) as? Boolean ?: false
            if (!avail) return false

            createEffectMethod = effectClazz.getMethod("create", String::class.java)
            playerCtor = playerClazz.getConstructor(effectClazz)

            val intType = Int::class.javaPrimitiveType
            val startCandidates = playerClazz.methods.filter { it.name == "start" }
            val chosenStart = startCandidates.firstOrNull { m ->
                m.parameterTypes.size == 1 && m.parameterTypes[0] == intType
            } ?: startCandidates.firstOrNull { m ->
                m.parameterTypes.size == 3 && m.parameterTypes.all { it == intType }
            } ?: startCandidates.firstOrNull { m ->
                m.parameterTypes.size == 4 && m.parameterTypes.all { it == intType }
            } ?: startCandidates.firstOrNull { m ->
                m.parameterTypes.isEmpty()
            } ?: return false

            startMethod = chosenStart
            startArgCount = chosenStart.parameterTypes.size
            stopMethod = playerClazz.methods.firstOrNull {
                it.name == "stop" && it.parameterTypes.isEmpty()
            }
            isReady = true
        } catch (_: Throwable) {
            isReady = false
        }
        return isReady
    }

    fun playTransient(intensity: Int, frequency: Int, interruptPrev: Boolean = true): Boolean {
        if (!init()) return false
        val qInt = ((intensity.coerceIn(10, 100) + 2) / 5 * 5).coerceIn(10, 100)
        val qFreq = ((frequency.coerceIn(0, 100) + 2) / 5 * 5).coerceIn(0, 100)
        val key = "T_${qInt}_$qFreq"
        val effect = effectCache.getOrPut(key) {
            val json = """
                {
                  "Metadata": { "Version": 1 },
                  "Pattern": [
                    {
                      "Event": {
                        "Type": "transient",
                        "RelativeTime": 0,
                        "Parameters": {
                          "Intensity": $qInt,
                          "Frequency": $qFreq
                        }
                      }
                    }
                  ]
                }
            """.trimIndent()
            createEffectMethod?.invoke(null, json) ?: return false
        }
        return playEffectObject(effect, interruptPrev)
    }

    fun playContinuousEnvelope(
        durationMs: Int,
        intensity: Int,
        baseFreq: Int,
        endFreqOffset: Int = 0,
        sustainRatio: Float = 0.55f,
        interruptPrev: Boolean = false
    ): Boolean {
        if (!init()) return false
        val qDur = ((durationMs.coerceIn(90, 460) + 10) / 20 * 20).coerceIn(100, 460)
        val qInt = ((intensity.coerceIn(12, 100) + 2) / 4 * 4).coerceIn(12, 100)
        val qFreq = ((baseFreq.coerceIn(10, 90) + 2) / 5 * 5).coerceIn(10, 90)
        val qSus = ((sustainRatio.coerceIn(0.3f, 0.95f) * 10).roundToInt() / 10.0f)
        val key = "C_${qDur}_${qInt}_${qFreq}_${endFreqOffset}_$qSus"

        val attackTime = (qDur * 0.16).roundToInt().coerceIn(18, 40)
        val releaseStart = (qDur * 0.72).roundToInt().coerceAtLeast(attackTime + 20)
        val midOffset = endFreqOffset / 2

        val effect = effectCache.getOrPut(key) {
            val json = """
                {
                  "Metadata": { "Version": 1 },
                  "Pattern": [
                    {
                      "Event": {
                        "Type": "continuous",
                        "RelativeTime": 0,
                        "Duration": $qDur,
                        "Parameters": {
                          "Intensity": $qInt,
                          "Frequency": $qFreq,
                          "Curve": [
                            { "Time": 0, "Intensity": 0, "Frequency": 0 },
                            { "Time": $attackTime, "Intensity": 1.0, "Frequency": 0 },
                            { "Time": $releaseStart, "Intensity": $qSus, "Frequency": $midOffset },
                            { "Time": $qDur, "Intensity": 0, "Frequency": $endFreqOffset }
                          ]
                        }
                      }
                    }
                  ]
                }
            """.trimIndent()
            createEffectMethod?.invoke(null, json) ?: return false
        }
        return playEffectObject(effect, interruptPrev)
    }

    @Synchronized
    private fun playEffectObject(effect: Any, interruptPrev: Boolean): Boolean {
        return try {
            if (interruptPrev) {
                activePlayer?.let { prev ->
                    try {
                        stopMethod?.invoke(prev)
                    } catch (_: Throwable) {
                    }
                }
            }
            val player = playerCtor?.newInstance(effect) ?: return false
            when (startArgCount) {
                1 -> startMethod?.invoke(player, 1)
                3 -> startMethod?.invoke(player, 1, 0, 255)
                4 -> startMethod?.invoke(player, 1, 0, 255, 0)
                0 -> startMethod?.invoke(player)
                else -> return false
            }
            activePlayer = player
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun stop() {
        activePlayer?.let { prev ->
            try {
                stopMethod?.invoke(prev)
            } catch (_: Throwable) {
            }
        }
        activePlayer = null
    }
}

private class BiquadBandpass(sampleRate: Int, centerHz: Double, q: Double) {
    private val b0: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    init {
        val w0 = 2.0 * PI * centerHz / sampleRate
        val alpha = sin(w0) / (2.0 * q)
        val cosW0 = cos(w0)
        val a0 = 1.0 + alpha
        b0 = alpha / a0
        b2 = -alpha / a0
        a1 = (-2.0 * cosW0) / a0
        a2 = (1.0 - alpha) / a0
    }

    fun process(x: Double): Double {
        val y = b0 * x + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = x
        y2 = y1
        y1 = y
        return y
    }
}

class HapticCaptureService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_TOGGLE_PAUSE = "ACTION_TOGGLE_PAUSE"
        const val ACTION_NEXT_MODE = "ACTION_NEXT_MODE"
        const val ACTION_RESUME_AUTO = "ACTION_RESUME_AUTO"
        const val ACTION_SYNC_NOTIF = "ACTION_SYNC_NOTIF"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_DATA = "EXTRA_DATA"
        private const val CHANNEL_ID = "audio_haptics_channel"
        private const val NOTIF_ID = 1001
    }

    private var mediaProjection: MediaProjection? = null
    @Volatile
    private var activeAudioRecord: AudioRecord? = null
    private var workerThread: Thread? = null

    @Volatile
    private var running = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var vibrator: Vibrator

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        HapticState.init(this)
        val vm = getSystemService(VibratorManager::class.java)
        vibrator = vm.defaultVibrator
        RichHapticEngine.init()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                HapticState.isPaused = !HapticState.isPaused
                if (HapticState.isPaused) {
                    RichHapticEngine.stop()
                    vibrator.cancel()
                    HapticState.liveEvent = "已暂停"
                    HapticState.liveAmplitude = 0
                }
                updateNotification()
                return START_NOT_STICKY
            }
            ACTION_NEXT_MODE -> {
                val nextId = AudioAutoClassifier.nextProfileId(HapticState.currentProfile.id)
                val nextProfile = AudioAutoClassifier.getProfileById(nextId)
                HapticState.onUserSelectProfile(nextProfile, learnFromCurrent = false)
                updateNotification()
                return START_NOT_STICKY
            }
            ACTION_RESUME_AUTO -> {
                HapticState.releaseTempOverride("已手动恢复自动识别")
                updateNotification()
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOTIF -> {
                if (HapticState.isRunning) updateNotification()
                return START_NOT_STICKY
            }
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            updateStatus("未拿到系统内录授权")
            stopSelf()
            return START_NOT_STICKY
        }

        // 防重复启动：若旧会话仍在运行，先彻底回收再启动新通道
        if (running || workerThread != null || mediaProjection != null) {
            stopCapture()
        }

        HapticState.isPaused = false
        startAsForeground()

        try {
            val pm = getSystemService(MediaProjectionManager::class.java)
            val projection = pm.getMediaProjection(resultCode, data)
            if (projection == null) {
                updateStatus("MediaProjection 初始化失败")
                stopSelf()
                return START_NOT_STICKY
            }
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (mediaProjection === projection) {
                        stopCapture()
                        stopSelf()
                    }
                }
            }, mainHandler)
            mediaProjection = projection
            startAudioLoop(projection)
        } catch (e: Exception) {
            updateStatus("启动失败: ${e.message}")
            stopCapture()
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getService(
            this, 1,
            Intent(this, HapticCaptureService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val nextModeIntent = PendingIntent.getService(
            this, 2,
            Intent(this, HapticCaptureService::class.java).apply { action = ACTION_NEXT_MODE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val modePrefix = when {
            !HapticState.autoModeEnabled -> "手动"
            HapticState.isTempOverride -> "临时接管"
            else -> "自动"
        }
        val stateText = if (HapticState.isPaused) "已暂停" else modePrefix
        val pauseBtnText = if (HapticState.isPaused) "恢复" else "暂停"

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("[$stateText] ${HapticState.currentProfile.name}")
            .setContentText(
                if (HapticState.isTempOverride) "切视频/静音 2.5 秒后自动回弹"
                else HapticState.liveAutoHint
            )
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, pauseBtnText, pauseIntent).build())
            .addAction(Notification.Action.Builder(null, "临时切档", nextModeIntent).build())

        if (HapticState.autoModeEnabled && HapticState.isTempOverride) {
            val resumeAutoIntent = PendingIntent.getService(
                this, 3,
                Intent(this, HapticCaptureService::class.java).apply { action = ACTION_RESUME_AUTO },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(Notification.Action.Builder(null, "回自动", resumeAutoIntent).build())
        }

        return builder.build()
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "全局音频震动服务",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
        startForeground(
            NOTIF_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
    }

    private fun updateNotification() {
        mainHandler.post {
            if (!running) return@post
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification())
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioLoop(projection: MediaProjection) {
        running = true
        mainHandler.post {
            HapticState.isRunning = true
            HapticState.statusMessage = if (RichHapticEngine.isReady) {
                "运行中（宽频开放引擎）"
            } else {
                "运行中（传统脉宽回退）"
            }
        }

        val thread = Thread {
            var localRecord: AudioRecord? = null
            try {
                val sampleRate = 16000
                val frameSize = 320

                val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val record = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(max(minBuf, frameSize * 2 * 4))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()

                localRecord = record
                activeAudioRecord = record
                record.startRecording()

                val featureTracker = SpectralFeatureTracker(sampleRate)
                val bassFilter = BiquadBandpass(sampleRate, centerHz = 60.0, q = 0.85)
                val warmLowMidFilter = BiquadBandpass(sampleRate, centerHz = 165.0, q = 0.90)
                val highEngineFilter = BiquadBandpass(sampleRate, centerHz = 290.0, q = 1.00)
                val voiceFilter = BiquadBandpass(sampleRate, centerHz = 950.0, q = 0.60)
                val crispHighFilter = BiquadBandpass(sampleRate, centerHz = 2800.0, q = 0.80)

                var bassFloor = 0.008
                var highFloor = 0.006
                var warmFloor = 0.008
                var prevBassRms = 0.0
                var prevHighRms = 0.0
                var prevEngineTotal = 0.0

                var agcPeak = 0.14
                var sustainFrames = 0
                var motorBusyUntilMs = 0L
                var lastTriggerMs = 0L
                var lastLevel = 0
                var currentEvent = "静默"
                var displayLevel = 0
                var uiCounter = 0

                val smoothProbs = HashMap<String, Float>()
                var silentFrames = 0
                var classifyFrameCounter = 0
                var switchHoldCounter = 0
                var driftHoldCounter = 0
                var pendingCandidateId = ""

                val buffer = ShortArray(frameSize)

                while (running) {
                    val read = record.read(buffer, 0, frameSize)
                    if (read <= 0) {
                        if (!running) break
                        continue
                    }
                    if (HapticState.isPaused) continue

                    var rawSq = 0.0
                    var bassSq = 0.0
                    var warmSq = 0.0
                    var engHighSq = 0.0
                    var voiceSq = 0.0
                    var crispSq = 0.0

                    for (i in 0 until read) {
                        val x = buffer[i] / 32768.0
                        rawSq += x * x
                        val b = bassFilter.process(x)
                        val w = warmLowMidFilter.process(x)
                        val eh = highEngineFilter.process(x)
                        val v = voiceFilter.process(x)
                        val h = crispHighFilter.process(x)
                        bassSq += b * b
                        warmSq += w * w
                        engHighSq += eh * eh
                        voiceSq += v * v
                        crispSq += h * h
                    }

                    val fullRms = sqrt(rawSq / read)
                    val now = SystemClock.elapsedRealtime()

                    if (fullRms < 0.0055) {
                        silentFrames++
                        if (silentFrames == 125) {
                            featureTracker.reset()
                            if (HapticState.autoModeEnabled && HapticState.isTempOverride) {
                                mainHandler.post {
                                    HapticState.releaseTempOverride("检测到切视频/静音，已自动回弹")
                                }
                                updateNotification()
                            }
                        }
                    } else {
                        silentFrames = 0
                        val feat = featureTracker.pushFrame(buffer, read)
                        if (feat != null) {
                            HapticState.latestFeatures = feat
                            HapticState.latestFeatureTimeMs = now
                            classifyFrameCounter++

                            if (classifyFrameCounter >= 5) {
                                classifyFrameCounter = 0
                                val pred = AudioAutoClassifier.predict(feat)
                                val secondText = pred.secondProfile?.let {
                                    " · ${it.name} ${(pred.secondProb * 100).roundToInt()}%"
                                } ?: ""
                                val hint = "${pred.bestProfile.name} ${(pred.bestProb * 100).roundToInt()}%$secondText"
                                mainHandler.post { HapticState.liveAutoHint = hint }

                                if (HapticState.autoModeEnabled) {
                                    if (HapticState.isTempOverride) {
                                        val anchor = HapticState.overrideAnchorFeatures
                                        if (anchor != null && now - HapticState.overrideStartMs > 12_000L) {
                                            val dist = AudioAutoClassifier.featureDistance(feat, anchor)
                                            if (dist > 0.62f) {
                                                driftHoldCounter++
                                                if (driftHoldCounter >= 4) {
                                                    driftHoldCounter = 0
                                                    mainHandler.post {
                                                        HapticState.releaseTempOverride("音色场景已切换，自动回弹至智能识别")
                                                    }
                                                    updateNotification()
                                                }
                                            } else {
                                                driftHoldCounter = 0
                                            }
                                        }
                                    } else {
                                        smoothProbs.keys.retainAll(pred.probMap.keys)
                                        pred.probMap.forEach { (id, prob) ->
                                            val old = smoothProbs[id] ?: prob
                                            smoothProbs[id] = 0.62f * old + 0.38f * prob
                                        }
                                        val bestEntry = smoothProbs.maxByOrNull { it.value }
                                        val curId = HapticState.currentProfile.id
                                        val curProb = smoothProbs[curId] ?: 0f

                                        if (bestEntry != null &&
                                            bestEntry.key != curId &&
                                            bestEntry.value >= curProb + 0.11f
                                        ) {
                                            if (pendingCandidateId == bestEntry.key) {
                                                switchHoldCounter++
                                            } else {
                                                pendingCandidateId = bestEntry.key
                                                switchHoldCounter = 1
                                            }
                                            if (switchHoldCounter >= 3) {
                                                switchHoldCounter = 0
                                                val target = AudioAutoClassifier.getProfileById(bestEntry.key)
                                                mainHandler.post { HapticState.applyProfile(target) }
                                                updateNotification()
                                            }
                                        } else {
                                            pendingCandidateId = ""
                                            switchHoldCounter = 0
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val rawBass = sqrt(bassSq / read)
                    val rawWarm = sqrt(warmSq / read)
                    val rawEngHigh = sqrt(engHighSq / read)
                    val rawVoice = sqrt(voiceSq / read)
                    val rawCrisp = sqrt(crispSq / read)

                    val frameMax = max(max(rawBass, rawWarm), max(rawVoice, rawCrisp))
                    if (frameMax > 0.012) {
                        agcPeak = if (frameMax > agcPeak) {
                            0.85 * agcPeak + 0.15 * frameMax
                        } else {
                            0.993 * agcPeak + 0.007 * frameMax
                        }
                    }
                    val agcScale = if (HapticState.enableAgc) {
                        (0.16 / agcPeak.coerceAtLeast(0.035)).coerceIn(0.65, 2.2)
                    } else {
                        1.0
                    }

                    val bassRms = rawBass * agcScale
                    val warmRms = rawWarm * agcScale
                    val engHighRms = rawEngHigh * agcScale
                    val voiceRms = rawVoice * agcScale
                    val highRms = rawCrisp * agcScale

                    val bassFlux = max(0.0, bassRms - prevBassRms)
                    val highFlux = max(0.0, highRms - prevHighRms)
                    prevBassRms = bassRms
                    prevHighRms = highRms

                    bassFloor = if (bassRms < bassFloor) 0.90 * bassFloor + 0.10 * bassRms else 0.985 * bassFloor + 0.015 * bassRms
                    highFloor = if (highRms < highFloor) 0.90 * highFloor + 0.10 * highRms else 0.985 * highFloor + 0.015 * highRms
                    warmFloor = if (warmRms < warmFloor) 0.90 * warmFloor + 0.10 * warmRms else 0.985 * warmFloor + 0.015 * warmRms

                    val netBass = max(0.0, bassRms - bassFloor * 0.70)
                    val netHigh = max(0.0, highRms - highFloor * 0.75)
                    val netWarm = max(0.0, warmRms - warmFloor * 0.70)

                    val arch = HapticState.editArchetype
                    val th = HapticState.threshold.toDouble()
                    val gain = HapticState.gain.toDouble()
                    val curve = HapticState.curve.toDouble()
                    val voiceReject = HapticState.voiceReject.toDouble()
                    val cooldown = HapticState.cooldownMs.toLong()
                    val scale = HapticState.masterScale.toDouble()
                    val cap = (HapticState.maxCap * scale).roundToInt().coerceIn(20, 100)
                    val baseFreq = HapticState.baseFreq.roundToInt().coerceIn(10, 85)
                    val crispFreq = HapticState.crispFreq.roundToInt().coerceIn(45, 100)
                    val enableCrisp = HapticState.enableCrisp
                    val useRich = RichHapticEngine.isReady

                    val bassToVoice = bassRms / (voiceRms + 0.004)
                    val isSpeechDominated = voiceReject > 0.01 &&
                            bassToVoice < voiceReject &&
                            !(netBass > th * 2.8 && bassToVoice > voiceReject * 0.55)

                    when (arch) {
                        EngineArchetype.SILENT -> {
                            sustainFrames = 0
                            displayLevel = 0
                            currentEvent = "静默档（不震动）"
                        }

                        EngineArchetype.SMOOTH_PAD -> {
                            val symEnergy = netBass * 0.75 + netWarm * 0.55
                            if (symEnergy > th) {
                                val normalized = ((symEnergy - th) * gain).coerceIn(0.0, 1.0)
                                val shaped = normalized.pow(curve)
                                val isTimpani = bassFlux > th * 0.65 && shaped > 0.45

                                if (isTimpani && now >= motorBusyUntilMs) {
                                    val intensity = (28 + shaped * (cap - 14)).toInt().coerceIn(22, (cap + 15).coerceAtMost(95))
                                    if (useRich) {
                                        RichHapticEngine.playTransient(intensity, frequency = (baseFreq - 4).coerceAtLeast(10), interruptPrev = true)
                                    } else {
                                        vibrator.vibrate(VibrationEffect.createOneShot(18L, 255))
                                    }
                                    motorBusyUntilMs = now + cooldown
                                    displayLevel = intensity
                                    currentEvent = "重击叠加 (强$intensity)"
                                } else if (now >= motorBusyUntilMs) {
                                    val padCap = cap.coerceAtMost(64)
                                    val intensity = (15 + shaped * (padCap - 15)).toInt().coerceIn(14, padCap)
                                    val pitch = if (netWarm > netBass * 1.15) (baseFreq + 16).coerceAtMost(65) else baseFreq
                                    if (useRich) {
                                        RichHapticEngine.playContinuousEnvelope(
                                            durationMs = 200,
                                            intensity = intensity,
                                            baseFreq = pitch,
                                            endFreqOffset = -4,
                                            sustainRatio = 0.80f,
                                            interruptPrev = false
                                        )
                                    }
                                    motorBusyUntilMs = now + 175L
                                    displayLevel = intensity
                                    currentEvent = "柔和铺底 (强$intensity 频$pitch)"
                                }
                            } else if (now >= motorBusyUntilMs) {
                                currentEvent = "静默"
                                displayLevel = 0
                            }
                        }

                        EngineArchetype.PITCH_ENGINE -> {
                            val engTotal = bassRms * 0.9 + warmRms * 1.0 + engHighRms * 1.1
                            val engDelta = engTotal - prevEngineTotal
                            prevEngineTotal = engTotal

                            if (engTotal > th * 1.4 && !isSpeechDominated) {
                                val sum = bassRms + warmRms + engHighRms + 1e-6
                                val rpmRatio = ((warmRms * 0.5 + engHighRms * 1.0) / sum).coerceIn(0.0, 1.0)
                                val targetFreq = (baseFreq - 7 + rpmRatio * 68.0).toInt().coerceIn(15, 88)
                                val norm = ((engTotal - th) * gain * 0.7).coerceIn(0.0, 1.0)
                                val intensity = (20 + norm.pow(curve) * (cap - 20)).toInt().coerceIn(18, cap)

                                val isShiftShock = (engDelta < -th * 1.3 || bassFlux > th * 0.9) && now >= lastTriggerMs + 180L
                                if (isShiftShock && useRich) {
                                    RichHapticEngine.playTransient((intensity + 15).coerceAtMost(95), baseFreq, interruptPrev = true)
                                    motorBusyUntilMs = now + 90L
                                    lastTriggerMs = now
                                    displayLevel = intensity
                                    currentEvent = "顿挫冲击 (频$targetFreq)"
                                } else if (now >= motorBusyUntilMs) {
                                    if (useRich) {
                                        RichHapticEngine.playContinuousEnvelope(
                                            durationMs = 150,
                                            intensity = intensity,
                                            baseFreq = targetFreq,
                                            endFreqOffset = 4,
                                            sustainRatio = 0.85f,
                                            interruptPrev = false
                                        )
                                    }
                                    motorBusyUntilMs = now + 130L
                                    displayLevel = intensity
                                    currentEvent = "声浪跟随 (强$intensity 频$targetFreq)"
                                }
                            } else if (now >= motorBusyUntilMs) {
                                currentEvent = if (isSpeechDominated) "解说已屏蔽" else "静默"
                                displayLevel = 0
                            }
                        }

                        EngineArchetype.DUAL_PUNCH -> {
                            if (netBass > th) {
                                if (isSpeechDominated) {
                                    sustainFrames = 0
                                    if (now >= motorBusyUntilMs) {
                                        currentEvent = "人声已屏蔽"
                                        displayLevel = 0
                                    }
                                } else {
                                    sustainFrames++
                                    val energyScore = netBass + bassFlux * 1.4
                                    val normalized = ((energyScore - th) * gain).coerceIn(0.0, 1.0)
                                    var shaped = normalized.pow(curve)
                                    if (sustainFrames > 100) shaped *= 0.55

                                    val level = (shaped * 100.0).toInt().coerceIn(0, 100)
                                    val isSharpHit = bassFlux > th * 0.42 && level >= 15
                                    val canOverride = isSharpHit &&
                                            level >= lastLevel + 30 &&
                                            now >= lastTriggerMs + 50L

                                    if (isSharpHit && (now >= motorBusyUntilMs || canOverride)) {
                                        val intensity = (22 + (level / 100.0) * (cap - 22)).toInt().coerceIn(20, cap)
                                        if (useRich) {
                                            val freq = (baseFreq + 6 - level * 0.16).toInt().coerceIn(10, 50)
                                            RichHapticEngine.playTransient(intensity, freq, interruptPrev = true)
                                            currentEvent = "低频重击 (强$intensity 频$freq)"
                                        } else {
                                            fireLegacyPunch(level)
                                            currentEvent = "脉宽重击 ($level%)"
                                        }
                                        motorBusyUntilMs = now + cooldown
                                        lastTriggerMs = now
                                        lastLevel = level
                                        displayLevel = intensity
                                    } else if (sustainFrames >= 4 && level >= 20 && now >= motorBusyUntilMs) {
                                        val intensity = (24 + (level / 100.0) * (cap - 24)).toInt().coerceIn(22, cap)
                                        if (useRich) {
                                            val dur = if (voiceReject >= 0.4) 220 else 150
                                            RichHapticEngine.playContinuousEnvelope(
                                                durationMs = dur,
                                                intensity = intensity,
                                                baseFreq = baseFreq,
                                                endFreqOffset = -15,
                                                sustainRatio = 0.55f,
                                                interruptPrev = false
                                            )
                                            motorBusyUntilMs = now + (dur - 15L)
                                            currentEvent = "持续低频衰减 (强$intensity)"
                                        } else {
                                            val gapMs = if (level >= 60) 26L else 44L
                                            vibrator.vibrate(
                                                VibrationEffect.createWaveform(
                                                    longArrayOf(15L, gapMs, 12L),
                                                    intArrayOf(255, 0, 255),
                                                    -1
                                                )
                                            )
                                            motorBusyUntilMs = now + 115L
                                            currentEvent = "脉宽轰鸣 ($level%)"
                                        }
                                        lastTriggerMs = now
                                        lastLevel = level
                                        displayLevel = intensity
                                    }
                                }
                            } else if (
                                useRich &&
                                enableCrisp &&
                                now >= motorBusyUntilMs &&
                                highFlux > th * 0.85 &&
                                netHigh > voiceRms * 0.90
                            ) {
                                sustainFrames = 0
                                val highNorm = ((highFlux * 1.8) * gain).coerceIn(0.0, 1.0)
                                val intensity = (24 + highNorm.pow(curve) * (cap - 24)).toInt().coerceIn(22, cap)
                                RichHapticEngine.playTransient(intensity, frequency = crispFreq, interruptPrev = false)
                                motorBusyUntilMs = now + max(65L, cooldown - 20L)
                                lastTriggerMs = now
                                lastLevel = intensity
                                displayLevel = intensity
                                currentEvent = "高频脆击 (强$intensity 频$crispFreq)"
                            } else {
                                sustainFrames = max(0, sustainFrames - 2)
                                if (now >= motorBusyUntilMs) {
                                    currentEvent = "静默"
                                    displayLevel = 0
                                    lastLevel = 0
                                }
                            }
                        }
                    }

                    uiCounter++
                    if (uiCounter >= 3) {
                        uiCounter = 0
                        val uiBass = (bassRms * 5.0).toFloat().coerceIn(0f, 1f)
                        val uiHigh = (highRms * 5.0).toFloat().coerceIn(0f, 1f)
                        val uiVoice = (voiceRms * 5.0).toFloat().coerceIn(0f, 1f)
                        val uiAgc = agcScale.toFloat()
                        val uiLvl = displayLevel
                        val uiEvent = currentEvent
                        mainHandler.post {
                            HapticState.liveBass = uiBass
                            HapticState.liveHigh = uiHigh
                            HapticState.liveVoice = uiVoice
                            HapticState.liveAgcScale = uiAgc
                            HapticState.liveAmplitude = uiLvl
                            HapticState.liveEvent = uiEvent
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) {
                    updateStatus("采集异常: ${e.message}")
                }
            } finally {
                // 仅在采集线程内部释放 AudioRecord，彻底避免跨线程释放崩溃
                try {
                    localRecord?.stop()
                } catch (_: Exception) {
                }
                try {
                    localRecord?.release()
                } catch (_: Exception) {
                }
                if (activeAudioRecord === localRecord) {
                    activeAudioRecord = null
                }
                if (running) {
                    running = false
                    mainHandler.post {
                        stopCapture()
                        stopSelf()
                    }
                }
            }
        }
        workerThread = thread
        thread.start()
    }

    private fun fireLegacyPunch(level: Int) {
        when {
            level >= 70 -> vibrator.vibrate(
                VibrationEffect.createWaveform(
                    longArrayOf(23L, 18L, 15L),
                    intArrayOf(255, 0, 255),
                    -1
                )
            )
            level >= 35 -> vibrator.vibrate(VibrationEffect.createOneShot(19L, 255))
            else -> vibrator.vibrate(VibrationEffect.createOneShot(10L, 255))
        }
    }

    private fun updateStatus(msg: String) {
        mainHandler.post {
            HapticState.statusMessage = msg
        }
    }

    private fun stopCapture() {
        running = false
        try {
            activeAudioRecord?.stop()
        } catch (_: Exception) {
        }

        val t = workerThread
        workerThread = null
        if (t != null && Thread.currentThread() !== t) {
            try {
                t.join(450)
            } catch (_: InterruptedException) {
            }
        }

        val proj = mediaProjection
        mediaProjection = null
        try {
            proj?.stop()
        } catch (_: Exception) {
        }

        try {
            RichHapticEngine.stop()
            vibrator.cancel()
        } catch (_: Exception) {
        }

        mainHandler.post {
            HapticState.isRunning = false
            HapticState.isPaused = false
            HapticState.isTempOverride = false
            HapticState.liveBass = 0f
            HapticState.liveHigh = 0f
            HapticState.liveVoice = 0f
            HapticState.liveAmplitude = 0
            HapticState.liveEvent = "静默"
            if (HapticState.statusMessage.startsWith("运行中")) {
                HapticState.statusMessage = "已停止"
            }
        }
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }
}