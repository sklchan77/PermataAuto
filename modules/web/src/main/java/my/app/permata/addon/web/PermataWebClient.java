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

        injectWebMediaSyncAndSmoothness(view, url);
    }

    private void injectWebMediaSyncAndSmoothness(@NonNull WebView view, @Nullable String url) {
        if (view.getClass() != PermataWebView.class || url == null) return;
        Uri parsed = Uri.parse(url);
        if (isYoutubeUri(parsed) || StandbyBridge.isStandbyUrl(url)) return;

        String js = """
            (function() {
              try {
                if (!window.__permataFrame) {
                  window.__permataFrame = document.createElement('iframe');
                  window.__permataFrame.style.display = 'none';
                  if (document.body) document.body.appendChild(window.__permataFrame);
                }
                if (navigator.mediaSession) {
                  navigator.mediaSession.setActionHandler('nexttrack', function() {
                    if (window.__permataFrame) window.__permataFrame.src = 'permata://scroll/next';
                  });
                  navigator.mediaSession.setActionHandler('previoustrack', function() {
                    if (window.__permataFrame) window.__permataFrame.src = 'permata://scroll/prev';
                  });
                }
              } catch(e) {}

              if (window.__permataMediaEngineV2) {
                if (window.__permataMediaEngineV2.rescan) window.__permataMediaEngineV2.rescan();
                return;
              }

              // 1. GPU Compositor Fast-Path & Ultra-Smooth Overlay CSS
              if (!document.getElementById('permata-video-smooth-css')) {
                var st = document.createElement('style');
                st.id = 'permata-video-smooth-css';
                st.textContent =
                  'video { transform: translate3d(0,0,0); -webkit-transform: translate3d(0,0,0); backface-visibility: hidden; -webkit-backface-visibility: hidden; will-change: transform; contain: layout style paint; }' +
                  'html.permata-video-playing * { scroll-behavior: auto !important; }' +
                  'html.permata-video-playing *:not(video) { backdrop-filter: none !important; -webkit-backdrop-filter: none !important; }' +
                  'html.permata-ultra-smooth *:not(video) { box-shadow: none !important; text-shadow: none !important; transition-duration: 0.05s !important; }';
                (document.head || document.documentElement).appendChild(st);
              }

              var bridge = window.AndroidMediaBridge || null;
              var isCar = false;
              var routeLatencyMs = 80;
              try {
                if (bridge && bridge.isCarSession) isCar = !!bridge.isCarSession();
                if (bridge && bridge.getAudioRouteLatencyMs) routeLatencyMs = Number(bridge.getAudioRouteLatencyMs()) || 80;
              } catch(e) {}

              var activeVideo = null;
              var playDebounce = null;
              var pauseDebounce = null;
              var scanTimer = null;
              var qualityTimer = null;
              var rateResetTimer = null;
              var lastMacroSyncMs = 0;
              var lastDroppedCount = 0;
              var lastTotalCount = 0;
              var stallSinceMs = 0;
              var lastMediaTime = -1;
              var lastWallMs = 0;
              var driftStreak = 0;
              var frozenFrameStreak = 0;
              var lastPresentedFrames = -1;
              var rvfcHandle = 0;
              var ultraSmoothActive = false;

              function setSmoothClasses(playing, ultra) {
                var root = document.documentElement;
                if (!root) return;
                if (playing) root.classList.add('permata-video-playing');
                else root.classList.remove('permata-video-playing');
                if (ultra) root.classList.add('permata-ultra-smooth');
                else root.classList.remove('permata-ultra-smooth');
              }

              function logSync(action, driftMs, dropped) {
                try {
                  if (bridge && bridge.onAvSyncEvent) {
                    bridge.onAvSyncEvent(action, Math.round(driftMs || 0), Math.round(dropped || 0));
                  }
                } catch(e) {}
              }

              function enforceSingleProducer(keepVideo) {
                var all = document.querySelectorAll('video, audio');
                for (var i = 0; i < all.length; i++) {
                  var m = all[i];
                  if (m !== keepVideo) {
                    try {
                      if (!m.paused) m.pause();
                      if (m.tagName === 'VIDEO' && !m.muted) m.muted = true;
                    } catch(e) {}
                  }
                }
              }

              function applyElasticRateSync(v, driftMs) {
                if (!v || v.paused || Math.abs(v.playbackRate - 1.0) > 0.04) return;
                if (rateResetTimer) clearTimeout(rateResetTimer);
                // Positive driftMs => video behind wall/audio clock => nudge slightly faster (1.025x)
                // Negative driftMs => video ahead => nudge slightly slower (0.975x)
                var rate = (driftMs > 0) ? 1.025 : 0.975;
                var holdMs = Math.max(350, Math.min(750, Math.abs(driftMs) * 4));
                try {
                  v.playbackRate = rate;
                  logSync('elastic_rate_' + rate, driftMs, 0);
                  rateResetTimer = setTimeout(function() {
                    rateResetTimer = null;
                    try {
                      if (v && Math.abs(v.playbackRate - rate) < 0.01) v.playbackRate = 1.0;
                    } catch(e) {}
                  }, holdMs);
                } catch(e) {}
              }

              function applyMacroSyncSnap(v, reason, driftMs) {
                var now = Date.now();
                if (!v || v.paused || v.readyState < 2 || (now - lastMacroSyncMs) < 4500) return;
                lastMacroSyncMs = now;
                try {
                  if (rateResetTimer) { clearTimeout(rateResetTimer); rateResetTimer = null; }
                  if (Math.abs(v.playbackRate - 1.0) <= 0.04) v.playbackRate = 1.0;
                  var isLive = (!isFinite(v.duration) || v.duration === Infinity);
                  if (isLive && v.seekable && v.seekable.length > 0) {
                    var edge = v.seekable.end(v.seekable.length - 1);
                    if (isFinite(edge) && (edge - v.currentTime) > 1.2) {
                      v.currentTime = Math.max(0, edge - 0.6);
                      logSync(reason + '_live_edge', driftMs, 0);
                      return;
                    }
                  }
                  if (v.buffered && v.buffered.length > 0) {
                    var ct = v.currentTime;
                    var endBuf = v.buffered.end(v.buffered.length - 1);
                    if (endBuf > ct + 0.15) {
                      v.currentTime = ct + 0.04;
                      logSync(reason + '_snap', driftMs, 0);
                    }
                  }
                } catch(e) {}
              }

              function resetVideoTelemetry(v) {
                lastMediaTime = -1;
                lastWallMs = 0;
                driftStreak = 0;
                frozenFrameStreak = 0;
                stallSinceMs = 0;
                lastPresentedFrames = -1;
                lastDroppedCount = 0;
                lastTotalCount = 0;
                if (v && v.getVideoPlaybackQuality) {
                  try {
                    var q = v.getVideoPlaybackQuality();
                    lastDroppedCount = q.droppedVideoFrames || 0;
                    lastTotalCount = q.totalVideoFrames || 0;
                  } catch(e) {}
                }
              }

              function armFrameClockMonitor(v) {
                if (!v || v !== activeVideo || v.paused || document.hidden) return;
                if (typeof v.requestVideoFrameCallback === 'function') {
                  if (rvfcHandle) {
                    try { v.cancelVideoFrameCallback(rvfcHandle); } catch(e) {}
                    rvfcHandle = 0;
                  }
                  var onFrame = function(nowMs, meta) {
                    rvfcHandle = 0;
                    if (v !== activeVideo || v.paused || document.hidden) return;
                    if (meta && typeof meta.mediaTime === 'number') {
                      if (lastWallMs > 0 && lastMediaTime >= 0 && v.readyState >= 3 && Math.abs(v.playbackRate - 1.0) <= 0.04) {
                        var wallDt = nowMs - lastWallMs;
                        if (wallDt >= 480) {
                          var mediaDt = (meta.mediaTime - lastMediaTime) * 1000.0;
                          var driftMs = wallDt - mediaDt;
                          var presented = meta.presentedFrames || 0;
                          if (presented === lastPresentedFrames && mediaDt > 300) {
                            frozenFrameStreak++;
                          } else {
                            frozenFrameStreak = 0;
                          }
                          lastPresentedFrames = presented;
                          lastWallMs = nowMs;
                          lastMediaTime = meta.mediaTime;

                          // Ignore large jumps (manual seeks / ad cuts / loop restarts)
                          if (Math.abs(driftMs) < 1200) {
                            var microThresh = isCar ? 55 : 45;
                            if (Math.abs(driftMs) >= 230 || frozenFrameStreak >= 2) {
                              driftStreak++;
                              if (driftStreak >= 2 || frozenFrameStreak >= 2) {
                                driftStreak = 0;
                                frozenFrameStreak = 0;
                                applyMacroSyncSnap(v, 'av_macro', driftMs);
                              }
                            } else if (Math.abs(driftMs) >= microThresh && Math.abs(driftMs) < 230) {
                              driftStreak++;
                              if (driftStreak >= 2) {
                                driftStreak = 0;
                                applyElasticRateSync(v, driftMs);
                              }
                            } else {
                              driftStreak = 0;
                            }
                          }
                        }
                      } else {
                        lastWallMs = nowMs;
                        lastMediaTime = meta.mediaTime;
                        lastPresentedFrames = meta.presentedFrames || 0;
                      }
                    }
                    rvfcHandle = v.requestVideoFrameCallback(onFrame);
                  };
                  rvfcHandle = v.requestVideoFrameCallback(onFrame);
                }
              }

              function startQualityMonitor() {
                if (qualityTimer) return;
                qualityTimer = setInterval(function() {
                  if (document.hidden || !activeVideo || activeVideo.paused) {
                    stopQualityMonitor();
                    return;
                  }
                  var v = activeVideo;
                  var now = Date.now();
                  try {
                    if (bridge && bridge.isThermalOrJankConstrained && bridge.isThermalOrJankConstrained()) {
                      if (!ultraSmoothActive) {
                        ultraSmoothActive = true;
                        setSmoothClasses(true, true);
                      }
                    }
                  } catch(e) {}

                  // Detect stalled playback when buffer already exists ahead
                  if (v.readyState < 3) {
                    if (!stallSinceMs) stallSinceMs = now;
                    else if ((now - stallSinceMs) >= 1800) {
                      stallSinceMs = 0;
                      applyMacroSyncSnap(v, 'stall_recover', 0);
                    }
                  } else {
                    stallSinceMs = 0;
                  }

                  if (v.getVideoPlaybackQuality) {
                    try {
                      var q = v.getVideoPlaybackQuality();
                      var dDrop = (q.droppedVideoFrames || 0) - lastDroppedCount;
                      var dTotal = (q.totalVideoFrames || 0) - lastTotalCount;
                      lastDroppedCount = q.droppedVideoFrames || 0;
                      lastTotalCount = q.totalVideoFrames || 0;
                      if (dTotal >= 30 && dDrop >= 10 && (dDrop / dTotal) >= 0.18) {
                        if (!ultraSmoothActive) {
                          ultraSmoothActive = true;
                          setSmoothClasses(true, true);
                          logSync('ultra_smooth_on', 0, dDrop);
                        }
                      }
                    } catch(e) {}
                  }
                }, 2500);
              }

              function stopQualityMonitor() {
                if (qualityTimer) { clearInterval(qualityTimer); qualityTimer = null; }
                if (rateResetTimer) { clearTimeout(rateResetTimer); rateResetTimer = null; }
              }

              function onPlayHandler() {
                var target = this;
                if (target && target.tagName === 'VIDEO') {
                  if (activeVideo !== target) {
                    activeVideo = target;
                    resetVideoTelemetry(target);
                  }
                  enforceSingleProducer(target);
                  setSmoothClasses(true, ultraSmoothActive);
                  armFrameClockMonitor(target);
                  startQualityMonitor();
                  try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(true); } catch(e) {}
                }
                if (playDebounce) clearTimeout(playDebounce);
                playDebounce = setTimeout(function() {
                  if (bridge && bridge.onMediaPlay) bridge.onMediaPlay();
                }, 120);
              }

              function onWaitingHandler() {
                var target = this;
                if (target === activeVideo) {
                  stallSinceMs = Date.now();
                }
              }

              function onSeekedHandler() {
                var target = this;
                if (target === activeVideo) {
                  lastWallMs = 0;
                  lastMediaTime = -1;
                  driftStreak = 0;
                  frozenFrameStreak = 0;
                }
              }

              function onPauseHandler() {
                var target = this;
                if (pauseDebounce) clearTimeout(pauseDebounce);
                pauseDebounce = setTimeout(function() {
                  if (target === activeVideo && target.paused) {
                    setSmoothClasses(false, false);
                    stopQualityMonitor();
                    try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(false); } catch(e) {}
                    if (bridge && bridge.onMediaPause) bridge.onMediaPause();
                  }
                }, 150);
              }

              function attachVideoListeners(v) {
                if (v.__permataListenersBound) return;
                v.__permataListenersBound = true;
                v.addEventListener('play', onPlayHandler);
                v.addEventListener('playing', onPlayHandler);
                v.addEventListener('pause', onPauseHandler);
                v.addEventListener('ended', onPauseHandler);
                v.addEventListener('waiting', onWaitingHandler);
                v.addEventListener('stalled', onWaitingHandler);
                v.addEventListener('seeked', onSeekedHandler);
              }

              var intObserver = new IntersectionObserver(function(entries) {
                var vh = window.innerHeight || 900;
                for (var i = 0; i < entries.length; i++) {
                  var entry = entries[i];
                  var v = entry.target;
                  var isValidIntersect = (entry.isIntersecting && entry.intersectionRatio > 0.5);
                  if (isValidIntersect) {
                    var isNewMedia = (activeVideo !== v);
                    activeVideo = v;
                    attachVideoListeners(v);
                    if (isNewMedia) {
                      enforceSingleProducer(v);
                      resetVideoTelemetry(v);
                      try {
                        if (v.muted && !v.__permataUserMuted) v.muted = false;
                        if (v.volume < 1.0) v.volume = 1.0;
                        if (v.preload === 'none') v.preload = 'auto';
                      } catch(e) {}
                      if (v.paused) {
                        var p = v.play();
                        if (p && p.catch) p.catch(function(){});
                      } else {
                        onPlayHandler.call(v);
                      }
                    }
                  } else if (!entry.isIntersecting) {
                    // Single-Hardware-Decoder Guard: pause off-screen feed clips immediately
                    try {
                      if (!v.paused) v.pause();
                      var rect = v.getBoundingClientRect();
                      if (Math.abs(rect.top) > vh * 1.8) {
                        v.preload = 'none';
                      }
                    } catch(e) {}
                    if (activeVideo === v) {
                      activeVideo = null;
                      setSmoothClasses(false, false);
                      stopQualityMonitor();
                      try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(false); } catch(e) {}
                    }
                  }
                }
              }, { threshold: [0.0, 0.5] });

              function scanVideos() {
                scanTimer = null;
                if (document.hidden) return;
                var vids = document.getElementsByTagName('video');
                for (var i = 0; i < vids.length; i++) {
                  var v = vids[i];
                  if (!v.__permataObserved) {
                    v.__permataObserved = true;
                    attachVideoListeners(v);
                    intObserver.observe(v);
                  }
                }
              }

              function scheduleScan() {
                if (!scanTimer && !document.hidden) scanTimer = setTimeout(scanVideos, 320);
              }

              scanVideos();
              document.addEventListener('visibilitychange', function() {
                if (document.hidden) {
                  stopQualityMonitor();
                  setSmoothClasses(false, false);
                } else {
                  scheduleScan();
                  if (activeVideo && !activeVideo.paused) {
                    setSmoothClasses(true, ultraSmoothActive);
                    armFrameClockMonitor(activeVideo);
                    startQualityMonitor();
                  }
                }
              });

              var mutObserver = new MutationObserver(function(mutations) {
                if (scanTimer || document.hidden) return;
                for (var i = 0; i < mutations.length; i++) {
                  var added = mutations[i].addedNodes;
                  if (added && added.length > 0) {
                    for (var j = 0; j < added.length; j++) {
                      var n = added[j];
                      if (n.nodeType === 1 && (n.tagName === 'VIDEO' || n.childElementCount > 0)) {
                        scheduleScan();
                        return;
                      }
                    }
                  }
                }
              });
              if (document.body) mutObserver.observe(document.body, { childList: true, subtree: true });

              window.__permataMediaEngineV2 = { rescan: scheduleScan };
            })();
            """;
        view.evaluateJavascript(js, null);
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
        injectWebMediaSyncAndSmoothness(view, url);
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