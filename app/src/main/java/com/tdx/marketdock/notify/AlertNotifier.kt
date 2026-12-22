package com.tdx.marketdock.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.tdx.marketdock.MainActivity
import com.tdx.marketdock.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

/**
 * 通知栏 + 声音预警 —— 与桌面 alert_sound.py 同口径：
 * 看多上行双音(880→1174.66Hz)，看空下行双音(440→293.66Hz)，连响3次，幅度0.65，Hann包络。
 * 用 AudioTrack 直接播程序化 PCM，不依赖 assets 音频文件（与桌面零依赖思路一致）。
 * v26：声音改走媒体音量（USAGE_MEDIA）；预警时同步主动强震动（约2.46s 波形），
 * 通知渠道震动也用同一强波形，解决"震动太弱"的反馈。
 */
class AlertNotifier(private val context: Context) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        const val CHANNEL_ALERT = "tdx-alert"
        const val CHANNEL_STATUS = "tdx-status"
        const val NOTIFY_ID_ALERT = 1001
        const val NOTIFY_ID_STATUS = 1000
        // 测试预警用独立 ID，避免测试通知覆盖真实预警通知（1001）
        const val NOTIFY_ID_TEST = 1002

        private const val SAMPLE_RATE = 22050
        private const val AMPLITUDE = 0.65
        private const val REPEAT = 3
        private const val GAP_MS = 180
        // v26：主动强震动波形（ms）——等0 → 震600 → 停180 → 震600 → 停180 → 震900，约2.46s。
        // 比通知渠道的短默认震动更持久明显，与声音同步触发。
        private val VIBRATE_PATTERN = longArrayOf(0, 600, 180, 600, 180, 900)
    }

    init {
        createChannels()
    }

    /**
     * v33：通知栏点击回主窗口的 Intent（常驻/预警/测试三处统一）。
     * 显式加 NEW_TASK 从 Service 上下文中拉起任务，CLEAR_TOP|SINGLE_TOP 保证复用栈顶唯一
     * MainActivity 并清掉其上页面，避免 vivo 等 ROM 上点击通知只亮通知栏、窗口不回前台。
     * v33 新增 RESET_TASK_IF_NEEDED：国产 ROM 上把后台任务栈整体带回前台，修复"通知常驻但看不到窗口"。
     * launchMode=singleTop 与 CLEAR_TOP|SINGLE_TOP 组合下会走 onNewIntent，不新建实例。
     */
    private fun mainActivityIntent(): Intent = Intent(context, MainActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                 Intent.FLAG_ACTIVITY_NEW_TASK or
                 Intent.FLAG_ACTIVITY_CLEAR_TOP or
                 Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    /** 取系统震动器：API 31+ 走 VibratorManager，低版本走 Vibrator（兼容 minSdk 24）。 */
    private fun systemVibrator(): Vibrator? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    } catch (_: Exception) {
        null
    }

    /** v26：主动强震动，与声音同步；无震动硬件时静默降级。 */
    private fun vibrateStrong() {
        val v = systemVibrator() ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(VIBRATE_PATTERN, -1))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(VIBRATE_PATTERN, -1)
            }
        } catch (_: Exception) {
            // 无震动硬件/被系统拒绝时静默降级，不影响预警通知与声音
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val alert = NotificationChannel(
                CHANNEL_ALERT, "大盘共振预警",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "四指数共振方向反转时提示（看多红/看空绿）"
                enableVibration(true)
                // v26：通知渠道震动也用强波形；API 26+ 生效，配合主动震动更明显。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrationPattern = VIBRATE_PATTERN
                }
            }
            val status = NotificationChannel(
                CHANNEL_STATUS, "监测状态",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "后台监测常驻状态" }
            nm.createNotificationChannel(alert)
            nm.createNotificationChannel(status)
        }
    }

    /** 常驻状态通知（前台服务用） */
    fun buildStatusNotification(text: String): android.app.Notification {
        val pi = PendingIntent.getActivity(
            context, 0, mainActivityIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("大盘共振监测中")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    /** 更新常驻状态通知（前台服务每轮刷新） */
    fun notifyStatusOnly(text: String) {
        nm.notify(NOTIFY_ID_STATUS, buildStatusNotification(text))
    }

    /** 预警通知：仅方向反转时调用 */
    fun notifyAlert(kind: String, barTime: String, votes: String) {
        val isBull = kind == "bullish"
        val pi = PendingIntent.getActivity(
            context, 1, mainActivityIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (isBull) "大盘共振 · 看多（红）" else "大盘共振 · 看空（绿）")
            .setContentText("四指数共振 $votes · $barTime")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "四指数共振 $votes · $barTime\n仅为技术信号提示，不构成投资建议"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(NOTIFY_ID_ALERT, n)
        // v26：声音（媒体音量）+ 主动强震动同步触发
        playSound(kind)
        vibrateStrong()
    }

    /**
     * 测试预警：发出与真实预警完全相同的声音（媒体音量）+ 强震动，并发一条测试通知。
     * 复用 notifyAlert 同款 playSound("bullish") + vibrateStrong()，两者同源，非"假测试"。
     * 测试通知用独立 ID 1002，不覆盖真实预警通知 1001。
     */
    fun testAlert() {
        val pi = PendingIntent.getActivity(
            context, 2, mainActivityIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("大盘共振 · 预警测试")
            .setContentText("这是测试：声音与震动与真实预警一致")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                // compliance：风险提示文案不得删减
                "这是测试：声音与震动与真实预警一致\n仅为技术信号提示，不构成投资建议"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(NOTIFY_ID_TEST, n)
        playSound("bullish")
        vibrateStrong()
    }

    /** 程序化生成双音 PCM 并播放（后台线程，避免阻塞 UI） */
    fun playSound(kind: String) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val tones = if (kind == "bullish") {
                    listOf(880.00 to 110, 1174.66 to 130)   // 上行双音（与桌面一致）
                } else {
                    listOf(440.00 to 150, 293.66 to 180)     // 下行双音
                }
                val pcm = buildSequence(tones)
                playPcm(pcm)
            } catch (_: Exception) {
                // 无声卡/被系统拒绝时静默降级，不影响预警通知
            }
        }
    }

    /** 生成一次双音 + 间隔，连响 REPEAT 次 */
    private fun buildSequence(tones: List<Pair<Double, Int>>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (repeat in 0 until REPEAT) {
            for ((freq, durMs) in tones) {
                out.write(tone(freq, durMs))
            }
            out.write(silence(GAP_MS))
        }
        return out.toByteArray()
    }

    private fun tone(freq: Double, durMs: Int): ByteArray {
        val frames = SAMPLE_RATE * durMs / 1000
        val buf = java.io.ByteArrayOutputStream(frames * 2)
        for (i in 0 until frames) {
            // Hann 包络：淡入淡出，避免削波爆音
            val env = 0.5 - 0.5 * cos(2.0 * PI * i / frames)
            val sample = (AMPLITUDE * env * sin(2.0 * PI * freq * i / SAMPLE_RATE) * 32767).toInt()
            val lo = sample and 0xFF
            val hi = (sample shr 8) and 0xFF
            buf.write(lo); buf.write(hi)
        }
        return buf.toByteArray()
    }

    private fun silence(durMs: Int): ByteArray = ByteArray(SAMPLE_RATE * durMs / 1000 * 2)

    private fun playPcm(pcm: ByteArray) {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // v26：改走媒体音量（原为闹钟音轨，走闹钟音量）。
                    // 用户提示"手机静音/勿扰或闹钟音量为0时只弹通知不响"，媒体音量更可控。
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, pcm.size))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(pcm, 0, pcm.size)
        track.play()
        // 等播放完再 release（阻塞后台线程）
        val durationMs = pcm.size / 2 * 1000L / SAMPLE_RATE
        Thread.sleep(durationMs + 200)
        track.stop()
        track.release()
    }

    private fun cos(x: Double) = Math.cos(x)
}
