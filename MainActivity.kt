package com.dark.browser

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.webkit.JavascriptInterface
import android.util.Base64
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.util.UUID
import java.util.Locale
import android.app.DownloadManager
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.fragment.app.FragmentActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : FragmentActivity() {

    private val PASSWORD_IMPORT_REQUEST = 7201
    private val WALLPAPER_PICK_REQUEST = 7202

    private fun parsePasswordCsv(text: String): List<JSONObject> {
        val clean = text.removePrefix("\uFEFF")
        val firstLine = clean.substringBefore('\n')
        val delimiter = when {
            firstLine.count { it == ';' } > firstLine.count { it == ',' } &&
                firstLine.count { it == ';' } >= firstLine.count { it == '\t' } -> ';'
            firstLine.count { it == '\t' } > firstLine.count { it == ',' } -> '\t'
            else -> ','
        }
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < clean.length) {
            val c = clean[i]
            when {
                c == '"' && quoted && i + 1 < clean.length && clean[i + 1] == '"' -> { cell.append('"'); i++ }
                c == '"' -> quoted = !quoted
                c == delimiter && !quoted -> { row.add(cell.toString()); cell.setLength(0) }
                (c.code == 10 || c.code == 13) && !quoted -> {
                    row.add(cell.toString()); cell.setLength(0)
                    if (row.any { it.isNotBlank() }) rows.add(row)
                    row = mutableListOf()
                    if (c.code == 13 && i + 1 < clean.length && clean[i + 1].code == 10) i++
                }
                else -> cell.append(c)
            }
            i++
        }
        row.add(cell.toString())
        if (row.any { it.isNotBlank() }) rows.add(row)
        if (rows.size < 2) return emptyList()
        val headers = rows.first().map { it.trim().trimStart('\uFEFF').lowercase(Locale.ROOT) }
        fun col(vararg names: String) = headers.indexOfFirst { it in names }
        val urlCol = col("url", "website", "origin", "site", "hostname")
        val userCol = col("username", "user name", "login", "user", "email")
        val passCol = col("password", "pass")
        if (urlCol < 0 || userCol < 0 || passCol < 0) return emptyList()
        val out = mutableListOf<JSONObject>()
        for (r in rows.drop(1)) {
            val rawUrl = r.getOrNull(urlCol)?.trim().orEmpty()
            val username = r.getOrNull(userCol)?.trim().orEmpty().take(512)
            val password = r.getOrNull(passCol).orEmpty()
            if (rawUrl.isBlank() || password.isBlank() || password.length > 4096) continue
            try {
                val normalized = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "https://$rawUrl"
                val uri = Uri.parse(normalized)
                val host = uri.host ?: continue
                if (uri.scheme != "https") continue
                val origin = "https://" + host.lowercase(Locale.ROOT) +
                    if (uri.port != -1 && uri.port != 443) ":\${uri.port}" else ""
                out.add(JSONObject().put("origin", origin).put("username", username).put("password", password))
            } catch (_: Exception) { }
        }
        return out
    }

    private fun importPasswordsCsv(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: throw IllegalStateException("Не удалось прочитать файл")
            val imported = parsePasswordCsv(text)
            if (imported.isEmpty()) {
                toast("Не удалось распознать CSV. Нужны столбцы URL, username и password.")
                return
            }
            val current = readPasswords()
            var added = 0
            var updated = 0
            imported.forEach { incoming ->
                val index = current.indexOfFirst {
                    it.optString("origin") == incoming.optString("origin") &&
                    it.optString("username") == incoming.optString("username")
                }
                val item = JSONObject()
                    .put("id", if (index >= 0) current[index].optString("id") else UUID.randomUUID().toString())
                    .put("origin", incoming.optString("origin"))
                    .put("username", incoming.optString("username"))
                    .put("password", incoming.optString("password"))
                if (index >= 0) { current[index] = item; updated++ } else { current.add(0, item); added++ }
            }
            writePasswords(current)
            toast("Импортировано: $added, обновлено: $updated")
        } catch (_: Exception) {
            toast("Ошибка импорта. Проверьте CSV-файл.")
        }
    }

    private fun choosePasswordImportFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/csv", "application/csv", "application/vnd.ms-excel", "text/comma-separated-values"))
        }
        startActivityForResult(intent, PASSWORD_IMPORT_REQUEST)
    }


    private class MenuItem(val icon: Int, val label: String, val action: () -> Unit)

    private class Dl(val id: Long, val title: String, val status: Int, val done: Long, val total: Long)

    private val handler = Handler(Looper.getMainLooper())
    private var downloadsDialog: Dialog? = null
    private var updateDownloadId: Long = -1L
    private var updateReceiverRegistered = false
    private val updateDownloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (id != updateDownloadId) return
            val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            val uri = manager.getUriForDownloadedFile(id)
            if (uri == null) {
                toast("Не удалось скачать обновление")
                return
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Обновление скачано")
                .setMessage("Файл готов. Android попросит подтвердить установку.")
                .setNegativeButton("Позже", null)
                .setPositiveButton("Установить") { _, _ -> installDownloadedUpdate(uri) }
                .show()
        }
    }

    private val BG = Color.BLACK
    private val PANEL = Color.parseColor("#141414")
    private val STROKE = Color.parseColor("#2A2A2A")
    private val SUB = Color.parseColor("#8A8A8A")
    private val RED = Color.parseColor("#E8202A")
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val engines = linkedMapOf(
        "DuckDuckGo" to "https://duckduckgo.com/?q=",
        "Google" to "https://www.google.com/search?q=",
        "Bing" to "https://www.bing.com/search?q=",
        "Brave Search" to "https://search.brave.com/search?q=",
        "Yandex" to "https://yandex.ru/search/?text="
    )

    private val trackerHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "google-analytics.com",
        "googletagmanager.com", "googleadservices.com", "adservice.google.com",
        "facebook.net", "scorecardresearch.com", "hotjar.com", "adnxs.com",
        "taboola.com", "outbrain.com", "criteo.com", "mc.yandex.ru", "an.yandex.ru",
        "amazon-adsystem.com", "moatads.com", "quantserve.com", "mixpanel.com"
    )

    private val prefs by lazy { getSharedPreferences("dark", MODE_PRIVATE) }
    private lateinit var rootLayout: FrameLayout
    private var needsBiometricAuth = true
    private var biometricPrompt: BiometricPrompt? = null

    private val homeAccent: Int
        get() = try { Color.parseColor(prefs.getString("home_accent", "#E8202A") ?: "#E8202A") }
        catch (_: Exception) { RED }

    private val homeBackground: Int
        get() = try { Color.parseColor(prefs.getString("home_background", "#000000") ?: "#000000") }
        catch (_: Exception) { BG }

    private fun readHomeShortcuts(): MutableList<Array<String>> {
        val defaults = mutableListOf(
            arrayOf("Google", "https://www.google.com"),
            arrayOf("YouTube", "https://m.youtube.com"),
            arrayOf("Wikipedia", "https://ru.wikipedia.org"),
            arrayOf("DuckDuckGo", "https://duckduckgo.com")
        )
        return try {
            val a = JSONArray(prefs.getString("home_shortcuts", null) ?: return defaults)
            val out = mutableListOf<Array<String>>()
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val title = o.optString("title").trim()
                val url = o.optString("url").trim()
                if (title.isNotBlank() && (url.startsWith("https://") || url.startsWith("http://"))) {
                    out.add(arrayOf(title.take(24), url))
                }
            }
            out
        } catch (_: Exception) { defaults }
    }

    private fun writeHomeShortcuts(items: List<Array<String>>) {
        val a = JSONArray()
        items.forEach { a.put(JSONObject().put("title", it[0]).put("url", it[1])) }
        prefs.edit().putString("home_shortcuts", a.toString()).apply()
    }

    private fun refreshHomeScreen() {
        if (!::rootLayout.isInitialized) return
        val oldIndex = rootLayout.indexOfChild(homeView)
        rootLayout.removeView(homeView)
        homeView = buildHome()
        rootLayout.addView(homeView, oldIndex.coerceAtLeast(0), FrameLayout.LayoutParams(MATCH, MATCH))
        if (browseView.visibility == View.VISIBLE) homeView.visibility = View.GONE
    }
    private val blockedCount = AtomicInteger(0)
    private var defaultUA = ""

    private var engine: String
        get() = prefs.getString("engine", "DuckDuckGo") ?: "DuckDuckGo"
        set(v) { prefs.edit().putString("engine", v).apply() }

    private var blockTrackers: Boolean
        get() = prefs.getBoolean("block", true)
        set(v) { prefs.edit().putBoolean("block", v).apply() }

    private var desktop: Boolean
        get() = prefs.getBoolean("desktop", false)
        set(v) { prefs.edit().putBoolean("desktop", v).apply() }

    private lateinit var web: WebView
    private lateinit var homeView: View
    private lateinit var browseView: View
    private lateinit var urlBar: EditText
    private lateinit var homeInput: EditText
    private lateinit var loadBar: ProgressBar
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var blockedText: TextView
    private var weatherCard: LinearLayout? = null
    private var weatherStatus: TextView? = null
    private var weatherTemp: TextView? = null
    private var weatherDetails: TextView? = null
    private val weatherPermissionRequest = 7301

    // ---------- helpers ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    private fun rounded(color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun circle(color: Int, stroke: Int = 0) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun tv(t: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun hideKeyboard(v: View) {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(v.windowToken, 0)
        v.clearFocus()
    }

    private fun spacer(weight: Float) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH, 0, weight)
    }

    // ---------- storage ----------

    private fun readList(key: String): MutableList<Array<String>> {
        val out = mutableListOf<Array<String>>()
        try {
            val a = JSONArray(prefs.getString(key, "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(arrayOf(o.getString("t"), o.getString("u")))
            }
        } catch (e: Exception) {
        }
        return out
    }

    private fun writeList(key: String, list: List<Array<String>>) {
        val a = JSONArray()
        for (x in list) {
            val o = JSONObject()
            o.put("t", x[0])
            o.put("u", x[1])
            a.put(o)
        }
        prefs.edit().putString(key, a.toString()).apply()
    }

    private fun addHistory(title: String, url: String) {
        if (url.isBlank() || url.startsWith("about:")) return
        val list = readList("history")
        if (list.isNotEmpty() && list[0][1] == url) return
        list.add(0, arrayOf(title, url))
        while (list.size > 200) list.removeAt(list.size - 1)
        writeList("history", list)
    }

    private fun addBookmark() {
        if (browseView.visibility != View.VISIBLE) {
            toast("Сначала откройте страницу")
            return
        }
        val u = web.url ?: return
        val list = readList("bookmarks")
        if (list.any { it[1] == u }) {
            toast("Уже в закладках")
            return
        }
        list.add(0, arrayOf(web.title ?: u, u))
        writeList("bookmarks", list)
        toast("Добавлено в закладки")
    }

    // ---------- encrypted local password vault ----------
    private val passwordKeyAlias = "dark_browser_password_vault_v1"
    @Volatile private var passwordBridgeToken = ""
    private data class PendingGooglePassword(
        val username: String,
        val password: String,
        val origin: String,
        val createdAt: Long
    )
    private var pendingGooglePassword: PendingGooglePassword? = null

    private fun passwordKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(passwordKeyAlias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                passwordKeyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun readPasswords(): MutableList<JSONObject> {
        val encoded = prefs.getString("password_vault_encrypted", null) ?: return mutableListOf()
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        require(packed.size > 12) { "Повреждено хранилище паролей" }
        val iv = packed.copyOfRange(0, 12)
        val encrypted = packed.copyOfRange(12, packed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, passwordKey(), GCMParameterSpec(128, iv))
        val json = String(cipher.doFinal(encrypted), Charsets.UTF_8)
        val array = JSONArray(json)
        val out = mutableListOf<JSONObject>()
        for (i in 0 until array.length()) out.add(array.getJSONObject(i))
        return out
    }

    private fun writePasswords(items: List<JSONObject>) {
        val array = JSONArray()
        items.forEach { array.put(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, passwordKey())
        val encrypted = cipher.doFinal(array.toString().toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        check(prefs.edit().putString("password_vault_encrypted", Base64.encodeToString(packed, Base64.NO_WRAP)).commit()) {
            "Не удалось записать хранилище"
        }
    }

    private fun secureOrigin(): String? {
        return try {
            val uri = Uri.parse(web.url ?: return null)
            val host = uri.host ?: return null
            if (uri.scheme != "https" || host.isBlank()) null
            else "https://" + host.lowercase() + if (uri.port != -1 && uri.port != 443) ":${uri.port}" else ""
        } catch (_: Exception) { null }
    }

    private fun savePasswordCandidate(usernameRaw: String, password: String, originRaw: String? = null) {
        val parsedOrigin = try { Uri.parse(originRaw ?: web.url ?: return) } catch (_: Exception) { return }
        val host = parsedOrigin.host ?: return
        if (parsedOrigin.scheme != "https" || host.isBlank()) return
        val origin = "https://" + host.lowercase() +
            if (parsedOrigin.port != -1 && parsedOrigin.port != 443) ":${parsedOrigin.port}" else ""
        val username = usernameRaw.take(512).trim()
        if (password.isEmpty() || password.length > 4096) return
        try { readPasswords() } catch (_: Exception) {
            toast("Не удалось открыть хранилище паролей")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Сохранить пароль?")
            .setMessage("${origin}\nЛогин: ${username.ifBlank { "не определён" }}")
            .setNegativeButton("Не сохранять", null)
            .setPositiveButton("Сохранить") { _, _ ->
                try {
                    val updated = readPasswords()
                    val index = updated.indexOfFirst {
                        it.optString("origin") == origin && it.optString("username") == username
                    }
                    val item = JSONObject()
                        .put("id", if (index >= 0) updated[index].optString("id") else UUID.randomUUID().toString())
                        .put("origin", origin)
                        .put("username", username)
                        .put("password", password)
                    if (index >= 0) updated[index] = item else updated.add(0, item)
                    writePasswords(updated)
                    toast("Пароль сохранён на устройстве")
                } catch (_: Exception) {
                    toast("Не удалось зашифровать или сохранить пароль")
                }
            }
            .show()
    }

    private fun requestPasswordFill() {
        val origin = secureOrigin() ?: return
        val items = try {
            readPasswords().filter { it.optString("origin") == origin }
        } catch (_: Exception) {
            toast("Не удалось открыть хранилище паролей")
            return
        }
        if (items.isEmpty()) return
        fun confirmFill(item: JSONObject) {
            val username = item.optString("username")
            val password = item.optString("password")
            AlertDialog.Builder(this)
                .setTitle("Заполнить пароль?")
                .setMessage("${origin}\nЛогин: ${username.ifBlank { "не указан" }}")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Заполнить") { _, _ ->
                    if (secureOrigin() != origin) {
                        toast("Страница изменилась — данные не заполнены")
                        return@setPositiveButton
                    }
                    val script = """
                        (function(){
                          var u=${JSONObject.quote(username)}, p=${JSONObject.quote(password)};
                          var fields=Array.from(document.querySelectorAll('input'));
                          var pw=document.activeElement && document.activeElement.type==='password'
                            ? document.activeElement : fields.find(function(x){return x.type==='password'});
                          if(!pw) return;
                          var form=pw.form || document;
                          var user=Array.from(form.querySelectorAll('input')).find(function(x){
                            return x!==pw && (x.autocomplete==='username' || x.type==='email');
                          }) || Array.from(form.querySelectorAll('input')).find(function(x){
                            return x!==pw && !['hidden','password','submit','button','checkbox','radio'].includes(x.type);
                          });
                          function setv(el,v){if(!el)return;var s=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;s.call(el,v);el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));}
                          setv(user,u);setv(pw,p);
                        })();
                    """.trimIndent()
                    web.evaluateJavascript(script, null)
                    toast("Данные заполнены")
                }
                .show()
        }
        if (items.size == 1) {
            confirmFill(items.first())
        } else {
            val labels = items.map { it.optString("username").ifBlank { "Без логина" } }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Выберите аккаунт")
                .setItems(labels) { _, which -> confirmFill(items[which]) }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    private inner class PasswordBridge {
        @JavascriptInterface
        fun onSave(token: String?, username: String?, password: String?, origin: String?) {
            runOnUiThread {
                if (token != passwordBridgeToken || password == null || origin == null) return@runOnUiThread
                val host = try { Uri.parse(origin).host?.lowercase() } catch (_: Exception) { null }
                if (host == "accounts.google.com") {
                    pendingGooglePassword = PendingGooglePassword(
                        (username ?: "").take(512), password, origin, System.currentTimeMillis()
                    )
                } else {
                    savePasswordCandidate(username ?: "", password, origin)
                }
            }
        }

        @JavascriptInterface
        fun onFillRequest(token: String?) {
            runOnUiThread { if (token == passwordBridgeToken) requestPasswordFill() }
        }
    }

    private fun installPasswordObserver(view: WebView) {
        val token = passwordBridgeToken
        if (token.isBlank()) return
        val script = """
            (function(){
              if(window.top!==window || window.__darkPasswordObserverInstalled) return;
              var bridgeToken=${JSONObject.quote(token)};
              window.__darkPasswordObserverInstalled=true;
              var lastFill=0, lastSave=0;
              function inspectAndOffer(form){
                form=form && form.querySelector ? form : document;
                var pw=form.querySelector('input[type="password"]') ||
                  document.querySelector('input[type="password"]');
                if(!pw || !pw.value || !window.DarkBrowserVault) return;
                var now=Date.now();
                if(now-lastSave<3000) return;
                var scope=pw.form || form;
                var fields=Array.from(scope.querySelectorAll('input'));
                var user=fields.find(function(x){return x!==pw && (x.autocomplete==='username' || x.type==='email');}) ||
                  fields.find(function(x){return x!==pw && !['hidden','password','submit','button','checkbox','radio'].includes(x.type);});
                lastSave=now;
                window.DarkBrowserVault.onSave(bridgeToken,user ? user.value : '',pw.value,location.origin);
              }
              document.addEventListener('submit',function(e){
                inspectAndOffer(e.target);
                setTimeout(function(){inspectAndOffer(e.target);},150);
              },true);
              document.addEventListener('click',function(e){
                var target=e.target && e.target.closest ? e.target.closest('button,input[type="submit"],[role="button"]') : null;
                if(!target) return;
                var form=target.form || target.closest('form') || document;
                inspectAndOffer(form);
                setTimeout(function(){inspectAndOffer(form);},250);
              },true);
              document.addEventListener('focusin',function(e){
                if(e.target && e.target.tagName==='INPUT' && e.target.type==='password'){
                  var now=Date.now();
                  if(now-lastFill>1800 && window.DarkBrowserVault){lastFill=now;window.DarkBrowserVault.onFillRequest(bridgeToken);}
                }
              },true);
            })();
        """.trimIndent()
        view.evaluateJavascript(script, null)
    }

    private fun showPasswords() {
        val (d, box) = newSheet()
        box.addView(tv("Менеджер паролей", 24f))
        box.addView(pillButton("Импорт из Google / Яндекс (CSV)", true) {
            choosePasswordImportFile()
        }, lp(MATCH, WRAP).apply { topMargin = dp(10) })
        val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this)
        scroll.addView(holder)
        box.addView(scroll, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        fun render() {
            holder.removeAllViews()
            val items = try { readPasswords() } catch (_: Exception) {
                holder.addView(tv("Не удалось расшифровать хранилище. Данные не удалены.", 14f, SUB))
                return
            }
            if (items.isEmpty()) {
                holder.addView(tv("Сохранённых паролей пока нет. На HTTPS-сайтах браузер предложит сохранить данные после входа или регистрации.", 14f, SUB))
            }
            items.forEach { item ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    background = rounded(PANEL, 16, STROKE)
                }
                val origin = item.optString("origin")
                val username = item.optString("username")
                row.addView(tv(origin, 14f))
                row.addView(tv(username.ifBlank { "Логин не указан" }, 12f, SUB), lp(MATCH, WRAP).apply { topMargin = dp(4) })
                val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                actions.addView(pillButton("Копировать", true) {
                    try {
                        val clip = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        clip.setPrimaryClip(ClipData.newPlainText("Пароль", item.optString("password")))
                        toast("Пароль скопирован")
                    } catch (_: Exception) { toast("Не удалось скопировать пароль") }
                })
                actions.addView(pillButton("Удалить", false) {
                    try {
                        val current = readPasswords()
                        current.removeAll { it.optString("id") == item.optString("id") }
                        writePasswords(current)
                        render()
                        toast("Запись удалена")
                    } catch (_: Exception) { toast("Не удалось удалить запись") }
                }, lp(WRAP, WRAP).apply { leftMargin = dp(8) })
                row.addView(actions, lp(MATCH, WRAP).apply { topMargin = dp(10) })
                holder.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
            }
        }
        render()
        d.show()
    }

    // ---------- screens ----------

    private fun showHome() {
        homeView.visibility = View.VISIBLE
        browseView.visibility = View.GONE
        blockedText.text = "ТРЕКЕРОВ ЗАБЛОКИРОВАНО  ·  " + blockedCount.get()
    }

    private fun showBrowse() {
        homeView.visibility = View.GONE
        browseView.visibility = View.VISIBLE
    }

    private fun load(input: String, remember: Boolean = false) {
        val t = input.trim()
        if (t.isEmpty()) return
        if (remember) addRecent(t)
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            !t.contains(" ") && t.contains(".") -> "https://$t"
            else -> (engines[engine] ?: "https://duckduckgo.com/?q=") + Uri.encode(t)
        }
        homeInput.setText("")
        showBrowse()
        web.loadUrl(url)
    }

    private fun applyUA() {
        web.settings.userAgentString = if (desktop) DESKTOP_UA else defaultUA
        if (browseView.visibility == View.VISIBLE) web.reload()
    }

    private fun isTracker(host: String): Boolean {
        for (t in trackerHosts) {
            if (host == t || host.endsWith(".$t")) return true
        }
        return false
    }

    // ---------- inputs ----------

    private fun makeInput(): AutoCompleteTextView = AutoCompleteTextView(this).apply {
        hint = "Поиск или адрес"
        setHintTextColor(SUB)
        setTextColor(Color.WHITE)
        textSize = 16f
        isSingleLine = true
        background = null
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        imeOptions = EditorInfo.IME_ACTION_GO
        threshold = 1
        setDropDownBackgroundDrawable(rounded(PANEL, 16, STROKE))
        dropDownVerticalOffset = dp(10)
        setOnEditorActionListener { v, _, _ ->
            load(v.text.toString(), true)
            hideKeyboard(v)
            true
        }
        setOnFocusChangeListener { v, has ->
            if (has) {
                (v as EditText).selectAll()
                showRecent(v as AutoCompleteTextView)
            }
        }
        setOnClickListener { showRecent(it as AutoCompleteTextView) }
        setOnItemClickListener { parent, _, position, _ ->
            val q = parent.getItemAtPosition(position) as String
            hideKeyboard(this)
            load(q, true)
        }
    }

    private fun recentAdapter(items: List<String>) =
        object : ArrayAdapter<String>(this, android.R.layout.simple_dropdown_item_1line, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(Color.WHITE)
                v.textSize = 16f
                return v
            }
        }

    private fun showRecent(v: AutoCompleteTextView) {
        val items = readRecent()
        if (items.isEmpty()) return
        v.setAdapter(recentAdapter(items))
        v.post { if (v.hasFocus()) v.showDropDown() }
    }

    private fun readRecent(): MutableList<String> {
        val out = mutableListOf<String>()
        try {
            val a = JSONArray(prefs.getString("recent", "[]"))
            for (i in 0 until a.length()) out.add(a.getString(i))
        } catch (e: Exception) {
        }
        return out
    }

    private fun addRecent(q: String) {
        val l = readRecent()
        l.remove(q)
        l.add(0, q)
        while (l.size > 15) l.removeAt(l.size - 1)
        val a = JSONArray()
        for (x in l) a.put(x)
        prefs.edit().putString("recent", a.toString()).apply()
    }

    private fun pill(input: EditText): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(PANEL, 28, STROKE)
        setPadding(dp(20), 0, dp(16), 0)
        val dot = View(context)
        dot.background = circle(homeAccent)
        addView(dot, lp(dp(10), dp(10)).apply { rightMargin = dp(14) })
        addView(input, lp(0, MATCH, 1f))
    }

    private fun navButton(t: String, color: Int = Color.WHITE, onClick: () -> Unit) =
        TextView(this).apply {
            text = t
            textSize = 22f
            setTextColor(color)
            gravity = Gravity.CENTER
            background = rounded(PANEL, 24, STROKE)
            setOnClickListener { onClick() }
            layoutParams = lp(0, dp(48), 1f).apply { setMargins(dp(4), 0, dp(4), 0) }
        }

    private fun menuCircle(): View = FrameLayout(this).apply {
        background = circle(PANEL, Color.parseColor("#3A3A3A"))
        val d = View(context)
        d.background = circle(RED)
        addView(d, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        setOnClickListener { showMenu() }
    }

    // ---------- build UI ----------

    private fun weatherCodeDescription(code: Int): String = when (code) {
        0 -> "Ясно"
        1, 2 -> "Преимущественно ясно"
        3 -> "Облачно"
        45, 48 -> "Туман"
        51, 53, 55 -> "Морось"
        56, 57 -> "Ледяная морось"
        61, 63, 65 -> "Дождь"
        66, 67 -> "Ледяной дождь"
        71, 73, 75, 77 -> "Снег"
        80, 81, 82 -> "Ливень"
        85, 86 -> "Снегопад"
        95, 96, 99 -> "Гроза"
        else -> "Погода"
    }

    private fun refreshWeather() {
        val card = weatherCard ?: return
        val hasPermission = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            weatherStatus?.text = "Погода по местоположению телефона"
            weatherTemp?.text = "Нажмите, чтобы разрешить доступ"
            weatherDetails?.text = "Город определится автоматически"
            card.setOnClickListener {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION), weatherPermissionRequest)
            }
            return
        }
        weatherStatus?.text = "Определяем местоположение…"
        weatherTemp?.text = "—"
        weatherDetails?.text = "Получаем прогноз"
        card.setOnClickListener { fetchPhoneLocation() }
        fetchPhoneLocation()
    }

    @Suppress("MissingPermission")
    private fun fetchPhoneLocation() {
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        try {
            val provider = when {
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                else -> null
            }
            if (provider == null) {
                weatherTemp?.text = "Геолокация выключена"
                weatherDetails?.text = "Включите местоположение телефона"
                return
            }
            val cached = manager.getLastKnownLocation(provider)
            if (cached != null && System.currentTimeMillis() - cached.time < 30 * 60 * 1000L) {
                loadWeather(cached)
                return
            }
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    try { manager.removeUpdates(this) } catch (_: Exception) {}
                    loadWeather(location)
                }
                @Deprecated("Deprecated in Android")
                override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            manager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
            handler.postDelayed({ try { manager.removeUpdates(listener) } catch (_: Exception) {
            } }, 15000L)
        } catch (_: SecurityException) {
            weatherTemp?.text = "Нет доступа к геолокации"
        } catch (e: Exception) {
            weatherTemp?.text = "Не удалось определить город"
            weatherDetails?.text = "Нажмите, чтобы повторить"
        }
    }

    private fun loadWeather(location: Location) {
        Thread {
            try {
                val url = URL("https://api.open-meteo.com/v1/forecast?latitude=${location.latitude}&longitude=${location.longitude}&current=temperature_2m,weather_code&daily=temperature_2m_max,temperature_2m_min&forecast_days=1&timezone=auto")
                val connection = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 10000
                }
                val json = try { JSONObject(connection.inputStream.bufferedReader().use { it.readText() }) }
                    finally { connection.disconnect() }
                val current = json.getJSONObject("current")
                val daily = json.getJSONObject("daily")
                val temp = current.getDouble("temperature_2m").toInt()
                val code = current.getInt("weather_code")
                val max = daily.getJSONArray("temperature_2m_max").optDouble(0).toInt()
                val min = daily.getJSONArray("temperature_2m_min").optDouble(0).toInt()
                runOnUiThread {
                    weatherStatus?.text = "Погода рядом с вами"
                    weatherTemp?.text = "${temp}°"
                    weatherDetails?.text = "${weatherCodeDescription(code)}  ·  Сегодня ${max}° / ${min}°"
                    weatherCard?.setOnClickListener { loadWeather(location) }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    weatherStatus?.text = "Погода"
                    weatherTemp?.text = "Не удалось загрузить"
                    weatherDetails?.text = "Нажмите, чтобы обновить"
                }
            }
        }.start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == weatherPermissionRequest) {
            if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) fetchPhoneLocation()
            else {
                weatherTemp?.text = "Доступ не разрешён"
                weatherDetails?.text = "Разрешите местоположение в настройках Android"
            }
        }
    }

    private fun buildHome(): View {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER_HORIZONTAL
        col.setPadding(dp(20), dp(16), dp(20), dp(20))
        val wallpaperUri = prefs.getString("home_wallpaper_uri", null)
        val wallpaperBitmap = wallpaperUri?.let { uriString ->
            try { contentResolver.openInputStream(Uri.parse(uriString))?.use { BitmapFactory.decodeStream(it) } }
            catch (_: Exception) { null }
        }
        if (wallpaperBitmap != null) {
            col.background = BitmapDrawable(resources, wallpaperBitmap).apply { gravity = Gravity.FILL }
        } else {
            col.setBackgroundColor(homeBackground)
        }

        // Customizable date and clock.
        col.addView(spacer(1f))

        val date = TextClock(this)
        date.format24Hour = prefs.getString("home_date_format", "EEE d MMM")
        date.format12Hour = prefs.getString("home_date_format", "EEE d MMM")
        date.setTextLocale(Locale.getDefault())
        date.gravity = Gravity.CENTER
        date.textSize = 24f
        date.letterSpacing = 0.015f
        date.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        date.setTextColor(Color.argb(245, 255, 255, 255))
        date.includeFontPadding = false
        date.visibility = if (prefs.getBoolean("home_show_date", true)) View.VISIBLE else View.GONE
        col.addView(date, lp(WRAP, WRAP).apply { bottomMargin = dp(12) })

        val clock = TextClock(this)
        clock.format24Hour = if (prefs.getString("home_clock_format", "24") == "12") "h:mm a" else "HH:mm"
        clock.format12Hour = "h:mm a"
        clock.setTextLocale(Locale.getDefault())
        clock.gravity = Gravity.CENTER
        clock.textAlignment = View.TEXT_ALIGNMENT_CENTER
        // Keep the digital clock on one line on narrow Android screens.
        clock.setSingleLine(true)
        clock.maxLines = 1
        clock.includeFontPadding = false
        val configuredClockSize = prefs.getInt("home_clock_size", 180).coerceIn(64, 220).toFloat()
        val availableClockWidthDp = resources.displayMetrics.widthPixels /
            resources.displayMetrics.density - 40f
        val clockWidthFactor = if (prefs.getString("home_clock_format", "24") == "12") 4.2f else 3.15f
        val fittedClockSize = (availableClockWidthDp / clockWidthFactor).coerceAtLeast(48f)
        clock.textSize = minOf(configuredClockSize, fittedClockSize)
        clock.letterSpacing = -0.06f
        clock.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        clock.setTextColor(try { Color.parseColor(prefs.getString("home_clock_color", "#FFFFFF")) } catch (_: Exception) { Color.parseColor("#FFFFFF") })
        clock.includeFontPadding = false
        clock.setShadowLayer(dp(16).toFloat(), 0f, 0f, Color.argb(62, 255, 255, 255))
        clock.visibility = if (prefs.getBoolean("home_show_clock", true)) View.VISIBLE else View.GONE
        col.addView(clock, lp(MATCH, WRAP).apply { gravity = Gravity.CENTER_HORIZONTAL })

        col.addView(spacer(1f))

        val weather = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = rounded(PANEL, 18, STROKE)
        }
        weatherStatus = tv("Погода по местоположению телефона", 12f, SUB).apply { gravity = Gravity.CENTER }
        weatherTemp = tv("Загрузка…", 30f).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        }
        weatherDetails = tv("Текущая температура и прогноз на сегодня", 12f, SUB).apply { gravity = Gravity.CENTER }
        weather.addView(weatherStatus, lp(MATCH, WRAP))
        weather.addView(weatherTemp, lp(MATCH, WRAP))
        weather.addView(weatherDetails, lp(MATCH, WRAP))
        weatherCard = weather
        col.addView(weather, lp(MATCH, WRAP).apply { topMargin = dp(16) })
        refreshWeather()

        homeInput = makeInput()
        col.addView(pill(homeInput), lp(MATCH, dp(58)).apply { topMargin = dp(26) })

        val shortcuts = readHomeShortcuts().take(8)
        if (shortcuts.isEmpty()) {
            val empty = tv("Добавьте свои быстрые ссылки в настройках главного экрана", 13f, SUB)
            empty.gravity = Gravity.CENTER
            col.addView(empty, lp(MATCH, WRAP).apply { topMargin = dp(28) })
        }
        for (chunk in shortcuts.chunked(4)) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            for ((name, url) in chunk) {
                val item = LinearLayout(this)
                item.orientation = LinearLayout.VERTICAL
                item.gravity = Gravity.CENTER_HORIZONTAL
                item.setOnClickListener { load(url) }
                val c = FrameLayout(this)
                c.background = circle(PANEL, STROKE)
                val l = tv(name.take(1).uppercase(Locale.getDefault()), 22f)
                l.gravity = Gravity.CENTER
                c.addView(l, FrameLayout.LayoutParams(MATCH, MATCH))
                item.addView(c, lp(dp(60), dp(60)))
                val n = tv(name, 12f, SUB)
                n.gravity = Gravity.CENTER
                n.maxLines = 1
                n.ellipsize = TextUtils.TruncateAt.END
                item.addView(n, lp(WRAP, WRAP).apply { topMargin = dp(8) })
                row.addView(item, lp(0, WRAP, 1f))
            }
            repeat(4 - chunk.size) { row.addView(View(this), lp(0, WRAP, 1f)) }
            col.addView(row, lp(MATCH, WRAP).apply { topMargin = dp(18) })
        }

        blockedText = tv("", 11f, SUB)
        blockedText.letterSpacing = 0.15f
        blockedText.visibility = if (prefs.getBoolean("home_show_blocked", true)) View.VISIBLE else View.GONE
        col.addView(blockedText, lp(WRAP, WRAP).apply { topMargin = dp(32) })

        col.addView(spacer(1f))
        col.addView(menuCircle(), lp(dp(68), dp(68)))
        return col
    }

    private fun buildBrowse(): LinearLayout {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL

        urlBar = makeInput()
        col.addView(pill(urlBar), lp(MATCH, dp(52)).apply { setMargins(dp(10), dp(8), dp(10), dp(6)) })

        loadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        loadBar.max = 100
        loadBar.progressDrawable.setTint(RED)
        loadBar.visibility = View.GONE
        col.addView(loadBar, lp(MATCH, dp(3)).apply { setMargins(dp(20), 0, dp(20), dp(4)) })

        web = WebView(this)
        setupWeb()
        col.addView(web, lp(MATCH, 0, 1f).apply { setMargins(dp(8), 0, dp(8), 0) })

        // поиск по странице
        findBar = LinearLayout(this)
        findBar.orientation = LinearLayout.HORIZONTAL
        findBar.gravity = Gravity.CENTER_VERTICAL
        findBar.background = rounded(PANEL, 24, STROKE)
        findBar.setPadding(dp(18), 0, dp(6), 0)
        findBar.visibility = View.GONE

        findInput = EditText(this)
        findInput.hint = "Поиск по странице"
        findInput.setHintTextColor(SUB)
        findInput.setTextColor(Color.WHITE)
        findInput.textSize = 15f
        findInput.isSingleLine = true
        findInput.background = null
        findInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString() ?: ""
                if (q.isEmpty()) web.clearMatches() else web.findAllAsync(q)
            }

            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
        })
        findBar.addView(findInput, lp(0, MATCH, 1f))
        findBar.addView(smallButton("↑") { web.findNext(false) }, lp(dp(42), MATCH))
        findBar.addView(smallButton("↓") { web.findNext(true) }, lp(dp(42), MATCH))
        findBar.addView(smallButton("✕") { closeFind() }, lp(dp(42), MATCH))
        col.addView(findBar, lp(MATCH, dp(48)).apply { setMargins(dp(8), dp(8), dp(8), 0) })

        // нижняя панель
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.addView(navButton("‹") { if (web.canGoBack()) web.goBack() })
        bar.addView(navButton("›") { if (web.canGoForward()) web.goForward() })
        bar.addView(navButton("⌂") { showHome() })
        bar.addView(navButton("●", RED) { showMenu() })
        col.addView(bar, lp(MATCH, dp(48)).apply { setMargins(dp(6), dp(8), dp(6), dp(8)) })
        return col
    }

    private fun smallButton(t: String, onClick: () -> Unit) = TextView(this).apply {
        text = t
        textSize = 20f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun setupWeb() {
        web.setBackgroundColor(BG)
        web.settings.javaScriptEnabled = true
        web.addJavascriptInterface(PasswordBridge(), "DarkBrowserVault")
        web.settings.domStorageEnabled = true
        web.settings.builtInZoomControls = true
        web.settings.displayZoomControls = false
        web.settings.loadWithOverviewMode = true
        web.settings.useWideViewPort = true
        defaultUA = web.settings.userAgentString
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
        web.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(20).toFloat())
            }
        }
        web.clipToOutline = true
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                passwordBridgeToken = UUID.randomUUID().toString()
                urlBar.setText(url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                addHistory(view.title ?: url, url)
                runScripts(view, url)
                installPasswordObserver(view)
                val pending = pendingGooglePassword
                if (pending != null) {
                    val age = System.currentTimeMillis() - pending.createdAt
                    val destination = try { Uri.parse(url) } catch (_: Exception) { null }
                    val host = destination?.host?.lowercase() ?: ""
                    val path = destination?.path ?: ""
                    val returnedToGoogleSearch = host in listOf("google.com", "www.google.com") &&
                        (path == "/" || path.startsWith("/search"))
                    if (age > 120_000L) {
                        pendingGooglePassword = null
                    } else if (returnedToGoogleSearch) {
                        pendingGooglePassword = null
                        savePasswordCandidate(pending.username, pending.password, pending.origin)
                    }
                }
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                if (blockTrackers) {
                    val host = request.url.host ?: ""
                    if (isTracker(host)) {
                        blockedCount.incrementAndGet()
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                loadBar.progress = newProgress
                loadBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }
        web.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            try {
                val req = DownloadManager.Request(Uri.parse(url))
                req.setMimeType(mimetype)
                req.addRequestHeader("User-Agent", userAgent)
                val cookie = CookieManager.getInstance().getCookie(url)
                if (cookie != null) req.addRequestHeader("Cookie", cookie)
                val name = URLUtil.guessFileName(url, contentDisposition, mimetype)
                req.setTitle(name)
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                showDownloads()
            } catch (e: Exception) {
                toast("Не удалось скачать файл")
            }
        }
    }

    private fun pillButton(t: String, filled: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = t
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(if (filled) Color.BLACK else Color.WHITE)
        background = if (filled) rounded(Color.parseColor("#F0F0F0"), 20) else rounded(BG, 20, STROKE)
        setPadding(dp(18), dp(9), dp(18), dp(9))
        setOnClickListener { onClick() }
    }

    private fun queryDownloads(dm: DownloadManager): List<Dl> {
        val out = mutableListOf<Dl>()
        val c = dm.query(DownloadManager.Query())
        try {
            while (c.moveToNext()) {
                val id = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID))
                val title = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)) ?: "Файл"
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                out.add(Dl(id, title, status, done, total))
                if (out.size >= 30) break
            }
        } finally {
            c.close()
        }
        return out
    }

    private fun actionLabel(title: String): String {
        val ext = title.substringAfterLast('.', "").lowercase()
        return when {
            ext == "apk" -> "Установить"
            ext in listOf("mp3", "m4a", "ogg", "oga", "wav", "flac", "aac", "opus") -> "Слушать"
            ext in listOf("mp4", "mkv", "webm", "avi", "mov", "3gp") -> "Смотреть"
            else -> "Открыть"
        }
    }

    private fun dlInfo(dl: Dl): String = when (dl.status) {
        DownloadManager.STATUS_SUCCESSFUL -> Formatter.formatFileSize(this, maxOf(dl.total, dl.done))
        DownloadManager.STATUS_FAILED -> "Ошибка загрузки"
        DownloadManager.STATUS_PAUSED -> "Пауза · ожидание сети"
        DownloadManager.STATUS_PENDING -> "Ожидание…"
        else -> if (dl.total > 0)
            (dl.done * 100 / dl.total).toString() + "%  ·  " + Formatter.formatFileSize(this, dl.done) +
                " из " + Formatter.formatFileSize(this, dl.total)
        else Formatter.formatFileSize(this, dl.done)
    }

    private fun openDownload(id: Long, title: String) {
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val uri = dm.getUriForDownloadedFile(id)
        if (uri == null) {
            toast("Файл не найден")
            return
        }
        val ext = title.substringAfterLast('.', "").lowercase()
        val raw = dm.getMimeTypeForDownloadedFile(id)
        val mime: String = when {
            ext == "apk" -> "application/vnd.android.package-archive"
            raw == null || raw == "application/octet-stream" ->
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            else -> raw
        }
        if (ext == "apk" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            toast("Разрешите установку для этого приложения и нажмите «Установить» снова")
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
            }
            return
        }
        val i = Intent(Intent.ACTION_VIEW)
        i.setDataAndType(uri, mime)
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(i)
        } catch (e: Exception) {
            toast("Нет приложения для этого файла")
        }
    }

    private fun showDownloads() {
        downloadsDialog?.dismiss()
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val (d, box) = newSheet()
        downloadsDialog = d
        box.addView(tv("Загрузки", 24f))

        val holder = LinearLayout(this)
        holder.orientation = LinearLayout.VERTICAL
        val sv = ScrollView(this)
        sv.addView(holder)
        box.addView(sv, lp(MATCH, WRAP).apply { topMargin = dp(10) })

        val bars = HashMap<Long, ProgressBar>()
        val infos = HashMap<Long, TextView>()
        var signature = "?"

        lateinit var ticker: Runnable
        ticker = Runnable {
            handler.removeCallbacks(ticker)
            val list = queryDownloads(dm)
            val sig = list.joinToString("|") { it.id.toString() + ":" + it.status }
            if (sig != signature) {
                signature = sig
                holder.removeAllViews()
                bars.clear()
                infos.clear()
                if (list.isEmpty()) {
                    val e = tv("Пока ничего не скачано", 15f, SUB)
                    e.setPadding(0, dp(20), 0, dp(20))
                    holder.addView(e)
                }
                for (dl in list) {
                    val row = LinearLayout(this)
                    row.orientation = LinearLayout.VERTICAL
                    row.setPadding(dp(16), dp(14), dp(16), dp(14))
                    row.background = rounded(PANEL, 20, STROKE)

                    val name = tv(dl.title, 16f)
                    name.isSingleLine = true
                    name.ellipsize = TextUtils.TruncateAt.END
                    row.addView(name)

                    val info = tv("", 12f, SUB)
                    row.addView(info, lp(WRAP, WRAP).apply { topMargin = dp(4) })
                    infos[dl.id] = info

                    val btns = LinearLayout(this)
                    btns.orientation = LinearLayout.HORIZONTAL
                    val running = dl.status == DownloadManager.STATUS_RUNNING ||
                        dl.status == DownloadManager.STATUS_PENDING ||
                        dl.status == DownloadManager.STATUS_PAUSED
                    if (running) {
                        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
                        bar.max = 100
                        bar.progressTintList = ColorStateList.valueOf(RED)
                        bar.progressBackgroundTintList = ColorStateList.valueOf(STROKE)
                        row.addView(bar, lp(MATCH, dp(4)).apply { topMargin = dp(10) })
                        bars[dl.id] = bar
                        btns.addView(pillButton("Отмена", false) {
                            dm.remove(dl.id)
                            ticker.run()
                        })
                    } else {
                        val ok = dl.status == DownloadManager.STATUS_SUCCESSFUL
                        if (ok) {
                            btns.addView(pillButton(actionLabel(dl.title), true) {
                                openDownload(dl.id, dl.title)
                            })
                        }
                        btns.addView(
                            pillButton("Удалить", false) {
                                dm.remove(dl.id)
                                ticker.run()
                            },
                            lp(WRAP, WRAP).apply { leftMargin = if (ok) dp(8) else 0 }
                        )
                    }
                    row.addView(btns, lp(WRAP, WRAP).apply { topMargin = dp(12) })
                    holder.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
                }
                val h = if (list.size > 3) (resources.displayMetrics.heightPixels * 0.5).toInt() else WRAP
                sv.layoutParams = lp(MATCH, h).apply { topMargin = dp(10) }
            }
            for (dl in list) {
                infos[dl.id]?.text = dlInfo(dl)
                val b = bars[dl.id]
                if (b != null) {
                    if (dl.total > 0) {
                        b.isIndeterminate = false
                        b.progress = (dl.done * 100 / dl.total).toInt()
                    } else {
                        b.isIndeterminate = true
                    }
                }
            }
            if (d.isShowing) handler.postDelayed(ticker, 700)
        }
        d.setOnDismissListener {
            handler.removeCallbacks(ticker)
            if (downloadsDialog === d) downloadsDialog = null
        }
        d.show()
        ticker.run()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        blockedCount.set(prefs.getInt("blocked", 0))
        val updateFilter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(updateDownloadReceiver, updateFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(updateDownloadReceiver, updateFilter)
        }
        updateReceiverRegistered = true

        rootLayout = FrameLayout(this)
        val root = rootLayout
        root.setBackgroundColor(BG)
        root.fitsSystemWindows = true

        browseView = buildBrowse()
        homeView = buildHome()
        root.addView(homeView, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(browseView, FrameLayout.LayoutParams(MATCH, MATCH))
        if (prefs.getBoolean("biometric_lock", false)) root.visibility = View.INVISIBLE
        setContentView(root)

        if (desktop) web.settings.userAgentString = DESKTOP_UA
        showHome()
        val data = intent?.dataString
        if (data != null) load(data)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PASSWORD_IMPORT_REQUEST && resultCode == RESULT_OK) {
            data?.data?.let { importPasswordsCsv(it) }
        } else if (requestCode == WALLPAPER_PICK_REQUEST && resultCode == RESULT_OK) {
            data?.data?.let { showWallpaperPreview(it) }
        }
    }

    override fun onStart() {
        super.onStart()
        if (prefs.getBoolean("biometric_lock", false) && needsBiometricAuth) {
            authenticateForUnlock()
        }
    }

    override fun onStop() {
        if (prefs.getBoolean("biometric_lock", false) && !isChangingConfigurations) {
            needsBiometricAuth = true
            if (::rootLayout.isInitialized) rootLayout.visibility = View.INVISIBLE
        }
        super.onStop()
    }

    private fun authenticateForUnlock() {
        val manager = BiometricManager.from(this)
        if (manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) !=
            BiometricManager.BIOMETRIC_SUCCESS) {
            prefs.edit().putBoolean("biometric_lock", false).apply()
            if (::rootLayout.isInitialized) rootLayout.visibility = View.VISIBLE
            toast("На устройстве не настроена биометрия. Защита отключена.")
            return
        }
        if (::rootLayout.isInitialized) rootLayout.visibility = View.INVISIBLE
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    needsBiometricAuth = false
                    if (::rootLayout.isInitialized) rootLayout.visibility = View.VISIBLE
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    toast("Браузер заблокирован")
                    finish()
                }

                override fun onAuthenticationFailed() {
                    toast("Отпечаток не распознан")
                }
            }
        )
        biometricPrompt = prompt
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Разблокировать Dark Browser")
            .setSubtitle("Подтвердите личность отпечатком или другой биометрией")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
            .setNegativeButtonText("Закрыть")
            .build()
        prompt.authenticate(info)
    }

    private fun showBiometricSettings() {
        val enabled = prefs.getBoolean("biometric_lock", false)
        val message = if (enabled) "Защита включена. При следующем открытии браузер попросит биометрию."
            else "Включите биометрическую блокировку. Поддерживается отпечаток пальца и доступная на устройстве биометрия."
        AlertDialog.Builder(this)
            .setTitle("Защита браузера")
            .setMessage(message)
            .setNegativeButton("Закрыть", null)
            .setPositiveButton(if (enabled) "Отключить" else "Включить") { _, _ ->
                if (enabled) {
                    prefs.edit().putBoolean("biometric_lock", false).apply()
                    needsBiometricAuth = false
                    rootLayout.visibility = View.VISIBLE
                    toast("Блокировка отключена")
                } else {
                    if (BiometricManager.from(this).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) !=
                        BiometricManager.BIOMETRIC_SUCCESS) {
                        toast("Сначала настройте отпечаток или биометрию в настройках Android")
                    } else {
                        prefs.edit().putBoolean("biometric_lock", true).apply()
                        needsBiometricAuth = true
                        authenticateForUnlock()
                    }
                }
            }
            .show()
    }

    override fun onDestroy() {
        if (updateReceiverRegistered) {
            try { unregisterReceiver(updateDownloadReceiver) } catch (_: Exception) {}
            updateReceiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        prefs.edit().putInt("blocked", blockedCount.get()).apply()
    }

    // ---------- sheets ----------

    private fun newSheet(): Pair<Dialog, LinearLayout> {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val r = dp(28).toFloat()
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(22), dp(20), dp(26))
        box.background = GradientDrawable().apply {
            setColor(Color.parseColor("#0E0E0E"))
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setStroke(dp(1), STROKE)
        }
        d.setContentView(box)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(MATCH, WRAP)
            setGravity(Gravity.BOTTOM)
        }
        return Pair(d, box)
    }

    private fun iconButton(item: MenuItem, d: Dialog): View {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER_HORIZONTAL
        col.setOnClickListener {
            d.dismiss()
            item.action()
        }
        val c = FrameLayout(this)
        c.background = circle(PANEL, STROKE)
        val img = ImageView(this)
        img.setImageResource(item.icon)
        img.setColorFilter(Color.WHITE)
        c.addView(img, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        col.addView(c, lp(dp(64), dp(64)))
        val l = tv(item.label, 12f, Color.parseColor("#CCCCCC"))
        l.gravity = Gravity.CENTER
        l.maxLines = 1
        col.addView(l, lp(WRAP, WRAP).apply { topMargin = dp(6) })
        return col
    }

    private fun tile(
        title: String,
        value: () -> String,
        active: () -> Boolean,
        onClick: () -> Unit
    ): View {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(16), dp(14), dp(16), dp(14))
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        val t = tv(title, 11f)
        t.letterSpacing = 0.1f
        val dot = View(this)
        dot.background = circle(RED)
        top.addView(t, lp(0, WRAP, 1f))
        top.addView(dot, lp(dp(8), dp(8)))
        val v = tv("", 20f)
        box.addView(top, lp(MATCH, WRAP))
        box.addView(v, lp(MATCH, WRAP).apply { topMargin = dp(8) })

        fun refresh() {
            val on = active()
            box.background = rounded(if (on) Color.parseColor("#F0F0F0") else PANEL, 20, STROKE)
            t.setTextColor(if (on) Color.parseColor("#555555") else SUB)
            v.setTextColor(if (on) Color.BLACK else Color.WHITE)
            v.text = value()
            dot.visibility = if (on) View.VISIBLE else View.INVISIBLE
        }
        box.setOnClickListener {
            onClick()
            refresh()
        }
        refresh()
        return box
    }


    // ---------- app updates ----------

    private fun compareVersions(remote: String, local: String): Int {
        fun parts(value: String) = value.trim().removePrefix("v").split(".")
            .map { it.takeWhile { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
        val a = parts(remote)
        val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    private fun checkForUpdates() {
        val progress = AlertDialog.Builder(this)
            .setTitle("Проверка обновлений")
            .setMessage("Подключаемся к GitHub…")
            .setNegativeButton("Отмена", null)
            .create()
        progress.show()
        Thread {
            var message: String
            var downloadUrl: String? = null
            var remoteVersion = ""
            try {
                val connection = (URL("https://api.github.com/repos/dima2021prog-droid/Browzerdj/releases/latest")
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12000
                    readTimeout = 12000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                }
                try {
                    if (connection.responseCode == 404) {
                        message = "Пока нет опубликованных обновлений. Попробуйте позже."
                    } else {
                        if (connection.responseCode !in 200..299) error("GitHub вернул код ${connection.responseCode}")
                        val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        remoteVersion = json.optString("tag_name").removePrefix("v")
                        val assets = json.optJSONArray("assets") ?: JSONArray()
                        for (i in 0 until assets.length()) {
                            val asset = assets.getJSONObject(i)
                            if (asset.optString("name") == "app-release.apk") {
                                downloadUrl = asset.optString("browser_download_url")
                                break
                            }
                        }
                        val localVersion = packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
                        message = when {
                            remoteVersion.isBlank() -> "Не удалось определить версию релиза."
                            compareVersions(remoteVersion, localVersion) <= 0 -> "У вас установлена последняя версия ($localVersion)."
                            downloadUrl.isNullOrBlank() -> "Найдена версия $remoteVersion, но APK ещё не прикреплён к релизу."
                            else -> "Доступна версия $remoteVersion. Сейчас: $localVersion."
                        }
                    }
                } finally { connection.disconnect() }
            } catch (e: Exception) {
                message = "Не удалось проверить обновления: ${e.message ?: "ошибка сети"}"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progress.dismiss()
                val url = downloadUrl
                if (url != null && remoteVersion.isNotBlank()) {
                    AlertDialog.Builder(this)
                        .setTitle("Доступно обновление")
                        .setMessage(message)
                        .setNegativeButton("Позже", null)
                        .setPositiveButton("Скачать") { _, _ -> downloadUpdate(url, remoteVersion) }
                        .show()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Обновления")
                        .setMessage(message)
                        .setPositiveButton("ОК", null)
                        .show()
                }
            }
        }.start()
    }

    private fun downloadUpdate(url: String, version: String) {
        try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("Dark Browser $version")
                .setDescription("Скачивание обновления")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, "dark-browser-update.apk")
            updateDownloadId = (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            toast("Скачивание обновления началось")
        } catch (e: Exception) {
            toast("Не удалось начать скачивание: ${e.message}")
        }
    }

    private fun installDownloadedUpdate(uri: Uri) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("Разрешение на установку")
                .setMessage("Разрешите Dark Browser устанавливать обновления из этого источника, затем нажмите «Проверить обновления» ещё раз.")
                .setPositiveButton("Настройки") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Отмена", null)
                .show()
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast("Не удалось открыть установщик: ${e.message}")
        }
    }

    private fun showMenu() {
        hideKeyboard(homeInput)
        val (d, box) = newSheet()
        box.addView(tv("Меню", 28f))
        box.addView(tv("Всё по папкам — ничего лишнего", 13f, SUB),
            lp(MATCH, WRAP).apply { topMargin = dp(4) })

        val folders = listOf(
            MenuItem(android.R.drawable.ic_menu_agenda, "Библиотека") {
                showMenuFolder("Библиотека", listOf(
                    MenuItem(android.R.drawable.btn_star_big_on, "Закладки") { showList("Закладки", "bookmarks") },
                    MenuItem(android.R.drawable.ic_menu_add, "В закладки") { addBookmark() },
                    MenuItem(android.R.drawable.ic_menu_recent_history, "История") { showList("История", "history") },
                    MenuItem(android.R.drawable.ic_lock_lock, "Пароли") { showPasswords() },
                    MenuItem(android.R.drawable.stat_sys_download, "Загрузки") { showDownloads() }
                ))
            },
            MenuItem(android.R.drawable.ic_menu_manage, "Настройки") {
                showSettingsFolder()
            },
            MenuItem(android.R.drawable.ic_menu_preferences, "Инструменты") {
                showMenuFolder("Инструменты", listOf(
                    MenuItem(android.R.drawable.ic_menu_search, "Поиск по странице") { showFind() },
                    MenuItem(android.R.drawable.ic_menu_share, "Поделиться") { shareCurrent() },
                    MenuItem(android.R.drawable.ic_menu_delete, "Очистить данные") { clearAll() },
                    MenuItem(android.R.drawable.ic_menu_rotate, "Обновить сайт") {
                        if (browseView.visibility == View.VISIBLE) web.reload()
                    },
                    MenuItem(android.R.drawable.ic_menu_compass, "Главная") { showHome() }
                ))
            },
            MenuItem(android.R.drawable.ic_menu_more, "Дополнения") { showScripts() }
        )
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        for (item in folders) row.addView(iconButton(item, d), lp(0, WRAP, 1f))
        box.addView(row, lp(MATCH, WRAP).apply { topMargin = dp(22) })
        d.show()
    }

    private fun showMenuFolder(title: String, items: List<MenuItem>) {
        val (d, box) = newSheet()
        box.addView(tv(title, 25f))
        var i = 0
        while (i < items.size) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            for (j in 0 until 3) {
                val item = items.getOrNull(i + j)
                if (item == null) row.addView(View(this), lp(0, 1, 1f))
                else row.addView(iconButton(item, d), lp(0, WRAP, 1f))
            }
            box.addView(row, lp(MATCH, WRAP).apply { topMargin = dp(18) })
            i += 3
        }
        d.show()
    }

    private fun showSettingsFolder() {
        val (d, box) = newSheet()
        box.addView(tv("Настройки", 25f))
        val items = listOf(
            MenuItem(android.R.drawable.ic_menu_gallery, "Внешний вид") { showHomeCustomization() },
            MenuItem(android.R.drawable.ic_menu_upload, "Обновления") { checkForUpdates() },
            MenuItem(android.R.drawable.ic_lock_lock, "Отпечаток") { showBiometricSettings() },
            MenuItem(android.R.drawable.ic_menu_search, "Поисковик") { showEngines(d) }
        )
        var i = 0
        while (i < items.size) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            for (j in 0 until 2) {
                val item = items.getOrNull(i + j)
                if (item == null) row.addView(View(this), lp(0, 1, 1f))
                else row.addView(iconButton(item, d), lp(0, WRAP, 1f))
            }
            box.addView(row, lp(MATCH, WRAP).apply { topMargin = dp(18) })
            i += 2
        }

        fun pair(a: View, b: View) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.addView(a, lp(0, WRAP, 1f).apply { rightMargin = dp(5) })
            row.addView(b, lp(0, WRAP, 1f).apply { leftMargin = dp(5) })
            box.addView(row, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        }
        box.addView(tv("Быстрые переключатели", 14f, SUB),
            lp(MATCH, WRAP).apply { topMargin = dp(22) })
        pair(
            tile("БЛОК ТРЕКЕРОВ", { if (blockTrackers) "ВКЛ" else "ВЫКЛ" }, { blockTrackers }) {
                blockTrackers = !blockTrackers
            },
            tile("ВЕРСИЯ ДЛЯ ПК", { if (desktop) "ВКЛ" else "ВЫКЛ" }, { desktop }) {
                desktop = !desktop
                applyUA()
            }
        )
        pair(
            tile("ПОИСКОВИК", { engine }, { false }) { showEngines(d) },
            tile("ЗАБЛОКИРОВАНО", { blockedCount.get().toString() }, { false }) { }
        )
        d.show()
    }

    private fun showHomeCustomization() {
        val (d, box) = newSheet()
        box.addView(tv("Главный экран", 24f))
        box.addView(tv("Настройте внешний вид и быстрые ссылки", 13f, SUB),
            lp(MATCH, WRAP).apply { topMargin = dp(6) })

        fun toggleRow(label: String, key: String, defaultValue: Boolean) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(0, dp(12), 0, dp(12))
            row.addView(tv(label, 16f), lp(0, WRAP, 1f))
            val sw = Switch(this)
            sw.isChecked = prefs.getBoolean(key, defaultValue)
            sw.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(key, checked).apply()
                refreshHomeScreen()
            }
            row.addView(sw)
            box.addView(row)
        }
        toggleRow("Показывать дату", "home_show_date", true)
        toggleRow("Показывать часы", "home_show_clock", true)
        toggleRow("Счётчик блокировок", "home_show_blocked", true)

        val colors = arrayOf("Чёрный", "Тёмно-синий", "Графитовый")
        val colorValues = arrayOf("#000000", "#071426", "#202124")
        box.addView(pillButton("Установить свои обои", true) { chooseHomeWallpaper() },
            lp(MATCH, WRAP).apply { topMargin = dp(12) })
        box.addView(pillButton("Сбросить обои", false) {
            prefs.edit().remove("home_wallpaper_uri").apply()
            refreshHomeScreen()
            toast("Обои сброшены")
        }, lp(MATCH, WRAP).apply { topMargin = dp(8) })

        val colorButton = pillButton("Цвет фона", false) {
            AlertDialog.Builder(this)
                .setTitle("Фон главного экрана")
                .setItems(colors) { _, which ->
                    prefs.edit().putString("home_background", colorValues[which]).apply()
                    refreshHomeScreen()
                }
                .show()
        }
        box.addView(colorButton, lp(WRAP, WRAP).apply { topMargin = dp(8) })

        val accentButton = pillButton("Цвет акцента", false) {
            val names = arrayOf("Красный", "Голубой", "Зелёный", "Фиолетовый")
            val values = arrayOf("#E8202A", "#36A9E1", "#25B56A", "#9B72CF")
            AlertDialog.Builder(this).setTitle("Цвет акцента")
                .setItems(names) { _, which ->
                    prefs.edit().putString("home_accent", values[which]).apply()
                    refreshHomeScreen()
                }.show()
        }
        box.addView(accentButton, lp(WRAP, WRAP).apply { topMargin = dp(8) })

        box.addView(pillButton("Добавить быструю ссылку", true) {
            d.dismiss()
            editHomeShortcut()
        }, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        box.addView(pillButton("Удалить быструю ссылку", false) {
            val items = readHomeShortcuts()
            if (items.isEmpty()) {
                toast("Быстрых ссылок нет")
            } else {
                AlertDialog.Builder(this).setTitle("Выберите ссылку")
                    .setItems(items.map { it[0] }.toTypedArray()) { _, which ->
                        val updated = readHomeShortcuts()
                        if (which in updated.indices) {
                            updated.removeAt(which)
                            writeHomeShortcuts(updated)
                            refreshHomeScreen()
                        }
                    }.show()
            }
        }, lp(MATCH, WRAP).apply { topMargin = dp(8) })
        box.addView(pillButton("Готово", false) { d.dismiss() },
            lp(MATCH, WRAP).apply { topMargin = dp(8) })
        d.show()
    }

    private fun chooseHomeWallpaper() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try { startActivityForResult(intent, WALLPAPER_PICK_REQUEST) }
        catch (_: Exception) { toast("Не удалось открыть галерею") }
    }

    private fun showWallpaperPreview(uri: Uri) {
        val bitmap = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val sample = BitmapFactory.Options().apply {
                inSampleSize = maxOf(1, minOf(bounds.outWidth / 1200, bounds.outHeight / 2000))
            }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, sample) }
        } catch (_: Exception) { null }
        if (bitmap == null) { toast("Не удалось открыть изображение"); return }
        val preview = ImageView(this).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(4))
            addView(preview, lp(MATCH, dp(300)))
        }
        AlertDialog.Builder(this).setTitle("Предпросмотр обоев").setView(container)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Установить") { _, _ ->
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                prefs.edit().putString("home_wallpaper_uri", uri.toString()).apply()
                refreshHomeScreen()
                toast("Обои установлены")
            }.show()
    }

    private fun editHomeShortcut() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(16), dp(20), dp(4))
        val name = EditText(this).apply {
            hint = "Название сайта"
            setTextColor(Color.WHITE)
            setHintTextColor(SUB)
            setSingleLine(true)
        }
        val url = EditText(this).apply {
            hint = "Адрес сайта (https://...)"
            setTextColor(Color.WHITE)
            setHintTextColor(SUB)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        box.addView(name)
        box.addView(url)
        AlertDialog.Builder(this).setTitle("Новая быстрая ссылка")
            .setView(box)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Добавить") { _, _ ->
                val title = name.text.toString().trim()
                var address = url.text.toString().trim()
                if (address.isNotBlank() && !address.startsWith("https://") && !address.startsWith("http://")) {
                    address = "https://$address"
                }
                if (title.isBlank() || Uri.parse(address).host.isNullOrBlank() ||
                    !(address.startsWith("https://") || address.startsWith("http://"))) {
                    toast("Проверьте название и адрес сайта")
                    return@setPositiveButton
                }
                val items = readHomeShortcuts()
                if (items.size >= 8) {
                    toast("Можно добавить не более 8 ссылок")
                    return@setPositiveButton
                }
                if (items.any { it[1].equals(address, true) }) {
                    toast("Такая ссылка уже есть")
                    return@setPositiveButton
                }
                items.add(arrayOf(title.take(24), address))
                writeHomeShortcuts(items)
                refreshHomeScreen()
            }.show()
    }

    private fun showEngines(parent: Dialog) {
        val (d, box) = newSheet()
        box.addView(tv("Поисковик", 24f))
        for (name in engines.keys) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(0, dp(14), 0, dp(14))
            val dot = View(this)
            dot.background = if (name == engine) circle(RED) else circle(Color.TRANSPARENT, SUB)
            row.addView(dot, lp(dp(16), dp(16)).apply { rightMargin = dp(16) })
            row.addView(tv(name, 17f))
            row.setOnClickListener {
                engine = name
                d.dismiss()
                parent.dismiss()
            }
            box.addView(row)
        }
        d.show()
    }

    private fun showList(title: String, key: String) {
        val (d, box) = newSheet()
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(tv(title, 24f), lp(0, WRAP, 1f))
        if (key == "history") {
            val clear = tv("Очистить", 14f, RED)
            clear.setPadding(dp(12), dp(8), dp(4), dp(8))
            clear.setOnClickListener {
                writeList("history", emptyList())
                d.dismiss()
            }
            head.addView(clear)
        }
        box.addView(head)

        val list = readList(key)
        val holder = LinearLayout(this)
        holder.orientation = LinearLayout.VERTICAL
        if (list.isEmpty()) {
            val e = tv("Пусто", 15f, SUB)
            e.setPadding(0, dp(20), 0, dp(20))
            holder.addView(e)
        }
        for (entry in list) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.VERTICAL
            row.setPadding(0, dp(10), 0, dp(10))
            val a = tv(entry[0], 16f)
            a.isSingleLine = true
            a.ellipsize = TextUtils.TruncateAt.END
            val b = tv(entry[1], 12f, SUB)
            b.isSingleLine = true
            b.ellipsize = TextUtils.TruncateAt.END
            row.addView(a)
            row.addView(b)
            row.setOnClickListener {
                d.dismiss()
                load(entry[1])
            }
            row.setOnLongClickListener {
                val cur = readList(key)
                cur.removeAll { it[1] == entry[1] }
                writeList(key, cur)
                holder.removeView(row)
                toast("Удалено")
                true
            }
            holder.addView(row)
        }
        val sv = ScrollView(this)
        sv.addView(holder)
        val h = if (list.size > 6) (resources.displayMetrics.heightPixels * 0.5).toInt() else WRAP
        box.addView(sv, lp(MATCH, h).apply { topMargin = dp(8) })
        if (list.isNotEmpty()) {
            box.addView(tv("Долгое нажатие — удалить запись", 11f, SUB), lp(WRAP, WRAP).apply { topMargin = dp(10) })
        }
        d.show()
    }

    // ---------- дополнения (свои скрипты) ----------

    private fun readScripts(): MutableList<JSONObject> {
        val out = mutableListOf<JSONObject>()
        try {
            val a = JSONArray(prefs.getString("scripts", "[]"))
            for (i in 0 until a.length()) out.add(a.getJSONObject(i))
        } catch (e: Exception) {
        }
        return out
    }

    private fun writeScripts(list: List<JSONObject>) {
        val a = JSONArray()
        for (x in list) a.put(x)
        prefs.edit().putString("scripts", a.toString()).apply()
    }

    private fun scriptMatches(m: String, url: String): Boolean {
        val pats = m.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (pats.isEmpty() || pats.contains("*")) return true
        val u = url.lowercase()
        return pats.any { u.contains(it) }
    }

    private fun runScripts(view: WebView, url: String) {
        for (s in readScripts()) {
            if (!s.optBoolean("e", true)) continue
            if (!scriptMatches(s.optString("m", "*"), url)) continue
            val code = s.optString("c", "")
            if (code.isBlank()) continue
            view.evaluateJavascript("(function(){try{" + code + "\n}catch(e){}})();", null)
        }
    }

    private fun showScripts() {
        val (d, box) = newSheet()
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(tv("Дополнения", 24f), lp(0, WRAP, 1f))
        val add = tv("+ Добавить", 14f, RED)
        add.setPadding(dp(12), dp(8), dp(4), dp(8))
        add.setOnClickListener {
            d.dismiss()
            editScript(null)
        }
        head.addView(add)
        box.addView(head)
        box.addView(
            tv("Свои скрипты (JavaScript) для сайтов. Расширения Chrome в Android WebView не работают.", 12f, SUB),
            lp(WRAP, WRAP).apply { topMargin = dp(6) }
        )

        val holder = LinearLayout(this)
        holder.orientation = LinearLayout.VERTICAL
        val sv = ScrollView(this)
        sv.addView(holder)
        box.addView(sv, lp(MATCH, WRAP).apply { topMargin = dp(10) })

        fun render() {
            holder.removeAllViews()
            val list = readScripts()
            if (list.none { it.optString("n") == "Тёмные сайты" }) {
                holder.addView(
                    pillButton("Добавить готовое: тёмные сайты", false) {
                        val o = JSONObject()
                        o.put("n", "Тёмные сайты")
                        o.put("m", "*")
                        o.put(
                            "c",
                            """if(!document.getElementById('__dark')){var s=document.createElement('style');s.id='__dark';s.textContent='html{filter:invert(1) hue-rotate(180deg)!important;background:#fff}img,video,picture,canvas{filter:invert(1) hue-rotate(180deg)!important}';document.documentElement.appendChild(s);}"""
                        )
                        o.put("e", false)
                        val l = readScripts()
                        l.add(0, o)
                        writeScripts(l)
                        render()
                    },
                    lp(WRAP, WRAP).apply { bottomMargin = dp(10) }
                )
            }
            if (list.isEmpty()) {
                val e = tv("Скриптов пока нет", 15f, SUB)
                e.setPadding(0, dp(10), 0, dp(10))
                holder.addView(e)
            }
            for ((idx, s) in list.withIndex()) {
                val on = s.optBoolean("e", true)
                val row = LinearLayout(this)
                row.orientation = LinearLayout.VERTICAL
                row.setPadding(dp(16), dp(14), dp(16), dp(14))
                row.background = rounded(PANEL, 20, STROKE)
                val name = tv(s.optString("n", "Скрипт"), 16f)
                name.isSingleLine = true
                name.ellipsize = TextUtils.TruncateAt.END
                row.addView(name)
                row.addView(
                    tv("Сайты: " + s.optString("m", "*"), 12f, SUB),
                    lp(WRAP, WRAP).apply { topMargin = dp(4) }
                )
                val btns = LinearLayout(this)
                btns.orientation = LinearLayout.HORIZONTAL
                btns.addView(pillButton(if (on) "Включено" else "Выключено", on) {
                    val cur = readScripts()
                    cur[idx].put("e", !on)
                    writeScripts(cur)
                    render()
                })
                btns.addView(
                    pillButton("Изменить", false) {
                        d.dismiss()
                        editScript(idx)
                    },
                    lp(WRAP, WRAP).apply { leftMargin = dp(8) }
                )
                btns.addView(
                    pillButton("Удалить", false) {
                        val cur = readScripts()
                        cur.removeAt(idx)
                        writeScripts(cur)
                        render()
                    },
                    lp(WRAP, WRAP).apply { leftMargin = dp(8) }
                )
                row.addView(btns, lp(WRAP, WRAP).apply { topMargin = dp(12) })
                holder.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
            }
        }
        render()
        d.show()
    }

    private fun editScript(idx: Int?) {
        val list = readScripts()
        val cur = if (idx != null && idx < list.size) list[idx] else null
        val (d, box) = newSheet()
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        box.addView(tv(if (cur == null) "Новый скрипт" else "Изменить скрипт", 24f))

        fun field(hintText: String, value: String, lines: Int): EditText {
            val e = EditText(this)
            e.hint = hintText
            e.setHintTextColor(SUB)
            e.setTextColor(Color.WHITE)
            e.textSize = 14f
            e.setText(value)
            e.background = rounded(PANEL, 16, STROKE)
            e.setPadding(dp(14), dp(10), dp(14), dp(10))
            if (lines > 1) {
                e.minLines = lines
                e.gravity = Gravity.TOP
                e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            } else {
                e.isSingleLine = true
            }
            box.addView(e, lp(MATCH, WRAP).apply { topMargin = dp(10) })
            return e
        }

        val name = field("Название", cur?.optString("n") ?: "", 1)
        val site = field("Сайты через запятую (* — все)", cur?.optString("m") ?: "*", 1)
        val code = field("JavaScript-код", cur?.optString("c") ?: "", 6)

        val btns = LinearLayout(this)
        btns.orientation = LinearLayout.HORIZONTAL
        btns.addView(pillButton("Сохранить", true) {
            val o = JSONObject()
            o.put("n", name.text.toString().trim().ifEmpty { "Скрипт" })
            o.put("m", site.text.toString().trim().ifEmpty { "*" })
            o.put("c", code.text.toString())
            o.put("e", cur?.optBoolean("e", true) ?: true)
            val l = readScripts()
            if (idx != null && idx < l.size) l[idx] = o else l.add(0, o)
            writeScripts(l)
            d.dismiss()
            showScripts()
        })
        btns.addView(
            pillButton("Отмена", false) {
                d.dismiss()
                showScripts()
            },
            lp(WRAP, WRAP).apply { leftMargin = dp(8) }
        )
        box.addView(btns, lp(WRAP, WRAP).apply { topMargin = dp(14) })
        d.show()
    }

    // ---------- actions ----------

    private fun showFind() {
        if (browseView.visibility != View.VISIBLE) {
            toast("Сначала откройте страницу")
            return
        }
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(findInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun closeFind() {
        web.clearMatches()
        findInput.setText("")
        hideKeyboard(findInput)
        findBar.visibility = View.GONE
    }

    private fun shareCurrent() {
        if (browseView.visibility != View.VISIBLE) {
            toast("Сначала откройте страницу")
            return
        }
        val u = web.url ?: return
        val i = Intent(Intent.ACTION_SEND)
        i.type = "text/plain"
        i.putExtra(Intent.EXTRA_TEXT, u)
        startActivity(Intent.createChooser(i, "Поделиться"))
    }

    private fun clearAll() {
        web.clearCache(true)
        web.clearHistory()
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
        writeList("history", emptyList())
        prefs.edit().remove("recent").apply()
        toast("Данные очищены")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (findBar.visibility == View.VISIBLE) {
            closeFind()
            return
        }
        if (browseView.visibility == View.VISIBLE) {
            if (web.canGoBack()) web.goBack() else showHome()
        } else {
            super.onBackPressed()
        }
    }
}