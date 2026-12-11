package my.app.permata.addon.web;

import static my.app.utils.ui.activity.ActivityListener.FRAGMENT_CONTENT_CHANGED;

import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.webkit.WebResourceErrorCompat;
import androidx.webkit.WebViewClientCompat;

import my.app.permata.addon.web.yt.YoutubeFragment;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.utils.async.FutureSupplier;
import my.app.utils.async.Promise;
import my.app.utils.function.BooleanConsumer;
import my.app.utils.log.Log;

public class PermataWebClient extends WebViewClientCompat {
    private static final long LOAD_SPINNER_TIMEOUT_MS = 15_000L;
    private static final long REFRESH_STALL_FALLBACK_MS = 2_500L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    BooleanConsumer loading;
    private Promise<Void> pageLoadPromise;
    @Nullable private Runnable pageLoadTimeoutRunnable;
    @Nullable private Runnable refreshTimeoutRunnable;
    @Nullable private Runnable refreshFallbackRunnable;

    private void finishPageLoadPromise() {
        if (pageLoadTimeoutRunnable != null) {
            mainHandler.removeCallbacks(pageLoadTimeoutRunnable);
            pageLoadTimeoutRunnable = null;
        }
        Promise<Void> p = pageLoadPromise;
        pageLoadPromise = null;
        if (p != null) p.complete(null);
    }

    private void finishRefreshSpinner() {
        if (refreshTimeoutRunnable != null) {
            mainHandler.removeCallbacks(refreshTimeoutRunnable);
            refreshTimeoutRunnable = null;
        }
        if (refreshFallbackRunnable != null) {
            mainHandler.removeCallbacks(refreshFallbackRunnable);
            refreshFallbackRunnable = null;
        }
        BooleanConsumer cb = loading;
        loading = null;
        if (cb != null) cb.accept(false);
    }

    public void startRefresh(@NonNull WebView view, @Nullable BooleanConsumer refreshing) {
        finishRefreshSpinner();
        loading = refreshing;
        if (refreshing != null) refreshing.accept(true);

        final String fallbackUrl = view.getUrl();
        Runnable fallback = () -> {
            refreshFallbackRunnable = null;
            if (loading == null || !view.isAttachedToWindow()) return;
            if (fallbackUrl != null && fallbackUrl.startsWith("http")) {
                Log.w("PermataWebClient: reload() stalled (>2.5s) -> forcing loadUrl fallback: " + fallbackUrl);
                view.stopLoading();
                view.loadUrl(fallbackUrl);
            }
        };
        refreshFallbackRunnable = fallback;
        mainHandler.postDelayed(fallback, REFRESH_STALL_FALLBACK_MS);

        Runnable timeout = () -> {
            refreshTimeoutRunnable = null;
            if (loading != null) {
                Log.w("PermataWebClient: refresh spinner failsafe timeout (15s) -> clearing spinner");
                finishRefreshSpinner();
            }
        };
        refreshTimeoutRunnable = timeout;
        mainHandler.postDelayed(timeout, LOAD_SPINNER_TIMEOUT_MS);

        view.reload();
    }

    @Override
    public void onPageStarted(WebView view, String url, Bitmap favicon) {
        if (refreshFallbackRunnable != null) {
            mainHandler.removeCallbacks(refreshFallbackRunnable);
            refreshFallbackRunnable = null;
        }
        if (view instanceof PermataWebView pv && pv.getStandbyBridge() != null) {
            pv.getStandbyBridge().onUrlUpdated(url);
        }
        if (loading != null) {
            loading.accept(true);
        } else if (view.isShown()) {
            finishPageLoadPromise();
            Promise<Void> p = new Promise<>();
            pageLoadPromise = p;
            Runnable loadTimeout = () -> {
                if (pageLoadPromise == p) {
                    finishPageLoadPromise();
                }
            };
            pageLoadTimeoutRunnable = loadTimeout;
            mainHandler.postDelayed(loadTimeout, LOAD_SPINNER_TIMEOUT_MS);
            MainActivityDelegate.getActivityDelegate(view.getContext())
                    .onSuccess(a -> {
                        if ((pageLoadPromise == p) && view.isShown()) {
                            a.setContentLoading(p);
                        }
                    });
        }
        super.onPageStarted(view, url, favicon);
    }

    @Override
    public void onPageFinished(WebView view, String url) {
        PermataWebView v = (PermataWebView) view;
        FutureSupplier<MainActivityDelegate> f =
                MainActivityDelegate.getActivityDelegate(v.getContext());
        finishPageLoadPromise();
        finishRefreshSpinner();

        super.onPageFinished(view, url);
        ((PermataWebView) view).hideKeyboard();
        v.pageLoaded(url);
        f.onSuccess(a -> a.fireBroadcastEvent(FRAGMENT_CONTENT_CHANGED));

        if (view.getClass() == PermataWebView.class && url != null
                && !isYoutubeUri(Uri.parse(url)) && !StandbyBridge.isStandbyUrl(url)) {
            String js = "try { " +
                "  if (!window.__permataFrame) { " +
                "    window.__permataFrame = document.createElement('iframe'); " +
                "    window.__permataFrame.style.display = 'none'; " +
                "    document.body.appendChild(window.__permataFrame); " +
                "  } " +
                "  if (navigator.mediaSession) {" +
                "    navigator.mediaSession.setActionHandler('nexttrack', () => { window.__permataFrame.src = 'permata://scroll/next'; }); " +
                "    navigator.mediaSession.setActionHandler('previoustrack', () => { window.__permataFrame.src = 'permata://scroll/prev'; }); " +
                "  }" +
                "} catch(e) {}";
            view.evaluateJavascript(js, null);

            String mediaObserverJs = "(function() { " +
                "  if (window.__permataMediaObserverAttached) return; " +
                "  window.__permataMediaObserverAttached = true; " +
                "  var activeVideo = null; " +
                "  var playDebounce = null; " +
                "  var pauseDebounce = null; " +
                "  var scanTimer = null; " +
                "  " +
                "  function onPlayHandler() { " +
                "      if (playDebounce) clearTimeout(playDebounce); " +
                "      playDebounce = setTimeout(function() { " +
                "          if (window.AndroidMediaBridge) window.AndroidMediaBridge.onMediaPlay(); " +
                "      }, 150); " +
                "  } " +
                "  function onPauseHandler() { " +
                "      var target = this; " +
                "      if (pauseDebounce) clearTimeout(pauseDebounce); " +
                "      pauseDebounce = setTimeout(function() { " +
                "          if (target === activeVideo && target.paused && window.AndroidMediaBridge) { " +
                "              window.AndroidMediaBridge.onMediaPause(); " +
                "          } " +
                "      }, 150); " +
                "  } " +
                "  " +
                "  var intObserver = new IntersectionObserver(function(entries) { " +
                "    for (var i = 0; i < entries.length; i++) { " +
                "      var entry = entries[i]; " +
                "      var v = entry.target; " +
                "      var isValidIntersect = (entry.isIntersecting && entry.intersectionRatio > 0.5); " +
                "      if (isValidIntersect) { " +
                "        var isNewMedia = (activeVideo !== v); " +
                "        activeVideo = v; " +
                "        if (isNewMedia) { " +
                "            if (v.muted) v.muted = false; " +
                "            if (v.volume < 1.0) v.volume = 1.0; " +
                "            if (v.paused) { " +
                "                var p = v.play(); " +
                "                if (p && p.catch) p.catch(function(e){}); " +
                "            } else { " +
                "                onPlayHandler(); " +
                "            } " +
                "        } " +
                "        v.addEventListener('play', onPlayHandler); " +
                "        v.addEventListener('playing', onPlayHandler); " +
                "        v.addEventListener('pause', onPauseHandler); " +
                "      } else { " +
                "        if (activeVideo === v) activeVideo = null; " +
                "        v.removeEventListener('play', onPlayHandler); " +
                "        v.removeEventListener('playing', onPlayHandler); " +
                "        v.removeEventListener('pause', onPauseHandler); " +
                "      } " +
                "    } " +
                "  }, { threshold: [0.0, 0.5] }); " +
                "  " +
                "  function scanVideos() { " +
                "    scanTimer = null; " +
                "    if (document.hidden) return; " +
                "    var vids = document.getElementsByTagName('video'); " +
                "    for (var i = 0; i < vids.length; i++) { " +
                "      var v = vids[i]; " +
                "      if (!v.__permataObserved) { " +
                "        v.__permataObserved = true; " +
                "        intObserver.observe(v); " +
                "      } " +
                "    } " +
                "  } " +
                "  function scheduleScan() { " +
                "    if (!scanTimer && !document.hidden) scanTimer = setTimeout(scanVideos, 350); " +
                "  } " +
                "  scanVideos(); " +
                "  document.addEventListener('visibilitychange', function() { if (!document.hidden) scheduleScan(); }); " +
                "  var mutObserver = new MutationObserver(function(mutations) { " +
                "    if (scanTimer || document.hidden) return; " +
                "    for (var i = 0; i < mutations.length; i++) { " +
                "      var added = mutations[i].addedNodes; " +
                "      if (added && added.length > 0) { " +
                "        for (var j = 0; j < added.length; j++) { " +
                "          var n = added[j]; " +
                "          if (n.nodeType === 1 && (n.tagName === 'VIDEO' || n.childElementCount > 0)) { " +
                "            scheduleScan(); " +
                "            return; " +
                "          } " +
                "        } " +
                "      } " +
                "    } " +
                "  }); " +
                "  if (document.body) mutObserver.observe(document.body, { childList: true, subtree: true }); " +
                "})();";
            view.evaluateJavascript(mediaObserverJs, null);
        }
    }

    @Nullable
    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        if (request != null && StandbyBridge.isStandbyUri(request.getUrl())) {
            return StandbyBridge.interceptRequest(view.getContext(), request);
        }
        return super.shouldInterceptRequest(view, request);
    }

    @Override
    public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
        super.doUpdateVisitedHistory(view, url, isReload);
        ((PermataWebView) view).urlChanged(url);
    }

    @Override
    public boolean shouldOverrideUrlLoading(@NonNull WebView view,
                                            @NonNull WebResourceRequest request) {
        Uri url = request.getUrl();
        String scheme = url.getScheme();

        if ("permata".equals(scheme) && "scroll".equals(url.getHost())) {
            boolean isNext = url.getPath() != null && url.getPath().contains("next");

            float centerX = view.getWidth() / 2f;
            float startY = isNext ? (view.getHeight() * 0.8f) : (view.getHeight() * 0.2f);
            float endY = isNext ? (view.getHeight() * 0.2f) : (view.getHeight() * 0.8f);

            long downTime = SystemClock.uptimeMillis();

            MotionEvent downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, centerX, startY, 0);
            view.dispatchTouchEvent(downEvent);
            downEvent.recycle();

            long moveTime = downTime + 30;
            MotionEvent moveEvent = MotionEvent.obtain(downTime, moveTime, MotionEvent.ACTION_MOVE, centerX, endY, 0);
            view.dispatchTouchEvent(moveEvent);
            moveEvent.recycle();

            long upTime = moveTime + 30;
            MotionEvent upEvent = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, centerX, endY, 0);
            view.dispatchTouchEvent(upEvent);
            upEvent.recycle();

            return true;
        }

        if (scheme != null && !scheme.startsWith("http") && !scheme.equals("file") && !scheme.equals("content") && !scheme.equals("permata")) {
            return true;
        }

        if (isYoutubeUri(url)) {
            try {
                MainActivityDelegate a =
                        MainActivityDelegate.getActivityDelegate(view.getContext()).peek();
                if (a == null) return false;
                if (!(a.showFragment(my.app.permata.R.id.youtube_fragment) instanceof YoutubeFragment f))
                    return false;
                f.loadUrl(url.toString());
                return true;
            } catch (IllegalArgumentException ex) {
                Log.d(ex);
            }
        }

        return false;
    }

    public static boolean isYoutubeUri(Uri uri) {
        String host = uri.getHost();
        return ((host != null) && ((host.endsWith("youtube.com") && !host.endsWith("tv.youtube.com")) ||
                host.equals("youtu.be")));
    }

    @Override
    public void onReceivedError(@NonNull WebView view, @NonNull WebResourceRequest request,
                                @NonNull WebResourceErrorCompat error) {
        if (request.isForMainFrame()) {
            finishPageLoadPromise();
            finishRefreshSpinner();
        }
        super.onReceivedError(view, request, error);
    }
}