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
                if (navigator.mediaSession) {
                  navigator.mediaSession.setActionHandler('nexttrack', function() {
                    if (window.__permataFrame) window.__permataFrame.src = 'permata://scroll/next';
                  });
                  navigator.mediaSession.setActionHandler('previoustrack', function() {
                    if (window.__permataFrame) window.__permataFrame.src = 'permata://scroll/prev';
                  });
                }
              } catch(e) {}

              if (window.__permataMediaEngineV3) {
                window.__permataMediaEngineV3.ensureAttached();
                return;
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
              var startupSyncTimer = null;
              var mutObserverAttached = false;

              var lastMacroSyncMs = 0;
              var lastDroppedCount = 0;
              var lastTotalCount = 0;
              var stallSinceMs = 0;
              var lastCheckWallMs = 0;
              var lastPresentedFrames = -1;
              var lastCheckedMediaTime = -1;
              var skewStreak = 0;
              var frozenFrameStreak = 0;
              var rvfcHandle = 0;

              function ensureFrame() {
                try {
                  if (!window.__permataFrame && document.body) {
                    window.__permataFrame = document.createElement('iframe');
                    window.__permataFrame.style.display = 'none';
                    document.body.appendChild(window.__permataFrame);
                  }
                } catch(e) {}
              }

              function logSync(action, skewMs, dropped) {
                try {
                  if (bridge && bridge.onAvSyncEvent) {
                    bridge.onAvSyncEvent(action, Math.round(skewMs || 0), Math.round(dropped || 0));
                  }
                } catch(e) {}
              }

              function enforceSingleProducer(keepMedia) {
                var all = document.querySelectorAll('video, audio');
                for (var i = 0; i < all.length; i++) {
                  var m = all[i];
                  if (m !== keepMedia) {
                    try {
                      if (!m.paused) m.pause();
                      if (m.tagName === 'VIDEO' && !m.muted) m.muted = true;
                    } catch(e) {}
                  }
                }
              }

              function isLiveStream(v) {
                try {
                  return (!isFinite(v.duration) || v.duration === Infinity);
                } catch(e) { return false; }
              }

              function hasBufferedAhead(v, minSec) {
                try {
                  if (!v.buffered || v.buffered.length === 0) return false;
                  var ct = v.currentTime;
                  for (var i = 0; i < v.buffered.length; i++) {
                    if (v.buffered.start(i) <= ct + 0.1 && v.buffered.end(i) >= ct + minSec) {
                      return true;
                    }
                  }
                } catch(e) {}
                return false;
              }

              function applyElasticRateSync(v, skewMs) {
                if (!v || v.paused || Math.abs(v.playbackRate - 1.0) > 0.04) return;
                if (rateResetTimer) clearTimeout(rateResetTimer);
                // skewMs = (audioClock currentTime - videoFrame mediaTime) * 1000
                // Positive skewMs => audio ahead / video lagging => briefly slow audio clock (0.965x) so video catches up
                // Negative skewMs => video ahead / audio lagging => briefly speed audio clock (1.035x)
                var rate = (skewMs > 0) ? 0.965 : 1.035;
                var holdMs = Math.max(350, Math.min(800, Math.abs(skewMs) * 4));
                try {
                  v.playbackRate = rate;
                  logSync('elastic_' + rate, skewMs, 0);
                  rateResetTimer = setTimeout(function() {
                    rateResetTimer = null;
                    try {
                      if (v && Math.abs(v.playbackRate - rate) < 0.01) v.playbackRate = 1.0;
                    } catch(e) {}
                  }, holdMs);
                } catch(e) {}
              }

              function applyPipelineFlushSync(v, reason, skewMs) {
                var now = Date.now();
                if (!v || v.paused || v.readyState < 3 || (now - lastMacroSyncMs) < 4000) return;
                lastMacroSyncMs = now;
                try {
                  if (rateResetTimer) { clearTimeout(rateResetTimer); rateResetTimer = null; }
                  if (Math.abs(v.playbackRate - 1.0) <= 0.04) v.playbackRate = 1.0;
                  if (isLiveStream(v)) {
                    if (v.seekable && v.seekable.length > 0) {
                      var edge = v.seekable.end(v.seekable.length - 1);
                      if (isFinite(edge) && (edge - v.currentTime) > 1.2) {
                        v.currentTime = Math.max(0, edge - 0.5);
                        logSync(reason + '_live', skewMs, 0);
                      }
                    }
                    return;
                  }
                  if (hasBufferedAhead(v, 0.20)) {
                    // Small forward seek flushes Chromium AudioRenderer & VideoRenderer onto exact same PTS
                    v.currentTime = v.currentTime + 0.02;
                    logSync(reason + '_flush', skewMs, 0);
                  }
                } catch(e) {}
              }

              function scheduleStartupPipelineSync(v) {
                if (startupSyncTimer) clearTimeout(startupSyncTimer);
                if (!v || v.tagName !== 'VIDEO') return;
                var srcKey = (v.currentSrc || v.src || '') + '#' + Math.floor(v.duration || 0);
                if (v.__permataSyncedSrc === srcKey) return;
                startupSyncTimer = setTimeout(function() {
                  startupSyncTimer = null;
                  if (v !== activeVideo || v.paused || document.hidden) return;
                  if (v.readyState < 3 || v.currentTime < 0.08) return;
                  if (v.__permataSyncedSrc === srcKey) return;
                  v.__permataSyncedSrc = srcKey;
                  // On Android Auto, Chromium often starts decoding video frames before the AA audio route
                  // stabilizes; one clean 20ms pipeline flush locks AudioTrack & MediaCodec to the same PTS.
                  if (isCar && !isLiveStream(v) && hasBufferedAhead(v, 0.25)) {
                    try {
                      v.currentTime = v.currentTime + 0.02;
                      lastMacroSyncMs = Date.now();
                      logSync('startup_flush', routeLatencyMs, 0);
                    } catch(e) {}
                  }
                }, 260);
              }

              function resetVideoTelemetry(v) {
                lastCheckWallMs = 0;
                lastPresentedFrames = -1;
                lastCheckedMediaTime = -1;
                skewStreak = 0;
                frozenFrameStreak = 0;
                stallSinceMs = 0;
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

              function stopFrameClockMonitor(v) {
                if (rvfcHandle && v && typeof v.cancelVideoFrameCallback === 'function') {
                  try { v.cancelVideoFrameCallback(rvfcHandle); } catch(e) {}
                }
                rvfcHandle = 0;
              }

              function armFrameClockMonitor(v) {
                if (!v || v !== activeVideo || v.paused || document.hidden) return;
                if (typeof v.requestVideoFrameCallback !== 'function') return;
                stopFrameClockMonitor(v);
                var onFrame = function(nowMs, meta) {
                  rvfcHandle = 0;
                  if (v !== activeVideo || v.paused || document.hidden) return;
                  if (meta && typeof meta.mediaTime === 'number') {
                    if (lastCheckWallMs === 0 || (nowMs - lastCheckWallMs) >= 500) {
                      var wallDt = lastCheckWallMs > 0 ? (nowMs - lastCheckWallMs) : 0;
                      lastCheckWallMs = nowMs;
                      var presented = meta.presentedFrames || 0;
                      // True Audio-to-Video skew: v.currentTime (Audio clock) minus meta.mediaTime (Presented Video PTS)
                      var skewMs = (v.currentTime - meta.mediaTime) * 1000.0;
                      var mediaAdvanced = (lastCheckedMediaTime >= 0) ? ((v.currentTime - lastCheckedMediaTime) * 1000.0) : 0;
                      if (wallDt >= 480 && mediaAdvanced > 250 && presented === lastPresentedFrames) {
                        frozenFrameStreak++;
                      } else {
                        frozenFrameStreak = 0;
                      }
                      lastPresentedFrames = presented;
                      lastCheckedMediaTime = v.currentTime;

                      if (v.readyState >= 3 && Math.abs(v.playbackRate - 1.0) <= 0.04 && Math.abs(skewMs) < 2500) {
                        if (Math.abs(skewMs) >= 180 || frozenFrameStreak >= 2) {
                          skewStreak++;
                          if (skewStreak >= 2 || frozenFrameStreak >= 2) {
                            skewStreak = 0;
                            frozenFrameStreak = 0;
                            applyPipelineFlushSync(v, 'av_skew', skewMs);
                          }
                        } else if (Math.abs(skewMs) >= 55) {
                          skewStreak++;
                          if (skewStreak >= 2) {
                            skewStreak = 0;
                            applyElasticRateSync(v, skewMs);
                          }
                        } else {
                          skewStreak = 0;
                        }
                      }
                    }
                  }
                  rvfcHandle = v.requestVideoFrameCallback(onFrame);
                };
                rvfcHandle = v.requestVideoFrameCallback(onFrame);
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
                  if (v.readyState < 3) {
                    if (!stallSinceMs) stallSinceMs = now;
                    else if ((now - stallSinceMs) >= 2000) {
                      stallSinceMs = 0;
                      applyPipelineFlushSync(v, 'stall_recover', 0);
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
                      if (dTotal >= 40 && dDrop >= 12 && (dDrop / dTotal) >= 0.25) {
                        logSync('high_drop', 0, dDrop);
                      }
                    } catch(e) {}
                  }
                }, 2500);
              }

              function stopQualityMonitor() {
                if (qualityTimer) { clearInterval(qualityTimer); qualityTimer = null; }
                if (rateResetTimer) { clearTimeout(rateResetTimer); rateResetTimer = null; }
                if (startupSyncTimer) { clearTimeout(startupSyncTimer); startupSyncTimer = null; }
              }

              function activateMedia(target, isPlayingEvent) {
                if (!target || (target.tagName !== 'VIDEO' && target.tagName !== 'AUDIO')) return;
                if (target.tagName === 'VIDEO') {
                  var switched = (activeVideo !== target);
                  if (switched) {
                    if (activeVideo) stopFrameClockMonitor(activeVideo);
                    activeVideo = target;
                    resetVideoTelemetry(target);
                  }
                  enforceSingleProducer(target);
                  try {
                    if (target.muted && !target.__permataUserMuted) target.muted = false;
                    if (target.volume < 1.0) target.volume = 1.0;
                  } catch(e) {}
                  if (isPlayingEvent) {
                    scheduleStartupPipelineSync(target);
                    armFrameClockMonitor(target);
                    startQualityMonitor();
                  }
                  try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(true); } catch(e) {}
                }
                if (playDebounce) clearTimeout(playDebounce);
                playDebounce = setTimeout(function() {
                  if (bridge && bridge.onMediaPlay) bridge.onMediaPlay();
                }, 120);
              }

              // Document-level capture listeners: catches 100% of videos instantaneously (even Douyin/TikTok
              // React/xgplayer dynamic mounts) without waiting for MutationObserver or document.body!
              document.addEventListener('play', function(e) {
                activateMedia(e.target, false);
              }, true);

              document.addEventListener('playing', function(e) {
                activateMedia(e.target, true);
              }, true);

              document.addEventListener('waiting', function(e) {
                if (e.target === activeVideo) stallSinceMs = Date.now();
              }, true);

              document.addEventListener('stalled', function(e) {
                if (e.target === activeVideo) stallSinceMs = Date.now();
              }, true);

              document.addEventListener('seeked', function(e) {
                if (e.target === activeVideo) {
                  lastCheckWallMs = 0;
                  lastCheckedMediaTime = -1;
                  skewStreak = 0;
                  frozenFrameStreak = 0;
                }
              }, true);

              document.addEventListener('pause', function(e) {
                var target = e.target;
                if (!target || (target.tagName !== 'VIDEO' && target.tagName !== 'AUDIO')) return;
                if (pauseDebounce) clearTimeout(pauseDebounce);
                pauseDebounce = setTimeout(function() {
                  if (target === activeVideo && target.paused) {
                    stopFrameClockMonitor(target);
                    stopQualityMonitor();
                    try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(false); } catch(e) {}
                    if (bridge && bridge.onMediaPause) bridge.onMediaPause();
                  }
                }, 160);
              }, true);

              document.addEventListener('ended', function(e) {
                if (e.target === activeVideo) {
                  stopFrameClockMonitor(activeVideo);
                  stopQualityMonitor();
                  try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(false); } catch(e) {}
                }
              }, true);

              // Viewport IntersectionObserver: auto-play visible swipe clip & pause off-screen decoders
              // (never clears preload so Douyin's circular pool stays instant)
              var intObserver = new IntersectionObserver(function(entries) {
                for (var i = 0; i < entries.length; i++) {
                  var entry = entries[i];
                  var v = entry.target;
                  var isValid = (entry.isIntersecting && entry.intersectionRatio > 0.5);
                  if (isValid) {
                    if (activeVideo !== v) {
                      if (activeVideo) stopFrameClockMonitor(activeVideo);
                      activeVideo = v;
                      enforceSingleProducer(v);
                      resetVideoTelemetry(v);
                      try {
                        if (v.muted && !v.__permataUserMuted) v.muted = false;
                        if (v.volume < 1.0) v.volume = 1.0;
                      } catch(e) {}
                      if (v.paused) {
                        var p = v.play();
                        if (p && p.catch) p.catch(function(){});
                      } else {
                        activateMedia(v, true);
                      }
                    }
                  } else if (!entry.isIntersecting) {
                    try {
                      if (!v.paused) v.pause();
                    } catch(e) {}
                    if (activeVideo === v) {
                      stopFrameClockMonitor(v);
                      activeVideo = null;
                      stopQualityMonitor();
                      try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(false); } catch(e) {}
                    }
                  }
                }
              }, { threshold: [0.0, 0.5] });

              function scanVideos() {
                scanTimer = null;
                if (document.hidden) return;
                ensureFrame();
                var vids = document.getElementsByTagName('video');
                for (var i = 0; i < vids.length; i++) {
                  var v = vids[i];
                  if (!v.__permataObserved) {
                    v.__permataObserved = true;
                    intObserver.observe(v);
                    if (!v.paused && v.readyState >= 2) {
                      activateMedia(v, true);
                    }
                  }
                }
              }

              function scheduleScan() {
                if (!scanTimer && !document.hidden) scanTimer = setTimeout(scanVideos, 280);
              }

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

              function ensureAttached() {
                ensureFrame();
                if (!mutObserverAttached && document.body) {
                  mutObserverAttached = true;
                  mutObserver.observe(document.body, { childList: true, subtree: true });
                }
                scheduleScan();
              }

              if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', ensureAttached, { once: true });
              }
              ensureAttached();

              document.addEventListener('visibilitychange', function() {
                if (document.hidden) {
                  if (activeVideo) stopFrameClockMonitor(activeVideo);
                  stopQualityMonitor();
                } else {
                  ensureAttached();
                  if (activeVideo && !activeVideo.paused) {
                    armFrameClockMonitor(activeVideo);
                    startQualityMonitor();
                  }
                }
              });

              window.__permataMediaEngineV3 = { ensureAttached: ensureAttached };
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