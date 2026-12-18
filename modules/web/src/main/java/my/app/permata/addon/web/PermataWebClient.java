package my.app.permata.addon.web;
// [PERMATA_VER] PWC-v6.31 | 2026-12-18 | Upgrade per-clip & steering Prev/Next resync to Full 3-Layer Audio Pipeline Flush: pre-swipe all-DOM pause+mute + native permata://audio/flush (AudioManager AUDIOFOCUS_GAIN_TRANSIENT) + 220-480ms PCM drain window so congested AudioTrack/AudioFlinger/AA buffers are completely discarded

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
    public static final String MODULE_VER = "PWC-v6.31";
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
        if (view instanceof PermataWebView pv) {
            if (pv.getStandbyBridge() != null) {
                pv.getStandbyBridge().onUrlUpdated(url);
            } else {
                WebBrowserFragment.onBrowserWebViewUrlChanged(pv, url);
            }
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
        if (view.getClass() == PermataWebView.class && isShortFormMediaUrl(url)) {
            final String startUrl = url;
            mainHandler.postDelayed(() -> {
                if (view.isAttachedToWindow()) injectWebMediaSyncAndSmoothness(view, startUrl);
            }, 300L);
            mainHandler.postDelayed(() -> {
                if (view.isAttachedToWindow()) injectWebMediaSyncAndSmoothness(view, startUrl);
            }, 950L);
        }
    }

    private static boolean isShortFormMediaUrl(@Nullable String url) {
        if (url == null) return false;
        String u = url.toLowerCase(java.util.Locale.US);
        return u.contains("douyin.com") || u.contains("iesdouyin.com")
                || u.contains("tiktok.com")
                || u.contains("instagram.com")
                || u.contains("facebook.com") || u.contains("fb.watch");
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

        StringBuilder jsBuilder = new StringBuilder(72_000);
        jsBuilder.append("""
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

              if (window.__permataMediaEngineV65) {
                window.__permataMediaEngineV65.ensureAttached();
                return;
              }

              var bridge = window.AndroidMediaBridge || null;
              var isCar = false;
              var routeLatencyMs = 80;
              try {
                if (bridge && bridge.isCarSession) isCar = !!bridge.isCarSession();
                if (bridge && bridge.getAudioRouteLatencyMs) routeLatencyMs = Number(bridge.getAudioRouteLatencyMs()) || 80;
              } catch(e) {}

              var hostLower = (location.hostname || '').toLowerCase();
              var isDouyinHost = /(^|\\.)(douyin\\.com|iesdouyin\\.com)$/.test(hostLower);
              var isTikTokHost = /(^|\\.)tiktok\\.com$/.test(hostLower);
              var isInstagramHost = /(^|\\.)instagram\\.com$/.test(hostLower);
              var isFacebookHost = /(^|\\.)(facebook\\.com|fb\\.watch|fb\\.com)$/.test(hostLower);
              var isAutoUnmuteHost = isDouyinHost || isTikTokHost || isInstagramHost || isFacebookHost;
              var useStaticCarTikTokCss = !!(isCar && isAutoUnmuteHost);

              // 1. GPU Compositor Fast-Path CSS:
              // - Keeps native swipe/snap transitions intact (zero stiff/heavy scroll feel)
              // - On Car Douyin, TikTok, Instagram & Facebook Reels, applies a static targeted stylesheet once
              //   (eliminates full-DOM universal * selector style recalcs on every swipe/play/pause).
              if (!document.getElementById('permata-video-smooth-css')) {
                var st = document.createElement('style');
                st.id = 'permata-video-smooth-css';
                if (useStaticCarTikTokCss) {
                  st.textContent =
                    'video.permata-active-gpu { transform: translate3d(0,0,0); -webkit-transform: translate3d(0,0,0); backface-visibility: hidden; -webkit-backface-visibility: hidden; isolation: isolate; }' +
                    'header, nav, aside, [role="dialog"] { backdrop-filter: none !important; -webkit-backdrop-filter: none !important; box-shadow: none !important; }' +
                    '[data-e2e="video-music"] *, [data-e2e="browse-music"] *, [class*="music-disc" i], [class*="MusicDisc" i], [class*="marquee" i], [role="progressbar"] { animation-play-state: paused !important; }';
                } else {
                  st.textContent =
                    'video.permata-active-gpu { transform: translate3d(0,0,0); -webkit-transform: translate3d(0,0,0); backface-visibility: hidden; -webkit-backface-visibility: hidden; isolation: isolate; }' +
                    'html.permata-video-playing * { scroll-behavior: auto !important; }' +
                    'html.permata-video-playing *:not(video) { backdrop-filter: none !important; -webkit-backdrop-filter: none !important; }' +
                    'html.permata-ultra-smooth *:not(video) { box-shadow: none !important; text-shadow: none !important; animation-play-state: paused !important; }';
                }
                (document.head || document.documentElement).appendChild(st);
              }

              var engineInitMs = Date.now();
              var lastUserTapMs = 0;
              var lastMuteBtnTapMs = 0;
              var isSyntheticUnmuteClick = false;
              var lastVolumeGuardMs = 0;
              var lastSiteUnmuteClickMs = 0;
              var unmuteSweepTimer1 = null;
              var unmuteSweepTimer2 = null;
              var reconcileTimer1 = null;
              var reconcileTimer2 = null;
              var reconcileTimer3 = null;
              var lastSwipeOrScrollMs = 0;
              var layerHidden = !!window.__permataLayerHidden;
              var nativeDocHiddenDesc = null;
              try {
                nativeDocHiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden')
                    || Object.getOwnPropertyDescriptor(document, 'hidden');
              } catch(e) {}
              function isNativeDocHidden() {
                try {
                  if (nativeDocHiddenDesc && nativeDocHiddenDesc.get) return !!nativeDocHiddenDesc.get.call(document);
                } catch(e) {}
                return !!document.hidden;
              }
              function isPageHidden() {
                return !!(layerHidden || isNativeDocHidden());
              }
              // Page Visibility Shield on short-form media hosts: keeps document.hidden=false &
              // document.visibilityState='visible' for site JS and blocks visibilitychange while
              // browserWebView sleeps behind Cockpit, preventing Facebook Comet / IG / Douyin auto-pause.
              if (isAutoUnmuteHost && !window.__permataVisShielded) {
                window.__permataVisShielded = true;
                try {
                  Object.defineProperty(document, 'hidden', {
                    configurable: true,
                    get: function() { return false; }
                  });
                  Object.defineProperty(document, 'visibilityState', {
                    configurable: true,
                    get: function() { return 'visible'; }
                  });
                  var blockVisEvent = function(ev) {
                    if (layerHidden || isBgSkipWindow()) {
                      try { ev.stopImmediatePropagation(); } catch(e) {}
                    }
                  };
                  document.addEventListener('visibilitychange', blockVisEvent, true);
                  document.addEventListener('webkitvisibilitychange', blockVisEvent, true);
                  window.addEventListener('visibilitychange', blockVisEvent, true);
                } catch(e) {}
              }
              var lastBgSkipMs = 0;
              var bgSkipBeforeVideo = null;
              var bgSkipBeforeSrc = '';
              var bgSkipBeforeHref = '';
              var bgSkipBeforeScroll = 0;
              var bgSkipBeforePaused = true;
              var bgSkipBeforeDuration = 0;
              var bgSkipBeforeContainer = null;
              var bgSkipBeforeCardKey = '';
              var bgSkipStep1Mode = '';
              var bgSkipScrollEl = null;
              var bgSkipWheelRetried = false;
              var bgSkipPauseResumes = 0;
              var bgSkipPauseResumeTimer = null;
              function isBgSkipWindow() {
                return isAutoUnmuteHost && (Date.now() - lastBgSkipMs) < 5500;
              }
              function isUserPausedRecently() {
                return !!(window.__permataUserPausedMs && (Date.now() - window.__permataUserPausedMs) < 15000);
              }
              function getDouyinActiveContainer() {
                if (!isDouyinHost) return null;
                try {
                  var containers = document.querySelectorAll('[data-e2e="feed-active-video"]');
                  if (!containers || !containers.length) return null;
                  var best = null;
                  var bestScore = -1;
                  for (var i = 0; i < containers.length; i++) {
                    var c = containers[i];
                    if (!c || !c.isConnected) continue;
                    var v = c.querySelector('video');
                    var m = v ? getVideoVisMetrics(v) : null;
                    var sc = (m && m.ratio > 0) ? m.ratio : 0;
                    var playB = (v && !v.paused) ? 0.5 : 0;
                    var tot = sc + playB;
                    if (tot > bestScore) { bestScore = tot; best = c; }
                  }
                  return best || containers[0];
                } catch(e) { return null; }
              }

              function getTikTokOrderedCards() {
                if (!isTikTokHost) return [];
                try {
                  var raw = document.querySelectorAll('article[data-e2e="recommend-list-item-container"], [data-e2e="recommend-list-item-container"], article[data-scroll-index], div[id^="column-item-video-container-"], #column-list-container > article, #column-list-container > div[data-scroll-index]');
                  if (!raw || !raw.length) return [];
                  var list = [];
                  for (var i = 0; i < raw.length; i++) {
                    var c = raw[i];
                    if (!c || !c.isConnected) continue;
                    var r = c.getBoundingClientRect();
                    if (r.width < 120 || r.height < 120) continue;
                    list.push({ el: c, top: r.top, rect: r });
                  }
                  // Keep only top-level feed cards (drop nested wrappers inside an outer <article>)
                  var topLevel = [];
                  for (var j = 0; j < list.length; j++) {
                    var nested = false;
                    for (var k = 0; k < list.length; k++) {
                      if (j !== k && list[k].el.contains(list[j].el)) { nested = true; break; }
                    }
                    if (!nested) topLevel.push(list[j]);
                  }
                  topLevel.sort(function(a, b) { return a.top - b.top; });
                  return topLevel;
                } catch(e) { return []; }
              }

              function getTikTokActiveCard() {
                if (!isTikTokHost) return null;
                try {
                  var cards = getTikTokOrderedCards();
                  if (!cards.length) return null;
                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var best = null;
                  var bestScore = -1;
                  for (var i = 0; i < cards.length; i++) {
                    var c = cards[i].el;
                    var r = cards[i].rect;
                    var visW = Math.max(0, Math.min(r.right, vw) - Math.max(r.left, 0));
                    var visH = Math.max(0, Math.min(r.bottom, vh) - Math.max(r.top, 0));
                    var ratio = (visW * visH) / Math.max(1, r.width * r.height);
                    if (ratio < 0.20) continue;
                    var cy = r.top + r.height * 0.5;
                    var dy = Math.abs(cy - vh * 0.5) / Math.max(1, vh * 0.5);
                    var v = c.querySelector('video, audio');
                    var playB = (v && !v.paused) ? 0.35 : 0;
                    var tot = ratio + Math.max(0, 0.5 - dy * 0.4) + playB;
                    if (tot > bestScore) { bestScore = tot; best = c; }
                  }
                  return best;
                } catch(e) { return null; }
              }

              function getTikTokCardKey(card) {
                if (!card) return '';
                try {
                  var idx = card.getAttribute('data-scroll-index') || card.id || '';
                  var a = card.querySelector('a[href*="/video/"], a[href*="/photo/"], a[href*="/live"]');
                  var href = a ? (a.getAttribute('href') || '') : '';
                  var v = card.querySelector('video, audio');
                  var src = v ? (v.currentSrc || v.src || '') : '';
                  var img = (!src && !href) ? card.querySelector('img[src]') : null;
                  var imgKey = img ? (img.getAttribute('src') || '').slice(0, 48) : '';
                  var txtKey = (!idx && !href && !src && !imgKey) ? (card.textContent || '').trim().slice(0, 40) : '';
                  return idx + '|' + href + '|' + src + '|' + imgKey + '|' + txtKey;
                } catch(e) { return ''; }
              }
              var lastTimeUpdateCheckMs = 0;
              var downX = 0;
              var downY = 0;
              var pointerMoved = false;
              var firstClipAutoResumes = 0;
              var autoResumeTimer = null;

              var activeVideo = null;
              var playDebounce = null;
              var pauseDebounce = null;
              var smoothOffDebounce = null;
              var scanTimer = null;
              var qualityTimer = null;
              var rateResetTimer = null;
              var offscreenCleanupTimer = null;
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
              var ultraSmoothActive = !!(isCar && isTikTokHost);
              var postGlitchCheckTimer = null;
              var clipAnchorTimer = null;
              var surfaceResumeTimer = null;
              var surfaceVerifyTimer = null;
              var surfaceKickUntilMs = 0;
              var lastSurfaceUnfreezeMs = 0;
              var lastQMediaTime = -1;
              var lastQRenderedFrames = -1;
              var waitingStartedMs = 0;
              var clipTelemetrySent = false;
              var clipStartWallMs = 0;
              var clipWasMutedOrPre = false;
              var clipFlushCount = 0;
              var fgReturnResyncPending = false;
              var lastRvfcWallMs = 0;
              var pageAudioClockAnchored = false;
              var mediaElIdSeq = 0;
              var lastActivatedMediaKey = '';
              var steeringChangeSeq = 0;
              var lastSteeringChangeMs = 0;
              var mediaChangeResyncTimer = null;
              var mediaChangeResyncTarget = null;
              var steeringResyncFallbackTimer = null;
              var postResyncPlayGuardTimer = null;
              var pendingFgReturnMediaResync = false;
              var internalResyncTarget = null;
              var internalResyncAllMedia = false;
              var internalResyncPauseUntilMs = 0;
              var lastNativeAudioFlushMs = 0;
              var lastNativeAudioFlushEndMs = 0;
              var steeringPrePausedVideo = null;
              var postResyncPlayGuardTimer2 = null;
              var lastHardResyncWallMs = 0;
              var clipPostResyncPending = false;
              var lastMeasuredSkewMs = 0;
              var lastMeasuredSkewWallMs = 0;
              var rvfcCoalesceTimer = null;
              var rvfcBurstLeft = 0;
              var prevRvfcPresMs = 0;
              var ewmaFrameIntMs = 0;
              var clipJitterSpikes = 0;
              var jitterCushionTimer = null;
              var jitterCushionTarget = null;
              var lastJitterCushionMs = 0;
              var cinemaFsArmed = false;
              var fbResizeBound = false;
              var fbResizeTimer = null;
              var isDispatchingFbResize = false;
              var fbReclaimLogged = false;
              var lastTopEdgeTapMs = 0;
              var fgSkipBeforeVideo = null;
              var fgSkipBeforeSrc = '';
              var fgSkipBeforeHref = '';
              var fgSkipBeforeScroll = 0;
              var fgSkipBeforeContainer = null;
              var fgSkipBeforeCardKey = '';
              var fgSkipScrollEl = null;

              function isMuteControlElement(el) {
                try {
                  var cur = el;
                  for (var d = 0; d < 5 && cur && cur.nodeType === 1; d++, cur = cur.parentElement) {
                    var lbl = ((cur.getAttribute('aria-label') || '') + ' ' +
                               (cur.getAttribute('data-e2e') || '') + ' ' +
                               (cur.getAttribute('title') || '')).toLowerCase();
                    if (/(mute|sound|audio|volume|静音|senyap)/i.test(lbl)) {
                      var r = cur.getBoundingClientRect();
                      if (r.width > 0 && r.height > 0 && r.width <= 180 && r.height <= 180) return true;
                    }
                  }
                } catch(e) {}
                return false;
              }

              function onPointerDownTrack(e) {
                if (isSyntheticUnmuteClick) return;
                lastUserTapMs = Date.now();
                pointerMoved = false;
                try {
                  var pt = (e.touches && e.touches[0]) ? e.touches[0] : e;
                  downX = pt.clientX || 0;
                  downY = pt.clientY || 0;
                } catch(ex) {}
              }
              function onPointerMoveTrack(e) {
                try {
                  var pt = (e.touches && e.touches[0]) ? e.touches[0] : e;
                  if (Math.abs((pt.clientX || 0) - downX) > 14 || Math.abs((pt.clientY || 0) - downY) > 14) {
                    pointerMoved = true;
                  }
                } catch(ex) {}
              }
              function onClickTrack(e) {
                if (isSyntheticUnmuteClick) return;
                var now = Date.now();
                lastUserTapMs = now;
                if (!pointerMoved && e && e.target && isMuteControlElement(e.target)) {
                  lastMuteBtnTapMs = now;
                }
                var anyCinemaFs = cinemaFsArmed || (isDouyinHost && !!document.getElementById('permata-douyin-fs'));
                if (!pointerMoved && anyCinemaFs && e && typeof e.clientY === 'number' && e.clientY <= 78) {
                  if ((now - lastTopEdgeTapMs) < 420) {
                    lastTopEdgeTapMs = 0;
                    ensureFrame();
                    try { if (window.__permataFrame) window.__permataFrame.src = 'permata://cinema/exit'; } catch(ex) {}
                  } else {
                    lastTopEdgeTapMs = now;
                  }
                }
              }
              document.addEventListener('pointerdown', onPointerDownTrack, true);
              document.addEventListener('touchstart', onPointerDownTrack, true);
              document.addEventListener('pointermove', onPointerMoveTrack, true);
              document.addEventListener('touchmove', onPointerMoveTrack, true);
              document.addEventListener('click', onClickTrack, true);

              // Native HTMLMediaElement muted/volume accessors + anti-remute hook for TikTok / IG Reels / FB Reels / Douyin
              var nativeMutedDesc = null;
              var nativeVolumeDesc = null;
              try {
                nativeMutedDesc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'muted');
                nativeVolumeDesc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'volume');
              } catch(e) {}

              function setNativeMuted(m, val) {
                if (!m) return;
                try {
                  if (nativeMutedDesc && nativeMutedDesc.set) nativeMutedDesc.set.call(m, !!val);
                  else m.muted = !!val;
                } catch(e) {}
              }

              function setNativeVolume(m, val) {
                if (!m) return;
                try {
                  if (nativeVolumeDesc && nativeVolumeDesc.set) nativeVolumeDesc.set.call(m, val);
                  else m.volume = val;
                } catch(e) {}
              }

              function muteVideoInternally(m) {
                if (!m) return;
                m.__permataAllowMute = true;
                try { setNativeMuted(m, true); } finally { m.__permataAllowMute = false; }
              }

              function isViewportCollapsed(rootBounds) {
                if (isPageHidden()) return true;
                var vw = window.innerWidth || document.documentElement.clientWidth || 0;
                var vh = window.innerHeight || document.documentElement.clientHeight || 0;
                if (vw < 50 || vh < 50) return true;
                if (rootBounds && (rootBounds.width < 50 || rootBounds.height < 50)) return true;
                return false;
              }

              function forceUnmuteVideo(v) {
                if (!v || v.tagName !== 'VIDEO' || v.__permataUserMuted) return;
                if (isPageHidden() && !isBgSkipWindow() && v !== activeVideo) return;
                try {
                  if (v.hasAttribute('muted')) v.removeAttribute('muted');
                  if (v.defaultMuted) v.defaultMuted = false;
                  if (v.muted) setNativeMuted(v, false);
                  if (v.volume < 0.99) setNativeVolume(v, 1.0);
                } catch(e) {}
              }

              if (isAutoUnmuteHost && !window.__permataUnmuteProtoHooked) {
                window.__permataUnmuteProtoHooked = true;
                try {
                  if (nativeMutedDesc && nativeMutedDesc.configurable && nativeMutedDesc.get && nativeMutedDesc.set) {
                    Object.defineProperty(HTMLMediaElement.prototype, 'muted', {
                      configurable: true,
                      enumerable: nativeMutedDesc.enumerable,
                      get: function() { return nativeMutedDesc.get.call(this); },
                      set: function(val) {
                        var wantMute = !!val;
                        if (wantMute && !this.__permataAllowMute && this.tagName === 'VIDEO' && (!isPageHidden() || isBgSkipWindow()) && !this.__permataUserMuted) {
                          var isFg = (this === activeVideo) || (getVideoVisibilityScore(this) > 0);
                          if (isFg) {
                            if ((Date.now() - lastMuteBtnTapMs) < 700) {
                              this.__permataUserMuted = true;
                              nativeMutedDesc.set.call(this, true);
                              return;
                            }
                            nativeMutedDesc.set.call(this, false);
                            try { if (nativeVolumeDesc && nativeVolumeDesc.get && nativeVolumeDesc.get.call(this) < 0.05) setNativeVolume(this, 1.0); } catch(e) {}
                            return;
                          }
                        } else if (!wantMute) {
                          this.__permataUserMuted = false;
                        }
                        nativeMutedDesc.set.call(this, wantMute);
                      }
                    });
                  }
                  if (nativeVolumeDesc && nativeVolumeDesc.configurable && nativeVolumeDesc.get && nativeVolumeDesc.set) {
                    Object.defineProperty(HTMLMediaElement.prototype, 'volume', {
                      configurable: true,
                      enumerable: nativeVolumeDesc.enumerable,
                      get: function() { return nativeVolumeDesc.get.call(this); },
                      set: function(val) {
                        var num = Number(val);
                        if (isFinite(num) && num < 0.05 && !this.__permataAllowMute && this.tagName === 'VIDEO' && (!isPageHidden() || isBgSkipWindow()) && !this.__permataUserMuted) {
                          var isFg = (this === activeVideo) || (getVideoVisibilityScore(this) > 0);
                          if (isFg && (Date.now() - lastMuteBtnTapMs) >= 700) {
                            nativeVolumeDesc.set.call(this, 1.0);
                            return;
                          }
                        }
                        nativeVolumeDesc.set.call(this, val);
                      }
                    });
                  }
                  var nativePlayFn = HTMLMediaElement.prototype.play;
                  if (typeof nativePlayFn === 'function') {
                    HTMLMediaElement.prototype.play = function() {
                      try {
                        if (this && this.tagName === 'VIDEO' && !this.__permataUserMuted
                            && (!isPageHidden() || isBgSkipWindow())) {
                          var isFgPlay = (this === activeVideo) || isBgSkipWindow() || (getVideoVisibilityScore(this) > 0);
                          if (isFgPlay) {
                            if (this.hasAttribute('muted')) this.removeAttribute('muted');
                            if (this.defaultMuted) this.defaultMuted = false;
                            if (nativeMutedDesc && nativeMutedDesc.get && nativeMutedDesc.get.call(this)) {
                              setNativeMuted(this, false);
                            }
                            if (nativeVolumeDesc && nativeVolumeDesc.get && nativeVolumeDesc.get.call(this) < 0.99) {
                              setNativeVolume(this, 1.0);
                            }
                            try { if ('preservesPitch' in this) this.preservesPitch = true; } catch(pe) {}
                          }
                        }
                      } catch(e) {}
                      return nativePlayFn.apply(this, arguments);
                    };
                  }
                } catch(e) {}
              }

              function isElementOnScreen(el) {
                try {
                  if (!el || !el.isConnected) return false;
                  var cs = window.getComputedStyle(el);
                  if (!cs || cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) < 0.05) return false;
                  var r = el.getBoundingClientRect();
                  if (r.width < 8 || r.height < 8) return false;
                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  return (r.right > 0 && r.left < vw && r.bottom > 0 && r.top < vh);
                } catch(e) { return false; }
              }

              function syncSiteUnmuteUi(v) {
                if (!(isTikTokHost || isInstagramHost || isFacebookHost)) return;
                if (!v || v.tagName !== 'VIDEO' || (isPageHidden() && !isBgSkipWindow()) || v.__permataUserMuted) return;
                if (getVideoVisibilityScore(v) <= 0) return;
                var now = Date.now();
                if ((now - lastSiteUnmuteClickMs) < 1200) return;
                var srcKey = (v.currentSrc || v.src || '') + '|' + Math.round(v.duration || 0);
                if (v.__permataUiUnmuteKey === srcKey && (v.__permataUiUnmuteTries || 0) >= 2) return;

                var rootScope = document;
                try {
                  var card = v.closest('article, [data-e2e="recommend-list-item-container"], [role="presentation"], [data-visualcompletion="ignore-dynamic"]');
                  if (card && card.isConnected) rootScope = card;
                } catch(e) {}

                var btn = null;
                var stillMuted = !!v.muted || v.volume < 0.05;

                // Fast-path: when audio is already unmuted, avoid full-DOM getComputedStyle/getBoundingClientRect
                // scans on TikTok & Instagram (only check explicit TikTok video-unmute overlay if present).
                if (!stillMuted) {
                  if (isTikTokHost) {
                    var ttOverlay = rootScope.querySelector('[data-e2e="video-unmute"]');
                    if (ttOverlay && isElementOnScreen(ttOverlay)) btn = ttOverlay;
                  }
                  if (!btn) return;
                }

                // 1. Strict unambiguous unmute-only labels/overlays (never matches an already-unmuted "Mute" button)
                var explicitCandidates = btn ? [] : rootScope.querySelectorAll(
                  '[data-e2e="video-unmute"], button[aria-label], [role="button"][aria-label], button[title], [role="button"][title]'
                );
                for (var i = 0; i < explicitCandidates.length; i++) {
                  var el = explicitCandidates[i];
                  if (!isElementOnScreen(el)) continue;
                  var e2e = (el.getAttribute('data-e2e') || '').toLowerCase();
                  if (e2e === 'video-unmute') { btn = el; break; }
                  var lbl = ((el.getAttribute('aria-label') || '') + ' ' + (el.getAttribute('title') || '')).trim();
                  if (/(audio is muted|video is muted|tap to unmute|click to unmute|turn on sound|unmute|sound off|取消静音|点击取消静音|开启声音|nyahsenyap)/i.test(lbl)) {
                    btn = el;
                    break;
                  }
                }

                // 2. Visible text-only unmute banners (e.g. TikTok/FB "Unmute" / "Tap to unmute")
                if (!btn) {
                  var txtEls = rootScope.querySelectorAll('button, [role="button"]');
                  for (var j = 0; j < txtEls.length; j++) {
                    var te = txtEls[j];
                    if (te.childElementCount > 2 || !isElementOnScreen(te)) continue;
                    var txt = (te.textContent || '').trim();
                    if (/^(unmute|tap to unmute|click to unmute|turn on sound|取消静音|点击取消静音|nyahsenyap)$/i.test(txt)) {
                      btn = te;
                      break;
                    }
                  }
                }

                // 3. Ambiguous sound toggle buttons: ONLY click if the video is STILL muted/silent
                if (!btn && stillMuted) {
                  var toggleSel = isTikTokHost
                    ? '[data-e2e="video-sound"], [data-e2e="browse-sound"], button[aria-label*="Volume" i]'
                    : (isInstagramHost
                        ? 'button[aria-label*="Toggle audio" i], [role="button"][aria-label*="Toggle audio" i]'
                        : '[aria-label*="Mute" i], [role="button"][aria-label*="Audio" i]');
                  var tBtns = rootScope.querySelectorAll(toggleSel);
                  for (var k = 0; k < tBtns.length; k++) {
                    if (isElementOnScreen(tBtns[k])) { btn = tBtns[k]; break; }
                  }
                }

                if (btn) {
                  lastSiteUnmuteClickMs = now;
                  if (v.__permataUiUnmuteKey !== srcKey) {
                    v.__permataUiUnmuteKey = srcKey;
                    v.__permataUiUnmuteTries = 1;
                  } else {
                    v.__permataUiUnmuteTries = (v.__permataUiUnmuteTries || 0) + 1;
                  }
                  isSyntheticUnmuteClick = true;
                  try { btn.click(); } catch(e) {} finally { isSyntheticUnmuteClick = false; }
                  forceUnmuteVideo(v);
                  logSync('site_unmute_click', 0, 0);
                }
              }

              function scheduleUnmuteSweeps(v) {
                if (!isAutoUnmuteHost || !v || v.tagName !== 'VIDEO') return;
                if (unmuteSweepTimer1) { clearTimeout(unmuteSweepTimer1); unmuteSweepTimer1 = null; }
                if (unmuteSweepTimer2) { clearTimeout(unmuteSweepTimer2); unmuteSweepTimer2 = null; }
                if (pageAudioClockAnchored && !v.muted && v.volume >= 0.05) return;
                unmuteSweepTimer1 = setTimeout(function() {
                  unmuteSweepTimer1 = null;
                  if (v === activeVideo && !v.paused && (!isPageHidden() || isBgSkipWindow()) && !v.__permataUserMuted) {
                    forceUnmuteVideo(v);
                    syncSiteUnmuteUi(v);
                  }
                }, 150);
                unmuteSweepTimer2 = setTimeout(function() {
                  unmuteSweepTimer2 = null;
                  if (v === activeVideo && !v.paused && (!isPageHidden() || isBgSkipWindow()) && !v.__permataUserMuted) {
                    forceUnmuteVideo(v);
                    syncSiteUnmuteUi(v);
                  }
                }, 480);
              }

              function getVideoVisMetrics(v) {
                try {
                  if (!v || !v.isConnected) return { score: 0, ratio: 0 };
                  var cs = window.getComputedStyle(v);
                  if (!cs || cs.display === 'none' || cs.visibility === 'hidden') {
                    return { score: 0, ratio: 0 };
                  }
                  var op = parseFloat(cs.opacity);
                  // Allow a playing video that is mid fade-in (opacity transition) on auto-unmute feeds
                  if (!isNaN(op) && op < 0.05 && !(isAutoUnmuteHost && !v.paused && v.readyState >= 2)) {
                    return { score: 0, ratio: 0 };
                  }
                  var rect = v.getBoundingClientRect();
                  if (rect.width < 100 || rect.height < 72) return { score: 0, ratio: 0 };
                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var visW = Math.max(0, Math.min(rect.right, vw) - Math.max(rect.left, 0));
                  var visH = Math.max(0, Math.min(rect.bottom, vh) - Math.max(rect.top, 0));
                  var area = rect.width * rect.height;
                  var visRatio = (visW * visH) / area;
                  if (visRatio < 0.42) return { score: 0, ratio: visRatio };
                  var cx = rect.left + rect.width * 0.5;
                  var cy = rect.top + rect.height * 0.5;
                  var dx = Math.abs(cx - vw * 0.5) / Math.max(1, vw * 0.5);
                  var dy = Math.abs(cy - vh * 0.5) / Math.max(1, vh * 0.5);
                  var centerBonus = Math.max(0.2, 1.0 - (dx + dy) * 0.35);
                  return { score: visRatio * Math.min(area, vw * vh) * centerBonus, ratio: visRatio };
                } catch(e) { return { score: 0, ratio: 0 }; }
              }

              function getVideoVisibilityScore(v) {
                return getVideoVisMetrics(v).score;
              }

              // Zero-Reflow steady-state visibility check: reuses IntersectionObserver state once a clip
              // settles (>=1.2s after swipe/scroll) so steady playback triggers 0 synchronous layout reflows.
              function isActiveVideoVisibleZeroReflow(v) {
                if (!v || !v.isConnected || isViewportCollapsed(null)) return false;
                if (v.__permataObserved && typeof v.__permataIoVisible === 'boolean'
                    && (Date.now() - lastSwipeOrScrollMs) >= 1200) {
                  return v.__permataIoVisible;
                }
                return getVideoVisibilityScore(v) > 0;
              }

              function canTakeOverActiveVideo(candidate) {
                // Allow already-active video to loop/continue smoothly while WebView is hidden in background
                if (candidate === activeVideo && isViewportCollapsed(null)) return true;
                if (isBgSkipWindow() && candidate && !candidate.paused) return true;
                // Background auto-advance (e.g. Douyin / Reels chaining to the next clip after the 5.5s
                // skip window expires while Cockpit Homepage is visible): accept a newly playing active slide
                // or any playing video once the previous activeVideo has ended/paused/disconnected.
                if (isPageHidden() && candidate && !candidate.paused) {
                  if (!activeVideo || !activeVideo.isConnected || activeVideo.paused || activeVideo.ended) {
                    return true;
                  }
                  if (isDouyinHost) {
                    var dyC = getDouyinActiveContainer();
                    var dyV = dyC ? dyC.querySelector('video') : null;
                    if (dyV && candidate === dyV) return true;
                  }
                }
                var cand = getVideoVisMetrics(candidate);
                if (cand.score <= 0) return false;
                if (!activeVideo || activeVideo === candidate || !activeVideo.isConnected) return true;
                var cur = getVideoVisMetrics(activeVideo);
                if (cur.score <= 0) return true;
                // Only block a muted secondary/ambient video when the current foreground video is
                // still firmly anchored onscreen (>=65% visible) and still dominates the viewport.
                if (!activeVideo.paused && candidate.muted && !activeVideo.muted && cur.ratio >= 0.65 && cand.score < cur.score * 1.12) {
                  return false;
                }
                return cand.score >= cur.score * 0.9;
              }

              function setSmoothClasses(playing, ultra) {
                if (useStaticCarTikTokCss) return;
                var root = document.documentElement;
                if (!root) return;
                if (playing) root.classList.add('permata-video-playing');
                else root.classList.remove('permata-video-playing');
                if (ultra) root.classList.add('permata-ultra-smooth');
                else root.classList.remove('permata-ultra-smooth');
              }

              function notifySmoothState(playing) {
                if (smoothOffDebounce) { clearTimeout(smoothOffDebounce); smoothOffDebounce = null; }
                if (playing && !isPageHidden()) {
                  if (isCar && isTikTokHost) ultraSmoothActive = true;
                  setSmoothClasses(true, ultraSmoothActive);
                  try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(true); } catch(e) {}
                } else if (!playing) {
                  smoothOffDebounce = setTimeout(function() {
                    smoothOffDebounce = null;
                    if (!activeVideo || activeVideo.paused || isPageHidden()) {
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

              function runOffscreenVideoCleanup(keepMedia, strictSingle) {
                var inBgSkip = !strictSingle && isBgSkipWindow();
                var dyActiveContainer = inBgSkip ? getDouyinActiveContainer() : null;
                var dyActiveVid = dyActiveContainer ? dyActiveContainer.querySelector('video') : null;
                var ttActiveCard = (inBgSkip && isTikTokHost) ? getTikTokActiveCard() : null;
                var ttActiveVid = ttActiveCard ? ttActiveCard.querySelector('video, audio') : null;
                var all = document.querySelectorAll('video, audio');
                for (var i = 0; i < all.length; i++) {
                  var m = all[i];
                  if (m === keepMedia) {
                    try {
                      if (m.tagName === 'VIDEO' && !isPageHidden()) {
                        m.classList.add('permata-active-gpu');
                      }
                    } catch(e) {}
                  } else {
                    try {
                      if (m.tagName === 'VIDEO') {
                        if (m.classList.contains('permata-active-gpu')) {
                          m.classList.remove('permata-active-gpu');
                        }
                        // During non-strict background skip transition, never pause an incoming active slide video
                        if (inBgSkip && ((dyActiveVid && m === dyActiveVid)
                            || (ttActiveVid && m === ttActiveVid)
                            || (keepMedia === bgSkipBeforeVideo && m !== bgSkipBeforeVideo && !m.paused))) {
                          continue;
                        }
                        // Pause and internally mute off-screen, audible, or (in strict/hidden mode) ALL competing videos
                        var visScore = strictSingle ? 0 : getVideoVisibilityScore(m);
                        if (strictSingle || isPageHidden() || visScore <= 0 || !m.muted) {
                          if (!m.paused) m.pause();
                          if (!m.muted) muteVideoInternally(m);
                        }
                        if (isCar && visScore <= 0 && m.preload !== 'none') {
                          var mSrc = m.currentSrc || m.src || '';
                          var isBlobMse = mSrc.indexOf('blob:') === 0;
                          var farOffscreen = true;
                          if (isTikTokHost || isBlobMse) {
                            try {
                              var mr = m.getBoundingClientRect();
                              var mvh = window.innerHeight || 800;
                              farOffscreen = (mr.bottom < -mvh * 1.4 || mr.top > mvh * 2.4);
                            } catch(e) { farOffscreen = false; }
                          }
                          if (!isBlobMse && farOffscreen) {
                            m.preload = 'none';
                          }
                        }
                      } else if (!m.paused) {
                        m.pause();
                      }
                    } catch(e) {}
                  }
                }
              }

              function enforceSingleProducer(keepMedia, strictSingle) {
                if (!strictSingle && !isPageHidden() && keepMedia && keepMedia.tagName === 'VIDEO' && getVideoVisibilityScore(keepMedia) <= 0) {
                  return;
                }
                if (keepMedia && keepMedia.tagName === 'VIDEO' && !isPageHidden()) {
                  try { keepMedia.classList.add('permata-active-gpu'); } catch(e) {}
                }
                if (!strictSingle && useStaticCarTikTokCss && !isBgSkipWindow() && (Date.now() - lastSwipeOrScrollMs) < 300) {
                  if (offscreenCleanupTimer) clearTimeout(offscreenCleanupTimer);
                  offscreenCleanupTimer = setTimeout(function() {
                    offscreenCleanupTimer = null;
                    if (!isPageHidden()) runOffscreenVideoCleanup(activeVideo || keepMedia, false);
                  }, 220);
                  return;
                }
                if (offscreenCleanupTimer) { clearTimeout(offscreenCleanupTimer); offscreenCleanupTimer = null; }
                runOffscreenVideoCleanup(keepMedia, !!strictSingle);
              }

              function isLiveStream(v) {
                try {
                  return (!isFinite(v.duration) || v.duration === Infinity);
                } catch(e) { return false; }
              }

              function getBufferedAheadSec(v) {
                try {
                  if (!v || !v.buffered || v.buffered.length === 0) return 0;
                  var ct = v.currentTime || 0;
                  for (var i = 0; i < v.buffered.length; i++) {
                    if (v.buffered.start(i) <= ct + 0.15 && v.buffered.end(i) >= ct) {
                      return Math.max(0, v.buffered.end(i) - ct);
                    }
                  }
                } catch(e) {}
                return 0;
              }

              function hasBufferedAhead(v, minSec) {
                return getBufferedAheadSec(v) >= minSec;
              }

              function cancelJitterBufferCushion() {
                if (jitterCushionTimer) {
                  clearTimeout(jitterCushionTimer);
                  jitterCushionTimer = null;
                }
                jitterCushionTarget = null;
              }

              // Option 2: Pre-Play & Mid-Stall Jitter-Buffer Cushion (Stream Pre-Processor)
              // Zero delay on preloaded clips (>=0.55s buffered or HAVE_ENOUGH_DATA). On weak 4G/5G
              // startup or mid-clip starvation, silently holds up to 320-350ms to build a ~0.80s buffer
              // runway before presenting frames, converting choppy 2-frame stutter loops into clean playback.
              function applyJitterBufferCushion(v, mode) {
                if (!isAutoUnmuteHost || !v || v.tagName !== 'VIDEO' || !v.isConnected
                    || isLiveStream(v) || isPageHidden() || isUserPausedRecently()) return false;
                if (v !== activeVideo || v.ended || v.__permataUserMuted) return false;
                var now = Date.now();
                if ((now - lastUserTapMs) < 900) return false;
                if (jitterCushionTimer && jitterCushionTarget === v) return false;
                if (isFinite(v.duration) && v.duration > 0 && v.duration <= 2.2) return false;

                var isStallMode = (mode === 'stall');
                var bufSec = getBufferedAheadSec(v);
                var minTriggerSec = isStallMode ? 0.35 : 0.55;
                var targetBufSec = isStallMode ? 0.85 : 0.80;
                var maxHoldMs = isStallMode ? 350 : 320;

                // Fast-path zero delay: clip already has healthy buffer runway
                if (!isStallMode && (bufSec >= minTriggerSec || (v.readyState >= 4 && bufSec >= 0.40))) {
                  return false;
                }
                if (isStallMode && bufSec >= minTriggerSec) return false;
                if (isStallMode && (now - lastJitterCushionMs) < 4000) return false;

                var cushionKey = getMediaSyncKey(v) + '#s' + steeringChangeSeq;
                if (!isStallMode) {
                  if (v.__permataStartCushionKey === cushionKey) return false;
                  if ((v.currentTime || 0) > 1.2) return false;
                  v.__permataStartCushionKey = cushionKey;
                }

                cancelJitterBufferCushion();
                lastJitterCushionMs = now;
                jitterCushionTarget = v;
                var startedMs = now;
                var expectedSteerSeq = steeringChangeSeq;

                // Engage Silent Internal Pause Shield so site UI & CROWN_WEB never see the cushion hold
                surfaceKickUntilMs = Math.max(surfaceKickUntilMs, now + maxHoldMs + 500);
                internalResyncTarget = v;
                internalResyncPauseUntilMs = Math.max(internalResyncPauseUntilMs, now + maxHoldMs + 180);
                try { if (!v.paused) v.pause(); } catch(e) {}

                var pollCushion = function() {
                  jitterCushionTimer = null;
                  if (!v || !v.isConnected || v !== activeVideo || steeringChangeSeq !== expectedSteerSeq
                      || isPageHidden() || isUserPausedRecently()) {
                    jitterCushionTarget = null;
                    return;
                  }
                  var elapsed = Date.now() - startedMs;
                  var curBuf = getBufferedAheadSec(v);
                  var done = (curBuf >= targetBufSec)
                      || (v.readyState >= 4 && curBuf >= 0.55 && elapsed >= 90)
                      || (elapsed >= maxHoldMs);
                  if (!done) {
                    jitterCushionTimer = setTimeout(pollCushion, 45);
                    return;
                  }
                  jitterCushionTarget = null;
                  try {
                    if (!v.__permataUserMuted) forceUnmuteVideo(v);
                    var pr = v.play();
                    if (pr && pr.catch) pr.catch(function(){});
                    armFrameClockMonitor(v);
                  } catch(e) {}
                  if (elapsed >= 40) {
                    logSync('jitter_cushion_' + mode + '_' + Math.round(elapsed) + 'ms', Math.round(curBuf * 1000), 0);
                  }
                  // Post-cushion resume safeguard
                  setTimeout(function() {
                    if (v === activeVideo && v.isConnected && v.paused && !v.ended
                        && !isPageHidden() && !isUserPausedRecently() && (Date.now() - lastUserTapMs) >= 1000) {
                      try {
                        if (!v.__permataUserMuted) forceUnmuteVideo(v);
                        var pr2 = v.play();
                        if (pr2 && pr2.catch) pr2.catch(function(){});
                      } catch(e2) {}
                    }
                  }, 220);
                };
                jitterCushionTimer = setTimeout(pollCushion, 45);
                return true;
              }

            """);
        jsBuilder.append("""
              function applyElasticRateSync(v, relSkewMs) {
                if (!v || v.paused || isViewportCollapsed(null) || Math.abs(v.playbackRate - 1.0) > 0.04) return;
                if (rateResetTimer) clearTimeout(rateResetTimer);
                var rate = (relSkewMs > 0) ? 0.985 : 1.015;
                var holdMs = Math.max(300, Math.min(600, Math.abs(relSkewMs) * 3));
                try {
                  if ('preservesPitch' in v) v.preservesPitch = true;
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

              function pauseAndMuteAllDomMedia() {
                try {
                  var allM = document.querySelectorAll('video, audio');
                  for (var i = 0; i < allM.length; i++) {
                    var m = allM[i];
                    try { if (!m.paused) m.pause(); } catch(e1) {}
                    try { if (!m.muted) muteVideoInternally(m); } catch(e2) {}
                  }
                } catch(e) {}
              }

              function triggerNativeAudioPipelineFlush(holdMs, reason) {
                var now = Date.now();
                var clamped = Math.max(160, Math.min(480, Math.round(holdMs || 240)));
                lastNativeAudioFlushMs = now;
                lastNativeAudioFlushEndMs = now + clamped;
                ensureFrame();
                try {
                  if (window.__permataFrame) {
                    var cleanR = String(reason || 'resync').replace(/[^a-zA-Z0-9_-]/g, '_');
                    window.__permataFrame.src = 'permata://audio/flush?ms=' + clamped + '&reason=' + cleanR + '&t=' + now;
                  }
                } catch(e) {}
              }

              function performHardAvReanchor(v, reason, skewMs) {
                if (!v || !v.isConnected || v.paused || isViewportCollapsed(null)) return;
                var nowKick = Date.now();
                var ctNow = Math.max(0, v.currentTime || 0);
                var ctMs = Math.round(ctNow * 1000);
                var isMediaChangeResync = (reason.indexOf('media_change_') === 0 || reason.indexOf('cold_anchor_') === 0);
                var recentPreFlush = (lastNativeAudioFlushMs > 0 && (nowKick - lastNativeAudioFlushMs) < 1400);
                var needNativeFlush = !recentPreFlush;
                var nativeHoldMs = isCar ? 320 : 200;
                var drainMs;
                if (needNativeFlush) {
                  drainMs = isCar ? 460 : 300;
                } else {
                  var remNative = Math.max(0, lastNativeAudioFlushEndMs - nowKick);
                  drainMs = Math.max(isCar ? 220 : 120, remNative + 110);
                }

                surfaceKickUntilMs = nowKick + drainMs + 750;
                internalResyncTarget = v;
                internalResyncAllMedia = true;
                internalResyncPauseUntilMs = nowKick + drainMs + 280;
                var logSkewMs = isMediaChangeResync
                    ? ((nowKick - lastMeasuredSkewWallMs) < 2500 ? lastMeasuredSkewMs : 0)
                    : skewMs;
                var flushTag = needNativeFlush ? ('_fullflush' + drainMs) : ('_drain' + drainMs);
                var logAction = isMediaChangeResync
                    ? (reason + '_hard_sync_at' + ctMs + 'ms' + flushTag)
                    : (reason + '_hard_sync' + flushTag);
                var targetT = (ctNow >= 0 && hasBufferedAhead(v, 0.15) && (isMediaChangeResync || skewMs > 0)) ? (ctNow + 0.01) : ctNow;
                baseSkewMs = null;
                baseSkewSamples = 0;
                baseSkewAccum = 0;
                skewStreak = 0;
                cancelJitterBufferCushion();
                lastHardResyncWallMs = nowKick + drainMs;
                clipStartWallMs = nowKick + drainMs;
                clipTelemetrySent = false;
                clipPostResyncPending = true;
                prevRvfcPresMs = 0;
                ewmaFrameIntMs = 0;
                clipJitterSpikes = 0;
                logSync(logAction, logSkewMs, 0);

                // Drop ALL Chromium active audio streams to 0 and flush OS/AudioFlinger/AA Media Audio sink
                pauseAndMuteAllDomMedia();
                if (needNativeFlush) {
                  triggerNativeAudioPipelineFlush(nativeHoldMs, reason);
                }
                var mySteerSeq = steeringChangeSeq;
                setTimeout(function() {
                  internalResyncAllMedia = false;
                  if (steeringChangeSeq !== mySteerSeq) return;
                  if (!v || !v.isConnected || v !== activeVideo || isPageHidden() || isUserPausedRecently()) return;
                  try {
                    if (!isLiveStream(v) && (!isFinite(v.duration) || targetT < Math.max(0.2, v.duration - 0.3))) {
                      v.currentTime = targetT;
                    }
                    if (!v.__permataUserMuted) forceUnmuteVideo(v);
                    var pr = v.play();
                    if (pr && pr.catch) pr.catch(function(){});
                    armFrameClockMonitor(v);
                  } catch(e) {}
                  if (postResyncPlayGuardTimer) { clearTimeout(postResyncPlayGuardTimer); postResyncPlayGuardTimer = null; }
                  if (postResyncPlayGuardTimer2) { clearTimeout(postResyncPlayGuardTimer2); postResyncPlayGuardTimer2 = null; }
                  var verifyResumed = function() {
                    if (steeringChangeSeq !== mySteerSeq) return;
                    if (v === activeVideo && v.isConnected && !v.ended
                        && !isPageHidden() && !isUserPausedRecently() && (Date.now() - lastUserTapMs) >= 1000) {
                      if (!v.__permataUserMuted && (v.muted || v.volume < 0.05)) {
                        forceUnmuteVideo(v);
                      }
                      if (v.paused) {
                        try {
                          if (!v.__permataUserMuted) forceUnmuteVideo(v);
                          var pr2 = v.play();
                          if (pr2 && pr2.catch) pr2.catch(function(){});
                        } catch(e2) {}
                      }
                    }
                  };
                  postResyncPlayGuardTimer = setTimeout(function() {
                    postResyncPlayGuardTimer = null;
                    verifyResumed();
                  }, 220);
                  postResyncPlayGuardTimer2 = setTimeout(function() {
                    postResyncPlayGuardTimer2 = null;
                    verifyResumed();
                  }, 650);
                }, drainMs);
              }

              function applyPipelineFlushSync(v, reason, skewMs) {
                var now = Date.now();
                var isUrgent = (reason === 'av_catastrophic' || reason === 'frozen_frame' || reason === 'fg_return_sync');
                var minCooldownMs = isUrgent ? 4000 : 6000;
                if (!v || v.paused || v.readyState < 3 || isViewportCollapsed(null)
                    || getVideoVisibilityScore(v) <= 0 || (now - lastMacroSyncMs) < minCooldownMs) return;
                if (!isUrgent && clipFlushCount >= 2) return;
                lastMacroSyncMs = now;
                clipFlushCount++;
                fgReturnResyncPending = false;
                try {
                  if (rateResetTimer) { clearTimeout(rateResetTimer); rateResetTimer = null; }
                  if (offscreenCleanupTimer) { clearTimeout(offscreenCleanupTimer); offscreenCleanupTimer = null; }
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
                  if (hasBufferedAhead(v, 0.15) || v.currentTime > 0.25) {
                    // Tier 3: Catastrophic desync (>=420ms) or frozen frame -> 1-tick hard AudioTrack+MediaCodec flush
                    if (isUrgent && (Math.abs(skewMs) >= 420 || reason === 'frozen_frame')) {
                      performHardAvReanchor(v, reason, skewMs);
                      return;
                    }
                    // Tier 2: Clean seek re-anchor at exact currentTime
                    var ctNow = Math.max(0, v.currentTime || 0);
                    var targetT = (skewMs > 0 && hasBufferedAhead(v, 0.15)) ? (ctNow + 0.01) : ctNow;
                    v.currentTime = targetT;
                    baseSkewMs = null;
                    baseSkewSamples = 0;
                    baseSkewAccum = 0;
                    skewStreak = 0;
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
                waitingStartedMs = 0;
                lastDroppedCount = 0;
                lastTotalCount = 0;
                lastQMediaTime = -1;
                lastQRenderedFrames = -1;
                clipTelemetrySent = false;
                clipPostResyncPending = false;
                clipStartWallMs = Date.now();
                clipFlushCount = 0;
                fgReturnResyncPending = false;
                lastRvfcWallMs = 0;
                lastMeasuredSkewMs = 0;
                lastMeasuredSkewWallMs = 0;
                prevRvfcPresMs = 0;
                ewmaFrameIntMs = 0;
                clipJitterSpikes = 0;
                rvfcBurstLeft = 0;
                if (jitterCushionTimer && (!v || jitterCushionTarget !== v)) {
                  cancelJitterBufferCushion();
                }
                if (clipAnchorTimer) { clearTimeout(clipAnchorTimer); clipAnchorTimer = null; }
                if (mediaChangeResyncTimer && (!v || mediaChangeResyncTarget !== v)) {
                  clearTimeout(mediaChangeResyncTimer);
                  mediaChangeResyncTimer = null;
                  mediaChangeResyncTarget = null;
                }
                if (postResyncPlayGuardTimer && (!v || internalResyncTarget !== v)) {
                  clearTimeout(postResyncPlayGuardTimer);
                  postResyncPlayGuardTimer = null;
                }
                if (postResyncPlayGuardTimer2 && (!v || internalResyncTarget !== v)) {
                  clearTimeout(postResyncPlayGuardTimer2);
                  postResyncPlayGuardTimer2 = null;
                }
                if (v && v.getVideoPlaybackQuality) {
                  try {
                    var q = v.getVideoPlaybackQuality();
                    lastDroppedCount = q.droppedVideoFrames || 0;
                    lastTotalCount = q.totalVideoFrames || 0;
                  } catch(e) {}
                }
              }

              function stopFrameClockMonitor(v) {
                if (rvfcCoalesceTimer) { clearTimeout(rvfcCoalesceTimer); rvfcCoalesceTimer = null; }
                rvfcBurstLeft = 0;
                if (rvfcHandle && v && typeof v.cancelVideoFrameCallback === 'function') {
                  try { v.cancelVideoFrameCallback(rvfcHandle); } catch(e) {}
                }
                rvfcHandle = 0;
              }

              function armFrameClockMonitor(v) {
                if (!v || v !== activeVideo || v.paused || isViewportCollapsed(null)) return;
                if (typeof v.requestVideoFrameCallback !== 'function') return;
                stopFrameClockMonitor(v);
                var onFrame = function(nowMs, meta) {
                  rvfcHandle = 0;
                  if (v !== activeVideo || v.paused || isViewportCollapsed(null)) return;
                  var nowWall = Date.now();
                  lastRvfcWallMs = nowWall;
                  if (meta && typeof meta.presentationTime === 'number') {
                    if (prevRvfcPresMs > 0 && rvfcBurstLeft === 0) {
                      var dtPres = meta.presentationTime - prevRvfcPresMs;
                      if (dtPres >= 8 && dtPres <= 250) {
                        if (ewmaFrameIntMs === 0) {
                          ewmaFrameIntMs = dtPres;
                        } else {
                          var spikeThresh = Math.max(42, ewmaFrameIntMs * 1.65);
                          if (dtPres > spikeThresh) {
                            clipJitterSpikes++;
                          } else if (dtPres <= ewmaFrameIntMs * 1.45) {
                            ewmaFrameIntMs = (ewmaFrameIntMs * 0.85) + (dtPres * 0.15);
                          }
                        }
                      }
                    }
                    prevRvfcPresMs = meta.presentationTime;
                  }
                  if (meta && typeof meta.mediaTime === 'number') {
                    if (lastCheckWallMs === 0 || (nowMs - lastCheckWallMs) >= 550) {
                      var wallDt = lastCheckWallMs > 0 ? (nowMs - lastCheckWallMs) : 0;
                      lastCheckWallMs = nowMs;
                      var presented = meta.presentedFrames || 0;
                      var rawSkewMs = (v.currentTime - meta.mediaTime) * 1000.0;
                      lastMeasuredSkewMs = rawSkewMs;
                      lastMeasuredSkewWallMs = nowWall;
                      var compLagMs = (typeof meta.presentationTime === 'number' && typeof meta.expectedDisplayTime === 'number')
                          ? (meta.presentationTime - meta.expectedDisplayTime) : 0;
                      var mediaAdvanced = (lastCheckedMediaTime >= 0) ? ((v.currentTime - lastCheckedMediaTime) * 1000.0) : 0;
                      if (!clipTelemetrySent && clipStartWallMs > 0) {
                        var waitMs = clipPostResyncPending ? 3200 : 1800;
                        var refWallMs = (clipPostResyncPending && lastHardResyncWallMs > 0) ? lastHardResyncWallMs : clipStartWallMs;
                        if ((nowWall - refWallMs) >= waitMs) {
                          clipTelemetrySent = true;
                          var wasPostResync = clipPostResyncPending;
                          clipPostResyncPending = false;
                          var dropNow = 0;
                          try { if (v.getVideoPlaybackQuality) dropNow = v.getVideoPlaybackQuality().droppedVideoFrames || 0; } catch(e) {}
                          var lagSuffix = '_j' + clipJitterSpikes + (wasPostResync ? '_post_resync' : (clipWasMutedOrPre ? '_pre' : ''));
                          logSync('clip_sync_lag' + Math.round(compLagMs) + lagSuffix, rawSkewMs, dropNow);
                        }
                      }
                      if (wallDt >= 500 && mediaAdvanced > 320 && presented === lastPresentedFrames) {
                        frozenFrameStreak++;
                      } else {
                        frozenFrameStreak = 0;
                      }
                      lastPresentedFrames = presented;
                      lastCheckedMediaTime = v.currentTime;

                      if (v.readyState >= 3 && Math.abs(v.playbackRate - 1.0) <= 0.04 && Math.abs(rawSkewMs) < 20000) {
                        // Internal audio-vs-video frame clock skew (pre-hardware output) should stay near 0ms.
                        // Keep healthy bounds tight (-85..+85ms) so 150-220ms TikTok audio lag is NEVER baked
                        // into baseSkewMs and NEVER falls into an uncorrectable dead zone.
                        var healthyMinMs = -75;
                        var healthyMaxMs = 75;
                        var elasticTriggerMs = 75;
                        var flushTriggerMs = (fgReturnResyncPending || clipWasMutedOrPre) ? 145 : 165;
                        var catastrophicMs = Math.max(420, routeLatencyMs + 220);

                        if (frozenFrameStreak >= 3 || Math.abs(rawSkewMs) >= catastrophicMs) {
                          skewStreak++;
                          if (frozenFrameStreak >= 3 || skewStreak >= 2) {
                            var reason = (frozenFrameStreak >= 3) ? 'frozen_frame' : 'av_catastrophic';
                            skewStreak = 0;
                            frozenFrameStreak = 0;
                            applyPipelineFlushSync(v, reason, rawSkewMs);
                          }
                        } else if (fgReturnResyncPending && mediaAdvanced >= 250) {
                          // Returning from Cockpit / background playback: resync if real lag >= 95ms
                          if (Math.abs(rawSkewMs) >= 95) {
                            applyPipelineFlushSync(v, 'fg_return_sync', rawSkewMs);
                          } else {
                            fgReturnResyncPending = false;
                          }
                        } else if (Math.abs(rawSkewMs) >= flushTriggerMs) {
                          // Tier 2: Sustained moderate drift (>=145-165ms) across 2 windows (~1.1s) -> clean seek
                          skewStreak++;
                          if (skewStreak >= 2) {
                            skewStreak = 0;
                            if (clipFlushCount < 2) {
                              applyPipelineFlushSync(v, clipWasMutedOrPre ? 'unmute_drift_sync' : 'av_drift_sync', rawSkewMs);
                            } else {
                              applyElasticRateSync(v, rawSkewMs);
                            }
                          }
                        } else if (Math.abs(rawSkewMs) >= elasticTriggerMs) {
                          // Tier 1: Smooth inaudible pitch-preserved +/-1.5% elastic pull for 75-165ms drift
                          skewStreak++;
                          if (skewStreak >= 2) {
                            skewStreak = 0;
                            applyElasticRateSync(v, rawSkewMs);
                          }
                        } else if (baseSkewMs === null) {
                          skewStreak = 0;
                          if (mediaAdvanced >= 350 && rawSkewMs >= healthyMinMs && rawSkewMs <= healthyMaxMs) {
                            baseSkewAccum += rawSkewMs;
                            baseSkewSamples++;
                            if (baseSkewSamples >= 2) {
                              baseSkewMs = Math.max(healthyMinMs, Math.min(healthyMaxMs, baseSkewAccum / baseSkewSamples));
                            }
                          }
                        } else {
                          var relSkewMs = rawSkewMs - baseSkewMs;
                          if (Math.abs(relSkewMs) >= 120) {
                            skewStreak++;
                            if (skewStreak >= 2) {
                              skewStreak = 0;
                              if (Math.abs(relSkewMs) >= 180 && clipFlushCount < 1) {
                                applyPipelineFlushSync(v, 'av_drift', relSkewMs);
                              } else {
                                applyElasticRateSync(v, relSkewMs);
                              }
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
                  // Option 1 Zero-Wakeup Steady Playback: once initial calibration & post-resync telemetry
                  // complete and skew is healthy, drop from 30-60Hz per-frame V8 wakeups to a 2-frame burst
                  // every 1.5s (~95% fewer main-thread callbacks during steady playback).
                  var inCalibration = !clipTelemetrySent || clipPostResyncPending || fgReturnResyncPending
                      || baseSkewMs === null || skewStreak > 0 || frozenFrameStreak > 0
                      || (clipStartWallMs > 0 && (nowWall - clipStartWallMs) < 4200);
                  if (inCalibration) {
                    rvfcBurstLeft = 0;
                    rvfcHandle = v.requestVideoFrameCallback(onFrame);
                  } else if (rvfcBurstLeft > 1) {
                    rvfcBurstLeft--;
                    rvfcHandle = v.requestVideoFrameCallback(onFrame);
                  } else {
                    rvfcBurstLeft = 0;
                    prevRvfcPresMs = 0;
                    if (rvfcCoalesceTimer) clearTimeout(rvfcCoalesceTimer);
                    rvfcCoalesceTimer = setTimeout(function() {
                      rvfcCoalesceTimer = null;
                      if (v === activeVideo && v.isConnected && !v.paused && !isViewportCollapsed(null)) {
                        rvfcBurstLeft = 2;
                        rvfcHandle = v.requestVideoFrameCallback(onFrame);
                      }
                    }, 1500);
                  }
                };
                rvfcHandle = v.requestVideoFrameCallback(onFrame);
              }

              function startQualityMonitor() {
                if (qualityTimer || isPageHidden()) return;
                qualityTimer = setInterval(function() {
                  if (isPageHidden() || !activeVideo || activeVideo.paused) {
                    stopQualityMonitor();
                    return;
                  }
                  var v = activeVideo;
                  // When WebView is hidden behind Cockpit/YouTube/IPTV (View.GONE), Chromium
                  // legitimately drops 100% of video frames while audio plays cleanly: never run
                  // video-frame drop checks or touch currentTime while off-screen!
                  if (!isActiveVideoVisibleZeroReflow(v)) {
                    stallSinceMs = 0;
                    if (v.getVideoPlaybackQuality) {
                      try {
                        var qBg = v.getVideoPlaybackQuality();
                        lastDroppedCount = qBg.droppedVideoFrames || 0;
                        lastTotalCount = qBg.totalVideoFrames || 0;
                      } catch(e) {}
                    }
                    return;
                  }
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
                    else if ((now - stallSinceMs) >= 3500) {
                      stallSinceMs = 0;
                      applyPipelineFlushSync(v, 'stall_recover', 0);
                    }
                  } else {
                    stallSinceMs = 0;
                  }
                  if (v.getVideoPlaybackQuality) {
                    try {
                      var q = v.getVideoPlaybackQuality();
                      var curDrop = q.droppedVideoFrames || 0;
                      var curTotal = q.totalVideoFrames || 0;
                      var curRendered = Math.max(0, curTotal - curDrop);
                      var dDrop = curDrop - lastDroppedCount;
                      var dTotal = curTotal - lastTotalCount;
                      lastDroppedCount = curDrop;
                      lastTotalCount = curTotal;

                      // Detect Coolwalk VirtualDisplay surface freeze: audio/media clock advances >= 1.0s
                      // while rendered video frames AND rvfc callbacks stay stuck.
                      if (v.readyState >= 3 && lastQMediaTime >= 0 && lastQRenderedFrames >= 0) {
                        var qMediaDt = (v.currentTime || 0) - lastQMediaTime;
                        var qRenderedDt = curRendered - lastQRenderedFrames;
                        var rvfcStale = (lastRvfcWallMs === 0) || ((now - lastRvfcWallMs) >= 3600);
                        if (qMediaDt >= 1.0 && qRenderedDt <= 1 && rvfcStale) {
                          unfreezeVideoSurface(v, 'monitor', true);
                        }
                      }
                      lastQMediaTime = v.currentTime || 0;
                      lastQRenderedFrames = curRendered;

                      // On Android Auto, short-form videos can drop bursts right after swipe while audio
                      // stays smooth: lighten GPU CSS (ultraSmooth) early, NEVER seek currentTime mid-beat!
                      var minDropTotal = isCar ? 18 : 30;
                      var minDropFrames = isCar ? 6 : 12;
                      var minDropRatio = isCar ? 0.20 : 0.25;
                      if (dTotal >= minDropTotal && dDrop >= minDropFrames && (dDrop / dTotal) >= minDropRatio) {
                        if (!ultraSmoothActive) {
                          ultraSmoothActive = true;
                          setSmoothClasses(true, true);
                          logSync('ultra_smooth_drop', 0, dDrop);
                        }
                      }
                    } catch(e) {}
                  }
                }, 2000);
              }

              function stopQualityMonitor() {
                if (qualityTimer) { clearInterval(qualityTimer); qualityTimer = null; }
                if (rateResetTimer) { clearTimeout(rateResetTimer); rateResetTimer = null; }
                if (autoResumeTimer) { clearTimeout(autoResumeTimer); autoResumeTimer = null; }
                if (postGlitchCheckTimer) { clearTimeout(postGlitchCheckTimer); postGlitchCheckTimer = null; }
                if (clipAnchorTimer) { clearTimeout(clipAnchorTimer); clipAnchorTimer = null; }
                if (surfaceResumeTimer) { clearTimeout(surfaceResumeTimer); surfaceResumeTimer = null; }
                if (surfaceVerifyTimer) { clearTimeout(surfaceVerifyTimer); surfaceVerifyTimer = null; }
                if (unmuteSweepTimer1) { clearTimeout(unmuteSweepTimer1); unmuteSweepTimer1 = null; }
                if (unmuteSweepTimer2) { clearTimeout(unmuteSweepTimer2); unmuteSweepTimer2 = null; }
              }

              function getRenderedFrameCount(v) {
                try {
                  if (v && v.getVideoPlaybackQuality) {
                    var q = v.getVideoPlaybackQuality();
                    return Math.max(0, (q.totalVideoFrames || 0) - (q.droppedVideoFrames || 0));
                  }
                } catch(e) {}
                return -1;
              }

              function nudgeVideoCompositor(v) {
                if (!v || !v.isConnected) return;
                try {
                  v.style.transform = 'translate3d(0,0,0.01px)';
                  void v.offsetHeight;
                  requestAnimationFrame(function() {
                    try { if (v && v.isConnected) v.style.transform = ''; } catch(e) {}
                  });
                } catch(e) {}
              }

              function unfreezeVideoSurface(v, reason, allowDecoderRebind) {
                if (!v || v.paused || v.ended || isPageHidden() || v.readyState < 2) return;
                var now = Date.now();
                if ((now - lastSurfaceUnfreezeMs) < 2200) return;
                lastSurfaceUnfreezeMs = now;
                nudgeVideoCompositor(v);
                try {
                  if (!isLiveStream(v)) {
                    var ct = v.currentTime || 0;
                    var dur = v.duration;
                    var targetT = (isFinite(dur) && ct + 0.02 < dur) ? (ct + 0.01) : Math.max(0, ct - 0.01);
                    v.currentTime = targetT;
                  }
                  baseSkewMs = null;
                  baseSkewSamples = 0;
                  baseSkewAccum = 0;
                  lastQMediaTime = -1;
                  lastQRenderedFrames = -1;
                  armFrameClockMonitor(v);
                  logSync('surface_unfreeze_seek_' + reason, Math.round((v.currentTime || 0) * 1000), 0);
                } catch(e) {}

                if (!allowDecoderRebind) return;
                if (surfaceVerifyTimer) { clearTimeout(surfaceVerifyTimer); surfaceVerifyTimer = null; }
                var tAfterSeek = v.currentTime || 0;
                var fAfterSeek = getRenderedFrameCount(v);
                surfaceVerifyTimer = setTimeout(function() {
                  surfaceVerifyTimer = null;
                  if (v !== activeVideo || v.paused || v.ended || isPageHidden() || v.readyState < 2) return;
                  var tNow = v.currentTime || 0;
                  var fNow = getRenderedFrameCount(v);
                  if ((tNow - tAfterSeek) >= 0.25 && fAfterSeek >= 0 && fNow >= 0 && (fNow - fAfterSeek) <= 1) {
                    // Stage 2: 1-tick pause -> seek -> play forces Chromium VideoFrameSubmitter to re-bind
                    // its MediaCodec SurfaceTexture to the new Coolwalk VirtualDisplay surface.
                    surfaceKickUntilMs = Date.now() + 900;
                    logSync('surface_decoder_rebind_' + reason, Math.round(tNow * 1000), fNow - fAfterSeek);
                    try { v.pause(); } catch(e) {}
                    setTimeout(function() {
                      if (!v || !v.isConnected || isPageHidden()) return;
                      try {
                        nudgeVideoCompositor(v);
                        if (!isLiveStream(v)) {
                          var ct2 = v.currentTime || 0;
                          if (!isFinite(v.duration) || ct2 + 0.04 < v.duration) v.currentTime = ct2 + 0.02;
                        }
                        if (!v.__permataUserMuted) forceUnmuteVideo(v);
                        var pr = v.play();
                        if (pr && pr.catch) pr.catch(function(){});
                        armFrameClockMonitor(v);
                      } catch(e) {}
                    }, 45);
                  }
                }, 550);
              }

              function onSurfaceResumed() {
                if (isPageHidden()) return;
                ensureAttached();
                var v = activeVideo;
                if (!v || !v.isConnected) {
                  var vids = document.getElementsByTagName('video');
                  for (var i = 0; i < vids.length; i++) {
                    if (!vids[i].paused && getVideoVisibilityScore(vids[i]) > 0) { v = vids[i]; break; }
                  }
                }
                if (!v || v.paused || v.ended) return;
                nudgeVideoCompositor(v);
                lastQMediaTime = -1;
                lastQRenderedFrames = -1;
                armFrameClockMonitor(v);
                startQualityMonitor();
                if (surfaceResumeTimer) { clearTimeout(surfaceResumeTimer); surfaceResumeTimer = null; }
                var t0 = v.currentTime || 0;
                var f0 = getRenderedFrameCount(v);
                surfaceResumeTimer = setTimeout(function() {
                  surfaceResumeTimer = null;
                  if (v.paused || v.ended || isPageHidden() || v.readyState < 2) return;
                  var t1 = v.currentTime || 0;
                  var f1 = getRenderedFrameCount(v);
                  if ((t1 - t0) >= 0.20 && f0 >= 0 && f1 >= 0 && (f1 - f0) <= 1) {
                    unfreezeVideoSurface(v, 'coolwalk', true);
                  }
                }, 420);
              }

              function scheduleClipAudioClockReanchor(v, reasonTag, attempt) {
                // Buffer-aware one-time cold-start AudioTrack + MediaCodec clock anchor per page session:
                // wait until MSE has real audio+video buffered (>=0.35s ahead & ct>=0.35s) before
                // executing a 1-tick hard pipeline re-anchor so Douyin/TikTok/FB cold startup locks
                // audio & video onto the exact same PTS instead of starving the first segment.
                if (pageAudioClockAnchored) return;
                if (!isCar || !v || v.tagName !== 'VIDEO' || isLiveStream(v) || isPageHidden()) return;
                var srcKey = (v.currentSrc || v.src || '') + '|' + Math.round(v.duration || 0);
                if (v.__permataAnchoredKey === srcKey) return;
                var tries = attempt || 0;
                if (clipAnchorTimer) clearTimeout(clipAnchorTimer);
                clipAnchorTimer = setTimeout(function() {
                  clipAnchorTimer = null;
                  if (pageAudioClockAnchored || v !== activeVideo || v.paused || isPageHidden() || v.muted) return;
                  var ct = v.currentTime || 0;
                  var ready = (v.readyState >= 3) && (hasBufferedAhead(v, 0.35) || tries >= 5) && (ct >= 0.35 || tries >= 5);
                  if (!ready && tries < 6) {
                    scheduleClipAudioClockReanchor(v, reasonTag, tries + 1);
                    return;
                  }
                  var curKey = (v.currentSrc || v.src || '') + '|' + Math.round(v.duration || 0);
                  if (v.__permataAnchoredKey === curKey) return;
                  v.__permataAnchoredKey = curKey;
                  pageAudioClockAnchored = true;
                  try {
                    if (ct >= 0.1 && (!isFinite(v.duration) || ct < v.duration - 0.5)) {
                      v.__permataMediaResyncToken = getMediaSyncKey(v) + '#s' + steeringChangeSeq;
                      performHardAvReanchor(v, 'cold_anchor_' + reasonTag, Math.round(ct * 1000));
                    }
                  } catch(e) {}
                }, tries === 0 ? 450 : 350);
              }

              function getMediaSyncKey(v) {
                if (!v) return '';
                if (!v.__permataElId) v.__permataElId = (++mediaElIdSeq);
                var durKey = isFinite(v.duration) ? Math.round(v.duration * 10) : 0;
                return v.__permataElId + '|' + (v.currentSrc || v.src || '') + '|' + durKey;
              }

              function scheduleMediaChangeAudioResync(v, triggerReason, attempt) {
                // Deterministic Per-Media-Change & Per-Steering-Skip Audio+Video Pipeline Resync
                // for Douyin, TikTok, Instagram Reels & Facebook Reels (runs alongside existing 3-tier A/V sync):
                // waits until the arriving clip is buffered and playing, then executes one clean silent-pause
                // AudioTrack + MediaCodec PTS lock so audio never drifts after clip switches.
                if (!isAutoUnmuteHost || !v || v.tagName !== 'VIDEO' || isLiveStream(v) || isPageHidden()
                    || v.__permataUserMuted || isUserPausedRecently()) return;
                var initToken = getMediaSyncKey(v) + '#s' + steeringChangeSeq;
                if (v.__permataMediaResyncToken === initToken) return;
                var tries = attempt || 0;
                var expectSteerSeq = steeringChangeSeq;
                if (mediaChangeResyncTimer) { clearTimeout(mediaChangeResyncTimer); mediaChangeResyncTimer = null; }
                mediaChangeResyncTarget = v;
                mediaChangeResyncTimer = setTimeout(function() {
                  mediaChangeResyncTimer = null;
                  mediaChangeResyncTarget = null;
                  if (steeringChangeSeq !== expectSteerSeq) return;
                  if (!v || !v.isConnected || v !== activeVideo || v.paused || v.ended
                      || isPageHidden() || v.muted || v.__permataUserMuted || isUserPausedRecently()) return;
                  if (getVideoVisibilityScore(v) <= 0) return;
                  var ct = v.currentTime || 0;
                  var ready = (v.readyState >= 3) && (hasBufferedAhead(v, 0.50) || tries >= 4) && (ct >= 0.30 || tries >= 4);
                  if (!ready && tries < 5) {
                    scheduleMediaChangeAudioResync(v, triggerReason, tries + 1);
                    return;
                  }
                  var finalToken = getMediaSyncKey(v) + '#s' + steeringChangeSeq;
                  if (v.__permataMediaResyncToken === finalToken) return;
                  v.__permataMediaResyncToken = finalToken;
                  var srcKey = (v.currentSrc || v.src || '') + '|' + Math.round(v.duration || 0);
                  v.__permataAnchoredKey = srcKey;
                  pageAudioClockAnchored = true;
                  if (clipAnchorTimer) { clearTimeout(clipAnchorTimer); clipAnchorTimer = null; }
                  try {
                    if (ct >= 0.12 && (!isFinite(v.duration) || ct < v.duration - 0.55)) {
                      performHardAvReanchor(v, 'media_change_' + triggerReason, Math.round(ct * 1000));
                    }
                  } catch(e) {}
                }, tries === 0 ? 380 : 240);
              }

              function armSteeringResyncFallback(mySeq, attempt) {
                if (steeringResyncFallbackTimer) { clearTimeout(steeringResyncFallbackTimer); steeringResyncFallbackTimer = null; }
                steeringResyncFallbackTimer = setTimeout(function() {
                  steeringResyncFallbackTimer = null;
                  if (steeringChangeSeq !== mySeq || isPageHidden() || isUserPausedRecently()) return;
                  var curV = (activeVideo && activeVideo.isConnected && !activeVideo.paused && getVideoVisibilityScore(activeVideo) > 0)
                      ? activeVideo : null;
                  if (!curV) {
                    var vids = document.getElementsByTagName('video');
                    var bestSc = 0;
                    for (var i = 0; i < vids.length; i++) {
                      if (!vids[i].paused) {
                        var sc = getVideoVisibilityScore(vids[i]);
                        if (sc > bestSc) { bestSc = sc; curV = vids[i]; }
                      }
                    }
                  }
                  // Boundary-press / pre-paused recovery (e.g. PREV at clip #0 where feed did not advance):
                  // resume the visible onscreen video cleanly on the freshly flushed audio pipeline.
                  if (!curV) {
                    var bestPaused = null;
                    var bestPausedSc = 0;
                    var allV = document.getElementsByTagName('video');
                    for (var j = 0; j < allV.length; j++) {
                      var scP = getVideoVisibilityScore(allV[j]);
                      if (scP > bestPausedSc) { bestPausedSc = scP; bestPaused = allV[j]; }
                    }
                    if (bestPaused && bestPaused.isConnected && bestPaused.paused && !bestPaused.ended
                        && (Date.now() - lastUserTapMs) >= 900) {
                      internalResyncAllMedia = false;
                      try {
                        if (!isLiveStream(bestPaused) && bestPaused.currentTime > 0.05) {
                          bestPaused.currentTime = bestPaused.currentTime;
                        }
                        if (!bestPaused.__permataUserMuted) forceUnmuteVideo(bestPaused);
                        var prB = bestPaused.play();
                        if (prB && prB.catch) prB.catch(function(){});
                      } catch(eB) {}
                      curV = bestPaused;
                    }
                  }
                  if (!curV) {
                    // Slow cellular load: retry once more before giving up on this steering sequence
                    if (attempt < 1) armSteeringResyncFallback(mySeq, attempt + 1);
                    return;
                  }
                  if (curV !== activeVideo) {
                    // Outgoing video exited and cleared activeVideo before curV was adopted: adopt now & resync
                    activateMedia(curV, true);
                  }
                  if (curV === activeVideo && !curV.paused && !curV.__permataUserMuted) {
                    var tok = getMediaSyncKey(curV) + '#s' + steeringChangeSeq;
                    if (curV.__permataMediaResyncToken !== tok && !mediaChangeResyncTimer) {
                      scheduleMediaChangeAudioResync(curV, 'steering_fb', 0);
                    }
                  }
                }, attempt === 0 ? 750 : 850);
              }

              function notifySteeringMediaChange() {
                if (!isAutoUnmuteHost) return 'SKIP_HOST';
                steeringChangeSeq++;
                var now = Date.now();
                lastSteeringChangeMs = now;
                cancelJitterBufferCushion();
                if (mediaChangeResyncTimer) { clearTimeout(mediaChangeResyncTimer); mediaChangeResyncTimer = null; mediaChangeResyncTarget = null; }
                if (steeringResyncFallbackTimer) { clearTimeout(steeringResyncFallbackTimer); steeringResyncFallbackTimer = null; }
                if (postResyncPlayGuardTimer) { clearTimeout(postResyncPlayGuardTimer); postResyncPlayGuardTimer = null; }
                if (postResyncPlayGuardTimer2) { clearTimeout(postResyncPlayGuardTimer2); postResyncPlayGuardTimer2 = null; }
                if (isPageHidden()) {
                  pendingFgReturnMediaResync = true;
                  return 'BG_ARMED:' + steeringChangeSeq;
                }
                // Pre-swipe outgoing audio kill + native OS/AA pipeline flush: stops old audio at t=0ms
                // so the hardware AudioTrack + AudioFlinger + Android Auto PCM queue drains DURING the swipe!
                steeringPrePausedVideo = activeVideo;
                internalResyncTarget = activeVideo;
                internalResyncAllMedia = true;
                internalResyncPauseUntilMs = now + 1500;
                surfaceKickUntilMs = Math.max(surfaceKickUntilMs, now + 1800);
                pauseAndMuteAllDomMedia();
                triggerNativeAudioPipelineFlush(isCar ? 240 : 160, 'steering_pre');
                armSteeringResyncFallback(steeringChangeSeq, 0);
                return 'FG_ARMED:' + steeringChangeSeq;
              }

              function activateMedia(target, isPlayingEvent, strictSingle) {
                if (!target || (target.tagName !== 'VIDEO' && target.tagName !== 'AUDIO')) return;
                if (target.tagName === 'VIDEO') {
                  if (!strictSingle && !canTakeOverActiveVideo(target)) {
                    // Reject off-screen preloaded / secondary muted videos so they never steal
                    // activeVideo or pause the foreground clip playing on screen.
                    // Never force-mute activeVideo or an incoming TikTok/Reels video mid-swipe/hidden.
                    var inSwipeWindow = isAutoUnmuteHost && ((Date.now() - lastSwipeOrScrollMs) < 1200);
                    try {
                      if (!inSwipeWindow && target !== activeVideo && !isViewportCollapsed(null)
                          && getVideoVisibilityScore(target) <= 0 && !target.muted) {
                        muteVideoInternally(target);
                      }
                    } catch(e) {}
                    if (activeVideo && !activeVideo.paused && !(isPageHidden() && isBgSkipWindow())) {
                      logSync('ignore_offscreen_play', 0, 0);
                    }
                    return;
                  }
                  if (pauseDebounce) { clearTimeout(pauseDebounce); pauseDebounce = null; }
                  if (autoResumeTimer) { clearTimeout(autoResumeTimer); autoResumeTimer = null; }
                  if (bgSkipPauseResumeTimer) { clearTimeout(bgSkipPauseResumeTimer); bgSkipPauseResumeTimer = null; }
                  var wasMuted = !!target.muted;
                  var wasPreAdvanced = (target.currentTime || 0) > 0.06;
                  var switched = (activeVideo !== target);
                  var curMediaKey = getMediaSyncKey(target);
                  var mediaChanged = switched || (!!curMediaKey && curMediaKey !== lastActivatedMediaKey);
                  if (switched) {
                    if (activeVideo) stopFrameClockMonitor(activeVideo);
                    activeVideo = target;
                  }
                  if (mediaChanged) {
                    lastActivatedMediaKey = curMediaKey;
                    resetVideoTelemetry(target);
                    clipWasMutedOrPre = wasMuted || wasPreAdvanced;
                  }
                  enforceSingleProducer(target, !!strictSingle);
                  forceUnmuteVideo(target);
                  if (cinemaFsArmed && !isDouyinHost && !isPageHidden()) {
                    if (isFacebookHost) {
                      reclaimFacebookHeaderGap();
                    } else {
                      untrapVideoAncestors(target);
                    }
                  }
                  if (isPlayingEvent) {
                    if (isAutoUnmuteHost && !target.__permataUserMuted) {
                      syncSiteUnmuteUi(target);
                      scheduleUnmuteSweeps(target);
                    }
                    if (!isPageHidden()) {
                      if (isAutoUnmuteHost && !target.__permataUserMuted) {
                        if (mediaChanged) {
                          applyJitterBufferCushion(target, 'start');
                        }
                        var resyncReason = ((Date.now() - lastSteeringChangeMs) < 3500) ? 'steering' : 'clip';
                        scheduleMediaChangeAudioResync(target, resyncReason, 0);
                      } else if (!pageAudioClockAnchored && !target.__permataUserMuted) {
                        if (wasMuted || (switched && wasPreAdvanced)) {
                          scheduleClipAudioClockReanchor(target, wasMuted ? 'unmute' : 'prebuf');
                        } else {
                          pageAudioClockAnchored = true;
                        }
                      }
                      armFrameClockMonitor(target);
                      startQualityMonitor();
                    }
                  }
                  if (!isPageHidden()) {
                    notifySmoothState(true);
                  }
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
              // Pre-unmute visible videos BEFORE play() so Chromium opens real 48kHz AudioTrack on frame 0
              function preUnmuteVisible(e) {
                var t = e.target;
                if (t && t.tagName === 'VIDEO' && (!isPageHidden() || isBgSkipWindow()) && !t.__permataUserMuted && getVideoVisibilityScore(t) > 0) {
                  forceUnmuteVideo(t);
                }
              }
              document.addEventListener('loadstart', preUnmuteVisible, true);
              document.addEventListener('loadedmetadata', preUnmuteVisible, true);
              document.addEventListener('loadeddata', preUnmuteVisible, true);
              document.addEventListener('canplay', preUnmuteVisible, true);

              document.addEventListener('volumechange', function(e) {
                var t = e.target;
                if (Date.now() < internalResyncPauseUntilMs && (t === internalResyncTarget || internalResyncAllMedia)) {
                  try { e.stopPropagation(); e.stopImmediatePropagation(); } catch(ex) {}
                  return;
                }
                if (!isAutoUnmuteHost || !t || t.tagName !== 'VIDEO' || t !== activeVideo) return;
                if ((isPageHidden() && !isBgSkipWindow()) || t.__permataUserMuted) return;
                if (t.muted || t.volume < 0.05) {
                  var now = Date.now();
                  if ((now - lastMuteBtnTapMs) < 700) {
                    t.__permataUserMuted = true;
                    return;
                  }
                  if ((now - lastVolumeGuardMs) < 120) return;
                  lastVolumeGuardMs = now;
                  forceUnmuteVideo(t);
                  syncSiteUnmuteUi(t);
                }
              }, true);

              document.addEventListener('play', function(e) {
                activateMedia(e.target, false);
              }, true);

              document.addEventListener('playing', function(e) {
                activateMedia(e.target, true);
                // Clear stale waiting timestamp without blind-seeking currentTime (let rvfc
                // verify whether any real persistent lip-sync drift actually exists).
                if (e.target === activeVideo) {
                  waitingStartedMs = 0;
                  stallSinceMs = 0;
                }
              }, true);

              document.addEventListener('waiting', function(e) {
                if (e.target === activeVideo) {
                  stallSinceMs = Date.now();
                  if (waitingStartedMs === 0) waitingStartedMs = stallSinceMs;
                  if (isAutoUnmuteHost && !isPageHidden() && !e.target.paused) {
                    applyJitterBufferCushion(e.target, 'stall');
                  }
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
                  waitingStartedMs = 0;
                  stallSinceMs = 0;
                }
              }, true);

              document.addEventListener('pause', function(e) {
                var target = e.target;
                if (!target || (target.tagName !== 'VIDEO' && target.tagName !== 'AUDIO')) return;
                if (target !== activeVideo) return;

                var now = Date.now();
                if (now < internalResyncPauseUntilMs && (target === internalResyncTarget || internalResyncAllMedia)) {
                  if (pauseDebounce) { clearTimeout(pauseDebounce); pauseDebounce = null; }
                  try { e.stopPropagation(); e.stopImmediatePropagation(); } catch(ex) {}
                  return;
                }
                if (now < surfaceKickUntilMs) {
                  if (pauseDebounce) { clearTimeout(pauseDebounce); pauseDebounce = null; }
                  return;
                }
                var userTappedRecently = (now - lastUserTapMs) < 1200;

                // Background skip transition guard: Douyin's xgplayer / Facebook Comet pauses outgoing or
                // newly mounted hidden-layer clips right after slide swap. Never resurrect the outgoing
                // bgSkipBeforeVideo when the feed has already moved to a newer clip (prevents audio overlap & 6s stop).
                if ((target.tagName === 'VIDEO' || target.tagName === 'AUDIO') && isPageHidden() && isBgSkipWindow()
                    && !isUserPausedRecently() && !target.ended && bgSkipPauseResumes < 3) {
                  if (pauseDebounce) { clearTimeout(pauseDebounce); pauseDebounce = null; }
                  if (bgSkipPauseResumeTimer) clearTimeout(bgSkipPauseResumeTimer);
                  bgSkipPauseResumeTimer = setTimeout(function() {
                    bgSkipPauseResumeTimer = null;
                    if (!isPageHidden() || !isBgSkipWindow() || isUserPausedRecently()) return;
                    // If the paused element is the old outgoing clip and a newer clip is already active/playing, switch cleanly without logging a false recovery.
                    if (target === bgSkipBeforeVideo) {
                      var dyC = getDouyinActiveContainer();
                      var dyV = dyC ? dyC.querySelector('video') : null;
                      var hasNewerPlaying = false;
                      var allM = document.querySelectorAll('video, audio');
                      for (var pm = 0; pm < allM.length; pm++) {
                        if (allM[pm] !== bgSkipBeforeVideo && !allM[pm].paused) { hasNewerPlaying = true; break; }
                      }
                      if (hasNewerPlaying || (dyV && dyV !== bgSkipBeforeVideo)) {
                        adoptAfterBgSkip();
                        return;
                      }
                    }
                    bgSkipPauseResumes++;
                    logSync('bg_skip_pause_recover', Math.round((target.currentTime || 0) * 1000), bgSkipPauseResumes);
                    adoptAfterBgSkip();
                  }, 240);
                  return;
                }

                // Cold-load first-clip protection: if Douyin or a focus hiccup auto-pauses the visible
                // first clip within 12s of page load without any user tap, resume it cleanly once.
                if (target.tagName === 'VIDEO' && !isPageHidden() && !userTappedRecently
                    && (now - engineInitMs) < 12000 && firstClipAutoResumes < 2
                    && !target.ended && getVideoVisibilityScore(target) > 0
                    && (!isFinite(target.duration) || target.currentTime < Math.max(0.5, target.duration - 1.0))) {
                  if (autoResumeTimer) clearTimeout(autoResumeTimer);
                  autoResumeTimer = setTimeout(function() {
                    autoResumeTimer = null;
                    if (target === activeVideo && target.paused && !target.ended && !isPageHidden()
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

                waitingStartedMs = 0;
                stallSinceMs = 0;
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

              // Fast-path timeupdate safety net: if any onscreen <video> is actively playing (e.g. TikTok
              // preloaded NEXT video that crossed 0.5 mid-swipe or faded in from opacity:0) while
              // activeVideo is null/stale or muted, immediately adopt and unmute it.
              document.addEventListener('timeupdate', function(e) {
                var t = e.target;
                if (!t || t.tagName !== 'VIDEO' || t.paused || isPageHidden()) return;
                var needAdopt = (t !== activeVideo);
                var needUnmute = isAutoUnmuteHost && !t.__permataUserMuted && (t.muted || t.volume < 0.05);
                if (!needAdopt && !needUnmute) return;
                var now = Date.now();
                if ((now - lastTimeUpdateCheckMs) < 350) return;
                lastTimeUpdateCheckMs = now;
                if (getVideoVisibilityScore(t) <= 0) return;
                if (needAdopt && canTakeOverActiveVideo(t)) {
                  logSync('fg_reconcile_timeupdate', Math.round((t.currentTime || 0) * 1000), t.muted ? 1 : 0);
                  activateMedia(t, true);
                } else if (needUnmute && t === activeVideo) {
                  forceUnmuteVideo(t);
                  syncSiteUnmuteUi(t);
                }
              }, true);

            """);
        jsBuilder.append("""
              function reconcileForegroundVideo(reason) {
                if (isPageHidden()) return;
                var vids = document.getElementsByTagName('video');
                var best = null;
                var bestScore = 0;
                for (var i = 0; i < vids.length; i++) {
                  var v = vids[i];
                  if (!v.__permataObserved) {
                    v.__permataObserved = true;
                    intObserver.observe(v);
                  }
                  var sc = getVideoVisibilityScore(v);
                  if (sc > bestScore) {
                    bestScore = sc;
                    best = v;
                  }
                }
                if (!best || bestScore <= 0) return;
                if (best !== activeVideo) {
                  if (!best.paused || isAutoUnmuteHost) {
                    if (isTikTokHost && best.paused && best.readyState < 2) {
                      // Let TikTok MSE attach audio+video segments before forcing play()
                      forceUnmuteVideo(best);
                      return;
                    }
                    forceUnmuteVideo(best);
                    if (best.paused && isAutoUnmuteHost) {
                      try {
                        var pr = best.play();
                        if (pr && pr.catch) pr.catch(function(){});
                      } catch(e) {}
                    }
                    logSync('fg_reconcile_' + reason, Math.round((best.currentTime || 0) * 1000), best.muted ? 1 : 0);
                    activateMedia(best, !best.paused);
                  }
                } else if (isAutoUnmuteHost && !best.__permataUserMuted && (best.muted || best.volume < 0.05)) {
                  forceUnmuteVideo(best);
                  syncSiteUnmuteUi(best);
                }
              }

              var lastScrollSchedMs = 0;
              function scheduleForegroundReconcile(reason) {
                var now = Date.now();
                lastSwipeOrScrollMs = now;
                if (isTikTokHost && reason === 'scroll' && (now - lastScrollSchedMs) < 140) {
                  return;
                }
                if (reason === 'scroll') lastScrollSchedMs = now;
                if (reconcileTimer1) clearTimeout(reconcileTimer1);
                if (reconcileTimer2) clearTimeout(reconcileTimer2);
                if (reconcileTimer3) clearTimeout(reconcileTimer3);
                reconcileTimer1 = setTimeout(function() {
                  reconcileTimer1 = null;
                  reconcileForegroundVideo(reason + '_1');
                }, isTikTokHost ? 260 : 160);
                reconcileTimer2 = setTimeout(function() {
                  reconcileTimer2 = null;
                  reconcileForegroundVideo(reason + '_2');
                }, isTikTokHost ? 680 : 520);
              }

              if (isAutoUnmuteHost) {
                document.addEventListener('touchend', function() { scheduleForegroundReconcile('swipe'); }, true);
                document.addEventListener('pointerup', function() { scheduleForegroundReconcile('swipe'); }, true);
                document.addEventListener('scroll', function() { scheduleForegroundReconcile('scroll'); }, true);
                document.addEventListener('scrollend', function() { reconcileForegroundVideo('scrollend'); }, true);
              }

              // Viewport IntersectionObserver: auto-play visible swipe clip & pause off-screen decoders
              var intObserver = new IntersectionObserver(function(entries) {
                var lostActive = false;
                for (var i = 0; i < entries.length; i++) {
                  var entry = entries[i];
                  var v = entry.target;
                  v.__permataIoRatio = entry.isIntersecting ? entry.intersectionRatio : 0;
                  v.__permataIoVisible = !!(entry.isIntersecting && entry.intersectionRatio >= 0.42);
                  var isValid = (entry.isIntersecting && entry.intersectionRatio >= 0.5);
                  if (isValid) {
                    if (activeVideo !== v && canTakeOverActiveVideo(v)) {
                      if (activeVideo) stopFrameClockMonitor(activeVideo);
                      activeVideo = v;
                      enforceSingleProducer(v);
                      resetVideoTelemetry(v);
                      forceUnmuteVideo(v);
                      if (isAutoUnmuteHost && !v.__permataUserMuted) {
                        syncSiteUnmuteUi(v);
                        scheduleUnmuteSweeps(v);
                      }
                      if (v.paused) {
                        var p = v.play();
                        if (p && p.catch) p.catch(function(){});
                      } else {
                        activateMedia(v, true);
                      }
                    } else if (activeVideo === v && isAutoUnmuteHost && !v.__permataUserMuted && (v.muted || v.volume < 0.05)) {
                      forceUnmuteVideo(v);
                      syncSiteUnmuteUi(v);
                    }
                  } else if (!entry.isIntersecting) {
                    // When WebView is hidden during tab/Cockpit/Coolwalk navigation, the viewport
                    // collapses: NEVER pause activeVideo so audio continues seamlessly in background!
                    if (isViewportCollapsed(entry.rootBounds)) {
                      if (activeVideo === v) {
                        stopFrameClockMonitor(v);
                        stopQualityMonitor();
                        cancelJitterBufferCushion();
                        if (mediaChangeResyncTimer) { clearTimeout(mediaChangeResyncTimer); mediaChangeResyncTimer = null; mediaChangeResyncTarget = null; }
                        if (steeringResyncFallbackTimer) { clearTimeout(steeringResyncFallbackTimer); steeringResyncFallbackTimer = null; }
                        if (postResyncPlayGuardTimer) { clearTimeout(postResyncPlayGuardTimer); postResyncPlayGuardTimer = null; }
                        if (postResyncPlayGuardTimer2) { clearTimeout(postResyncPlayGuardTimer2); postResyncPlayGuardTimer2 = null; }
                        internalResyncAllMedia = false;
                        notifySmoothState(false);
                      }
                      continue;
                    }
                    try {
                      if (!v.paused) v.pause();
                      if (v.classList.contains('permata-active-gpu')) v.classList.remove('permata-active-gpu');
                      if (isCar && v.preload !== 'none') {
                        var vSrc = v.currentSrc || v.src || '';
                        if (vSrc.indexOf('blob:') !== 0 && !isTikTokHost) v.preload = 'none';
                      }
                    } catch(e) {}
                    if (activeVideo === v) {
                      stopFrameClockMonitor(v);
                      activeVideo = null;
                      stopQualityMonitor();
                      notifySmoothState(false);
                      lostActive = true;
                    }
                  }
                }
                if (lostActive) {
                  if (!isTikTokHost) {
                    reconcileForegroundVideo('exit');
                  }
                  scheduleForegroundReconcile('exit');
                }
              }, { threshold: [0.0, 0.25, 0.5, 0.75, 0.95] });

              function scanVideos() {
                scanTimer = null;
                if (isPageHidden()) return;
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
                if (!scanTimer && !isPageHidden()) scanTimer = setTimeout(scanVideos, 280);
              }

              var mutObserver = new MutationObserver(function(mutations) {
                if (scanTimer || isPageHidden()) return;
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
                if (isAutoUnmuteHost && activeVideo && !activeVideo.paused && !isPageHidden() && !activeVideo.__permataUserMuted) {
                  forceUnmuteVideo(activeVideo);
                  syncSiteUnmuteUi(activeVideo);
                }
                scheduleScan();
              }

              function pruneOffscreenMedia(aggressive) {
                try {
                  var vids = document.querySelectorAll('video');
                  if (!vids || !vids.length) return 'PRUNED:0/0';
                  var vh = window.innerHeight || 800;
                  var distLimit = aggressive ? (vh * 2.5) : (vh * 4.0);
                  var demoted = 0;
                  for (var i = 0; i < vids.length; i++) {
                    var v = vids[i];
                    if (!v || v === activeVideo) continue;
                    // Never disturb any actively playing media element
                    if (!v.paused && !v.ended) continue;
                    try { v.classList.remove('permata-active-gpu'); } catch(e) {}
                    // NEVER strip src or call v.load() on blob: MSE streams or SPA reels feeds
                    // (Douyin xgplayer / Instagram Reels / TikTok / Facebook pool <video> + MediaSource instances;
                    // tearing src out breaks subsequent slides and can corrupt Chromium MediaCodec surfaces).
                    var curSrc = v.currentSrc || v.src || v.getAttribute('src') || '';
                    if (curSrc.indexOf('blob:') === 0) continue;
                    var r = null;
                    try { r = v.getBoundingClientRect(); } catch(e) {}
                    var farAway = !!(r && r.width > 0 && r.height > 0
                        && Math.abs(r.top) > distLimit && Math.abs(r.bottom) > distLimit);
                    if (farAway && v.preload !== 'none') {
                      try { v.preload = 'none'; demoted++; } catch(e) {}
                    }
                    // Only call load() unload on non-SPA, non-blob far-offscreen videos during Level-2 OS memory pressure
                    if (aggressive && !isAutoUnmuteHost && farAway && v.readyState > 0) {
                      try {
                        v.pause();
                        if (v.getAttribute('src')) v.removeAttribute('src');
                        v.load();
                        demoted++;
                      } catch(e) {}
                    }
                  }
                  return 'PRUNED:' + demoted + '/' + vids.length;
                } catch(e) {
                  return 'ERR:' + e.message;
                }
              }

              function setLayerHidden(hidden) {
                layerHidden = !!hidden;
                window.__permataLayerHidden = layerHidden;
                if (isPageHidden()) {
                  if (activeVideo) {
                    stopFrameClockMonitor(activeVideo);
                    try { activeVideo.classList.remove('permata-active-gpu'); } catch(e) {}
                  }
                  stopQualityMonitor();
                  cancelJitterBufferCushion();
                  if (mediaChangeResyncTimer) { clearTimeout(mediaChangeResyncTimer); mediaChangeResyncTimer = null; mediaChangeResyncTarget = null; }
                  if (steeringResyncFallbackTimer) { clearTimeout(steeringResyncFallbackTimer); steeringResyncFallbackTimer = null; }
                  if (postResyncPlayGuardTimer) { clearTimeout(postResyncPlayGuardTimer); postResyncPlayGuardTimer = null; }
                  if (postResyncPlayGuardTimer2) { clearTimeout(postResyncPlayGuardTimer2); postResyncPlayGuardTimer2 = null; }
                  internalResyncAllMedia = false;
                  if (reconcileTimer1) { clearTimeout(reconcileTimer1); reconcileTimer1 = null; }
                  if (reconcileTimer2) { clearTimeout(reconcileTimer2); reconcileTimer2 = null; }
                  if (reconcileTimer3) { clearTimeout(reconcileTimer3); reconcileTimer3 = null; }
                  if (rateResetTimer) { clearTimeout(rateResetTimer); rateResetTimer = null; }
                  try { if (activeVideo && Math.abs(activeVideo.playbackRate - 1.0) <= 0.04) activeVideo.playbackRate = 1.0; } catch(e) {}
                  setSmoothClasses(false, false);
                } else {
                  ensureAttached();
                  if (!activeVideo || !activeVideo.isConnected || getVideoVisibilityScore(activeVideo) <= 0) {
                    reconcileForegroundVideo('fg_return');
                  }
                  if (activeVideo && !activeVideo.paused) {
                    // Reset skew & drop counters on foreground return so hidden background frame drops
                    // never trigger false ultra_smooth_drop, while arming drift-gated A/V resync & surface check.
                    lastCheckWallMs = 0;
                    lastPresentedFrames = -1;
                    lastCheckedMediaTime = -1;
                    baseSkewMs = null;
                    baseSkewSamples = 0;
                    baseSkewAccum = 0;
                    skewStreak = 0;
                    frozenFrameStreak = 0;
                    lastQMediaTime = -1;
                    lastQRenderedFrames = -1;
                    lastRvfcWallMs = 0;
                    fgReturnResyncPending = true;
                    if (activeVideo.getVideoPlaybackQuality) {
                      try {
                        var qFg = activeVideo.getVideoPlaybackQuality();
                        lastDroppedCount = qFg.droppedVideoFrames || 0;
                        lastTotalCount = qFg.totalVideoFrames || 0;
                      } catch(e) {}
                    }
                    try { activeVideo.classList.add('permata-active-gpu'); } catch(e) {}
                    nudgeVideoCompositor(activeVideo);
                    if (isCar && isTikTokHost) ultraSmoothActive = true;
                    setSmoothClasses(true, ultraSmoothActive);
                    armFrameClockMonitor(activeVideo);
                    startQualityMonitor();
                    if (pendingFgReturnMediaResync && isAutoUnmuteHost && !activeVideo.__permataUserMuted) {
                      pendingFgReturnMediaResync = false;
                      scheduleMediaChangeAudioResync(activeVideo, 'fg_return', 0);
                    }
                    if (surfaceResumeTimer) { clearTimeout(surfaceResumeTimer); surfaceResumeTimer = null; }
                    var fgV = activeVideo;
                    var fgT0 = fgV.currentTime || 0;
                    var fgF0 = getRenderedFrameCount(fgV);
                    surfaceResumeTimer = setTimeout(function() {
                      surfaceResumeTimer = null;
                      if (fgV !== activeVideo || fgV.paused || fgV.ended || isPageHidden() || fgV.readyState < 2) return;
                      var fgT1 = fgV.currentTime || 0;
                      var fgF1 = getRenderedFrameCount(fgV);
                      if ((fgT1 - fgT0) >= 0.20 && fgF0 >= 0 && fgF1 >= 0 && (fgF1 - fgF0) <= 1) {
                        unfreezeVideoSurface(fgV, 'fg_return', true);
                      }
                    }, 320);
                  }
                }
              }

              if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', ensureAttached, { once: true });
              }
              ensureAttached();

              document.addEventListener('visibilitychange', function() {
                setLayerHidden(layerHidden);
              });

              function findBgScrollContainer(refEl) {
                try {
                  var startEl = (refEl && refEl.isConnected) ? refEl : (isTikTokHost ? getTikTokActiveCard() : null);
                  var cur = startEl ? startEl.parentElement : null;
                  while (cur && cur !== document.body && cur !== document.documentElement) {
                    var cs = window.getComputedStyle(cur);
                    var ov = cs ? (cs.overflowY || cs.overflow || '') : '';
                    if ((ov.indexOf('auto') !== -1 || ov.indexOf('scroll') !== -1 || ov.indexOf('overlay') !== -1)
                        && cur.scrollHeight > cur.clientHeight + 80) {
                      return cur;
                    }
                    cur = cur.parentElement;
                  }
                  if (isTikTokHost) {
                    var ttList = document.querySelector('#column-list-container, [data-e2e="recommend-list-container"], [class*="DivColumnListContainer"]');
                    if (ttList && ttList.scrollHeight > ttList.clientHeight + 80) return ttList;
                  }
                } catch(e) {}
                return document.scrollingElement || document.documentElement || document.body;
              }

              function findPlatformSkipButton(isNext) {
                var sels = [];
                if (isDouyinHost) {
                  sels = isNext
                    ? ['.xgplayer-playswitch-next', '[data-e2e="video-switch-next-arrow"]', 'button[data-e2e*="switch-next"]', 'button[aria-label*="下一个"]', '[class*="playswitch-next"]']
                    : ['.xgplayer-playswitch-prev', '[data-e2e="video-switch-prev-arrow"]', 'button[data-e2e*="switch-prev"]', 'button[aria-label*="上一个"]', '[class*="playswitch-prev"]'];
                } else if (isTikTokHost) {
                  // Only match TikTok's vertical For You feed buttons; NEVER match arrow-right/arrow-left
                  // (those are horizontal photo-carousel arrows that trap photo posts and fail to advance the feed).
                  sels = isNext
                    ? ['button[aria-label*="Go to next video" i]', 'button[aria-label*="Next video" i]', '[role="button"][aria-label*="Go to next video" i]', 'button[data-e2e="arrow-down"]', 'button[data-e2e="browse-next"]']
                    : ['button[aria-label*="Go to previous video" i]', 'button[aria-label*="Previous video" i]', '[role="button"][aria-label*="Go to previous video" i]', 'button[data-e2e="arrow-up"]', 'button[data-e2e="browse-prev"]'];
                } else if (isFacebookHost) {
                  sels = isNext
                    ? ['[aria-label="Next Card" i]', '[aria-label*="Next reel" i]', '[aria-label*="Next video" i]', '[aria-label="Next" i]']
                    : ['[aria-label="Previous Card" i]', '[aria-label*="Previous reel" i]', '[aria-label*="Previous video" i]', '[aria-label="Previous" i]'];
                } else if (isInstagramHost) {
                  sels = isNext
                    ? ['button[aria-label*="Next reel" i]', 'button[aria-label*="Next video" i]']
                    : ['button[aria-label*="Previous reel" i]', 'button[aria-label*="Previous video" i]'];
                }
                for (var i = 0; i < sels.length; i++) {
                  try {
                    var list = document.querySelectorAll(sels[i]);
                    for (var j = 0; j < list.length; j++) {
                      var el = list[j];
                      if (!el || !el.isConnected || el.disabled || el.getAttribute('aria-disabled') === 'true') continue;
                      if (!isElementOnScreen(el)) continue;
                      var r = el.getBoundingClientRect();
                      if (r.width >= 6 && r.height >= 6) return el;
                    }
                  } catch(e) {}
                }
                return null;
              }

              function dispatchFeedArrowKey(isNext, targetEl) {
                var keyName = isNext ? 'ArrowDown' : 'ArrowUp';
                var keyCode = isNext ? 40 : 38;
                var keyTarget = targetEl
                    || ((document.activeElement && document.activeElement !== document.body) ? document.activeElement : null)
                    || document.body || document.documentElement;
                try {
                  var kd = new KeyboardEvent('keydown', { key: keyName, code: keyName, keyCode: keyCode, which: keyCode, bubbles: true, cancelable: true });
                  var ku = new KeyboardEvent('keyup', { key: keyName, code: keyName, keyCode: keyCode, which: keyCode, bubbles: true, cancelable: true });
                  keyTarget.dispatchEvent(kd);
                  keyTarget.dispatchEvent(ku);
                } catch(e) {}
              }

              function adoptAfterBgSkip() {
                try {
                  if (isUserPausedRecently()) return 'USER_PAUSED';
                  var dyContainer = getDouyinActiveContainer();
                  var dyVid = dyContainer ? dyContainer.querySelector('video') : null;
                  var ttCard = getTikTokActiveCard();
                  var ttMedia = ttCard ? (ttCard.querySelector('video') || ttCard.querySelector('audio')) : null;
                  var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
                  var best = null;
                  // On TikTok Photo/Slideshow cards, audio lives in <audio> with zero <video> inside ttCard:
                  // adopt ttMedia directly so we never fall back to the previous off-screen <video>.
                  if (isTikTokHost && ttMedia && ttMedia.isConnected && ttMedia.tagName === 'AUDIO') {
                    best = ttMedia;
                  }
                  var bestScore = -1;
                  for (var i = 0; !best && i < vids.length; i++) {
                    var v = vids[i];
                    var m = getVideoVisMetrics(v);
                    var normVis = (m && m.ratio > 0) ? m.ratio : 0;
                    var isCardActive = !!(dyVid && v === dyVid) || !!(ttMedia && v === ttMedia);
                    if (normVis <= 0 && !isCardActive) continue;
                    var isNewEl = (v !== bgSkipBeforeVideo);
                    var srcNow = v.currentSrc || v.src || '';
                    var isNewSrc = !!(srcNow && srcNow !== bgSkipBeforeSrc);
                    var total = normVis
                        + (isCardActive ? 1.20 : 0)
                        + (isNewEl ? 0.65 : 0)
                        + (isNewSrc ? 0.45 : 0)
                        + (!v.paused ? 0.40 : 0);
                    if (total > bestScore) {
                      bestScore = total;
                      best = v;
                    }
                  }
                  if (!best && dyVid && dyVid.isConnected) best = dyVid;
                  if (!best && ttMedia && ttMedia.isConnected) best = ttMedia;
                  if (!best) {
                    for (var k = 0; k < vids.length; k++) {
                      if (!vids[k].paused && vids[k] !== bgSkipBeforeVideo) { best = vids[k]; break; }
                    }
                  }
                  if (!best) {
                    for (var pIdx = 0; pIdx < vids.length; pIdx++) {
                      if (!vids[pIdx].paused) { best = vids[pIdx]; break; }
                    }
                  }
                  if (!best && vids.length) best = vids[0];
                  if (!best) {
                    var auds = document.querySelectorAll('audio');
                    if (auds && auds.length) best = auds[0];
                  }
                  // On Douyin, if feed-active-video already points to a new video different from bgSkipBeforeVideo,
                  // lock onto it directly so we never re-start the outgoing clip.
                  if (isDouyinHost && dyVid && dyVid.isConnected && dyVid !== bgSkipBeforeVideo) {
                    best = dyVid;
                  }
                  if (!best) return 'NO_BEST';
                  // On Facebook Reels background skips, guarantee the adopted Reel card is snapped dead-center
                  // so Chromium never leaves the feed partially scrolled between two Reels.
                  if (isFacebookHost && best.tagName === 'VIDEO') {
                    try {
                      var fbM = getVideoVisMetrics(best);
                      if (!fbM || fbM.ratio < 0.80) {
                        best.scrollIntoView({ behavior: 'instant', block: 'center' });
                      }
                    } catch(e) {}
                  }
                  // Hard single-producer lock: pause & internally mute EVERY other <video>/<audio> in the DOM
                  // before unmuting/playing `best` so Douyin/Instagram/Facebook can NEVER play overlapping audio.
                  try {
                    var allMedia = document.querySelectorAll('video, audio');
                    for (var am = 0; am < allMedia.length; am++) {
                      var other = allMedia[am];
                      if (other === best) continue;
                      try { if (!other.paused) other.pause(); } catch(e) {}
                      try { if (!other.muted) muteVideoInternally(other); } catch(e) {}
                    }
                  } catch(e) {}
                  if (!best.__permataUserMuted) {
                    if (best.tagName === 'VIDEO') {
                      forceUnmuteVideo(best);
                      syncSiteUnmuteUi(best);
                    } else {
                      setNativeMuted(best, false);
                      setNativeVolume(best, 1.0);
                    }
                  }
                  if (best.paused) {
                    try {
                      var pr = best.play();
                      if (pr && pr.catch) pr.catch(function(){});
                    } catch(e) {}
                  }
                  if (best === activeVideo && best !== bgSkipBeforeVideo && !best.paused) {
                    return 'ALREADY_PLAYING';
                  }
                  activateMedia(best, true, true);
                  return 'ADOPTED';
                } catch(e) {
                  return 'ERR:' + e.message;
                }
              }

              function skipBackground(isNext) {
                try {
                  window.__permataUserPausedMs = 0;
                  lastBgSkipMs = Date.now();
                  steeringChangeSeq++;
                  lastSteeringChangeMs = lastBgSkipMs;
                  pendingFgReturnMediaResync = true;
                  lastSwipeOrScrollMs = lastBgSkipMs;
                  bgSkipWheelRetried = false;
                  bgSkipPauseResumes = 0;
                  bgSkipStep1Mode = '';
                  if (bgSkipPauseResumeTimer) { clearTimeout(bgSkipPauseResumeTimer); bgSkipPauseResumeTimer = null; }
                  bgSkipBeforeContainer = isDouyinHost ? getDouyinActiveContainer() : (isTikTokHost ? getTikTokActiveCard() : null);
                  bgSkipBeforeCardKey = isTikTokHost ? getTikTokCardKey(bgSkipBeforeContainer) : '';
                  var cardInitMedia = bgSkipBeforeContainer ? (bgSkipBeforeContainer.querySelector('video') || bgSkipBeforeContainer.querySelector('audio')) : null;
                  if (cardInitMedia && cardInitMedia.isConnected) {
                    bgSkipBeforeVideo = cardInitMedia;
                  } else if (activeVideo && activeVideo.isConnected) {
                    bgSkipBeforeVideo = activeVideo;
                  } else {
                    bgSkipBeforeVideo = null;
                  }
                  if (!bgSkipBeforeVideo) {
                    var allV = document.querySelectorAll('video, audio');
                    for (var i = 0; i < allV.length; i++) {
                      if (!allV[i].paused) { bgSkipBeforeVideo = allV[i]; break; }
                    }
                    if (!bgSkipBeforeVideo && allV.length) bgSkipBeforeVideo = allV[0];
                  }
                  bgSkipBeforeSrc = bgSkipBeforeVideo ? (bgSkipBeforeVideo.currentSrc || bgSkipBeforeVideo.src || '') : '';
                  bgSkipBeforeDuration = (bgSkipBeforeVideo && isFinite(bgSkipBeforeVideo.duration))
                      ? Math.round(bgSkipBeforeVideo.duration * 10) : 0;
                  bgSkipBeforePaused = bgSkipBeforeVideo ? !!bgSkipBeforeVideo.paused : true;
                  bgSkipBeforeHref = location.href || '';
                  bgSkipScrollEl = findBgScrollContainer(bgSkipBeforeVideo || bgSkipBeforeContainer);
                  bgSkipBeforeScroll = bgSkipScrollEl ? (bgSkipScrollEl.scrollTop || window.scrollY || 0) : (window.scrollY || 0);

                  // Strategy 1: Native vertical feed Next/Prev button (exact 1-clip step, zero double-skip).
                  // Do NOT run premature adoptAfterBgSkip() before verifyBgSkip() so we never re-play the outgoing clip mid-scroll.
                  var btn = findPlatformSkipButton(!!isNext);
                  if (btn) {
                    try { btn.click(); } catch(e) {}
                    bgSkipStep1Mode = 'BTN';
                    return 'BTN';
                  }

                  // Strategy 2: On TikTok, if vertical feed button is absent (e.g. LIVE/Photo/Ad card),
                  // advance directly via instant card snap + ArrowKey; on other hosts dispatch ArrowKey.
                  if (isTikTokHost) {
                    var directMode = advanceTikTokFeedDirect(!!isNext);
                    bgSkipStep1Mode = directMode;
                    return directMode;
                  }
                  var keyTarget = bgSkipBeforeContainer || (bgSkipBeforeVideo && bgSkipBeforeVideo.parentElement) || document.body || document.documentElement;
                  dispatchFeedArrowKey(!!isNext, keyTarget);
                  if (isDouyinHost) {
                    bgSkipStep1Mode = 'KEY_ONLY';
                    return 'KEY_ONLY';
                  }
                  try {
                    var wh = new WheelEvent('wheel', { deltaY: isNext ? 420 : -420, deltaMode: 0, bubbles: true, cancelable: true });
                    (bgSkipScrollEl || keyTarget).dispatchEvent(wh);
                  } catch(e) {}
                  if (isInstagramHost && bgSkipScrollEl) {
                    try {
                      var igStep = Math.round((bgSkipScrollEl.clientHeight || window.innerHeight || 800) * 0.96);
                      if (igStep > 120) {
                        var curTop = bgSkipScrollEl.scrollTop || 0;
                        bgSkipScrollEl.scrollTop = Math.max(0, curTop + (isNext ? igStep : -igStep));
                        bgSkipScrollEl.dispatchEvent(new Event('scroll', { bubbles: true }));
                      }
                    } catch(e) {}
                  }
                  bgSkipStep1Mode = 'KEY_WHEEL';
                  return 'KEY_WHEEL';
                } catch(e) {
                  return 'ERR:' + e.message;
                }
              }

              function advanceTikTokFeedDirect(isNext) {
                try {
                  if (bgSkipBeforeVideo && !bgSkipBeforeVideo.paused) {
                    try { bgSkipBeforeVideo.pause(); } catch(e) {}
                  }
                  var cards = getTikTokOrderedCards();
                  var curCard = getTikTokActiveCard() || bgSkipBeforeContainer;
                  var curIdx = -1;
                  for (var i = 0; i < cards.length; i++) {
                    if (cards[i].el === curCard) { curIdx = i; break; }
                  }
                  var nextIdx = (curIdx >= 0) ? (curIdx + (isNext ? 1 : -1)) : -1;
                  var targetCard = (nextIdx >= 0 && nextIdx < cards.length) ? cards[nextIdx].el : null;
                  var scrollEl = findBgScrollContainer(curCard || bgSkipBeforeVideo);
                  bgSkipScrollEl = scrollEl;

                  // Dispatch ArrowDown/ArrowUp so TikTok's React feed controller updates its active index
                  dispatchFeedArrowKey(!!isNext, document.body || document.documentElement);

                  if (targetCard && targetCard.isConnected) {
                    try {
                      if (scrollEl && scrollEl !== document.body && scrollEl !== document.documentElement) {
                        var sr = scrollEl.getBoundingClientRect();
                        var tr = targetCard.getBoundingClientRect();
                        var delta = Math.round(tr.top - sr.top);
                        if (Math.abs(delta) > 40) {
                          scrollEl.scrollTop = Math.max(0, (scrollEl.scrollTop || 0) + delta);
                        } else {
                          targetCard.scrollIntoView({ behavior: 'instant', block: 'start' });
                        }
                      } else {
                        targetCard.scrollIntoView({ behavior: 'instant', block: 'start' });
                      }
                    } catch(se) {
                      try { targetCard.scrollIntoView(true); } catch(se2) {}
                    }
                    try { (scrollEl || window).dispatchEvent(new Event('scroll', { bubbles: true })); } catch(e) {}
                    return 'TT_CARD_SNAP';
                  }

                  // Fallback when virtualized list has not mounted the adjacent card yet
                  var stepPx = Math.round(((scrollEl && scrollEl.clientHeight) || window.innerHeight || 800) * 0.94);
                  if (scrollEl) {
                    scrollEl.scrollTop = Math.max(0, (scrollEl.scrollTop || 0) + (isNext ? stepPx : -stepPx));
                    try { scrollEl.dispatchEvent(new Event('scroll', { bubbles: true })); } catch(e) {}
                  } else {
                    window.scrollBy({ top: isNext ? stepPx : -stepPx, behavior: 'instant' });
                  }
                  return 'TT_SCROLL_STEP';
                } catch(e) {
                  return 'KEY_ONLY';
                }
              }

              function verifyBgSkip(isNext) {
                try {
                  var curScroll = bgSkipScrollEl ? (bgSkipScrollEl.scrollTop || window.scrollY || 0) : (window.scrollY || 0);
                  var scrollMoved = Math.abs(curScroll - bgSkipBeforeScroll) > 60;
                  var hrefChanged = (location.href || '') !== bgSkipBeforeHref;
                  var curContainer = isDouyinHost ? getDouyinActiveContainer() : (isTikTokHost ? getTikTokActiveCard() : null);
                  var curCardKey = isTikTokHost ? getTikTokCardKey(curContainer) : '';
                  var containerChanged = !!(curContainer && bgSkipBeforeContainer && curContainer !== bgSkipBeforeContainer)
                      || !!(isTikTokHost && curCardKey && bgSkipBeforeCardKey && curCardKey !== bgSkipBeforeCardKey);
                  var containerMedia = curContainer ? (curContainer.querySelector('video') || curContainer.querySelector('audio')) : null;

                  var curVid = (containerMedia && containerMedia.isConnected) ? containerMedia : null;
                  if (!curVid) {
                    var vids = document.querySelectorAll('video');
                    var bestRatio = -1;
                    for (var i = 0; i < vids.length; i++) {
                      var m = getVideoVisMetrics(vids[i]);
                      if (!vids[i].paused && m.ratio > bestRatio) { bestRatio = m.ratio; curVid = vids[i]; }
                    }
                    if (!curVid) {
                      var bestAll = -1;
                      for (var j = 0; j < vids.length; j++) {
                        var m2 = getVideoVisMetrics(vids[j]);
                        if (m2.ratio > bestAll) { bestAll = m2.ratio; curVid = vids[j]; }
                      }
                    }
                  }
                  var curSrc = curVid ? (curVid.currentSrc || curVid.src || '') : '';
                  var curDur = (curVid && isFinite(curVid.duration)) ? Math.round(curVid.duration * 10) : 0;
                  var durChanged = (curDur > 0 && bgSkipBeforeDuration > 0 && curDur !== bgSkipBeforeDuration);
                  var prevDisconnected = !!(bgSkipBeforeVideo && !bgSkipBeforeVideo.isConnected);
                  var prevTransitioned = (!bgSkipBeforePaused && bgSkipBeforeVideo && bgSkipBeforeVideo.paused);
                  var videoChanged = containerChanged
                      || prevDisconnected
                      || (curVid && curVid !== bgSkipBeforeVideo)
                      || (curSrc && curSrc !== bgSkipBeforeSrc)
                      || durChanged
                      || prevTransitioned;

                  if (scrollMoved || hrefChanged || videoChanged) {
                    adoptAfterBgSkip();
                    setTimeout(adoptAfterBgSkip, 420);
                    if (isDouyinHost || isTikTokHost || prevTransitioned) setTimeout(adoptAfterBgSkip, 950);
                    return 'CHANGED';
                  }

                  // Stage-2 JS retry before falling back to hardware touch swipe:
                  // - Douyin: one clean WheelEvent after ArrowKey.
                  // - TikTok: when BTN click stalled on a Photo/LIVE/Sponsored card or throttled smooth-scroll,
                  //   perform deterministic instant card snap + ArrowKey (zero smooth-scroll stall).
                  if (isDouyinHost && !bgSkipWheelRetried) {
                    bgSkipWheelRetried = true;
                    try {
                      var wTarget = curContainer || bgSkipBeforeContainer || bgSkipScrollEl || document.body || document.documentElement;
                      var whRetry = new WheelEvent('wheel', { deltaY: isNext ? 480 : -480, deltaMode: 0, bubbles: true, cancelable: true });
                      wTarget.dispatchEvent(whRetry);
                    } catch(e) {}
                    return 'NEED_WHEEL_RETRY';
                  }
                  if (isTikTokHost && !bgSkipWheelRetried) {
                    bgSkipWheelRetried = true;
                    advanceTikTokFeedDirect(!!isNext);
                    return 'NEED_JS_RETRY';
                  }

                  // If still unchanged at feed boundary (e.g. PREV at clip #0) and paused, keep current clip playing
                  if ((isDouyinHost || isTikTokHost) && curVid && curVid.paused && !isUserPausedRecently()) {
                    adoptAfterBgSkip();
                  }

                  // Never fire behavior:'smooth' scrollBy right before NEED_TOUCH_SWIPE: Android ACTION_DOWN
                  // immediately aborts smooth scrolling and turns the gesture into a center tap-to-pause.
                  return 'NEED_TOUCH_SWIPE';
                } catch(e) {
                  return 'NEED_TOUCH_SWIPE';
                }
              }

              function untrapVideoAncestors(v) {
                if (!cinemaFsArmed || isDouyinHost || isFacebookHost || !(isTikTokHost || isInstagramHost)) return;
                if (!v || !v.isConnected || v.__permataFsUntrapped) return;
                v.__permataFsUntrapped = true;
                try {
                  var cur = v.parentElement;
                  var depth = 0;
                  while (cur && depth < 6 && cur !== document.body && cur !== document.documentElement) {
                    var role = cur.getAttribute ? (cur.getAttribute('role') || '') : '';
                    if (role === 'main') break;
                    var cs = window.getComputedStyle(cur);
                    var ov = cs ? (cs.overflowY || cs.overflow || '') : '';
                    if ((ov.indexOf('auto') !== -1 || ov.indexOf('scroll') !== -1 || ov.indexOf('overlay') !== -1)
                        && cur.scrollHeight > cur.clientHeight + 80) {
                      break;
                    }
                    var r = cur.getBoundingClientRect();
                    if (r.height >= 160 && r.width >= 120) {
                      cur.setAttribute('data-permata-fs-card', '1');
                    }
                    cur = cur.parentElement;
                    depth++;
                  }
                } catch(e) {}
              }

              function hideDesktopSidebarsOnce() {
                if (!cinemaFsArmed || isDouyinHost || isFacebookHost || !(isTikTokHost || isInstagramHost)) return;
                try {
                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var skipSel = '[aria-label="Next Card" i], [aria-label="Previous Card" i], [aria-label*="Go to next video" i], [aria-label*="Go to previous video" i], [data-e2e="arrow-down"], [data-e2e="arrow-up"]';
                  var blocks = document.querySelectorAll('aside, nav, [role="navigation"], [role="complementary"], div[data-e2e*="nav"]');
                  for (var i = 0; i < blocks.length; i++) {
                    var b = blocks[i];
                    if (!b || !b.isConnected || b.querySelector('video') || b.querySelector(skipSel)) continue;
                    var r = b.getBoundingClientRect();
                    if (r.width >= 48 && r.width <= 360 && r.height >= vh * 0.45 && (r.left <= 16 || r.right >= vw - 16)) {
                      b.setAttribute('data-permata-fs-hide', '1');
                    }
                  }
                  if (activeVideo && activeVideo.isConnected) {
                    var p = activeVideo.parentElement;
                    for (var d = 0; d < 10 && p && p !== document.body && p !== document.documentElement; d++, p = p.parentElement) {
                      var pcs = window.getComputedStyle(p);
                      var ml = pcs ? parseFloat(pcs.marginLeft) : 0;
                      var pl = pcs ? parseFloat(pcs.paddingLeft) : 0;
                      if ((ml >= 48 && ml <= 360) || (pl >= 48 && pl <= 360)) {
                        p.setAttribute('data-permata-fs-expand', '1');
                      }
                    }
                  }
                } catch(e) {}
              }

              function reclaimFacebookHeaderGap() {
                if (!cinemaFsArmed || !isFacebookHost || isPageHidden()) return 0;
                try {
                  var vw = window.innerWidth || document.documentElement.clientWidth || 0;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 0;
                  if (vw < 200 || vh < 200) return 0;

                  var curV = (activeVideo && activeVideo.isConnected) ? activeVideo : null;
                  if (!curV) {
                    var vids = document.getElementsByTagName('video');
                    var bestSc = 0;
                    for (var i = 0; i < vids.length; i++) {
                      var sc = getVideoVisibilityScore(vids[i]);
                      if (sc > bestSc) { bestSc = sc; curV = vids[i]; }
                    }
                  }
                  var beforeTop = curV ? curV.getBoundingClientRect().top : -1;
                  var fixed = 0;

                  // Build candidate list: ancestors of active video (or [role="main"]) + [role="main"] + [role="dialog"]
                  var seen = [];
                  function addEl(el) {
                    if (!el || el === document.body || el === document.documentElement || el.nodeType !== 1) return;
                    if (seen.indexOf(el) === -1) seen.push(el);
                  }
                  var seed = curV ? curV.parentElement : document.querySelector('[role="main"]');
                  var walk = seed;
                  for (var d = 0; d < 18 && walk && walk !== document.body && walk !== document.documentElement; d++, walk = walk.parentElement) {
                    addEl(walk);
                  }
                  var mains = document.querySelectorAll('[role="main"], [role="dialog"]');
                  for (var m = 0; m < mains.length; m++) addEl(mains[m]);

                  // 1. Hide empty top header spacer <div>s (56px fixed-header placeholder siblings)
                  for (var s = 0; s < seen.length; s++) {
                    var prev = seen[s].previousElementSibling;
                    for (var pSteps = 0; pSteps < 2 && prev; pSteps++, prev = prev.previousElementSibling) {
                      if (prev.getAttribute('data-permata-fs-hide') === '1') continue;
                      if (prev.querySelector && prev.querySelector('video')) continue;
                      var pr = prev.getBoundingClientRect();
                      if (pr.width >= vw * 0.80 && pr.height >= 28 && pr.height <= 96 && pr.top >= -8 && pr.top <= 24) {
                        var isBanner = (prev.getAttribute('role') === 'banner');
                        var hasInteractive = !!(prev.querySelector && prev.querySelector('button, a, input'));
                        var txtLen = (prev.textContent || '').trim().length;
                        if (isBanner || (!hasInteractive && txtLen === 0)) {
                          prev.setAttribute('data-permata-fs-hide', '1');
                          fixed++;
                        }
                      }
                    }
                  }

                  // 2. Reclaim top/padding/margin & calc(100vh - 56px) height ONLY on outer layout shells
                  //    (strictly skips <video> and its immediate parent so landscape aspect-ratio boxes stay intact).
                  var directVideoParent = curV ? curV.parentElement : null;
                  for (var k = 0; k < seen.length; k++) {
                    var el = seen[k];
                    if (el === curV || el === directVideoParent) continue;
                    var r = el.getBoundingClientRect();
                    if (r.width <= 0 || r.height <= 0) continue;
                    var isOuterWideShell = (r.width >= vw * 0.82 && r.height >= vh * 0.62);
                    var isTallCardShell = (r.width >= vw * 0.40 && r.height >= vh * 0.72 && r.height <= vh - 16);
                    if (!isOuterWideShell && !isTallCardShell) continue;

                    var cs = window.getComputedStyle(el);
                    if (!cs) continue;
                    var topPx = parseFloat(cs.top);
                    var ptPx = parseFloat(cs.paddingTop);
                    var pbPx = parseFloat(cs.paddingBottom);
                    var mtPx = parseFloat(cs.marginTop);
                    var mbPx = parseFloat(cs.marginBottom);

                    if (isOuterWideShell) {
                      if (cs.position !== 'static' && isFinite(topPx) && topPx >= 8 && topPx <= 96
                          && el.getAttribute('data-permata-fb-top0') !== '1') {
                        el.setAttribute('data-permata-fb-top0', '1');
                        fixed++;
                      }
                      if (isFinite(ptPx) && ptPx >= 8 && ptPx <= 96
                          && el.getAttribute('data-permata-fb-pt0') !== '1') {
                        el.setAttribute('data-permata-fb-pt0', '1');
                        fixed++;
                      }
                      if (isFinite(pbPx) && pbPx >= 8 && pbPx <= 32
                          && el.getAttribute('data-permata-fb-pb0') !== '1') {
                        el.setAttribute('data-permata-fb-pb0', '1');
                        fixed++;
                      }
                      if (isFinite(mtPx) && mtPx >= 8 && mtPx <= 96
                          && el.getAttribute('data-permata-fb-mt0') !== '1') {
                        el.setAttribute('data-permata-fb-mt0', '1');
                        fixed++;
                      }
                      if (isFinite(mbPx) && mbPx >= 8 && mbPx <= 32
                          && el.getAttribute('data-permata-fb-mb0') !== '1') {
                        el.setAttribute('data-permata-fb-mb0', '1');
                        fixed++;
                      }
                      if (r.height >= vh - 110 && r.height <= vh - 12
                          && el.getAttribute('data-permata-fb-fullh') !== '1') {
                        el.setAttribute('data-permata-fb-fullh', '1');
                        fixed++;
                      }
                    } else if (isTallCardShell) {
                      // Tall Reels card shell (~75-92% vh, e.g. calc(100vh - 56px - 32px)) without touching width
                      if (isFinite(mtPx) && mtPx >= 8 && mtPx <= 96
                          && el.getAttribute('data-permata-fb-mt0') !== '1') {
                        el.setAttribute('data-permata-fb-mt0', '1');
                        fixed++;
                      }
                      if (isFinite(mbPx) && mbPx >= 8 && mbPx <= 32
                          && el.getAttribute('data-permata-fb-mb0') !== '1') {
                        el.setAttribute('data-permata-fb-mb0', '1');
                        fixed++;
                      }
                      if (isFinite(ptPx) && ptPx >= 8 && ptPx <= 96
                          && el.getAttribute('data-permata-fb-pt0') !== '1') {
                        el.setAttribute('data-permata-fb-pt0', '1');
                        fixed++;
                      }
                      if (isFinite(pbPx) && pbPx >= 8 && pbPx <= 32
                          && el.getAttribute('data-permata-fb-pb0') !== '1') {
                        el.setAttribute('data-permata-fb-pb0', '1');
                        fixed++;
                      }
                      if (r.height >= vh - 110 && r.height <= vh - 16
                          && el.getAttribute('data-permata-fb-fullh') !== '1') {
                        el.setAttribute('data-permata-fb-fullh', '1');
                        fixed++;
                      }
                    }
                  }

                  // 3. Hide top-left 'X' close button + 'Reels' heading label without touching modals or video
                  try {
                    var closeBtns = document.querySelectorAll('button, [role="button"], a[role="link"]');
                    for (var cIdx = 0; cIdx < closeBtns.length; cIdx++) {
                      var cb = closeBtns[cIdx];
                      if (!cb || !cb.isConnected || cb.getAttribute('data-permata-fs-hide') === '1') continue;
                      if (cb.querySelector && cb.querySelector('video')) continue;
                      var cbLbl = ((cb.getAttribute('aria-label') || '') + ' ' + (cb.getAttribute('title') || '')).trim();
                      if (!/^(close|close video|exit|back|关闭|tutup)/i.test(cbLbl)) continue;
                      var cbr = cb.getBoundingClientRect();
                      if (cbr.width > 0 && cbr.height > 0 && cbr.width <= 84 && cbr.height <= 84
                          && cbr.left >= -8 && cbr.left <= vw * 0.25 && cbr.top >= -8 && cbr.top <= 140) {
                        cb.setAttribute('data-permata-fs-hide', '1');
                      }
                    }
                    var lblEls = document.querySelectorAll('h1, h2, h3, [role="heading"], span, div, a');
                    for (var lIdx = 0; lIdx < lblEls.length; lIdx++) {
                      var le = lblEls[lIdx];
                      if (!le || !le.isConnected || le.getAttribute('data-permata-fs-hide') === '1') continue;
                      if (le.childElementCount > 1 || (le.querySelector && le.querySelector('video'))) continue;
                      var lt = (le.textContent || '').trim();
                      if (!/^reels$/i.test(lt)) continue;
                      var lr = le.getBoundingClientRect();
                      if (lr.width > 0 && lr.height > 0 && lr.width <= 220 && lr.height <= 80
                          && lr.left >= -8 && lr.left <= vw * 0.30 && lr.top >= -8 && lr.top <= 140) {
                        le.setAttribute('data-permata-fs-hide', '1');
                        var lp = le.parentElement;
                        if (lp && lp !== document.body && lp.getAttribute('data-permata-fs-hide') !== '1'
                            && !(lp.querySelector && lp.querySelector('video'))) {
                          var lpr = lp.getBoundingClientRect();
                          if (lpr.width > 0 && lpr.width <= 320 && lpr.height > 0 && lpr.height <= 96
                              && lpr.left >= -8 && lpr.left <= vw * 0.25 && lpr.top >= -8 && lpr.top <= 140) {
                            lp.setAttribute('data-permata-fs-hide', '1');
                          }
                        }
                      }
                    }
                  } catch(eHdr) {}

                  // 4. Strip rounded corners (border-radius:0) from video, its clipping ancestors, and card overlays
                  //    (zero layout/aspect-ratio mutation; keeps circular action buttons untouched).
                  try {
                    if (curV && curV.isConnected) {
                      var vr = curV.getBoundingClientRect();
                      var rp = curV.parentElement;
                      for (var rd = 0; rd < 12 && rp && rp !== document.body && rp !== document.documentElement; rd++, rp = rp.parentElement) {
                        if (rp.getAttribute('data-permata-fb-noradius') !== '1') {
                          var rcs = window.getComputedStyle(rp);
                          if (rcs && (parseFloat(rcs.borderTopLeftRadius) > 0 || parseFloat(rcs.borderTopRightRadius) > 0
                              || parseFloat(rcs.borderBottomLeftRadius) > 0 || parseFloat(rcs.borderBottomRightRadius) > 0)) {
                            rp.setAttribute('data-permata-fb-noradius', '1');
                          }
                        }
                        if (rd < 4 && vr.width > 120 && rp.children) {
                          for (var ch = 0; ch < rp.children.length; ch++) {
                            var sib = rp.children[ch];
                            if (!sib || sib === curV || sib.getAttribute('data-permata-fb-noradius') === '1') continue;
                            var sr = sib.getBoundingClientRect();
                            if (sr.width >= vr.width * 0.50 && sr.width > 80 && sr.height >= 40) {
                              var scs = window.getComputedStyle(sib);
                              if (scs && (parseFloat(scs.borderTopLeftRadius) > 0 || parseFloat(scs.borderTopRightRadius) > 0
                                  || parseFloat(scs.borderBottomLeftRadius) > 0 || parseFloat(scs.borderBottomRightRadius) > 0)) {
                                sib.setAttribute('data-permata-fb-noradius', '1');
                              }
                            }
                          }
                        }
                      }
                    }
                  } catch(eRad) {}

                  if (fixed > 0) {
                    if (!fbReclaimLogged) {
                      fbReclaimLogged = true;
                      var afterTop = curV ? curV.getBoundingClientRect().top : -1;
                      logSync('fb_header_reclaimed_t' + Math.round(beforeTop) + '_to_' + Math.round(afterTop), Math.round(beforeTop - afterTop), fixed);
                    }
                    isDispatchingFbResize = true;
                    try { window.dispatchEvent(new Event('resize')); } catch(re) {} finally { isDispatchingFbResize = false; }
                  }
                  return fixed;
                } catch(e) { return 0; }
              }

              function armCinemaFullScreen() {
                if (isDouyinHost || !(isTikTokHost || isInstagramHost || isFacebookHost)) return 'SKIP_HOST';
                if (cinemaFsArmed) {
                  if (isFacebookHost) {
                    reclaimFacebookHeaderGap();
                  } else if (activeVideo && activeVideo.isConnected) {
                    untrapVideoAncestors(activeVideo);
                  }
                  return 'ALREADY_ARMED';
                }
                cinemaFsArmed = true;
                try {
                  if (!document.getElementById('permata-cinema-fs-css')) {
                    var css =
                      'html, body { background: #000000 !important; margin: 0 !important; padding: 0 !important; }' +
                      '[data-permata-fs-hide="1"] { display: none !important; width: 0 !important; height: 0 !important; opacity: 0 !important; pointer-events: none !important; }' +
                      '[data-permata-fs-expand="1"] { margin-left: 0 !important; padding-left: 0 !important; left: 0 !important; width: 100vw !important; max-width: 100vw !important; }' +
                      '[data-permata-fs-card="1"] { height: 100vh !important; max-height: 100vh !important; max-width: 100vw !important; margin-top: 0 !important; margin-bottom: 0 !important; padding-top: 0 !important; padding-bottom: 0 !important; border-radius: 0 !important; background: #000000 !important; }' +
                      '[data-permata-fs-card="1"] video { width: 100% !important; height: 100% !important; max-width: 100vw !important; max-height: 100vh !important; object-fit: contain !important; background: #000000 !important; border-radius: 0 !important; }';
                    if (isTikTokHost) {
                      css +=
                        '#app-header, header, aside, nav, [role="navigation"], [data-e2e="nav-side-bar"],' +
                        '[data-e2e="nav-login"], [data-e2e="browse-login"], [data-e2e="top-login-button"], [data-e2e="nav-more-menu"],' +
                        '[data-e2e="video-author-avatar"], [data-e2e="video-desc"], [data-e2e="video-music"], [data-e2e="sponsored-label"], [data-e2e="follow-button"] {' +
                        '  display: none !important; width: 0 !important; height: 0 !important; opacity: 0 !important; pointer-events: none !important;' +
                        '}' +
                        'main, #main-content-homepage_hot, #column-list-container, [data-e2e="recommend-list-container"] {' +
                        '  margin: 0 !important; padding: 0 !important; width: 100vw !important; max-width: 100vw !important; left: 0 !important; right: 0 !important; background: #000000 !important;' +
                        '}' +
                        'article[data-e2e="recommend-list-item-container"], [data-e2e="recommend-list-item-container"], article[data-scroll-index], div[id^="column-item-video-container-"] {' +
                        '  height: 100vh !important; min-height: 100vh !important; max-height: 100vh !important; width: 100vw !important; max-width: 100vw !important; margin: 0 !important; padding: 0 !important; background: #000000 !important;' +
                        '}' +
                        'article video { width: 100% !important; height: 100% !important; max-width: 100vw !important; max-height: 100vh !important; object-fit: contain !important; background: #000000 !important; border-radius: 0 !important; }' +
                        '[data-e2e="video-progress-bar"], [class*="DivSeekBarContainer"], [class*="DivMusicDisc"], [role="progressbar"] { opacity: 0 !important; pointer-events: none !important; animation-play-state: paused !important; }' +
                        'button[data-e2e="arrow-down"], button[data-e2e="arrow-up"], button[aria-label*="Go to next video" i], button[aria-label*="Go to previous video" i] { opacity: 0.08 !important; }';
                    } else if (isInstagramHost) {
                      css +=
                        'header, nav, aside, [role="navigation"], [role="banner"] {' +
                        '  display: none !important; width: 0 !important; height: 0 !important; opacity: 0 !important; pointer-events: none !important;' +
                        '}' +
                        'main, [role="main"] {' +
                        '  margin-left: 0 !important; margin-right: 0 !important; padding: 0 !important; width: 100vw !important; max-width: 100vw !important; background: #000000 !important;' +
                        '}' +
                        '[role="progressbar"] { opacity: 0 !important; pointer-events: none !important; animation-play-state: paused !important; }';
                    } else if (isFacebookHost) {
                      // Surgical Facebook Reels Cinema CSS: zero Comet's --header-height variable, hide
                      // the top banner & right comment panel, and expose outer-shell height/offset hooks
                      // without touching inner <video> aspect-ratio wrappers.
                      css +=
                        ':root, html, body { --header-height: 0px !important; --topbar-height: 0px !important; }' +
                        '[role="banner"], [role="complementary"] {' +
                        '  display: none !important; width: 0 !important; height: 0 !important; opacity: 0 !important; pointer-events: none !important;' +
                        '}' +
                        '[data-permata-fb-top0="1"] { top: 0 !important; inset-block-start: 0 !important; }' +
                        '[data-permata-fb-pt0="1"] { padding-top: 0 !important; }' +
                        '[data-permata-fb-pb0="1"] { padding-bottom: 0 !important; }' +
                        '[data-permata-fb-mt0="1"] { margin-top: 0 !important; }' +
                        '[data-permata-fb-mb0="1"] { margin-bottom: 0 !important; }' +
                        '[data-permata-fb-fullh="1"] { height: 100vh !important; min-height: 100vh !important; max-height: 100vh !important; }' +
                        'video, [data-permata-fb-noradius="1"] { border-radius: 0 !important; -webkit-border-radius: 0 !important; }' +
                        '[role="progressbar"], [aria-label*="Seek" i], [aria-label*="Video time" i] { opacity: 0 !important; pointer-events: none !important; animation-play-state: paused !important; }' +
                        '[aria-label="Next Card" i], [aria-label="Previous Card" i], [aria-label*="Next reel" i], [aria-label*="Previous reel" i] { opacity: 0.08 !important; }';
                    }
                    var fsStyle = document.createElement('style');
                    fsStyle.id = 'permata-cinema-fs-css';
                    fsStyle.textContent = css;
                    (document.head || document.documentElement).appendChild(fsStyle);
                  }
                  if (isFacebookHost) {
                    reclaimFacebookHeaderGap();
                    setTimeout(reclaimFacebookHeaderGap, 240);
                    setTimeout(reclaimFacebookHeaderGap, 700);
                    if (!fbResizeBound) {
                      fbResizeBound = true;
                      window.addEventListener('resize', function() {
                        if (isDispatchingFbResize || !cinemaFsArmed || isPageHidden()) return;
                        if (fbResizeTimer) clearTimeout(fbResizeTimer);
                        fbResizeTimer = setTimeout(function() {
                          fbResizeTimer = null;
                          reclaimFacebookHeaderGap();
                        }, 120);
                      });
                    }
                  } else {
                    hideDesktopSidebarsOnce();
                    var curV = (activeVideo && activeVideo.isConnected) ? activeVideo : null;
                    if (!curV) {
                      var allV = document.getElementsByTagName('video');
                      var bestSc = 0;
                      for (var k = 0; k < allV.length; k++) {
                        var sc = getVideoVisibilityScore(allV[k]);
                        if (sc > bestSc) { bestSc = sc; curV = allV[k]; }
                      }
                    }
                    if (curV) {
                      untrapVideoAncestors(curV);
                      try { curV.scrollIntoView({ behavior: 'instant', block: 'center' }); } catch(se) {}
                    }
                  }
                  logSync('cinema_fs_armed', 0, 0);
                  return 'CINEMA_FS_ARMED';
                } catch(e) {
                  return 'ERR:' + e.message;
                }
              }

              function skipForeground(isNext) {
                if (isDouyinHost || !isTikTokHost) return 'NEED_TOUCH_SWIPE';
                try {
                  window.__permataUserPausedMs = 0;
                  lastSwipeOrScrollMs = Date.now();
                  fgSkipBeforeContainer = isTikTokHost ? getTikTokActiveCard() : null;
                  fgSkipBeforeCardKey = isTikTokHost ? getTikTokCardKey(fgSkipBeforeContainer) : '';
                  var initM = fgSkipBeforeContainer ? (fgSkipBeforeContainer.querySelector('video') || fgSkipBeforeContainer.querySelector('audio')) : null;
                  fgSkipBeforeVideo = (initM && initM.isConnected) ? initM : ((activeVideo && activeVideo.isConnected) ? activeVideo : null);
                  fgSkipBeforeSrc = fgSkipBeforeVideo ? (fgSkipBeforeVideo.currentSrc || fgSkipBeforeVideo.src || '') : '';
                  fgSkipBeforeHref = location.href || '';
                  fgSkipScrollEl = findBgScrollContainer(fgSkipBeforeVideo || fgSkipBeforeContainer);
                  fgSkipBeforeScroll = fgSkipScrollEl ? (fgSkipScrollEl.scrollTop || window.scrollY || 0) : (window.scrollY || 0);

                  var btn = findPlatformSkipButton(!!isNext);
                  if (btn) {
                    try { btn.click(); } catch(e) {}
                    return 'FG_BTN';
                  }
                  return 'NEED_TOUCH_SWIPE';
                } catch(e) {
                  return 'NEED_TOUCH_SWIPE';
                }
              }

              function verifyFgSkip(isNext) {
                try {
                  var curScroll = fgSkipScrollEl ? (fgSkipScrollEl.scrollTop || window.scrollY || 0) : (window.scrollY || 0);
                  var scrollMoved = Math.abs(curScroll - fgSkipBeforeScroll) > 60;
                  var hrefChanged = (location.href || '') !== fgSkipBeforeHref;
                  var curC = isTikTokHost ? getTikTokActiveCard() : null;
                  var curKey = isTikTokHost ? getTikTokCardKey(curC) : '';
                  var containerChanged = !!(curC && fgSkipBeforeContainer && curC !== fgSkipBeforeContainer)
                      || !!(isTikTokHost && curKey && fgSkipBeforeCardKey && curKey !== fgSkipBeforeCardKey);
                  var curV = null;
                  var vids = document.getElementsByTagName('video');
                  var bestSc = 0;
                  for (var i = 0; i < vids.length; i++) {
                    var sc = getVideoVisibilityScore(vids[i]);
                    if (sc > bestSc) { bestSc = sc; curV = vids[i]; }
                  }
                  var curSrc = curV ? (curV.currentSrc || curV.src || '') : '';
                  var prevDisconnected = !!(fgSkipBeforeVideo && !fgSkipBeforeVideo.isConnected);
                  var videoChanged = containerChanged || prevDisconnected
                      || (curV && curV !== fgSkipBeforeVideo)
                      || (curSrc && curSrc !== fgSkipBeforeSrc);
                  if (scrollMoved || hrefChanged || videoChanged) {
                    reconcileForegroundVideo('fg_btn');
                    if (cinemaFsArmed && curV) untrapVideoAncestors(curV);
                    return 'CHANGED';
                  }
                  return 'NEED_TOUCH_SWIPE';
                } catch(e) {
                  return 'NEED_TOUCH_SWIPE';
                }
              }

              logSync('engine_armed', routeLatencyMs, 0);
              window.__permataMediaEngineV65 = {
                ver: ENGINE_VER,
                ensureAttached: ensureAttached,
                setLayerHidden: setLayerHidden,
                onSurfaceResumed: onSurfaceResumed,
                armCinemaFullScreen: armCinemaFullScreen,
                notifySteeringMediaChange: notifySteeringMediaChange,
                skipForeground: skipForeground,
                verifyFgSkip: verifyFgSkip,
                skipBackground: skipBackground,
                verifyBgSkip: verifyBgSkip,
                adoptAfterBgSkip: adoptAfterBgSkip,
                pruneOffscreenMedia: pruneOffscreenMedia
              };
            })();
            """);
        view.evaluateJavascript(jsBuilder.toString().replace("__PWC_VER__", MODULE_VER), null);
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
        PermataWebView pv = (PermataWebView) view;
        pv.urlChanged(url);
        if (pv.getStandbyBridge() == null) {
            WebBrowserFragment.onBrowserWebViewUrlChanged(pv, url);
        }
        injectWebMediaSyncAndSmoothness(view, url);
    }

    @Override
    public boolean shouldOverrideUrlLoading(@NonNull WebView view,
                                            @NonNull WebResourceRequest request) {
        Uri url = request.getUrl();
        String scheme = url.getScheme();

        if ("permata".equals(scheme) && "audio".equals(url.getHost())) {
            if (url.getPath() != null && url.getPath().contains("flush")) {
                long holdMs = 240L;
                try {
                    String msParam = url.getQueryParameter("ms");
                    if (msParam != null) holdMs = Long.parseLong(msParam);
                } catch (Exception ignored) {}
                String reason = url.getQueryParameter("reason");
                WebBrowserFragment.flushWebAudioPipeline(view, holdMs, reason);
            }
            return true;
        }

        if ("permata".equals(scheme) && "cinema".equals(url.getHost())) {
            boolean enable = url.getPath() != null && url.getPath().contains("enter");
            WebBrowserFragment.setWebCinemaMode(view, enable);
            return true;
        }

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

    @Override
    public boolean onRenderProcessGone(@NonNull WebView view,
                                       @NonNull android.webkit.RenderProcessGoneDetail detail) {
        finishPageLoadPromise();
        finishRefreshSpinner();
        if (view instanceof PermataWebView pv) {
            WebBrowserFragment.handleRenderProcessGone(pv, detail.didCrash());
            return true;
        }
        return super.onRenderProcessGone(view, detail);
    }
}