package kz.gintszko.chinagid

import android.content.ContentValues
import android.content.ContentUris
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import android.webkit.JavascriptInterface
import android.widget.Toast
import java.io.File

/** Мост window.GincNativeBridge. Методы вызываются из JS в фоновом потоке. */
class NativeBridge(private val act: MainActivity) {

    private val profile get() = File(act.filesDir, "pdd_profile.json")

    // ---- Нативная озвучка (русский язык). JS отдаёт по одному предложению ----
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pending: Pair<String, String>? = null
    private var lastText = ""
    private var lastId = ""

    private fun ensureTts() {
        if (tts != null) return
        tts = TextToSpeech(act.applicationContext) { status ->
            val t = tts
            if (status == TextToSpeech.SUCCESS && t != null) {
                val r = t.setLanguage(Locale("ru", "RU"))
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { notifyDone(id) }
                    @Deprecated("old API") override fun onError(id: String?) { notifyDone(id) }
                })
                if (!ttsReady) act.runOnUiThread {
                    Toast.makeText(act, "Нет русского голоса: установите «Синтез речи Google» и русский язык в настройках Android", Toast.LENGTH_LONG).show()
                }
                pending?.let { (text, id) -> pending = null; say(text, id) }
            }
        }
    }

    private fun notifyDone(id: String?) {
        val safe = (id ?: "").filter { it.isLetterOrDigit() || it == '_' }
        act.runOnUiThread { MainActivity.instance?.web?.evaluateJavascript("window.onNativeSpeechDone&&window.onNativeSpeechDone('$safe')", null) }
    }

    private fun say(text: String, id: String) {
        val t = tts ?: return
        if (!ttsReady) { notifyDone(id); return }
        lastText = text; lastId = id
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    @JavascriptInterface fun speakText(text: String, id: String) = act.runOnUiThread {
        ensureTts()
        if (tts == null || !ttsReady) { pending = text to id } else say(text, id)
    }

    /** Пауза: речь останавливается, «Продолжить» повторяет текущее предложение. */
    @JavascriptInterface fun pauseSpeech() = act.runOnUiThread { tts?.stop() }

    @JavascriptInterface fun resumeSpeech() = act.runOnUiThread { if (lastText.isNotEmpty()) say(lastText, lastId) }

    @JavascriptInterface fun stopSpeech() = act.runOnUiThread { pending = null; lastText = ""; tts?.stop() }

    fun shutdownTts() { tts?.stop(); tts?.shutdown(); tts = null; ttsReady = false }

    @JavascriptInterface fun isNative(): Boolean = true

    /** Реальный статус службы радара (для живой синхронизации меню). */
    @JavascriptInterface fun isRunning(): Boolean = CaptureService.isRunning()

    @JavascriptInterface fun startScreenCapture() = act.runOnUiThread { act.startCapture() }

    @JavascriptInterface fun stopScreenCapture() = act.runOnUiThread { CaptureService.stop(act) }

    @JavascriptInterface fun showVerdict(json: String) {
        act.runOnUiThread { CaptureService.instance?.showVerdict(json) }
    }

    /** Профиль хранится одним файлом внутри приложения и переживает смену адреса сервера. */
    @JavascriptInterface fun saveProfile(json: String): Boolean = try {
        val tmp = File(act.filesDir, "pdd_profile.tmp")
        tmp.writeText(json, Charsets.UTF_8)
        tmp.renameTo(profile) || (profile.delete() && tmp.renameTo(profile))
    } catch (e: Exception) { false }

    @JavascriptInterface fun loadProfile(): String =
        try { if (profile.isFile) profile.readText(Charsets.UTF_8) else "" } catch (e: Exception) { "" }

    @JavascriptInterface fun deleteProfile() { profile.delete() }

    /** Сохранение .json (бэкап) в папку «Загрузки». */
    @JavascriptInterface fun saveFile(name: String, text: String) {
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "pdd_file.json" }
        val place = try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safe)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
                act.contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                "Загрузки/$safe"
            } else {
                val dir = act.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!
                File(dir, safe).writeText(text, Charsets.UTF_8)
                dir.absolutePath + "/" + safe
            }
        } catch (e: Exception) { null }
        act.runOnUiThread {
            Toast.makeText(act, if (place != null) "Сохранено: $place" else "Не удалось сохранить файл", Toast.LENGTH_LONG).show()
        }
    }

    @JavascriptInterface fun shareText(title: String, text: String, url: String) {
        val body = listOf(text, url).filter { it.isNotBlank() }.joinToString("\n")
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        act.runOnUiThread { act.startActivity(Intent.createChooser(send, "Поделиться")) }
    }

    /** Тихая автокопия профиля (без ключа Gemini) в «Загрузки»: pdd_profile_auto.json, файл перезаписывается. */
    @JavascriptInterface fun saveAuto(text: String) {
        Thread {
            try {
                val name = "pdd_profile_auto.json"
                if (Build.VERSION.SDK_INT >= 29) {
                    val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                    var uri: android.net.Uri? = null
                    act.contentResolver.query(base, arrayOf(MediaStore.Downloads._ID), "${MediaStore.Downloads.DISPLAY_NAME}=?", arrayOf(name), null)?.use {
                        if (it.moveToFirst()) uri = ContentUris.withAppendedId(base, it.getLong(0))
                    }
                    if (uri == null) {
                        val v = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, name)
                            put(MediaStore.Downloads.MIME_TYPE, "application/json")
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                        uri = act.contentResolver.insert(base, v)
                    }
                    act.contentResolver.openOutputStream(uri!!, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                } else {
                    File(act.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!, name).writeText(text, Charsets.UTF_8)
                }
            } catch (e: Exception) { }
        }.start()
    }

    /** Настройки двух плавающих значков (JSON из вкладки «Перевод»). */
    @JavascriptInterface fun setIcons(json: String) {
        try { CaptureService.cfg = org.json.JSONObject(json) } catch (e: Exception) { return }
        act.getSharedPreferences("china_gid", 0).edit().putString("icons", json).apply()
        act.runOnUiThread { CaptureService.instance?.applyConfig(json) }
    }

    /** Язык интерфейса ru/kk для нативных текстов (уведомление, зона, подсказки). */
    @JavascriptInterface fun setLang(l: String) {
        act.getSharedPreferences("china_gid", 0).edit().putString("lang", if (l == "kk") "kk" else "ru").apply()
        act.runOnUiThread { CaptureService.instance?.refreshLang() }
    }

    @JavascriptInterface fun showTranslation(json: String) {
        act.runOnUiThread { CaptureService.instance?.showTranslation(json) }
    }

    @JavascriptInterface fun openSettings() = act.runOnUiThread { act.showSettings() }
}
