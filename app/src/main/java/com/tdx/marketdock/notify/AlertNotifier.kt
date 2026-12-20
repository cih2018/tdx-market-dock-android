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
 */
class AlertNotifier(private val context: Context) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        const val CHANNEL_ALERT = "tdx-alert"
        const val CHANNEL_STATUS = "tdx-status"
        const val NOTIFY_ID_ALERT = 1001
        const val NOTIFY_ID_STATUS = 1000

        private const val SAMPLE_RATE = 22050
        private const val AMPLITUDE = 0.65
        private const val REPEAT = 3
        private const val GAP_MS = 180
    }

    init {
        createChannels()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val alert = NotificationChannel(
                CHANNEL_ALERT, "大盘共振预警",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "四指数共振方向反转时提示（看多红/看空绿）"
                enableVibration(true)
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
            context, 0, Intent(context, MainActivity::class.java),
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
            context, 1, Intent(context, MainActivity::class.java),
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
        playSound(kind)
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
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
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
