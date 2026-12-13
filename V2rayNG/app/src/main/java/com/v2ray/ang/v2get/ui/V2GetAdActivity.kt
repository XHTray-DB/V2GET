package com.v2ray.ang.v2get.ui

import android.annotation.SuppressLint
import androidx.activity.addCallback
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
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.v2ray.ang.handler.SettingsManager
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executor
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.v2ray.ang.BuildConfig
import androidx.appcompat.app.AppCompatActivity
import com.v2ray.ang.v2get.V2GetGuest

/**
 * The rewarded ad of a guest: the page of the Worker (/ad, which holds the admin's ad-network code) is shown, the
 * seconds the panel set are counted while the ad is on the screen, and then the volume the panel set is added.
 *
 * Shown by hand ([EXTRA_TUNNEL] false) the button adds the volume. Shown after a guest with nothing left connected
 * ([EXTRA_TUNNEL] true) the page cannot be left: when the time is over the volume is added at once and the screen
 * closes (the main screen ends the tunnel); leaving it by any way before that gives nothing and ends the tunnel too.
 */
class V2GetAdActivity : AppCompatActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var button: Button
    private lateinit var web: WebView
    private lateinit var spinner: android.widget.ProgressBar
    private lateinit var progress: android.widget.ProgressBar
    private var left = 0
    private var loaded = false
    private var failed = false
    private var resumed = false
    private var tunnel = false
    private var completed = false
    private var waited = 0
    private var proxied = false
    private var proxyTries = 0
    private var triedDirect = false
    private var total = 1
    private var index = 1
    private var adUrl = ""
    private var pageError = false
    private var retries = 0

    companion object {
        const val EXTRA_TUNNEL = "v2get_ad_tunnel"
        private const val LOAD_TIMEOUT_S = 100

        /** True while the ad screen is open: the main screen does not start a second one. */
        @Volatile var showing: Boolean = false
    }

    private val tick = object : Runnable {
        override fun run() {
            if (loaded && resumed && left > 0) left--
            if (!loaded && !failed && ++waited >= LOAD_TIMEOUT_S) failed = true
            render()
            if (tunnel && loaded && left <= 0 && !failed) {
                if (index < total) {
                    // The next ad of the same connection.
                    index++
                    left = V2GetGuest.adSeconds()
                    loaded = false
                    waited = 0
                    render()
                    web.loadUrl("$adUrl?n=$index")
                    handler.postDelayed(this, 1_000L)
                    return
                }
                finishWithGrant()
                return
            }
            if (left > 0 || (!loaded && !failed)) handler.postDelayed(this, 1_000L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tunnel = intent.getBooleanExtra(EXTRA_TUNNEL, false)
        if (!V2GetGuest.adAvailable()) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        showing = true
        // Back does nothing while the ad runs after a connection; it closes the screen in the other cases.
        onBackPressedDispatcher.addCallback(this) {
            if (completed) { setResult(RESULT_OK); finish() }
            else if (!tunnel || failed) { setResult(RESULT_CANCELED); finish() }
        }
        left = V2GetGuest.adSeconds()
        total = V2GetGuest.adsPerConnection()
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
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    pageError = false
                    com.v2ray.ang.util.LogUtil.w(com.v2ray.ang.AppConfig.TAG, "V2GetFlow: ad: page started $url proxied=$proxied")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!failed && !pageError) loaded = true
                    com.v2ray.ang.util.LogUtil.w(com.v2ray.ang.AppConfig.TAG, "V2GetFlow: ad: page finished loaded=$loaded index=$index/$total")
                    render()
                    // The ad fills the whole screen: its frame is stretched (now, and again when a late script adds it).
                    val fill = "(function(){var m=document.createElement('meta');m.name='viewport';m.content='width=device-width,initial-scale=1';document.head.appendChild(m);" +
                        "document.documentElement.style.cssText='margin:0;height:100%';document.body.style.cssText='margin:0;height:100%';" +
                        "var f=document.querySelectorAll('iframe');for(var i=0;i<f.length;i++){f[i].style.cssText='position:fixed;left:0;top:0;width:100vw;height:100vh;border:0';f[i].removeAttribute('width');f[i].removeAttribute('height');}})()"
                    view?.evaluateJavascript(fill, null)
                    view?.postDelayed({ view.evaluateJavascript(fill, null) }, 1_500L)
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    com.v2ray.ang.util.LogUtil.w(com.v2ray.ang.AppConfig.TAG, "V2GetFlow: ad: error main=${request?.isForMainFrame} host=${request?.url?.host} ${error?.description} retries=$retries proxied=$proxied")
                    if (request?.isForMainFrame == true) {
                        pageError = true
                        loaded = false
                        // The tunnel's Aether hop can need a while to come up: the page is tried again every few seconds.
                        if (tunnel && retries < 12) {
                            retries++
                            handler.postDelayed({ if (!completed && !failed) web.loadUrl("$adUrl?n=$index") }, 4_000L)
                        } else {
                            failed = true
                        }
                        render()
                    }
                }

                // A tap on the ad opens in the browser: the ad screen itself never leaves the Worker's page.
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    if (request.isForMainFrame && uri.host != baseHost) {
                        // Leaving the app would end the tunnel without a gift: a tap on the ad does nothing here.
                        if (tunnel) return true
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        return true
                    }
                    return false
                }
            }
        }
        button = Button(this).apply {
            text = "فعال‌سازی اتصال"
            isEnabled = false
            visibility = if (tunnel) View.GONE else View.VISIBLE
            setOnClickListener { claim() }
        }
        // Full screen, like a rewarded ad: the ad fills the screen, a pill at the top shows the time, an X closes it.
        status.apply {
            textSize = 14f
            setTextColor(Color.parseColor("#1B1B1F"))
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 40 * dp
                setColor(Color.parseColor("#E6E6E6"))
            }
        }
        button.apply {
            text = "✕"
            textSize = 18f
            setTextColor(Color.parseColor("#1B1B1F"))
            isAllCaps = false
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minHeight = 0
            isEnabled = true
            visibility = View.GONE
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
        }
        spinner = android.widget.ProgressBar(this)
        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(web, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(spinner, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            // The bar at the top: what is going on, an X when the screen may be closed, and under them the playing of the ads.
            progress = android.widget.ProgressBar(this@V2GetAdActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F5B800"))
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#55FFFFFF"))
            }
            val bar = LinearLayout(this@V2GetAdActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    LinearLayout(this@V2GetAdActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutDirection = View.LAYOUT_DIRECTION_RTL
                        addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        addView(button, LinearLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt()).apply { marginStart = (8 * dp).toInt() })
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (6 * dp).toInt()).apply { topMargin = (8 * dp).toInt() })
            }
            addView(bar, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
                setMargins(pad, (44 * dp).toInt(), pad, 0)
            })
        }
        setContentView(root)
        render()
        adUrl = "$base/ad"
        loadThroughTunnel(adUrl)
        handler.postDelayed(tick, 1_000L)
    }

    /**
     * The app itself stays out of the VPN, so the ad page would leave by the phone's own network (where the ad host may
     * be blocked, and with the real IP). When the tunnel is up, the page is loaded through its local SOCKS port instead:
     * the ad then comes from the tunnel's exit.
     */
    private fun loadThroughTunnel(url: String) {
        Thread {
            val port = SettingsManager.getSocksPort()
            val up = try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 400) }
                true
            } catch (_: Exception) {
                false
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (up && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    val config = ProxyConfig.Builder().addProxyRule("socks5://127.0.0.1:$port").build()
                    ProxyController.getInstance().setProxyOverride(
                        config, Executor { it.run() },
                        Runnable { proxied = true; web.loadUrl(url) },
                    )
                } else if (proxyTries < 15) {
                    // No tunnel yet: the ad is never loaded straight (it would show the ads of the phone's own country);
                    // the tunnel is waited for.
                    proxyTries++
                    handler.postDelayed({ loadThroughTunnel(url) }, 1_000L)
                } else {
                    failed = true
                    render()
                }
            }
        }.start()
    }

    private fun render() {
        try { renderInner() } finally {
            if (::spinner.isInitialized) spinner.visibility = if (!loaded && !failed) View.VISIBLE else View.GONE
            status.visibility = if (status.text.isNullOrEmpty()) View.GONE else View.VISIBLE }
    }

    private fun renderInner() {
        if (::progress.isInitialized) {
            // The bar is the playing of the ads: every ad takes its share of it.
            val each = V2GetGuest.adSeconds().coerceAtLeast(1)
            val done = if (completed) 1f else (((index - 1) * each + (each - left.coerceIn(0, each))).toFloat() / (total * each))
            val target = (done.coerceIn(0f, 1f) * 1000).toInt()
            if (target != progress.progress) {
                // One second of travel for one second of ad: the bar slides instead of jumping.
                android.animation.ObjectAnimator.ofInt(progress, "progress", progress.progress, target).apply {
                    duration = 1_000L
                    interpolator = android.view.animation.LinearInterpolator()
                }.start()
            }
        }
        web.visibility = if (loaded) View.VISIBLE else View.INVISIBLE
        when {
            failed -> {
                status.text = "بارگذاری تبلیغ ناموفق بود؛ برای تلاش دوباره لمس کنید"
                status.setOnClickListener { retry() }
                button.visibility = View.VISIBLE
                button.setOnClickListener { setResult(RESULT_CANCELED); finish() }
            }
            completed -> {
                status.text = "اتصال شما فعال شد"
                status.setOnClickListener(null)
                button.visibility = View.VISIBLE
                button.setOnClickListener { setResult(RESULT_OK); finish() }
            }
            left > 0 -> {
                status.text = if (!loaded) "در حال پایدار کردن اتصال…" else "در حال پایدار کردن اتصال… در صورت خروج، اتصال قطع می‌شود"
                button.visibility = View.GONE
            }
            else -> {
                status.text = "تمام شد؛ برای فعال‌سازی اتصال ✕ را لمس کنید"
                button.visibility = View.VISIBLE
                button.setOnClickListener { claim() }
            }
        }
    }

    private fun retry() {
        failed = false
        pageError = false
        loaded = false
        waited = 0
        retries = 0
        render()
        web.loadUrl("$adUrl?n=$index")
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1_000L)
    }

    private fun claim() {
        if (left > 0 || failed || completed || !V2GetGuest.adAvailable()) return
        completed = true
        V2GetGuest.grantSession()
        Toast.makeText(this, "اتصال شما فعال شد", Toast.LENGTH_LONG).show()
        setResult(RESULT_OK)
        finish()
    }

    /** After a connection: the time is over, so the volume is added and the screen closes at once; the main screen ends the tunnel. */
    private fun finishWithGrant() {
        if (completed || !V2GetGuest.adAvailable()) return
        // The connection is granted now; the person closes the screen with the X when they like (leaving does not cut it).
        completed = true
        V2GetGuest.grantSession()
        setResult(RESULT_OK)
        render()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    /** Leaving the screen by any way (home, another app, a call) before the volume was added ends the tunnel, with nothing given. */
    override fun onStop() {
        if (tunnel && !completed && !isFinishing && !isChangingConfigurations) {
            // Leaving ends the connection at once, here, whether or not the main screen is there to hear the result.
            V2GetGuest.endAdPhase()
            V2GetGuest.endSession()
            runCatching { com.v2ray.ang.core.LauncherManager.stopService(applicationContext) }
            setResult(RESULT_CANCELED)
            finish()
        }
        super.onStop()
    }

    override fun onDestroy() {
        showing = false
        handler.removeCallbacksAndMessages(null)
        // The proxy applies to every WebView of the app: it is taken off when the ad screen goes.
        if (proxied && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().clearProxyOverride(Executor { it.run() }, Runnable { })
        }
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }
}
