package com.motarjem.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.content.pm.ServiceInfo
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread
import kotlin.math.sqrt

class AudioCaptureService : Service(), TextToSpeech.OnInitListener {
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var voskModel: Model? = null
    private var recognizer: Recognizer? = null
    private var translator: Translator? = null
    private var tts: TextToSpeech? = null
    @Volatile private var capturing = false
    @Volatile private var speechReady = false
    @Volatile private var femaleArabicVoiceReady = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ar")
            val voices = tts?.voices.orEmpty()
            val arabicFemale = voices.firstOrNull { it.locale.language == "ar" && (it.name.contains("female", true) || it.features.any { f -> f.contains("female", true) }) }
            if (arabicFemale != null) { tts?.voice = arabicFemale; femaleArabicVoiceReady = true }
            sendStatus(if (arabicFemale != null) "تم تجهيز صوت عربي نسائي" else "لم أعثر على صوت عربي نسائي مثبت؛ لن أستخدم صوتاً رجاليّاً")
        } else sendStatus("تعذر تشغيل محرك النطق على الجهاز")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = Notification.Builder(this, CHANNEL_ID).setContentTitle("مترجم")
            .setContentText("يلتقط صوت الجهاز ويترجمه").setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIFICATION_ID, notification)

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java) else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (resultCode == 0 || data == null) { sendStatus("بيانات إذن التقاط الصوت غير صالحة"); stopSelf(); return START_NOT_STICKY }
        try {
            projection = (getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).getMediaProjection(resultCode, data)
            prepareEnginesAndCapture()
        } catch (e: Exception) { sendStatus("تعذر بدء الدبلجة: ${e.message ?: "خطأ"}"); stopSelf() }
        return START_NOT_STICKY
    }

    private fun prepareEnginesAndCapture() {
        thread(name = "SpeechEngineSetup") {
            try {
                sendStatus("تحميل محرك التعرف على الكلام لأول مرة (حوالي 40 ميغابايت)")
                val modelDir = ensureEnglishModel()
                voskModel = Model(modelDir.absolutePath)
                recognizer = Recognizer(voskModel, 16000.0f)
                val options = TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.ENGLISH).setTargetLanguage(TranslateLanguage.ARABIC).build()
                translator = Translation.getClient(options)
                translator!!.downloadModelIfNeeded(DownloadConditions.Builder().requireWifi().build())
                    .addOnSuccessListener {
                        speechReady = true
                        sendStatus("اكتملت المحركات — الدبلجة الإنجليزية إلى العربية جاهزة")
                        beginCapture()
                    }
                    .addOnFailureListener { e -> sendStatus("تعذر تنزيل نموذج الترجمة؛ اتصل بالإنترنت ثم أعد المحاولة: ${e.localizedMessage}"); stopSelf() }
            } catch (e: Exception) {
                sendStatus("تعذر تجهيز محرك الكلام: ${e.localizedMessage ?: e.javaClass.simpleName}")
                stopSelf()
            }
        }
    }

    private fun ensureEnglishModel(): File {
        val base = File(filesDir, "vosk-model-small-en-us-0.15")
        if (File(base, "conf/model.conf").exists()) return base
        val zipFile = File(cacheDir, "vosk-en.zip")
        val url = URL("https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip")
        val connection = (url.openConnection() as HttpURLConnection).apply { connectTimeout = 20000; readTimeout = 60000 }
        connection.connect()
        if (connection.responseCode !in 200..299) throw IllegalStateException("تعذر تنزيل نموذج التعرف (${connection.responseCode})")
        connection.inputStream.use { input -> FileOutputStream(zipFile).use { output -> input.copyTo(output) } }
        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val out = File(filesDir, entry.name)
                if (!out.canonicalPath.startsWith(filesDir.canonicalPath + File.separator)) throw IllegalStateException("ملف نموذج غير صالح")
                if (entry.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { stream -> zis.copyTo(stream) }
                }
                zis.closeEntry(); entry = zis.nextEntry
            }
        }
        zipFile.delete()
        if (!File(base, "conf/model.conf").exists()) throw IllegalStateException("ملف نموذج التعرف غير مكتمل")
        return base
    }

    private fun beginCapture() {
        val mp = projection ?: return
        val rate = 16000
        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(android.media.AudioAttributes.USAGE_GAME)
            .addMatchingUsage(android.media.AudioAttributes.USAGE_UNKNOWN).build()
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw IllegalStateException("صيغة التقاط الصوت غير مدعومة")
        val size = min.coerceAtLeast(4096) * 2
        val audio = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(size).setAudioPlaybackCaptureConfig(config).build()
        if (audio.state != AudioRecord.STATE_INITIALIZED) { audio.release(); throw IllegalStateException("فشل تهيئة التقاط صوت الجهاز") }
        recorder = audio; capturing = true; audio.startRecording()
        sendStatus("يستمع الآن — يتعرف على الإنجليزية ويترجمها للفصحى")
        thread(name = "SystemAudioSpeechRecognition") {
            val shorts = ShortArray(size / 2)
            val bytes = ByteArray(shorts.size * 2)
            while (capturing) {
                val count = try { audio.read(shorts, 0, shorts.size) } catch (_: Exception) { -1 }
                if (count > 0) {
                    var sum = 0.0
                    for (i in 0 until count) { val v = shorts[i].toDouble(); sum += v * v; val s = shorts[i].toInt(); bytes[i * 2] = (s and 0xff).toByte(); bytes[i * 2 + 1] = ((s shr 8) and 0xff).toByte() }
                    val rms = sqrt(sum / count).toInt()
                    val r = recognizer ?: continue
                    try {
                        if (r.acceptWaveForm(bytes, count * 2)) {
                            val text = JSONObject(r.result).optString("text").trim()
                            if (text.isNotBlank()) translateAndSpeak(text)
                        }
                        val partial = JSONObject(r.partialResult).optString("partial").trim()
                        if (rms > 80 && partial.isNotBlank()) sendStatus("يتعرف على الكلام: $partial")
                    } catch (e: Exception) { sendStatus("خطأ في التعرف على الكلام: ${e.localizedMessage}") }
                } else if (count < 0) { sendStatus("توقف التقاط الصوت (رمز $count)"); break }
            }
        }
    }

    private fun translateAndSpeak(source: String) {
        val tr = translator ?: return
        sendStatus("الكلام الأصلي: $source")
        tr.translate(source).addOnSuccessListener { translated ->
            if (translated.isNotBlank()) {
                sendBroadcast(Intent(ACTION_TRANSLATION).setPackage(packageName).putExtra(EXTRA_ORIGINAL, source).putExtra(EXTRA_TRANSLATED, translated))
                sendStatus("الترجمة: $translated")
                if (femaleArabicVoiceReady) tts?.speak(translated, TextToSpeech.QUEUE_ADD, null, "motarjem-${System.currentTimeMillis()}")
                else sendStatus("الترجمة جاهزة، لكن يلزم تثبيت صوت عربي نسائي من إعدادات تحويل النص إلى كلام في الهاتف")
            }
        }.addOnFailureListener { e -> sendStatus("فشلت الترجمة: ${e.localizedMessage}") }
    }

    private fun sendStatus(message: String) { sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, message)) }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL_ID, "التقاط ودبلجة صوت الجهاز", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onDestroy() {
        capturing = false
        try { recorder?.stop() } catch (_: Exception) {}
        recorder?.release(); recorder = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { recognizer?.close() } catch (_: Exception) {}
        try { voskModel?.close() } catch (_: Exception) {}
        translator?.close(); translator = null
        tts?.stop(); tts?.shutdown(); tts = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_STATUS = "com.motarjem.app.CAPTURE_STATUS"
        const val ACTION_TRANSLATION = "com.motarjem.app.TRANSLATION"
        const val EXTRA_STATUS = "status"
        const val EXTRA_ORIGINAL = "original"
        const val EXTRA_TRANSLATED = "translated"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        private const val CHANNEL_ID = "audio_capture"
        private const val NOTIFICATION_ID = 72
    }
}
