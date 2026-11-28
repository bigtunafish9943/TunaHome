package com.tunastream.home

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import org.json.JSONObject
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.concurrent.thread

/**
 * A website in a corner of the TV, on top of every app and the home screen, for as long as it's
 * wanted: Paramount+ in the corner while a game or another show plays. The site is one added on
 * TunaStream's Apps page; it opens in the PC's browser, and the PC sends just that window (with
 * only its sound) to the TV through its Watch picture, which this draws in a small window of
 * the Home button service. Android TV's own picture-in-picture closes as soon as another app
 * plays video and can't be resized, which is why the corner is TunaHome's own.
 *
 * The size (small, medium, large) and the corner are kept, and so is the corner itself: it
 * comes back when the TV wakes, until it's closed. It never takes the remote: the app under it
 * keeps it. Its sound starts off, so the show underneath keeps the sound.
 */
object SiteCorner {
    private const val TAG = "TunaHome"
    private const val ACTIVE = "site_corner_active"
    private const val SITE = "site_corner_site"
    private const val SIZE = "site_corner_size"
    private const val PLACE = "site_corner_place"
    private const val SOUND = "site_corner_sound"

    /** Share of the screen's width for small, medium and large. */
    private val WIDTHS = floatArrayOf(0.25f, 0.33f, 0.45f)

    private val main = Handler(Looper.getMainLooper())
    private var frame: FrameLayout? = null
    private var web: WebView? = null
    private var hiddenForStream = false

    fun active(context: Context): Boolean = Prefs.of(context).getBoolean(ACTIVE, false)
    fun site(context: Context): String? = Prefs.of(context).getString(SITE, null)
    fun size(context: Context): Int = Prefs.of(context).getInt(SIZE, 1)
    fun place(context: Context): Int = Prefs.of(context).getInt(PLACE, 0)
    fun soundOn(context: Context): Boolean = Prefs.of(context).getBoolean(SOUND, false)

    /** The websites on the PC's Apps page, by name (off the main thread). Null when the PC can't be asked. */
    fun sites(context: Context): List<String>? {
        val answer = PcLink.call(context, "GET", "/api/tunahome/sites")
        val list = answer.optJSONArray("sites") ?: return null
        return (0 until list.length()).mapNotNull { list.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotEmpty() } }
    }

    /** Opens a website in the corner: the PC opens it, then the corner shows it. */
    fun start(context: Context, name: String) {
        val app = context.applicationContext
        thread(name = "TunaHome corner site") {
            val answer = PcLink.call(app, "POST", "/api/tunahome/corner", JSONObject().put("name", name))
            main.post {
                if (!answer.optBoolean("status")) {
                    Log.w(TAG, "Corner: the PC didn't open $name: $answer")
                    Toast.makeText(app, app.getString(R.string.site_corner_failed, name), Toast.LENGTH_LONG).show()
                    return@post
                }
                Prefs.of(app).edit().putBoolean(ACTIVE, true).putString(SITE, name).apply()
                Toast.makeText(app, app.getString(R.string.site_corner_opening, name), Toast.LENGTH_LONG).show()
                show()
            }
        }
    }

    /** Closes the corner, and the PC stops sending the window. */
    fun close(context: Context) {
        val app = context.applicationContext
        Prefs.of(app).edit().putBoolean(ACTIVE, false).apply()
        hiddenForStream = false
        remove()
        thread(name = "TunaHome corner stop") { PcLink.call(app, "POST", "/api/tunahome/corner/stop") }
    }

    fun setSize(context: Context, index: Int) {
        Prefs.of(context).edit().putInt(SIZE, index.coerceIn(0, WIDTHS.size - 1)).apply()
        place()
    }

    fun setPlace(context: Context, index: Int) {
        Prefs.of(context).edit().putInt(PLACE, index.coerceIn(0, 3)).apply()
        place()
    }

    fun setSound(context: Context, on: Boolean) {
        Prefs.of(context).edit().putBoolean(SOUND, on).apply()
        web?.evaluateJavascript("window.tunaSound && window.tunaSound($on)", null)
    }

    // ------------------------------------------------------------------ the window

    /** Shows the corner if it's wanted and the service is running (the service calls this as it starts and wakes). */
    fun show() {
        val service = HomeButtonService.running ?: return
        if (!active(service) || frame != null || hiddenForStream) return
        val base = PcLink.base(service) ?: return
        val token = PcLink.token(service) ?: return
        val view = try {
            makeWebView(service)
        } catch (e: Exception) {
            // No WebView on this TV (it's missing or being updated)
            Log.w(TAG, "Corner: no WebView: $e")
            Toast.makeText(service, R.string.site_corner_no_webview, Toast.LENGTH_LONG).show()
            return
        }
        val box = FrameLayout(service).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try {
            wm.addView(box, params(service))
        } catch (e: Exception) {
            Log.w(TAG, "Corner: couldn't show it: $e")
            view.destroy()
            return
        }
        frame = box
        web = view
        view.loadUrl("$base/watch?token=${android.net.Uri.encode(token)}&embed=1")
    }

    /** Takes the corner off the screen (the TV sleeping, or a stream in front), leaving it wanted. */
    fun remove() {
        val box = frame ?: return
        try {
            (box.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(box)
        } catch (e: Exception) {
            // Already gone
        }
        web?.let {
            it.loadUrl("about:blank")
            it.destroy()
        }
        frame = null
        web = null
    }

    /**
     * A TunaReceive stream in front: the corner steps aside (the PC's Watch picture then shows that
     * stream, not the website), and comes back after.
     */
    fun streamInFront(inFront: Boolean) {
        if (inFront) {
            if (frame != null) {
                remove()
                hiddenForStream = true
            }
        } else if (hiddenForStream) {
            hiddenForStream = false
            show()
        }
    }

    private fun params(context: Context): WindowManager.LayoutParams {
        val screen = Point()
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealSize(screen)
        val width = (screen.x * WIDTHS[size(context).coerceIn(0, WIDTHS.size - 1)]).toInt()
        val height = width * 9 / 16
        val margin = screen.x / 40
        return WindowManager.LayoutParams(
            width, height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // Never the remote's: the app underneath keeps it
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = when (place(context)) {
                1 -> Gravity.TOP or Gravity.START
                2 -> Gravity.BOTTOM or Gravity.END
                3 -> Gravity.BOTTOM or Gravity.START
                else -> Gravity.TOP or Gravity.END
            }
            x = margin
            y = margin
        }
    }

    /** Moves or resizes the corner that's showing. */
    private fun place() {
        val box = frame ?: return
        try {
            (box.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(box, params(box.context))
        } catch (e: Exception) {
            Log.w(TAG, "Corner: couldn't move it: $e")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun makeWebView(context: Context): WebView {
        val view = WebView(context)
        view.setBackgroundColor(Color.BLACK)
        view.isFocusable = false
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        // The sound starts when asked for, without a tap (there's nothing to tap on a TV)
        view.settings.mediaPlaybackRequiresUserGesture = false
        view.webViewClient = object : WebViewClient() {
            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // The PC's certificate is its own, not from an authority: it's trusted only when it's
                // the one TunaHome saw when it was linked
                val cert = certificateOf(error)
                if (cert != null && PcLink.isLinkedPc(context, cert)) handler.proceed() else handler.cancel()
            }

            override fun onPageFinished(view: WebView, url: String) {
                // The page's player starts a moment after it loads: then the sound as chosen
                main.postDelayed({
                    web?.evaluateJavascript("window.tunaSound && window.tunaSound(${soundOn(context)})", null)
                }, 1500)
            }
        }
        return view
    }

    private fun certificateOf(error: SslError): X509Certificate? = try {
        if (Build.VERSION.SDK_INT >= 29) {
            error.certificate.x509Certificate
        } else {
            val bytes = android.net.http.SslCertificate.saveState(error.certificate).getByteArray("x509-certificate")
            bytes?.let {
                CertificateFactory.getInstance("X.509").generateCertificate(it.inputStream()) as X509Certificate
            }
        }
    } catch (e: Exception) {
        null
    }
}
