package com.example.tvbrowser

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceResponse
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    private lateinit var urlBar: EditText
    private lateinit var webView: WebView
    private lateinit var cursor: ImageView
    private lateinit var adBlocker: AdBlocker

    private var cursorX = 0f
    private var cursorY = 0f
    private var okPressed = false

    /** Drop .js files here to run them on every page. */
    private val scriptDir: File? by lazy { getExternalFilesDir("scripts") }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlBar = findViewById(R.id.urlBar)
        webView = findViewById(R.id.webView)
        cursor = findViewById(R.id.cursor)

        scriptDir?.mkdirs()

        adBlocker = AdBlocker(this)
        adBlocker.start()
        // Service worker requests bypass WebViewClient, so filter them too.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                    adBlocker.intercept(request)
            })
        }
        findViewById<Button>(R.id.adsButton).setOnClickListener { showAdMenu() }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = false
            allowContentAccess = false
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = adBlocker.intercept(request)

            // Block intent:, market: and other non-web links.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme !in listOf("http", "https")

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (!urlBar.hasFocus()) urlBar.setText(url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                injectUserScripts(view)
            }
        }

        findViewById<Button>(R.id.goButton).setOnClickListener { loadFromUrlBar() }

        urlBar.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || enter) {
                loadFromUrlBar()
                true
            } else {
                false
            }
        }

        // The cursor shows only while the web page has focus.
        webView.setOnFocusChangeListener { _, hasFocus ->
            cursor.visibility = if (hasFocus) View.VISIBLE else View.GONE
            if (!hasFocus) okPressed = false
        }

        webView.post {
            cursorX = webView.width / 2f
            cursorY = webView.height / 2f
            drawCursor()
        }

        urlBar.requestFocus()
    }

    private fun showAdMenu() {
        val toggle = if (adBlocker.enabled) "Turn blocker off" else "Turn blocker on"
        AlertDialog.Builder(this)
            .setTitle("Ad blocker: ${adBlocker.size} domains")
            .setItems(arrayOf(toggle, "Update filter list now")) { _, which ->
                if (which == 0) {
                    adBlocker.toggle()
                    webView.reload()
                } else {
                    toast("Updating filter list...")
                    adBlocker.update { ok ->
                        runOnUiThread {
                            toast(if (ok) "Updated: ${adBlocker.size} domains" else "Update failed")
                        }
                    }
                }
            }
            .show()
    }

    private fun toast(message: String) =
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()

    private fun loadFromUrlBar() {
        val input = urlBar.text.toString().trim()
        if (input.isEmpty()) return

        val url = when {
            input.startsWith("http://") || input.startsWith("https://") -> input
            input.contains('.') && !input.contains(' ') -> "https://$input"
            else -> "https://www.google.com/search?q=" + android.net.Uri.encode(input)
        }

        getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(urlBar.windowToken, 0)
        urlBar.setText(url)
        webView.loadUrl(url)
        webView.requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN

        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                    if (webView.canGoBack()) webView.goBack() else finish()
                }
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (down) urlBar.requestFocus()
                return true
            }
        }

        if (!webView.hasFocus()) return super.dispatchKeyEvent(event)

        val density = resources.displayMetrics.density
        // Speeds up while a direction is held.
        val step = minOf(16 + event.repeatCount * 3, 64) * density

        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) moveCursor(-step, 0f)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) moveCursor(step, 0f)
            KeyEvent.KEYCODE_DPAD_UP -> if (down) moveCursor(0f, -step)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) moveCursor(0f, step)
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (down && event.repeatCount == 0) {
                    okPressed = true
                } else if (!down && okPressed) {
                    okPressed = false
                    click()
                }
            }
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    /** Moves the cursor, scrolling the page when it hits an edge. */
    private fun moveCursor(dx: Float, dy: Float) {
        val maxX = (webView.width - 1).toFloat()
        val maxY = (webView.height - 1).toFloat()
        val newX = cursorX + dx
        val newY = cursorY + dy

        // Up from the very top of the page returns to the URL bar.
        if (dy < 0 && cursorY <= 0f && !webView.canScrollVertically(-1)) {
            urlBar.requestFocus()
            return
        }

        if ((newX < 0 && webView.canScrollHorizontally(-1)) ||
            (newX > maxX && webView.canScrollHorizontally(1))
        ) webView.scrollBy(dx.toInt(), 0)

        if ((newY < 0 && webView.canScrollVertically(-1)) ||
            (newY > maxY && webView.canScrollVertically(1))
        ) webView.scrollBy(0, dy.toInt())

        cursorX = newX.coerceIn(0f, maxX)
        cursorY = newY.coerceIn(0f, maxY)
        drawCursor()
    }

    private fun drawCursor() {
        cursor.translationX = cursorX
        cursor.translationY = cursorY
    }

    /** Sends a synthetic tap to the WebView at the cursor position. */
    private fun click() {
        val x = cursorX
        val y = cursorY
        val start = SystemClock.uptimeMillis()
        sendTouch(start, start, MotionEvent.ACTION_DOWN, x, y)
        webView.postDelayed({
            sendTouch(start, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
        }, 50)
    }

    private fun sendTouch(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        webView.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun injectUserScripts(view: WebView) {
        val scripts = scriptDir?.listFiles { f -> f.extension == "js" } ?: return
        for (file in scripts.sortedBy { it.name }) {
            try {
                val code = file.readText()
                view.evaluateJavascript(
                    "(function(){try{\n$code\n}catch(e){console.error(e)}})();", null
                )
            } catch (e: Exception) {
                Log.w("TvBrowser", "Could not load ${file.name}", e)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
