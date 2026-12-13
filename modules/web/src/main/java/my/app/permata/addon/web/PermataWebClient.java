package my.app.permata.addon.web;
// [PERMATA_VER] PWC-v6.1 | 2026-12-13 | Douyin NullAudioSink->AudioTrack unmute clock re-anchor + real rVFC compositor lag telemetry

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
    public static final String MODULE_VER = "PWC-v6.1";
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
                Log.w("[" + MODULE_VER + "] PermataWebClient: reload() stalled (>2.5s) -> forcing loadUrl fallback: " + fallbackUrl);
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

              if (window.__permataMediaEngineV61) {
                window.__permataMediaEngineV61.ensureAttached();
                return;
              }

              // 1. GPU Compositor Fast-Path CSS: keeps video on a dedicated GPU layer and disables
              // expensive backdrop-filter blur overlays while video plays on 30Hz Android Auto.
              if (!document.getElementById('permata-video-smooth-css')) {
                var st = document.createElement('style');
                st.id = 'permata-video-smooth-css';
                st.textContent =
                  'video { transform: translate3d(0,0,0); -webkit-transform: translate3d(0,0,0); backface-visibility: hidden; -webkit-backface-visibility: hidden; }' +
                  'html.permata-video-playing * { scroll-behavior: auto !important; }' +
                  'html.permata-video-playing *:not(video) { backdrop-filter: none !important; -webkit-backdrop-filter: none !important; }' +
                  'html.permata-ultra-smooth *:not(video) { box-shadow: none !important; text-shadow: none !important; }';
                (document.head || document.documentElement).appendChild(st);
              }

              var bridge = window.AndroidMediaBridge || null;
              var isCar = false;
              var routeLatencyMs = 80;
              try {
                if (bridge && bridge.isCarSession) isCar = !!bridge.isCarSession();
                if (bridge && bridge.getAudioRouteLatencyMs) routeLatencyMs = Number(bridge.getAudioRouteLatencyMs()) || 80;
              } catch(e) {}

              var engineInitMs = Date.now();
              var lastUserTapMs = 0;
              var firstClipAutoResumes = 0;
              var autoResumeTimer = null;

              var activeVideo = null;
              var playDebounce = null;
              var pauseDebounce = null;
              var smoothOffDebounce = null;
              var scanTimer = null;
              var qualityTimer = null;
              var rateResetTimer = null;
              var mutObserverAttached = false;

              var lastMacroSyncMs = 0;
              var lastDroppedCount = 0;
              var lastTotalCount = 0;
              var stallSinceMs = 0;
              var lastCheckWallMs = 0;
              var lastPresentedFrames = -1;
              var lastCheckedMediaTime = -1;
              var baseSkewMs = null;
              var baseSkewSamples = 0;
              var baseSkewAccum = 0;
              var skewStreak = 0;
              var frozenFrameStreak = 0;
              var rvfcHandle = 0;
              var ultraSmoothActive = false;
              var postGlitchCheckTimer = null;
              var clipAnchorTimer = null;
              var waitingStartedMs = 0;
              var clipTelemetrySent = false;
              var clipStartWallMs = 0;
              var clipWasMutedOrPre = false;

              function markUserTap() {
                lastUserTapMs = Date.now();
              }
              document.addEventListener('pointerdown', markUserTap, true);
              document.addEventListener('touchstart', markUserTap, true);
              document.addEventListener('click', markUserTap, true);

              function getVideoVisibilityScore(v) {
                try {
                  if (!v || !v.isConnected) return 0;
                  var cs = window.getComputedStyle(v);
                  if (!cs || cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) < 0.05) {
                    return 0;
                  }
                  var rect = v.getBoundingClientRect();
                  if (rect.width < 120 || rect.height < 120) return 0;
                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var visW = Math.max(0, Math.min(rect.right, vw) - Math.max(rect.left, 0));
                  var visH = Math.max(0, Math.min(rect.bottom, vh) - Math.max(rect.top, 0));
                  var area = rect.width * rect.height;
                  var visRatio = (visW * visH) / area;
                  if (visRatio < 0.45) return 0;
                  var cx = rect.left + rect.width * 0.5;
                  var cy = rect.top + rect.height * 0.5;
                  var dx = Math.abs(cx - vw * 0.5) / Math.max(1, vw * 0.5);
                  var dy = Math.abs(cy - vh * 0.5) / Math.max(1, vh * 0.5);
                  var centerBonus = Math.max(0.2, 1.0 - (dx + dy) * 0.35);
                  return visRatio * Math.min(area, vw * vh) * centerBonus;
                } catch(e) { return 0; }
              }

              function canTakeOverActiveVideo(candidate) {
                var candScore = getVideoVisibilityScore(candidate);
                if (candScore <= 0) return false;
                if (!activeVideo || activeVideo === candidate || !activeVideo.isConnected) return true;
                var curScore = getVideoVisibilityScore(activeVideo);
                if (curScore <= 0) return true;
                // If current foreground video is actively playing in viewport, do not let a muted
                // secondary/ambient/preload <video> hijack activeVideo and pause it.
                if (!activeVideo.paused && candidate.muted && !activeVideo.muted && candScore < curScore * 1.15) {
                  return false;
                }
                return candScore >= curScore * 0.9;
              }

              function setSmoothClasses(playing, ultra) {
                var root = document.documentElement;
                if (!root) return;
                if (playing) root.classList.add('permata-video-playing');
                else root.classList.remove('permata-video-playing');
                if (ultra) root.classList.add('permata-ultra-smooth');
                else root.classList.remove('permata-ultra-smooth');
              }

              function notifySmoothState(playing) {
                if (smoothOffDebounce) { clearTimeout(smoothOffDebounce); smoothOffDebounce = null; }
                if (playing) {
                  setSmoothClasses(true, ultraSmoothActive);
                  try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(true); } catch(e) {}
                } else {
                  smoothOffDebounce = setTimeout(function() {
                    smoothOffDebounce = null;
                    if (!activeVideo || activeVideo.paused || document.hidden) {
                      setSmoothClasses(false, false);
                      try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(false); } catch(e) {}
                    }
                  }, 380);
                }
              }

              function ensureFrame() {
                try {
                  if (!window.__permataFrame && document.body) {
                    window.__permataFrame = document.createElement('iframe');
                    window.__permataFrame.style.display = 'none';
                    document.body.appendChild(window.__permataFrame);
                  }
                } catch(e) {}
              }

              var ENGINE_VER = '__PWC_VER__';
              function logSync(action, skewMs, dropped) {
                try {
                  if (bridge && bridge.onAvSyncEvent) {
                    bridge.onAvSyncEvent(ENGINE_VER + ':' + action, Math.round(skewMs || 0), Math.round(dropped || 0));
                  }
                } catch(e) {}
              }

              function enforceSingleProducer(keepMedia) {
                if (keepMedia && keepMedia.tagName === 'VIDEO' && getVideoVisibilityScore(keepMedia) <= 0) {
                  return;
                }
                var all = document.querySelectorAll('video, audio');
                for (var i = 0; i < all.length; i++) {
                  var m = all[i];
                  if (m !== keepMedia) {
                    try {
                      if (m.tagName === 'VIDEO') {
                        // Only pause off-screen or audible competing videos; never break muted in-viewport layers
                        if (getVideoVisibilityScore(m) <= 0 || !m.muted) {
                          if (!m.paused) m.pause();
                          if (!m.muted) m.muted = true;
                        }
                      } else if (!m.paused) {
                        m.pause();
                      }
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

              function applyElasticRateSync(v, relSkewMs) {
                if (!v || v.paused || Math.abs(v.playbackRate - 1.0) > 0.04) return;
                if (rateResetTimer) clearTimeout(rateResetTimer);
                var rate = (relSkewMs > 0) ? 0.975 : 1.025;
                var holdMs = Math.max(350, Math.min(700, Math.abs(relSkewMs) * 4));
                try {
                  v.playbackRate = rate;
                  logSync('elastic_' + rate, relSkewMs, 0);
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
                if (!v || v.paused || v.readyState < 3 || (now - lastMacroSyncMs) < 4500) return;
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
                  if (hasBufferedAhead(v, 0.08) || v.currentTime > 0.05) {
                    var targetT = hasBufferedAhead(v, 0.12) ? (v.currentTime + 0.015) : Math.max(0, v.currentTime);
                    v.currentTime = targetT;
                    baseSkewMs = null;
                    baseSkewSamples = 0;
                    baseSkewAccum = 0;
                    logSync(reason + '_flush', skewMs, 0);
                  }
                } catch(e) {}
              }

              function resetVideoTelemetry(v) {
                lastCheckWallMs = 0;
                lastPresentedFrames = -1;
                lastCheckedMediaTime = -1;
                baseSkewMs = null;
                baseSkewSamples = 0;
                baseSkewAccum = 0;
                skewStreak = 0;
                frozenFrameStreak = 0;
                stallSinceMs = 0;
                lastDroppedCount = 0;
                lastTotalCount = 0;
                clipTelemetrySent = false;
                clipStartWallMs = Date.now();
                if (clipAnchorTimer) { clearTimeout(clipAnchorTimer); clipAnchorTimer = null; }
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
                    if (lastCheckWallMs === 0 || (nowMs - lastCheckWallMs) >= 550) {
                      var wallDt = lastCheckWallMs > 0 ? (nowMs - lastCheckWallMs) : 0;
                      lastCheckWallMs = nowMs;
                      var presented = meta.presentedFrames || 0;
                      var rawSkewMs = (v.currentTime - meta.mediaTime) * 1000.0;
                      var compLagMs = (typeof meta.presentationTime === 'number' && typeof meta.expectedDisplayTime === 'number')
                          ? (meta.presentationTime - meta.expectedDisplayTime) : 0;
                      var mediaAdvanced = (lastCheckedMediaTime >= 0) ? ((v.currentTime - lastCheckedMediaTime) * 1000.0) : 0;
                      if (!clipTelemetrySent && clipStartWallMs > 0 && (Date.now() - clipStartWallMs) >= 1800) {
                        clipTelemetrySent = true;
                        var dropNow = 0;
                        try { if (v.getVideoPlaybackQuality) dropNow = v.getVideoPlaybackQuality().droppedVideoFrames || 0; } catch(e) {}
                        logSync('clip_sync_lag' + Math.round(compLagMs) + (clipWasMutedOrPre ? '_reanch' : ''), rawSkewMs, dropNow);
                      }
                      if (wallDt >= 500 && mediaAdvanced > 320 && presented === lastPresentedFrames) {
                        frozenFrameStreak++;
                      } else {
                        frozenFrameStreak = 0;
                      }
                      lastPresentedFrames = presented;
                      lastCheckedMediaTime = v.currentTime;

                      if (v.readyState >= 3 && Math.abs(v.playbackRate - 1.0) <= 0.04 && Math.abs(rawSkewMs) < 2500) {
                        var healthyMinMs = isCar ? -200 : -90;
                        var healthyMaxMs = 60;
                        var glitchMinMs = isCar ? -245 : -130;
                        var glitchMaxMs = 115;
                        var catastrophicMs = Math.max(400, routeLatencyMs + 220);

                        if (frozenFrameStreak >= 2 || Math.abs(rawSkewMs) >= catastrophicMs) {
                          skewStreak++;
                          if (frozenFrameStreak >= 2 || skewStreak >= 2) {
                            var reason = (frozenFrameStreak >= 2) ? 'frozen_frame' : 'av_catastrophic';
                            skewStreak = 0;
                            frozenFrameStreak = 0;
                            applyPipelineFlushSync(v, reason, rawSkewMs);
                          }
                        } else if (rawSkewMs < glitchMinMs || rawSkewMs > glitchMaxMs) {
                          // Never absorb a post-glitch A/V desync into baseSkewMs: flush cleanly after 2 windows.
                          skewStreak++;
                          if (skewStreak >= 2) {
                            skewStreak = 0;
                            applyPipelineFlushSync(v, 'av_glitch_recover', rawSkewMs);
                          }
                        } else if (baseSkewMs === null) {
                          if (mediaAdvanced >= 350 && rawSkewMs >= healthyMinMs && rawSkewMs <= healthyMaxMs) {
                            baseSkewAccum += rawSkewMs;
                            baseSkewSamples++;
                            if (baseSkewSamples >= 2) {
                              baseSkewMs = Math.max(healthyMinMs, Math.min(healthyMaxMs, baseSkewAccum / baseSkewSamples));
                            }
                          }
                        } else {
                          var relSkewMs = rawSkewMs - baseSkewMs;
                          if (Math.abs(relSkewMs) >= 180) {
                            skewStreak++;
                            if (skewStreak >= 2) {
                              skewStreak = 0;
                              applyPipelineFlushSync(v, 'av_drift', relSkewMs);
                            }
                          } else if (Math.abs(relSkewMs) >= 60) {
                            skewStreak++;
                            if (skewStreak >= 2) {
                              skewStreak = 0;
                              applyElasticRateSync(v, relSkewMs);
                            }
                          } else {
                            skewStreak = 0;
                            var nextBase = (baseSkewMs * 0.92) + (rawSkewMs * 0.08);
                            baseSkewMs = Math.max(healthyMinMs, Math.min(healthyMaxMs, nextBase));
                          }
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
                  try {
                    if (bridge && bridge.isThermalOrJankConstrained && bridge.isThermalOrJankConstrained()) {
                      if (!ultraSmoothActive) {
                        ultraSmoothActive = true;
                        setSmoothClasses(true, true);
                      }
                    }
                  } catch(e) {}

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
                      if (dTotal >= 30 && dDrop >= 8 && (dDrop / dTotal) >= 0.18) {
                        if (!ultraSmoothActive) {
                          ultraSmoothActive = true;
                          setSmoothClasses(true, true);
                        }
                        logSync('high_drop', 0, dDrop);
                        // After a heavy video glitch/frame drop burst, re-align A/V pipeline cleanly
                        if (dDrop >= 12) {
                          applyPipelineFlushSync(v, 'drop_glitch', 0);
                        }
                      }
                    } catch(e) {}
                  }
                }, 2500);
              }

              function stopQualityMonitor() {
                if (qualityTimer) { clearInterval(qualityTimer); qualityTimer = null; }
                if (rateResetTimer) { clearTimeout(rateResetTimer); rateResetTimer = null; }
                if (autoResumeTimer) { clearTimeout(autoResumeTimer); autoResumeTimer = null; }
                if (postGlitchCheckTimer) { clearTimeout(postGlitchCheckTimer); postGlitchCheckTimer = null; }
                if (clipAnchorTimer) { clearTimeout(clipAnchorTimer); clipAnchorTimer = null; }
              }

              function scheduleClipAudioClockReanchor(v, reasonTag) {
                if (!isCar || !v || v.tagName !== 'VIDEO' || isLiveStream(v)) return;
                var srcKey = (v.currentSrc || v.src || '') + '|' + Math.round(v.duration || 0);
                if (v.__permataAnchoredKey === srcKey) return;
                if (clipAnchorTimer) clearTimeout(clipAnchorTimer);
                clipAnchorTimer = setTimeout(function() {
                  clipAnchorTimer = null;
                  if (v !== activeVideo || v.paused || document.hidden || v.readyState < 3 || v.muted) return;
                  var curKey = (v.currentSrc || v.src || '') + '|' + Math.round(v.duration || 0);
                  if (v.__permataAnchoredKey === curKey) return;
                  v.__permataAnchoredKey = curKey;
                  try {
                    // Single clean micro-seek after AudioTrack opens: flushes Chromium MediaCodec +
                    // AudioRendererImpl off the 0ms NullAudioSink clock onto the real 48kHz AA clock.
                    var ct = v.currentTime || 0;
                    if (ct >= 0 && (!isFinite(v.duration) || ct < v.duration - 0.5)) {
                      v.currentTime = ct;
                      baseSkewMs = null;
                      baseSkewSamples = 0;
                      baseSkewAccum = 0;
                      logSync('unmute_clock_anchor_' + reasonTag, Math.round(ct * 1000), 0);
                    }
                  } catch(e) {}
                }, 240);
              }

              function activateMedia(target, isPlayingEvent) {
                if (!target || (target.tagName !== 'VIDEO' && target.tagName !== 'AUDIO')) return;
                if (target.tagName === 'VIDEO') {
                  if (!canTakeOverActiveVideo(target)) {
                    // Reject off-screen preloaded / secondary muted videos so they never steal
                    // activeVideo or pause the foreground clip playing on screen.
                    try {
                      if (getVideoVisibilityScore(target) <= 0 && !target.muted) target.muted = true;
                    } catch(e) {}
                    if (activeVideo && !activeVideo.paused) {
                      logSync('ignore_offscreen_play', 0, 0);
                    }
                    return;
                  }
                  if (pauseDebounce) { clearTimeout(pauseDebounce); pauseDebounce = null; }
                  if (autoResumeTimer) { clearTimeout(autoResumeTimer); autoResumeTimer = null; }
                  var wasMuted = !!target.muted;
                  var wasPreAdvanced = (target.currentTime || 0) > 0.06;
                  var switched = (activeVideo !== target);
                  if (switched) {
                    if (activeVideo) stopFrameClockMonitor(activeVideo);
                    activeVideo = target;
                    resetVideoTelemetry(target);
                    clipWasMutedOrPre = wasMuted || wasPreAdvanced;
                  }
                  enforceSingleProducer(target);
                  try {
                    if (target.muted && !target.__permataUserMuted) target.muted = false;
                    if (target.volume < 1.0) target.volume = 1.0;
                  } catch(e) {}
                  if (isPlayingEvent) {
                    if ((wasMuted || (switched && wasPreAdvanced)) && !target.__permataUserMuted) {
                      scheduleClipAudioClockReanchor(target, wasMuted ? 'unmute' : 'prebuf');
                    }
                    armFrameClockMonitor(target);
                    startQualityMonitor();
                  }
                  notifySmoothState(true);
                } else {
                  if (pauseDebounce) { clearTimeout(pauseDebounce); pauseDebounce = null; }
                }
                if (playDebounce) clearTimeout(playDebounce);
                playDebounce = setTimeout(function() {
                  if (bridge && bridge.onMediaPlay) bridge.onMediaPlay();
                }, 120);
              }

              // Document-level capture listeners: catches 100% of videos instantaneously while
              // gating activation strictly on visible foreground media.
              // Pre-unmute visible videos on loadedmetadata BEFORE play() so Chromium opens real 48kHz AudioTrack on frame 0
              document.addEventListener('loadedmetadata', function(e) {
                var t = e.target;
                if (t && t.tagName === 'VIDEO' && !document.hidden && !t.__permataUserMuted && getVideoVisibilityScore(t) > 0) {
                  try {
                    if (t.muted) t.muted = false;
                    if (t.volume < 1.0) t.volume = 1.0;
                  } catch(ex) {}
                }
              }, true);

              document.addEventListener('play', function(e) {
                activateMedia(e.target, false);
              }, true);

              document.addEventListener('playing', function(e) {
                activateMedia(e.target, true);
                if (e.target === activeVideo && waitingStartedMs > 0) {
                  var glitchDur = Date.now() - waitingStartedMs;
                  waitingStartedMs = 0;
                  if (glitchDur >= 350 && e.target.tagName === 'VIDEO') {
                    var targetV = e.target;
                    if (postGlitchCheckTimer) clearTimeout(postGlitchCheckTimer);
                    postGlitchCheckTimer = setTimeout(function() {
                      postGlitchCheckTimer = null;
                      if (targetV === activeVideo && !targetV.paused && !document.hidden) {
                        applyPipelineFlushSync(targetV, 'stall_glitch', glitchDur);
                      }
                    }, 450);
                  }
                }
              }, true);

              document.addEventListener('waiting', function(e) {
                if (e.target === activeVideo) {
                  stallSinceMs = Date.now();
                  if (waitingStartedMs === 0) waitingStartedMs = stallSinceMs;
                }
              }, true);

              document.addEventListener('stalled', function(e) {
                if (e.target === activeVideo) {
                  stallSinceMs = Date.now();
                  if (waitingStartedMs === 0) waitingStartedMs = stallSinceMs;
                }
              }, true);

              document.addEventListener('seeked', function(e) {
                if (e.target === activeVideo) {
                  lastCheckWallMs = 0;
                  lastCheckedMediaTime = -1;
                  baseSkewMs = null;
                  baseSkewSamples = 0;
                  baseSkewAccum = 0;
                  skewStreak = 0;
                  frozenFrameStreak = 0;
                }
              }, true);

              document.addEventListener('pause', function(e) {
                var target = e.target;
                if (!target || (target.tagName !== 'VIDEO' && target.tagName !== 'AUDIO')) return;
                if (target !== activeVideo) return;

                // Cold-load first-clip protection: if Douyin or a focus hiccup auto-pauses the visible
                // first clip within 12s of page load without any user tap, resume it cleanly once.
                var now = Date.now();
                var userTappedRecently = (now - lastUserTapMs) < 1200;
                if (target.tagName === 'VIDEO' && !document.hidden && !userTappedRecently
                    && (now - engineInitMs) < 12000 && firstClipAutoResumes < 2
                    && !target.ended && getVideoVisibilityScore(target) > 0
                    && (!isFinite(target.duration) || target.currentTime < Math.max(0.5, target.duration - 1.0))) {
                  if (autoResumeTimer) clearTimeout(autoResumeTimer);
                  autoResumeTimer = setTimeout(function() {
                    autoResumeTimer = null;
                    if (target === activeVideo && target.paused && !target.ended && !document.hidden
                        && (Date.now() - lastUserTapMs) >= 1200 && getVideoVisibilityScore(target) > 0) {
                      firstClipAutoResumes++;
                      logSync('first_clip_auto_resume', Math.round((target.currentTime || 0) * 1000), firstClipAutoResumes);
                      try {
                        var p = target.play();
                        if (p && p.catch) p.catch(function(){});
                      } catch(ex) {}
                    }
                  }, 260);
                  return;
                }

                if (pauseDebounce) clearTimeout(pauseDebounce);
                pauseDebounce = setTimeout(function() {
                  if (target === activeVideo && target.paused) {
                    stopFrameClockMonitor(target);
                    stopQualityMonitor();
                    notifySmoothState(false);
                    if (bridge && bridge.onMediaPause) bridge.onMediaPause();
                  }
                }, 380);
              }, true);

              document.addEventListener('ended', function(e) {
                if (e.target === activeVideo) {
                  stopFrameClockMonitor(activeVideo);
                  stopQualityMonitor();
                  notifySmoothState(false);
                }
              }, true);

              // Viewport IntersectionObserver: auto-play visible swipe clip & pause off-screen decoders
              var intObserver = new IntersectionObserver(function(entries) {
                for (var i = 0; i < entries.length; i++) {
                  var entry = entries[i];
                  var v = entry.target;
                  var isValid = (entry.isIntersecting && entry.intersectionRatio > 0.5);
                  if (isValid) {
                    if (activeVideo !== v && canTakeOverActiveVideo(v)) {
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
                      notifySmoothState(false);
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
                    if (!v.paused && v.readyState >= 2 && canTakeOverActiveVideo(v)) {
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
                  setSmoothClasses(false, false);
                } else {
                  ensureAttached();
                  if (activeVideo && !activeVideo.paused) {
                    setSmoothClasses(true, ultraSmoothActive);
                    armFrameClockMonitor(activeVideo);
                    startQualityMonitor();
                  }
                }
              });

              logSync('engine_armed', routeLatencyMs, 0);
              window.__permataMediaEngineV61 = { ver: ENGINE_VER, ensureAttached: ensureAttached };
            })();
            """;
        view.evaluateJavascript(js.replace("__PWC_VER__", MODULE_VER), null);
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