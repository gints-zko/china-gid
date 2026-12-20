package kz.gintszko.chinagid

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MainActivity : Activity() {

    companion object {
        var instance: MainActivity? = null
        const val ASSET_HOST = "appassets.androidplatform.net"
        const val SITE_URL = "https://gints-zko.github.io/china-gid/"
        const val START_URL = "https://$ASSET_HOST/assets/www/index.html"
        private const val REQ_PROJECTION = 11
        private const val REQ_OVERLAY = 12
        private const val REQ_NOTIF = 13
        private const val REQ_FILE = 14
    }

    lateinit var web: WebView
    private lateinit var loader: WebViewAssetLoader
    private val prefs by lazy { getSharedPreferences("china_gid", Context.MODE_PRIVATE) }
    private var pageReady = false
    private var pendingShare: String? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var askedNotifications = false

    private fun serverUrl(): String =
        prefs.getString("server_url", "")!!.takeIf { it.startsWith("https://") } ?: SITE_URL

    private fun serverHost(): String? = Uri.parse(serverUrl()).host

    // при смене адреса сайта (или первом запуске этой версии) сбрасываем кэш WebView и старый сохранённый адрес
    private fun migrateSite() {
        if (prefs.getString("loaded_url", "") != SITE_URL) {
            prefs.edit().remove("server_url").putString("loaded_url", SITE_URL).apply()
            web.clearCache(true)
            web.clearHistory()
        }
    }

    private lateinit var bridge: NativeBridge
    private var fromTile = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web = WebView(this)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#12141A")) }
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
        }
        // Ввод кириллицы: WebView получает фокус и обычную системную клавиатуру, клавиши не перехватываются
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.requestFocus()
        web.setBackgroundColor(Color.parseColor("#12141A"))
        bridge = NativeBridge(this)
        web.addJavascriptInterface(bridge, "GincNativeBridge")

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host
                if (host == ASSET_HOST || (host != null && host == serverHost())) return false
                // всё чужое (ссылки магазинов) открываем во внешнем браузере или приложении магазина
                if (request.url.scheme == "https" || request.url.scheme == "http") {
                    try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                    catch (e: Exception) { Toast.makeText(this@MainActivity, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show() }
                }
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                // нет сети: открываем встроенную копию сайта из приложения
                if (request.isForMainFrame && request.url.host != ASSET_HOST) view.loadUrl(START_URL)
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                deliverShare()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val images = params.acceptTypes.any { it.contains("image") }
                val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (images) "image/*" else "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                return try {
                    startActivityForResult(Intent.createChooser(pick, "Выберите файл"), REQ_FILE)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }

        loadStart()
        handleShare(intent)
        handleTile(intent)
    }

    private fun loadStart() {
        pageReady = false
        migrateSite()
        web.loadUrl(serverUrl())
    }

    fun showSettings() {
        val input = EditText(this).apply {
            hint = "https://адрес-вашего-сайта"
            setText(prefs.getString("server_url", ""))
        }
        AlertDialog.Builder(this)
            .setTitle("Адрес сервера")
            .setMessage("Пусто — основной сайт ($SITE_URL), без сети — встроенная версия 1.1.7. Разрешены только адреса https://")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isEmpty() || v.startsWith("https://")) {
                    prefs.edit().putString("server_url", v).apply()
                    loadStart()
                } else Toast.makeText(this, "Нужен адрес, начинающийся с https://", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ---------- «Поделиться» ----------
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
        handleTile(intent)
    }

    @Suppress("DEPRECATION")
    private fun streamUri(i: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streamUris(i: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)) ?: emptyList()

    /** Запуск значков из плитки быстрых настроек: сразу к шагу разрешений и захвата, затем обратно в магазин. */
    private fun handleTile(i: Intent?) {
        if (i?.getBooleanExtra("tile_start", false) != true) return
        i.removeExtra("tile_start")
        fromTile = true
        startCapture()
    }

    private fun handleShare(i: Intent?) {
        if (i == null) return
        if (i.action != Intent.ACTION_SEND && i.action != Intent.ACTION_SEND_MULTIPLE) return
        val text = i.getStringExtra(Intent.EXTRA_TEXT)
        val uris = if (i.action == Intent.ACTION_SEND) listOfNotNull(streamUri(i)) else streamUris(i)
        Thread {
            val images = JSONArray()
            for (u in uris.take(6)) encodeImage(u)?.let { images.put(it) }
            val obj = JSONObject()
            if (text != null) obj.put("text", text)
            obj.put("images", images)
            runOnUiThread { pendingShare = obj.toString(); deliverShare() }
        }.start()
    }

    private fun encodeImage(uri: Uri): String? = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        var sample = 1
        while (maxOf(opts.outWidth, opts.outHeight) / sample > 3200) sample *= 2
        val bmp = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        }
        bmp?.let {
            val k = minOf(1f, 1600f / maxOf(it.width, it.height))
            val scaled = Bitmap.createScaledBitmap(it, (it.width * k).toInt(), (it.height * k).toInt(), true)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
    } catch (e: Exception) { null }

    private fun deliverShare() {
        val data = pendingShare ?: return
        if (!pageReady) return
        pendingShare = null
        web.evaluateJavascript("window.onNativeShare && window.onNativeShare(${JSONObject.quote(data)})", null)
    }

    // ---------- Радар: разрешения и запуск ----------
    fun startCapture() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разрешите показ поверх других окон для «Китай-Гида»", Toast.LENGTH_LONG).show()
            startActivityForResult(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")), REQ_OVERLAY)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !askedNotifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askedNotifications = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == REQ_NOTIF) startCapture() // уведомления не обязательны, продолжаем в любом случае
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FILE -> {
                fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
                fileCallback = null
            }
            REQ_OVERLAY -> if (Settings.canDrawOverlays(this)) startCapture()
                else Toast.makeText(this, "Без этого разрешения кружок-радар не появится", Toast.LENGTH_LONG).show()
            REQ_PROJECTION -> if (resultCode == RESULT_OK && data != null) {
                val svc = Intent(this, CaptureService::class.java)
                    .putExtra("code", resultCode).putExtra("data", data)
                startForegroundService(svc)
                if (fromTile) { fromTile = false; moveTaskToBack(true) }
                // уходим к магазину: кружок остаётся поверх всех окон
                moveTaskToBack(true)
            } else web.evaluateJavascript("window.onNativeCaptureStopped && window.onNativeCaptureStopped()", null)
        }
    }

    fun sendFrameToWeb(base64: String, mode: String) {
        web.evaluateJavascript("window.onNativeRadarFrame && window.onNativeRadarFrame('$base64','$mode')", null)
    }

    override fun onResume() {
        super.onResume()
        syncRadarState()
        QuickTileService.refresh(this)
    }

    /** Сообщаем интерфейсу реальный статус службы при каждом возврате в приложение. */
    fun syncRadarState() {
        val on = CaptureService.isRunning()
        web.evaluateJavascript("window.onNativeRadarState && window.onNativeRadarState($on)", null)
    }

    fun notifyCaptureStopped() {
        web.evaluateJavascript("window.onNativeCaptureStopped && window.onNativeCaptureStopped()", null)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onStop() {
        web.evaluateJavascript("window.__autoSave&&window.__autoSave()", null)
        super.onStop()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        bridge.shutdownTts()
        web.removeJavascriptInterface("GincNativeBridge")
        web.destroy()
        super.onDestroy()
    }
}
