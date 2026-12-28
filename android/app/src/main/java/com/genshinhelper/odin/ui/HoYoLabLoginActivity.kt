package com.genshinhelper.odin.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.genshinhelper.odin.cloud.AccountProfileStore
import com.genshinhelper.odin.cloud.HoYoLabCloudSync
import com.genshinhelper.odin.overlay.CollectedPinsStore
import kotlin.concurrent.thread

/**
 * One-time temporary HoYoLAB login screen.
 *
 * Opens `https://www.hoyolab.com/home` (clean login page without the interactive map canvas
 * blocking touch taps). Once verified, saves your `.hoyolab.com` session cookies privately
 * and destroys this WebView so zero browser RAM is used while playing Genshin Impact.
 */
class HoYoLabLoginActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var statusTv: TextView
    private lateinit var verifyBtn: Button

    @Volatile
    private var verifying = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(15, 18, 26))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(22, 27, 38))
            setPadding(14, 8, 14, 8)
        }

        val activeProfile = AccountProfileStore.active(this)
        // Clear WebView cookies before opening login so signing into Alt never auto-reuses Main's
        // browser session (saved sessions remain safely isolated in SharedPreferences!).
        HoYoLabCloudSync.clearWebViewCookies()

        statusTv = TextView(this).apply {
            text = "[${activeProfile.label} Profile] 1. Log in to HoYoLAB below  2. Tap 'Verify & Save Login'"
            textSize = 12.5f
            setTextColor(Color.rgb(245, 224, 175))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val homeBtn = Button(this).apply {
            text = "HoYoLAB Home"
            textSize = 11f
            isAllCaps = false
            setOnClickListener { webView.loadUrl(HOYOLAB_HOME_URL) }
        }

        val mapBtn = Button(this).apply {
            text = "Map Page"
            textSize = 11f
            isAllCaps = false
            setOnClickListener { webView.loadUrl(HOYOLAB_MAP_URL) }
        }

        verifyBtn = Button(this).apply {
            text = "Verify & Save Login"
            textSize = 11.5f
            isAllCaps = false
            setOnClickListener { verifyAndSaveSession() }
        }

        val cancelBtn = Button(this).apply {
            text = "Cancel"
            textSize = 11f
            isAllCaps = false
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }

        topBar.addView(statusTv)
        topBar.addView(homeBtn)
        topBar.addView(mapBtn)
        topBar.addView(verifyBtn)
        topBar.addView(cancelBtn)
        root.addView(topBar)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            isFocusable = true
            isFocusableInTouchMode = true

            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Standard desktop Chrome UA so HoYoLAB shows the clean full login button & dialog cleanly on 1920x1080 landscape.
            settings.userAgentString =
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)

            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val cookies = HoYoLabCloudSync.collectCookiesFromWebView()
                    if (HoYoLabCloudSync.hasAuthCookieKeys(cookies)) {
                        statusTv.text = "HoYoLAB login detected! Tap 'Verify & Save Login' ->"
                        statusTv.setTextColor(Color.rgb(120, 235, 160))
                    }
                }
            }
        }
        root.addView(webView)
        setContentView(root)

        webView.loadUrl(HOYOLAB_HOME_URL)
    }

    private fun verifyAndSaveSession() {
        if (verifying) return
        val cookies = HoYoLabCloudSync.collectCookiesFromWebView()
        if (!HoYoLabCloudSync.hasAuthCookieKeys(cookies)) {
            Toast.makeText(
                this,
                "Not signed in yet — tap Log In on HoYoLAB first (or switch to Map Page).",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        verifying = true
        verifyBtn.isEnabled = false
        statusTv.text = "Verifying HoYoLAB session & pulling your marked pins..."

        thread(name = "VerifyHoYoLabLogin") {
            val pull = HoYoLabCloudSync.pullMarkedPins(
                context = this,
                mapIds = listOf(2),
                cookieOverride = cookies,
            )
            runOnUiThread {
                verifying = false
                verifyBtn.isEnabled = true
                if (pull.ok) {
                    HoYoLabCloudSync.saveCookieHeader(this, cookies)
                    CollectedPinsStore(this).replaceAll(pull.markedPinIds)
                    Toast.makeText(
                        this,
                        "HoYoLAB Cloud connected! Pulled ${pull.markedPinIds.size} marked pins.",
                        Toast.LENGTH_LONG,
                    ).show()
                    setResult(RESULT_OK)
                    finish()
                } else {
                    statusTv.text = "Session check returned '${pull.message}' — tap 'Map Page', wait 2s, then Verify again."
                    statusTv.setTextColor(Color.rgb(255, 165, 120))
                }
            }
        }
    }

    override fun onDestroy() {
        try {
            webView.stopLoading()
            webView.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    companion object {
        private const val HOYOLAB_HOME_URL = "https://www.hoyolab.com/home"
        private const val HOYOLAB_MAP_URL =
            "https://act.hoyolab.com/ys/app/interactive-map/index.html?lang=en-us#/map/2"
    }
}
