package com.example.webdav

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Offscreen headless Android WebView stream sniffer.
 * Lays out the WebView at 1280x720, hooks fetch/XHR, actively clicks play buttons &
 * triggers synthetic touch taps on players that require interaction before requesting master.m3u8.
 */
object HeadlessStreamSniffer {
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private const val MAX_SNIFF_TIMEOUT_MS = 18_000L
    private const val MASTER_GRACE_MS = 1_100L
    private const val VARIANT_GRACE_MS = 2_600L
    private const val VIEW_W = 1280
    private const val VIEW_H = 720

    @SuppressLint("SetJavaScriptEnabled")
    fun sniff(context: Context, pageUrl: String, timeoutMs: Long = MAX_SNIFF_TIMEOUT_MS): SniffedPageResult? {
        val mainHandler = Handler(Looper.getMainLooper())
        val doneLatch = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val foundStreams = CopyOnWriteArraySet<String>()
        val titleRef = AtomicReference<String?>(null)
        val webViewRef = AtomicReference<WebView?>(null)
        val masterGraceScheduled = AtomicBoolean(false)
        val variantGraceScheduled = AtomicBoolean(false)
        val discoveredIframes = CopyOnWriteArraySet<String>()

        fun finish() {
            if (!finished.compareAndSet(false, true)) return
            mainHandler.post {
                val wv = webViewRef.getAndSet(null)
                if (wv != null) {
                    runCatching { wv.stopLoading() }
                    runCatching { wv.loadUrl("about:blank") }
                    runCatching { wv.removeAllViews() }
                    runCatching { wv.destroy() }
                }
                doneLatch.countDown()
            }
        }

        fun recordCandidate(url: String) {
            if (url.isBlank()) return
            val lower = url.lowercase(Locale.US)
            if (lower.startsWith("blob:") || lower.startsWith("data:")) return
            if (lower.contains("doubleclick") || lower.contains("googlesyndication")) return
            if (HlsParser.looksLikePreviewVideoUrl(url)) return
            if (HlsParser.looksLikeHlsUrl(url) || HlsParser.looksLikeDirectMediaUrl(url)) {
                val added = foundStreams.add(url)
                if (added && HlsParser.looksLikeHlsUrl(url)) {
                    if (HlsParser.isMasterPlaylistUrlHint(url)) {
                        if (masterGraceScheduled.compareAndSet(false, true)) {
                            mainHandler.postDelayed({ finish() }, MASTER_GRACE_MS)
                        }
                    } else if (variantGraceScheduled.compareAndSet(false, true)) {
                        // Give a little extra time for master.m3u8 to show up too
                        mainHandler.postDelayed({
                            if (!masterGraceScheduled.get()) finish()
                        }, VARIANT_GRACE_MS)
                    }
                }
            }
        }

        fun dispatchCenterTap(wv: WebView, x: Float = VIEW_W / 2f, y: Float = VIEW_H / 2f) {
            runCatching {
                val now = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
                val up = MotionEvent.obtain(now, now + 60L, MotionEvent.ACTION_UP, x, y, 0)
                wv.dispatchTouchEvent(down)
                wv.dispatchTouchEvent(up)
                down.recycle()
                up.recycle()
            }
        }

        val hookNetworkScript = """
            (function() {
              if (window.__davHooked) return;
              window.__davHooked = true;
              window.__davUrls = window.__davUrls || [];
              function pushUrl(u) {
                try {
                  if (typeof u === 'string' && (u.indexOf('.m3u8') !== -1 || u.indexOf('.mp4') !== -1)) {
                    window.__davUrls.push(u);
                  }
                } catch(_) {}
              }
              var origFetch = window.fetch;
              if (typeof origFetch === 'function') {
                window.fetch = function(input) {
                  try { pushUrl(typeof input === 'string' ? input : (input && input.url) || ''); } catch(_) {}
                  return origFetch.apply(this, arguments);
                };
              }
              var origOpen = XMLHttpRequest.prototype.open;
              XMLHttpRequest.prototype.open = function(method, url) {
                try { pushUrl(url); } catch(_) {}
                return origOpen.apply(this, arguments);
              };
            })();
        """.trimIndent()

        val inspectAndClickPlayScript = """
            (function() {
              try {
                var og = document.querySelector('meta[property="og:title"], meta[name="twitter:title"]');
                var title = (og && og.content) ? og.content : (document.title || '');
                var urls = (window.__davUrls || []).slice(0, 30);
                var iframes = [];
                document.querySelectorAll('video, source').forEach(function(el) {
                  var s = el.currentSrc || el.src || el.getAttribute('src') || '';
                  if (s && s.indexOf('http') === 0) urls.push(s);
                  if (el.tagName === 'VIDEO' && typeof el.play === 'function') {
                    try { el.muted = true; el.play().catch(function(){}); } catch(_) {}
                  }
                });
                document.querySelectorAll('iframe').forEach(function(f) {
                  var s = f.src || f.getAttribute('src') || '';
                  if (s && s.indexOf('http') === 0) iframes.push(s);
                });
                if (window.performance && performance.getEntriesByType) {
                  performance.getEntriesByType('resource').forEach(function(r) {
                    var n = r.name || '';
                    if (n.indexOf('.m3u8') !== -1 || n.indexOf('.mp4') !== -1) urls.push(n);
                  });
                }
                // Click common video player play buttons aggressively
                var playSelectors = [
                  '.vjs-big-play-button', '.jw-display-icon-container', '.jw-icon-playback',
                  '.plyr__control--overlaid', '.fp-play', '.ytp-large-play-button',
                  '.mejs__overlay-button', '.play-button', '.play-btn', '.btn-play',
                  '[data-action*="play" i]', '[aria-label*="play" i]', '[title*="play" i]',
                  '.player-play', '.video-play', '.overlay-play', '.dplayer-play-icon'
                ];
                function fireClick(el) {
                  if (!el) return;
                  try {
                    ['pointerdown','mousedown','pointerup','mouseup','click'].forEach(function(ev) {
                      el.dispatchEvent(new MouseEvent(ev, { bubbles: true, cancelable: true, view: window }));
                    });
                    if (typeof el.click === 'function') el.click();
                  } catch(_) {}
                }
                var clicked = false;
                for (var i = 0; i < playSelectors.length; i++) {
                  var node = document.querySelector(playSelectors[i]);
                  if (node) { fireClick(node); clicked = true; break; }
                }
                if (!clicked) {
                  var vid = document.querySelector('video, .video-player, #player, .player');
                  if (vid) fireClick(vid);
                }
                // Report video/player center for native touch event fallback
                var tapX = 0, tapY = 0;
                var target = document.querySelector('video, iframe, .video-player, #player, .player');
                if (target && target.getBoundingClientRect) {
                  var r = target.getBoundingClientRect();
                  if (r.width > 100 && r.height > 80) {
                    tapX = r.left + r.width / 2;
                    tapY = r.top + r.height / 2;
                  }
                }
                return JSON.stringify({ title: title, urls: urls.slice(0, 40), iframes: iframes.slice(0, 5), tapX: tapX, tapY: tapY });
              } catch (e) {
                return JSON.stringify({ title: document.title || '', urls: [], iframes: [], tapX: 0, tapY: 0 });
              }
            })();
        """.trimIndent()

        mainHandler.post {
            try {
                val wv = WebView(context.applicationContext)
                webViewRef.set(wv)
                // Give WebView real layout dimensions so player overlays & clicks resolve properly
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(VIEW_W, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(VIEW_H, View.MeasureSpec.EXACTLY),
                )
                wv.layout(0, 0, VIEW_W, VIEW_H)

                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    loadsImagesAutomatically = false
                    blockNetworkImage = true
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    userAgentString = DESKTOP_USER_AGENT
                }
                wv.webChromeClient = WebChromeClient()
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString().orEmpty()
                        recordCandidate(reqUrl)
                        val path = reqUrl.lowercase(Locale.US).substringBefore('?')
                        if (path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                            path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".woff2") ||
                            path.endsWith(".woff") || path.endsWith(".ttf") || path.endsWith(".ico") ||
                            path.endsWith(".ts") || path.endsWith(".m4s")
                        ) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        runCatching { view?.evaluateJavascript(hookNetworkScript, null) }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        runCatching { view?.evaluateJavascript(hookNetworkScript, null) }
                        val poll = object : Runnable {
                            var tries = 0
                            override fun run() {
                                if (finished.get()) return
                                tries++
                                val activeWv = webViewRef.get() ?: return
                                activeWv.evaluateJavascript(inspectAndClickPlayScript) { raw ->
                                    if (!raw.isNullOrBlank() && raw != "null") {
                                        runCatching {
                                            val unwrapped = JSONObject("{\"v\":$raw}").optString("v", "")
                                            val obj = JSONObject(unwrapped)
                                            val t = obj.optString("title", "").trim()
                                            if (t.isNotEmpty()) titleRef.set(t)
                                            val arr = obj.optJSONArray("urls")
                                            if (arr != null) {
                                                for (i in 0 until arr.length()) {
                                                    recordCandidate(arr.optString(i, ""))
                                                }
                                            }
                                            val iArr = obj.optJSONArray("iframes")
                                            if (iArr != null) {
                                                for (i in 0 until iArr.length()) {
                                                    val iu = iArr.optString(i, "").trim()
                                                    if (iu.startsWith("http")) discoveredIframes.add(iu)
                                                }
                                            }
                                            if (foundStreams.none { HlsParser.looksLikeHlsUrl(it) } && tries in 2..4) {
                                                val tx = obj.optDouble("tapX", 0.0).toFloat()
                                                val ty = obj.optDouble("tapY", 0.0).toFloat()
                                                if (tx > 10f && ty > 10f) {
                                                    dispatchCenterTap(activeWv, tx, ty)
                                                } else {
                                                    dispatchCenterTap(activeWv)
                                                }
                                            }
                                        }
                                    }
                                }
                                if (tries < 8 && !finished.get()) {
                                    mainHandler.postDelayed(this, 1_350L)
                                }
                            }
                        }
                        mainHandler.postDelayed(poll, 450L)
                    }
                }
                wv.loadUrl(pageUrl)
                mainHandler.postDelayed({ finish() }, timeoutMs)
            } catch (_: Throwable) {
                finish()
            }
        }

        runCatching { doneLatch.await(timeoutMs + 2_500L, TimeUnit.MILLISECONDS) }
        finish()

        val streams = foundStreams
            .sortedWith(
                compareBy<String> { if (HlsParser.looksLikeHlsUrl(it)) 0 else 1 }
                    .thenBy { if (HlsParser.isMasterPlaylistUrlHint(it)) 0 else 1 },
            )
            .take(12)
        val title = titleRef.get()?.takeIf { it.isNotBlank() }
        return if (streams.isEmpty() && title == null) {
            null
        } else {
            SniffedPageResult(
                title = title,
                streamUrls = streams,
                referer = pageUrl,
                userAgent = DESKTOP_USER_AGENT,
            )
        }
    }
}
