package com.v2ray.ang.v2get.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.ui.base.BaseComponentActivity
import com.v2ray.ang.v2get.V2GetGuest

/**
 * The rewarded ad of a guest: the page of the Worker (/ad, which holds the admin's ad-network code) is shown, the
 * seconds the panel set are counted while the ad is on the screen, and then the button gives the day's quota back.
 * Leaving earlier gives nothing.
 */
class V2GetAdActivity : BaseComponentActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var button: Button
    private lateinit var web: WebView
    private var left = 0
    private var loaded = false
    private var failed = false
    private var resumed = false

    private val tick = object : Runnable {
        override fun run() {
            if (loaded && resumed && left > 0) left--
            render()
            if (left > 0) handler.postDelayed(this, 1_000L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!V2GetGuest.adAvailable()) {
            finish()
            return
        }
        left = V2GetGuest.adSeconds()
        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val base = BuildConfig.V2GET_API_URL.trim().trimEnd('/')
        val baseHost = Uri.parse(base).host.orEmpty()

        status = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
        }
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!failed) loaded = true
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (request?.isForMainFrame == true) { failed = true; render() }
                }

                // A tap on the ad opens in the browser: the ad screen itself never leaves the Worker's page.
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    if (request.isForMainFrame && uri.host != baseHost) {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        return true
                    }
                    return false
                }
            }
        }
        button = Button(this).apply {
            text = "ریست حجم"
            isEnabled = false
            setOnClickListener { claim() }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F1A"))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            fitsSystemWindows = true
            addView(status, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(pad, pad, pad, pad)
            })
        }
        setContentView(root)
        render()
        web.loadUrl("$base/ad")
        handler.postDelayed(tick, 1_000L)
    }

    private fun render() {
        when {
            failed -> {
                status.text = "بارگذاری تبلیغ ناموفق بود؛ اینترنت را بررسی کنید و دوباره امتحان کنید."
                button.text = "بستن"
                button.isEnabled = true
                button.setOnClickListener { finish() }
            }
            left > 0 -> {
                status.text = if (loaded) "تبلیغ را تا $left ثانیه‌ی دیگر ببینید" else "در حال بارگذاری تبلیغ…"
                button.isEnabled = false
            }
            else -> {
                status.text = "تمام شد. برای ریست حجم امروز دکمه را بزنید."
                button.isEnabled = true
            }
        }
    }

    private fun claim() {
        if (left > 0 || failed || !V2GetGuest.adAvailable()) return
        V2GetGuest.resetUsage()
        Toast.makeText(this, "حجم امروز شما ریست شد", Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }
}
