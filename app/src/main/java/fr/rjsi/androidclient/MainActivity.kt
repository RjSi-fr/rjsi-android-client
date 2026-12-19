package fr.rjsi.androidclient

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.widget.PopupMenu
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import fr.rjsi.androidclient.databinding.ActivityMainBinding
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var store: CredentialsStore
    private var credentialsApplied = false
    private var loginMethod: String? = null
    private var titleBarVisible = true
    private var titleBarNormalHeight = 0
    private var titleBarSystemTop = 0
    private var authenticatedSession = false
    private var pendingOAuthVerifier: String? = null
    private var sessionCheckRunning = false
    private val diagnostics = ArrayDeque<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionPoller = object : Runnable {
        override fun run() {
            checkSessionStatus()
            mainHandler.postDelayed(this, 30_000)
        }
    }

    companion object {
        private const val SITE_URL = "https://rjsi.fr/"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = ContextCompat.getColor(this, R.color.rjsi_navy)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val titleBarLayout = binding.titleBar.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams
            titleBarNormalHeight = dp(56) + systemBars.top
            titleBarSystemTop = systemBars.top
            titleBarLayout.height = titleBarNormalHeight
            binding.titleBar.layoutParams = titleBarLayout
            binding.titleBar.setPadding(dp(10), systemBars.top, dp(4), 0)
            binding.root.setPadding(0, 0, 0, systemBars.bottom)
            insets
        }
        store = CredentialsStore(this)
        loginMethod = store.loginMethod
        titleBarVisible = true
        authenticatedSession = false
        showLoginTitleBar()

        with(binding.webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
            builtInZoomControls = true
            displayZoomControls = false
            userAgentString = "$userAgentString RjSiAndroid/1.25.63"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        binding.webView.isVerticalScrollBarEnabled = true
        binding.webView.addJavascriptInterface(AppMenuInterface(), "RjSiAppMenu")
        binding.webView.addJavascriptInterface(SessionStatusInterface(), "RjSiSessionStatus")

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                binding.progressBar.progress = newProgress
                binding.progressBar.visibility =
                    if (newProgress in 1 until 100) View.VISIBLE else View.GONE
            }
        }
        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                val host = uri.host?.lowercase() ?: ""
                if (host == "rjsi.fr" && uri.path?.endsWith("/logout.php") == true) {
                    credentialsApplied = false
                    authenticatedSession = false
                    binding.logoutButton.visibility = View.GONE
                    binding.titleBar.visibility = View.VISIBLE
                    binding.progressBar.visibility = View.VISIBLE
                    showLoginTitleBar()
                    return false
                }
                if (isOAuthHost(host)) {
                    startAndroidOAuth(
                        if (host == "accounts.google.com" || host.endsWith(".google.com")) "google"
                        else "microsoft"
                    )
                    return true
                }
                if (host == "github.com" || host.endsWith(".github.com") ||
                    host == "viniou.fr" || host.endsWith(".viniou.fr")
                ) {
                    launchCustomTab(uri)
                    return true
                }
                if (!isAllowedHost(host)) {
                    AlertDialog.Builder(this@MainActivity, R.style.RjSiDialog)
                        .setTitle(getString(R.string.navigation_blocked))
                        .setMessage("Le domaine \"$host\" n'est pas autorisé.")
                        .setPositiveButton(R.string.close, null)
                        .show()
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView, url: String) {
                val host = URI(url).host?.lowercase() ?: ""
                if (host == "rjsi.fr" || host.endsWith(".rjsi.fr")) {
                    sessionCheckRunning = false
                    view.evaluateJavascript(appMenuInjectionScript(), null)
                    checkSessionStatus()
                }
                when {
                    host.contains("accounts.google.com") || host.endsWith(".google.com") ->
                        rememberProvider("google")
                    host.contains("login.microsoftonline.com") || host == "login.live.com" ->
                        rememberProvider("microsoft")
                }

                if (host == "rjsi.fr" || host.endsWith(".rjsi.fr")) {
                    val provider = loginMethod
                    if (provider == "google" || provider == "microsoft") {
                        return
                    }
                    if (!credentialsApplied) applyCredentials(view)
                }
            }
        }

        binding.homeButton.setOnClickListener {
            credentialsApplied = false
            binding.webView.loadUrl(SITE_URL)
            mainHandler.post(sessionPoller)
        }
        binding.settingsButton.setOnClickListener { showGearMenu() }
        binding.diagnosticButton.setOnClickListener { showDiagnostics() }
        binding.logoutButton.setOnClickListener { confirmLogout() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.webView.canGoBack()) binding.webView.goBack()
                else moveTaskToBack(true)
            }
        })

        binding.webView.loadUrl(SITE_URL)
        handleAuthRedirect(intent)
        applyUnauthenticatedState()
        addDiagnostic("Application démarrée")
        binding.webView.postDelayed({
            checkSessionStatus()
        }, 1000)
        mainHandler.post(sessionPoller)
    }

    private fun checkSessionStatus() {
        addDiagnostic("Vérification session /api/session/status")
        binding.webView.evaluateJavascript(
            """
            (() => {
              fetch('/api/session/status', {
                method: 'GET',
                credentials: 'include',
                cache: 'no-store',
                headers: {'Accept': 'application/json'}
              }).then(response => {
                if (!response.ok) throw new Error('status');
                return response.json();
              }).then(data => {
                RjSiSessionStatus.addDebug(
                  'Réponse brute session: ' + JSON.stringify(data)
                );
                RjSiSessionStatus.update(Boolean(data.authenticated));
              }).catch(() => RjSiSessionStatus.update(false));
            })();
            """.trimIndent(),
            null
        )
    }

    private fun applyUnauthenticatedState() {
        authenticatedSession = false
        binding.logoutButton.visibility = View.GONE
        binding.diagnosticButton.visibility = View.VISIBLE
        showLoginTitleBar()
    }

    private fun addDiagnostic(message: String) {
        val stamp = java.text.SimpleDateFormat(
            "HH:mm:ss",
            java.util.Locale.FRANCE
        ).format(java.util.Date())
        diagnostics.addLast("$stamp  $message")
        while (diagnostics.size > 100) diagnostics.removeFirst()
    }

    private fun showDiagnostics() {
        val cookies = CookieManager.getInstance().getCookie("https://rjsi.fr")
        val diagnosticText = buildString {
            appendLine("RjSi Client 1.25.63")
            appendLine("URL: ${binding.webView.url ?: "-"}")
            appendLine("Session: ${if (authenticatedSession) "connectée" else "déconnectée"}")
            appendLine("Méthode: ${loginMethod ?: "aucune"}")
            appendLine("OAuth verifier: ${if (store.oauthVerifier != null) "présent" else "absent"}")
            appendLine("Cookies RjSi: ${if (!cookies.isNullOrBlank()) "présents" else "absents"}")
            appendLine()
            appendLine("Journal:")
            if (diagnostics.isEmpty()) appendLine("Aucun événement")
            else diagnostics.forEach { appendLine(it) }
        }
        val scroll = android.widget.ScrollView(this)
        val content = TextView(this).apply {
            setTextIsSelectable(true)
            setTextColor(ContextCompat.getColor(context, R.color.rjsi_text))
            setPadding(dp(24), dp(20), dp(24), dp(20))
            text = diagnosticText
        }
        scroll.addView(content)
        AlertDialog.Builder(this, R.style.RjSiDialog)
            .setTitle("Diagnostic RjSi")
            .setView(scroll)
            .setPositiveButton("Fermer", null)
            .setNeutralButton("Effacer") { _, _ ->
                diagnostics.clear()
            }
            .show()
    }

    private fun applyServerSession(authenticated: Boolean) {
        if (authenticated) {
            authenticatedSession = true
            binding.logoutButton.visibility = View.VISIBLE
            addDiagnostic("Session serveur: connectée")
            binding.titleBar.visibility = View.GONE
            binding.progressBar.visibility = View.GONE
            binding.webView.layoutParams =
                (binding.webView.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams).apply {
                    topToTop = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
                    topToBottom = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.UNSET
                    topMargin = titleBarSystemTop
                }
        } else {
            applyUnauthenticatedState()
            addDiagnostic("Session serveur: déconnectée")
        }
    }

    inner class SessionStatusInterface {
        @JavascriptInterface
        fun addDebug(message: String) {
            runOnUiThread { addDiagnostic(message) }
        }

        @JavascriptInterface
        fun update(authenticated: Boolean) {
            runOnUiThread {
                addDiagnostic(
                    "Réponse session: ${if (authenticated) "authenticated=true" else "authenticated=false"}"
                )
                applyServerSession(authenticated)
            }
        }

        @JavascriptInterface
        fun oauthExchange(payload: String) {
            runOnUiThread {
                val result = runCatching { JSONObject(payload) }.getOrNull()
                val exchangeError = result?.optString("error")
                    ?.takeIf { it.isNotBlank() } ?: "aucune erreur JSON"
                addDiagnostic("OAuth exchange réponse: $exchangeError")
                if (result?.optBoolean("authenticated") == true) {
                    pendingOAuthVerifier = null
                    store.oauthVerifier = null
                    authenticatedSession = true
                    addDiagnostic("OAuth exchange: succès")
                    binding.diagnosticButton.setOnClickListener { showDiagnostics() }
                    checkSessionStatus()
                } else {
                    authenticatedSession = false
                    addDiagnostic("OAuth exchange: échec")
                    showLoginTitleBar()
                    Toast.makeText(this@MainActivity, "OAuth non confirmé par le serveur.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAuthRedirect(intent)
    }

    private fun handleAuthRedirect(intent: Intent) {
        val uri = intent.data ?: return
        addDiagnostic("Callback OAuth reçu: ${uri.scheme}://${uri.host}${uri.path ?: ""}")
        val host = uri.host?.lowercase()
        val callbackStatus = uri.getQueryParameter("status")?.lowercase()
        val callbackProvider = uri.getQueryParameter("provider")
        addDiagnostic(
            "Callback params: status=${callbackStatus ?: "-"}, provider=${callbackProvider ?: "-"}"
        )
        if (callbackStatus == "error" || callbackStatus == "failure" || callbackStatus == "failed") {
            pendingOAuthVerifier = null
            store.oauthVerifier = null
            addDiagnostic("Callback OAuth refusé ou annulé")
            applyUnauthenticatedState()
            binding.webView.loadUrl(SITE_URL)
            Toast.makeText(this, "Connexion OAuth annulée ou refusée.", Toast.LENGTH_LONG).show()
            return
        }
        val provider = when {
            uri.getQueryParameter("provider") == "google" -> "google"
            uri.getQueryParameter("provider") == "microsoft" -> "microsoft"
            host == "auth" &&
                uri.pathSegments.firstOrNull()?.lowercase() == "google" -> "google"
            host == "auth" &&
                uri.pathSegments.firstOrNull()?.lowercase() == "microsoft" -> "microsoft"
            uri.path?.contains("/modules/Authentication/oauth_callback.php") == true ->
                loginMethod ?: "oauth"
            else -> null
        } ?: return

        rememberProvider(provider)
        credentialsApplied = false
        val verifier = pendingOAuthVerifier ?: store.oauthVerifier
        if (verifier == null) {
            addDiagnostic("Callback OAuth $provider sans verifier PKCE")
            addDiagnostic("Callback OAuth sans verifier PKCE")
            applyUnauthenticatedState()
            binding.webView.loadUrl(SITE_URL)
            Toast.makeText(this, "Session OAuth indisponible. Recommencez la connexion.", Toast.LENGTH_LONG).show()
            return
        }
        exchangeAndroidOAuth(verifier)
    }

    private fun isAllowedHost(host: String): Boolean {
        if (host == "rjsi.fr" || host.endsWith(".rjsi.fr")) return true
        if (host == "github.com" || host.endsWith(".github.com")) return true
        if (host == "viniou.fr" || host.endsWith(".viniou.fr")) return true
        if (host == "www.viniou.fr") return true
        if (host in setOf(
                "accounts.google.com",
                "login.microsoftonline.com",
                "login.live.com"
            )
        ) return true
        return host.endsWith(".google.com") || host.endsWith(".microsoft.com")
    }

    private fun isOAuthHost(host: String): Boolean =
        host == "accounts.google.com" ||
            host.endsWith(".google.com") ||
            host == "login.microsoftonline.com" ||
            host == "login.live.com" ||
            host.endsWith(".microsoft.com")

    inner class AppMenuInterface {
        @JavascriptInterface
        fun openSettings() {
            runOnUiThread { showSettings() }
        }

        @JavascriptInterface
        fun clearCache() {
            runOnUiThread { confirmClearCache() }
        }

        @JavascriptInterface
        fun refresh() {
            runOnUiThread {
                binding.webView.reload()
            }
        }

        @JavascriptInterface
        fun openAbout() {
            runOnUiThread { showAbout() }
        }

        @JavascriptInterface
        fun openDiagnostics() {
            runOnUiThread { showDiagnostics() }
        }
    }

    private fun appMenuInjectionScript(): String = """
        (() => {
          const inject = () => {
          if (document.querySelector('[data-rjsi-app-menu]')) return;
          const menus = [...document.querySelectorAll('.dropdown-menu')];
          const menu = menus.find(el =>
            el.querySelector('a[href*="logout.php"], a[href*="MonCompte"]')
          );
          if (!menu) return;

          const divider = document.createElement('li');
          divider.setAttribute('data-rjsi-app-menu', 'true');
          divider.innerHTML = '<div class="dropdown-divider"></div>';

          const settings = document.createElement('li');
          settings.setAttribute('data-rjsi-app-menu', 'true');
          settings.innerHTML =
            '<a class="dropdown-item waves-effect" href="javascript:RjSiAppMenu.openSettings();">' +
            '<i class="ri-settings-4-line ri-22px me-3"></i>' +
            '<span class="align-middle">Paramètres de l’application</span></a>';

          const cache = document.createElement('li');
          cache.setAttribute('data-rjsi-app-menu', 'true');
          cache.innerHTML =
            '<a class="dropdown-item waves-effect" href="javascript:RjSiAppMenu.clearCache();">' +
            '<i class="ri-delete-bin-line ri-22px me-3"></i>' +
            '<span class="align-middle">Vider le cache</span></a>';

          const refresh = document.createElement('li');
          refresh.setAttribute('data-rjsi-app-menu', 'true');
          refresh.innerHTML =
            '<a class="dropdown-item waves-effect" href="javascript:RjSiAppMenu.refresh();">' +
            '<i class="ri-refresh-line ri-22px me-3"></i>' +
            '<span class="align-middle">Actualiser</span></a>';

          const about = document.createElement('li');
          about.setAttribute('data-rjsi-app-menu', 'true');
          about.innerHTML =
            '<a class="dropdown-item waves-effect" href="javascript:RjSiAppMenu.openAbout();">' +
            '<i class="ri-information-line ri-22px me-3"></i>' +
            '<span class="align-middle">À propos</span></a>';

          const diagnostic = document.createElement('li');
          diagnostic.setAttribute('data-rjsi-app-menu', 'true');
          diagnostic.innerHTML =
            '<a class="dropdown-item waves-effect" href="javascript:RjSiAppMenu.openDiagnostics();">' +
            '<i class="ri-bug-line ri-22px me-3"></i>' +
            '<span class="align-middle">Diagnostic</span></a>';

          const logoutItem = [...menu.querySelectorAll('li')].find(li =>
            li.querySelector('a[href*="logout.php"]')
          );
          menu.insertBefore(divider, logoutItem || null);
          menu.insertBefore(settings, logoutItem || null);
          menu.insertBefore(about, logoutItem || null);
          menu.insertBefore(cache, logoutItem || null);
          menu.insertBefore(refresh, logoutItem || null);
          menu.insertBefore(diagnostic, logoutItem || null);
          };
          inject();
          if (window.__rjsiAppMenuObserver) return;
          window.__rjsiAppMenuObserver = true;
          new MutationObserver(inject).observe(document.documentElement, {
            subtree:true,
            childList:true
          });
        })();
    """.trimIndent()

    private fun showGearMenu() {
        val popup = PopupMenu(this, binding.settingsButton)
        popup.menu.add(0, 1, 0, "Paramètres")
        popup.menu.add(0, 2, 1, "À propos")
        popup.menu.add(0, 3, 2, "Supprimer le cache")
        popup.menu.add(0, 4, 3, "Actualiser")
        popup.menu.add(0, 5, 4, "Se connecter")
        popup.menu.add(0, 7, 6, "Diagnostic")
        if (authenticatedSession) popup.menu.add(0, 6, 5, "Déconnexion")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showSettings()
                2 -> showAbout()
                3 -> confirmClearCache()
                4 -> binding.webView.reload()
                5 -> showLoginChoice()
                6 -> confirmLogout()
                7 -> showDiagnostics()
            }
            true
        }
        popup.show()
    }

    private fun showLoginChoice() {
        val choices = arrayOf(
            "Identifiant / mot de passe",
            "Compte Google",
            "Compte Microsoft"
        )
        AlertDialog.Builder(this, R.style.RjSiDialog)
            .setTitle("Se connecter")
            .setItems(choices) { _, selected ->
                when (selected) {
                    0 -> showSettings()
                    1 -> startAndroidOAuth("google")
                    2 -> startAndroidOAuth("microsoft")
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmLogout() {
        val forgetCredentials = CheckBox(this).apply {
            text = "Oublier les identifiants enregistrés"
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        AlertDialog.Builder(this, R.style.RjSiDialog)
            .setTitle(getString(R.string.logout))
            .setMessage("Se déconnecter du site RjSi ?")
            .setView(forgetCredentials)
            .setPositiveButton(getString(R.string.logout)) { _, _ ->
                binding.webView.evaluateJavascript(
                    """
                    (() => {
                      const items=[...document.querySelectorAll('a,button,[role=button]')];
                      const item=items.find(el =>
                        /(deconnexion|déconnexion|se déconnecter|log out|logout|sign out)/i.test(
                          el.textContent || ''
                        )
                      );
                      if(item) item.click();
                    })();
                    """.trimIndent(),
                    null
                )
                if (forgetCredentials.isChecked) store.clear()
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                credentialsApplied = false
                loginMethod = null
                authenticatedSession = false
                binding.webView.postDelayed({
                    binding.webView.loadUrl(SITE_URL)
                    showLoginTitleBar()
                    checkSessionStatus()
                }, 300)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun launchCustomTab(uri: android.net.Uri) {
        val customTab = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
            .setToolbarColor(ContextCompat.getColor(this, R.color.rjsi_navy))
            .build()
        try {
            customTab.launchUrl(this, uri)
        } catch (_: Exception) {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        }
    }

    private fun startAndroidOAuth(provider: String) {
        if (provider != "google" && provider != "microsoft") return
        addDiagnostic("Démarrage OAuth $provider")
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val verifier = Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(Charsets.US_ASCII)),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        pendingOAuthVerifier = verifier
        store.oauthVerifier = verifier
        rememberProvider(provider)
        launchCustomTab(
            Uri.parse(
                "https://rjsi.fr/modules/Authentication/oauth_start.php" +
                    "?provider=$provider&client=android&challenge=$challenge"
            )
        )
    }

    private fun exchangeAndroidOAuth(verifier: String) {
        Thread {
            try {
                val url = URL("https://rjsi.fr/api/session/oauth-android-exchange.php")
                val connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.connectTimeout = 10000
                connection.readTimeout = 10000
                connection.instanceFollowRedirects = true
                connection.doInput = true
                connection.doOutput = true
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty(
                    "Content-Type",
                    "application/x-www-form-urlencoded;charset=UTF-8"
                )

                val webCookie = CookieManager.getInstance().getCookie(url.toString())
                if (!webCookie.isNullOrBlank()) {
                    connection.setRequestProperty("Cookie", webCookie)
                }

                val body = "verifier=${java.net.URLEncoder.encode(verifier, "UTF-8")}"
                connection.outputStream.bufferedWriter(Charsets.UTF_8).use {
                    it.write(body)
                }

                val status = connection.responseCode
                val stream =
                    if (status in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() }
                    ?: ""

                val setCookies = connection.headerFields.entries
                    .filter { it.key?.equals("Set-Cookie", true) == true }
                    .flatMap { it.value }
                setCookies.forEach { cookie ->
                    val first = cookie.substringBefore(';')
                    CookieManager.getInstance().setCookie(
                        "https://rjsi.fr",
                        first
                    )
                    if (first.startsWith("PHPSESSID=", true)) {
                        addDiagnostic("Cookie PHPSESSID reçu")
                    }
                }
                CookieManager.getInstance().flush()

                val result = runCatching { JSONObject(text) }.getOrElse {
                    JSONObject()
                        .put("authenticated", false)
                        .put("error", text.take(300).ifBlank { "Réponse JSON invalide" })
                }

                runOnUiThread {
                    addDiagnostic("Échange OAuth HTTP $status")
                    val error = result.optString("error")
                        .takeIf { it.isNotBlank() } ?: "aucune erreur JSON"
                    addDiagnostic("OAuth exchange erreur: $error")
                    val payload = result.toString()
                    runCatching {
                        binding.webView.evaluateJavascript(
                            "RjSiSessionStatus.oauthExchange(${JSONObject.quote(payload)})",
                            null
                        )
                    }
                    binding.webView.postDelayed({
                        checkSessionStatus()
                    }, 2000)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    addDiagnostic("Échange OAuth erreur réseau: ${error.message ?: error.javaClass.simpleName}")
                    binding.webView.evaluateJavascript(
                        "RjSiSessionStatus.oauthExchange('{\"authenticated\":false}')",
                        null
                    )
                }
            }
        }.start()
    }

    private fun rememberProvider(provider: String) {
        loginMethod = provider
        store.loginMethod = provider
    }

    private fun applyCredentials(view: WebView) {
        val credentials = store.credentials ?: return
        val username = JSONObject.quote(credentials.username)
        val password = JSONObject.quote(credentials.password)
        val autoLogin = credentials.autoLogin
        val script = """
            (() => {
              const username = $username;
              const password = $password;
              const candidates = [
                'input[type=email]', 'input[name*=email i]', 'input[name*=user i]',
                'input[name*=login i]', 'input[autocomplete=username]',
                'input[placeholder*=email i]', 'input[placeholder*=utilisateur i]'
              ];
              let user = null;
              for (const selector of candidates) {
                user = document.querySelector(selector);
                if (user) break;
              }
              const pass = document.querySelector(
                'input[type=password], input[name*=pass i], input[autocomplete=current-password]'
              );
              if (user) {
                user.value = username;
                user.dispatchEvent(new Event('input', {bubbles:true}));
                user.dispatchEvent(new Event('change', {bubbles:true}));
              }
              if (pass) {
                pass.value = password;
                pass.dispatchEvent(new Event('input', {bubbles:true}));
                pass.dispatchEvent(new Event('change', {bubbles:true}));
              }
              if ($autoLogin && user && pass) {
                setTimeout(() => {
                  const form = pass.closest('form');
                  if (form) {
                    const submit = form.querySelector('button[type=submit], input[type=submit], button');
                    if (submit) submit.click();
                    else form.requestSubmit();
                  }
                }, 500);
              }
            })();
        """.trimIndent()
        view.evaluateJavascript(script, null)
        credentialsApplied = true
    }

    private fun showSettings() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(8))
        }
        val username = EditText(this).apply {
            hint = getString(R.string.username)
            setTextColor(ContextCompat.getColor(context, R.color.rjsi_text))
            setHintTextColor(ContextCompat.getColor(context, R.color.rjsi_muted))
        }
        val password = EditText(this).apply {
            hint = getString(R.string.password)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(ContextCompat.getColor(context, R.color.rjsi_text))
            setHintTextColor(ContextCompat.getColor(context, R.color.rjsi_muted))
        }
        val autoLogin = CheckBox(this).apply {
            text = getString(R.string.auto_login)
            isChecked = true
            setTextColor(ContextCompat.getColor(context, R.color.rjsi_muted))
        }
        val spinner = Spinner(this)
        val languages = arrayOf("Français", "English")
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, languages)
        val title = TextView(this).apply {
            text = getString(R.string.settings)
            textSize = 20f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        }
        val languageLabel = TextView(this).apply {
            text = getString(R.string.language)
            setTextColor(ContextCompat.getColor(context, R.color.rjsi_muted))
            setPadding(0, dp(8), 0, dp(4))
        }
        container.addView(title)
        container.addView(languageLabel)
        container.addView(spinner)
        container.addView(username)
        container.addView(password)
        container.addView(autoLogin)

        store.credentials?.let {
            username.setText(it.username)
            password.setText(it.password)
            autoLogin.isChecked = it.autoLogin
        }

        AlertDialog.Builder(this, R.style.RjSiDialog)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val user = username.text.toString().trim()
                val pass = password.text.toString()
                if (user.isEmpty() || pass.isEmpty()) {
                    Toast.makeText(this, "Renseignez l'identifiant et le mot de passe.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                store.credentials = Credentials(user, pass, autoLogin.isChecked)
                rememberProvider("password")
                credentialsApplied = false
                Toast.makeText(this, "Identifiants enregistrés.", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(R.string.reset) { _, _ -> confirmReset() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmReset() {
        AlertDialog.Builder(this, R.style.RjSiDialog)
            .setTitle(getString(R.string.reset))
            .setMessage("Effacer les identifiants, la méthode mémorisée et les cookies du site ?")
            .setPositiveButton(R.string.reset) { _, _ ->
                store.clear()
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                credentialsApplied = false
                binding.webView.loadUrl(SITE_URL)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showAbout() {
        AlertDialog.Builder(this, R.style.RjSiDialog)
            .setTitle(getString(R.string.about))
            .setMessage(
                "Application mobile dédiée à l'application web RjSi.\n\n" +
                    "Elle ouvre rjsi.fr dans un navigateur Android sécurisé " +
                    "et protège les identifiants dans le stockage chiffré Android.\n\n" +
                    "Version 1.25.63\nhttps://rjsi.fr"
            )
            .setNeutralButton("Vérifier les mises à jour") { _, _ -> checkForUpdate() }
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun showLoginTitleBar() {
        titleBarVisible = true
        binding.titleBar.visibility = View.VISIBLE
        binding.titleBar.translationY = 0f
        binding.titleBar.alpha = 1f
        binding.progressBar.visibility = View.VISIBLE
    }

    private fun confirmClearCache() {
        AlertDialog.Builder(this, R.style.RjSiDialog)
            .setTitle(getString(R.string.clear_cache))
            .setMessage("Vider le cache du navigateur et recharger la page RjSi ?")
            .setPositiveButton(getString(R.string.clear_cache)) { _, _ ->
                binding.webView.clearCache(true)
                binding.webView.clearFormData()
                binding.webView.clearHistory()
                binding.webView.loadUrl(SITE_URL)
                credentialsApplied = false
                showLoginTitleBar()
                Toast.makeText(this, "Cache vidé.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun checkForUpdate() {
        Toast.makeText(this, "Vérification...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val connection = URL(
                    "https://api.github.com/repos/RjSi-fr/rjsi-android-client/releases/latest"
                ).openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("User-Agent", "RjSi-Android")
                connection.connectTimeout = 10000
                connection.readTimeout = 10000

                val response = BufferedReader(InputStreamReader(connection.inputStream)).use {
                    it.readText()
                }
                val release = JSONObject(response)
                val latest = release.optString("tag_name").removePrefix("v")
                val url = release.optString("html_url")
                runOnUiThread {
                    if (compareVersions(latest, "1.25.63") > 0) {
                        AlertDialog.Builder(this, R.style.RjSiDialog)
                            .setTitle("Mise à jour disponible")
                            .setMessage("La version $latest est disponible.")
                            .setPositiveButton("Voir la mise à jour") { _, _ ->
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    } else {
                        Toast.makeText(this, "Vous utilisez la dernière version.", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Impossible de vérifier les mises à jour.", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun compareVersions(left: String, right: String): Int {
        val leftParts = left.split(".").map { it.toIntOrNull() ?: 0 }
        val rightParts = right.split(".").map { it.toIntOrNull() ?: 0 }
        val size = maxOf(leftParts.size, rightParts.size)
        for (index in 0 until size) {
            val difference = leftParts.getOrElse(index) { 0 } - rightParts.getOrElse(index) { 0 }
            if (difference != 0) return difference
        }
        return 0
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        mainHandler.removeCallbacks(sessionPoller)
        super.onDestroy()
    }
}

data class Credentials(
    val username: String,
    val password: String,
    val autoLogin: Boolean
)

class CredentialsStore(context: Context) {
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "rjsi_secure_prefs",
        MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var credentials: Credentials?
        get() {
            val username = prefs.getString("username", null) ?: return null
            val password = prefs.getString("password", null) ?: return null
            val autoLogin = prefs.getBoolean("auto_login", true)
            return Credentials(username, password, autoLogin)
        }
        set(value) {
            prefs.edit()
                .putString("username", value?.username)
                .putString("password", value?.password)
                .putBoolean("auto_login", value?.autoLogin ?: true)
                .apply()
        }

    var loginMethod: String?
        get() = prefs.getString("login_method", null)
        set(value) = prefs.edit().putString("login_method", value).apply()

    var oauthVerifier: String?
        get() = prefs.getString("oauth_verifier", null)
        set(value) = prefs.edit().putString("oauth_verifier", value).apply()

    fun clear() {
        prefs.edit().clear().apply()
    }
}
