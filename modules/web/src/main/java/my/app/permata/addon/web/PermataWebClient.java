package my.app.permata.addon.web;
// [PERMATA_VER] PWC-v6.62 | 2026-12-27 | Fix TikTok resumed /video/ page: strip right Sponsored/Comments black sidebar for true edge-to-edge full-screen + preserve exact-resume across @handle URL rewrite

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
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.util.Collections;
import java.util.WeakHashMap;

import my.app.permata.addon.web.yt.YoutubeFragment;
import my.app.permata.media.service.PermataMediaService;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.utils.async.FutureSupplier;
import my.app.utils.async.Promise;
import my.app.utils.function.BooleanConsumer;
import my.app.utils.log.Log;

public class PermataWebClient extends WebViewClientCompat {
    public static final String MODULE_VER = "PWC-v6.62";
    private static final WeakHashMap<WebView, Boolean> DOC_START_CODEC_GUARD_ATTACHED = new WeakHashMap<>();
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
                if (url != null && url.startsWith("http") && !StandbyBridge.isStandbyUrl(url)) {
                    PermataMediaService.onWebHostNavigated(url);
                }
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
        if (view.getClass() == PermataWebView.class && url != null && url.startsWith("http")
                && !StandbyBridge.isStandbyUrl(url) && !isYoutubeUri(Uri.parse(url))) {
            final String startUrl = url;
            injectEarlyCarCodecGuard(view, startUrl);
            if (isShortFormMediaUrl(url)) {
                mainHandler.postDelayed(() -> {
                    if (view.isAttachedToWindow()) injectWebMediaSyncAndSmoothness(view, startUrl);
                }, 300L);
                mainHandler.postDelayed(() -> {
                    if (view.isAttachedToWindow()) injectWebMediaSyncAndSmoothness(view, startUrl);
                }, 950L);
            }
        }
    }

    private static final String DOCUMENT_START_CAR_CODEC_GUARD_JS =
            "(function(){" +
            "try{" +
            "var b=window.AndroidMediaBridge;" +
            "if(!b||!b.isCarSession||!b.isCarSession())return;" +
            "if(window.__permataCarCodecGuardV660)return;" +
            "var h=(location.hostname||'').toLowerCase();" +
            "if(!h||h==='permata.local'||/(^|\\.)youtube\\.com$/.test(h)||h==='youtu.be')return;" +
            "window.__permataCarCodecGuardV660=true;" +
            "window.__permataCarCodecGuardV659=true;" +
            "window.__permataCarCodecGuardV653=true;" +
            "window.__permataBlockedCodecCount=window.__permataBlockedCodecCount||0;" +
            "window.__permataSoftSteerCodecCount=window.__permataSoftSteerCodecCount||0;" +
            "var isTT=/(^|\\.)tiktok\\.com$/.test(h);" +
            "var isReels=/(^|\\.)(instagram\\.com|facebook\\.com|fb\\.watch|fb\\.com)$/.test(h);" +
            "var isDY=/(^|\\.)(douyin\\.com|iesdouyin\\.com)$/.test(h);" +
            "var hardBlockRe=(isTT||isReels)?/(av01|codecs=[^;]*av1|hev1|hvc1|hevc|vp0?9|vp8)/i:(isDY?/(av01|codecs=[^;]*av1)/i:null);" +
            "var softSteerRe=/(av01|codecs=[^;]*av1|hev1|hvc1|hevc|vp0?9|vp8)/i;" +
            "var parseCodec=function(mime){" +
            "  var s=String(mime||'').toLowerCase();" +
            "  if(s.indexOf('video/')!==0)return '';" +
            "  if(/avc1|avc3|h264/.test(s))return 'avc1';" +
            "  if(/hvc1/.test(s))return 'hvc1';" +
            "  if(/hev1|hevc/.test(s))return 'hev1';" +
            "  if(/av01|av1/.test(s))return 'av01';" +
            "  if(/vp0?9/.test(s))return 'vp09';" +
            "  if(/vp8/.test(s))return 'vp8';" +
            "  var m=s.match(/codecs=[^a-z0-9]*([a-z0-9]+)/);" +
            "  return m?m[1].slice(0,8):'vid';" +
            "};" +
            "var wrapMse=function(Ctor){" +
            "  if(!Ctor)return;" +
            "  if(hardBlockRe&&typeof Ctor.isTypeSupported==='function'){" +
            "    var orig=Ctor.isTypeSupported.bind(Ctor);" +
            "    Ctor.isTypeSupported=function(t){" +
            "      try{if(t&&hardBlockRe.test(String(t))){window.__permataBlockedCodecCount++;return false;}}catch(e){}" +
            "      return orig(t);" +
            "    };" +
            "  }" +
            "  if(Ctor.prototype&&typeof Ctor.prototype.addSourceBuffer==='function'&&!Ctor.prototype.__permataSbHooked){" +
            "    Ctor.prototype.__permataSbHooked=true;" +
            "    var origAddSb=Ctor.prototype.addSourceBuffer;" +
            "    Ctor.prototype.addSourceBuffer=function(mime){" +
            "      try{var c=parseCodec(mime);if(c){window.__permataLastVideoCodec=c;window.__permataLastVideoCodecTs=Date.now();}}catch(e){}" +
            "      return origAddSb.apply(this,arguments);" +
            "    };" +
            "  }" +
            "};" +
            "wrapMse(window.MediaSource);" +
            "wrapMse(window.ManagedMediaSource);" +
            "if(hardBlockRe&&window.HTMLMediaElement&&HTMLMediaElement.prototype&&typeof HTMLMediaElement.prototype.canPlayType==='function'){" +
            "  var origCpt=HTMLMediaElement.prototype.canPlayType;" +
            "  HTMLMediaElement.prototype.canPlayType=function(t){" +
            "    try{if(t&&hardBlockRe.test(String(t))){window.__permataBlockedCodecCount++;return '';}}catch(e){}" +
            "    return origCpt.call(this,t);" +
            "  };" +
            "}" +
            "if(navigator.mediaCapabilities&&typeof navigator.mediaCapabilities.decodingInfo==='function'&&!window.__permataDocStartMcHooked){" +
            "  window.__permataDocStartMcHooked=true;" +
            "  var origDi=navigator.mediaCapabilities.decodingInfo.bind(navigator.mediaCapabilities);" +
            "  navigator.mediaCapabilities.decodingInfo=function(cfg){" +
            "    var ct='';" +
            "    try{ct=cfg&&cfg.video?String(cfg.video.contentType||''):'';}catch(e){}" +
            "    if(ct&&hardBlockRe&&hardBlockRe.test(ct)){" +
            "      window.__permataBlockedCodecCount++;" +
            "      return Promise.resolve({supported:false,smooth:false,powerEfficient:false});" +
            "    }" +
            "    var p=origDi(cfg);" +
            "    if(ct&&!hardBlockRe&&softSteerRe.test(ct)&&p&&typeof p.then==='function'){" +
            "      return p.then(function(info){" +
            "        if(!info||!info.supported)return info;" +
            "        window.__permataSoftSteerCodecCount++;" +
            "        return {supported:true,smooth:false,powerEfficient:false,keySystemAccess:info.keySystemAccess,configuration:info.configuration};" +
            "      });" +
            "    }" +
            "    return p;" +
            "  };" +
            "}" +
            "if(hardBlockRe&&window.VideoDecoder&&typeof window.VideoDecoder.isConfigSupported==='function'){" +
            "  var origVd=window.VideoDecoder.isConfigSupported.bind(window.VideoDecoder);" +
            "  window.VideoDecoder.isConfigSupported=function(cfg){" +
            "    try{" +
            "      var c=cfg&&cfg.codec?String(cfg.codec):'';" +
            "      if(c&&hardBlockRe.test(c)){" +
            "        window.__permataBlockedCodecCount++;" +
            "        return Promise.resolve({supported:false,config:cfg});" +
            "      }" +
            "    }catch(e){}" +
            "    return origVd(cfg);" +
            "  };" +
            "}" +
            "}catch(e){}" +
            "})();";

    public static void attachDocumentStartCarCodecGuard(@NonNull WebView view) {
        synchronized (DOC_START_CODEC_GUARD_ATTACHED) {
            if (Boolean.TRUE.equals(DOC_START_CODEC_GUARD_ATTACHED.get(view))) return;
            DOC_START_CODEC_GUARD_ATTACHED.put(view, Boolean.TRUE);
        }
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(
                        view,
                        DOCUMENT_START_CAR_CODEC_GUARD_JS,
                        Collections.singleton("*")
                );
                Log.i("[" + MODULE_VER + "] PermataWebClient: Document-start Car H.264 codec guard armed (WebViewCompat)");
            }
        } catch (Throwable t) {
            Log.w("[" + MODULE_VER + "] PermataWebClient: Document-start codec guard unavailable; using onPageStarted fallback | err=" + t.getMessage());
        }
    }

    private void injectEarlyCarCodecGuard(@NonNull WebView view, @Nullable String url) {
        if (url == null) return;
        try {
            view.evaluateJavascript(DOCUMENT_START_CAR_CODEC_GUARD_JS, null);
        } catch (Throwable ignored) {}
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

        StringBuilder jsBuilder = new StringBuilder(196_000);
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
                if (window.__permataMediaEngineV65.onUrlChanged) window.__permataMediaEngineV65.onUrlChanged();
                return;
              }

              var bridge = window.AndroidMediaBridge || null;
              var resumeBridge = window.PermataResumeBridge || null;
              var exactResumeCfg = null;
              var exactResumeSeekTargetSec = 0;
              var exactResumeSeekDone = true;
              var exactResumeSeekRetries = 0;
              var exactResumeStandaloneReturn = false;
              var exactResumeMainFeedUrl = '';
              var exactResumePlatform = '';
              var exactResumeReturnFired = false;
              var exactResumeActiveEl = null;
              var exactResumeMaxTimeSec = 0;
              var exactResumeStartSec = 0;
              var exactResumeArmedMs = 0;
              var exactResumeLastPosPushMs = 0;
              var exactResumeJustReturnedFeed = false;

              function getSimpleHostFamily(urlStr) {
                try {
                  var u = new URL(urlStr, location.origin);
                  var h = (u.hostname || '').toLowerCase().replace(/^www\\./, '');
                  if (h.indexOf('tiktok') !== -1) return 'tiktok';
                  if (h.indexOf('douyin') !== -1 || h.indexOf('iesdouyin') !== -1) return 'douyin';
                  if (h.indexOf('instagram') !== -1) return 'instagram';
                  if (h.indexOf('facebook') !== -1 || h.indexOf('fb.watch') !== -1 || h.indexOf('fb.com') !== -1) return 'facebook';
                  if (h.indexOf('bilibili') !== -1) return 'bilibili';
                  return h;
                } catch(e) { return ''; }
              }

              function extractNumericVideoId(urlStr) {
                if (!urlStr) return '';
                try {
                  var m = String(urlStr).match(/(?:\\/video\\/|\\/photo\\/|modal_id=|\\/reel\\/|\\/videos\\/|[?&]v=)(\\d{10,22})/);
                  return (m && m[1]) ? m[1] : '';
                } catch(e) { return ''; }
              }

              function isTikTokDetailPage() {
                if (!isTikTokHost) return false;
                try {
                  return /\\/(?:video|photo)\\/\\d{15,22}/.test(location.href || '');
                } catch(e) { return false; }
              }

              try {
                if (resumeBridge && resumeBridge.consumeJustReturnedToFeed) {
                  exactResumeJustReturnedFeed = !!resumeBridge.consumeJustReturnedToFeed();
                }
              } catch(eRf) {}

              try {
                if (resumeBridge && resumeBridge.getPendingResumeJson) {
                  var rawResJson = resumeBridge.getPendingResumeJson();
                  if (rawResJson && rawResJson.length > 2) {
                    var parsedRes = JSON.parse(rawResJson);
                    var curFamR = getSimpleHostFamily(location.href || '');
                    var cfgFamR = getSimpleHostFamily((parsedRes && parsedRes.canonicalUrl) || '');
                    if (parsedRes && (!cfgFamR || !curFamR || cfgFamR === curFamR)) {
                      exactResumeCfg = parsedRes;
                      exactResumeSeekTargetSec = (parsedRes.seekSec && parsedRes.seekSec >= 3.0) ? Number(parsedRes.seekSec) : 0;
                      exactResumeSeekDone = (exactResumeSeekTargetSec < 3.0);
                      exactResumeStandaloneReturn = !!parsedRes.standaloneReturnToFeed;
                      exactResumeMainFeedUrl = parsedRes.mainFeedUrl || '';
                      exactResumePlatform = parsedRes.platform || '';
                      exactResumeArmedMs = Date.now();
                    }
                  }
                }
              } catch(eInitR) {}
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
              var isBilibiliHost = /(^|\\.)bilibili\\.com$/.test(hostLower);
              var isAutoUnmuteHost = isDouyinHost || isTikTokHost || isInstagramHost || isFacebookHost;
              var useStaticCarTikTokCss = !!(isCar);

              // 0. Universal Car 1080p Full HD Default + Smart 720p Auto-Fallback (ALL web media/video):
              // - Reports <=1080p streams as smooth & powerEfficient when supported so ABR players
              //   eagerly select 1080p Full HD first, and naturally drop to 720p when 1080p is absent.
              // - Marks >1080p (2K/1440p/4K) as non-smooth/non-powerEfficient (keeping supported=true)
              //   so ultra-high streams do not overload Android Auto projection.
              if (isCar && !window.__permataCap1080Hooked) {
                window.__permataCap1080Hooked = true;
                if (!window.__permataCarCodecGuardV660) {
                  window.__permataCarCodecGuardV660 = true;
                  window.__permataCarCodecGuardV659 = true;
                  window.__permataCarCodecGuardV653 = true;
                  window.__permataBlockedCodecCount = window.__permataBlockedCodecCount || 0;
                  window.__permataSoftSteerCodecCount = window.__permataSoftSteerCodecCount || 0;
                  try {
                    var blockCodecRe = (isTikTokHost || isInstagramHost || isFacebookHost)
                        ? /(av01|codecs=[^;]*av1|hev1|hvc1|hevc|vp0?9|vp8)/i
                        : (isDouyinHost ? /(av01|codecs=[^;]*av1)/i : null);
                    var parseCodecInline = function(mime) {
                      var s = String(mime || '').toLowerCase();
                      if (s.indexOf('video/') !== 0) return '';
                      if (/avc1|avc3|h264/.test(s)) return 'avc1';
                      if (/hvc1/.test(s)) return 'hvc1';
                      if (/hev1|hevc/.test(s)) return 'hev1';
                      if (/av01|av1/.test(s)) return 'av01';
                      if (/vp0?9/.test(s)) return 'vp09';
                      if (/vp8/.test(s)) return 'vp8';
                      return 'vid';
                    };
                    var hookMseCtor = function(Ctor) {
                      if (!Ctor) return;
                      if (blockCodecRe && typeof Ctor.isTypeSupported === 'function') {
                        var origIts = Ctor.isTypeSupported.bind(Ctor);
                        Ctor.isTypeSupported = function(mime) {
                          try { if (mime && blockCodecRe.test(String(mime))) { window.__permataBlockedCodecCount++; return false; } } catch(eM) {}
                          return origIts(mime);
                        };
                      }
                      if (Ctor.prototype && typeof Ctor.prototype.addSourceBuffer === 'function' && !Ctor.prototype.__permataSbHooked) {
                        Ctor.prototype.__permataSbHooked = true;
                        var origAddSb = Ctor.prototype.addSourceBuffer;
                        Ctor.prototype.addSourceBuffer = function(mime) {
                          try { var c = parseCodecInline(mime); if (c) { window.__permataLastVideoCodec = c; window.__permataLastVideoCodecTs = Date.now(); } } catch(eSb) {}
                          return origAddSb.apply(this, arguments);
                        };
                      }
                    };
                    hookMseCtor(window.MediaSource);
                    hookMseCtor(window.ManagedMediaSource);
                    if (blockCodecRe && window.HTMLMediaElement && HTMLMediaElement.prototype && typeof HTMLMediaElement.prototype.canPlayType === 'function') {
                      var origCanPlay = HTMLMediaElement.prototype.canPlayType;
                      HTMLMediaElement.prototype.canPlayType = function(mime) {
                        try { if (mime && blockCodecRe.test(String(mime))) { window.__permataBlockedCodecCount++; return ''; } } catch(eCpt) {}
                        return origCanPlay.call(this, mime);
                      };
                    }
                  } catch(eCg) {}
                }
                try {
                  if (navigator.mediaCapabilities && typeof navigator.mediaCapabilities.decodingInfo === 'function') {
                    var origDecodingInfo = navigator.mediaCapabilities.decodingInfo.bind(navigator.mediaCapabilities);
                    navigator.mediaCapabilities.decodingInfo = function(cfg) {
                      var hasVideoDim = false;
                      var over1080 = false;
                      var isAv1Codec = false;
                      var isNonAvcCodec = false;
                      try {
                        if (cfg && cfg.video) {
                          var ctLow = String(cfg.video.contentType || '').toLowerCase();
                          isAv1Codec = /av01|codecs=[^;]*av1/i.test(ctLow);
                          isNonAvcCodec = isAv1Codec || /vp0?9|hev1|hvc1|hevc|vp8/i.test(ctLow);
                          var vwC = Number(cfg.video.width) || 0;
                          var vhC = Number(cfg.video.height) || 0;
                          if (vwC > 0 && vhC > 0) {
                            hasVideoDim = true;
                            if (Math.min(vwC, vhC) > 1120 || Math.max(vwC, vhC) > 2000) {
                              over1080 = true;
                            }
                          }
                        }
                      } catch(eC) {}
                      var resP = origDecodingInfo(cfg);
                      if ((!hasVideoDim && !isNonAvcCodec) || !resP || typeof resP.then !== 'function') return resP;
                      return resP.then(function(info) {
                        if (!info) return info;
                        var sup = !!info.supported;
                        var nextSmooth;
                        var nextEff;
                        if (over1080) {
                          nextSmooth = false;
                          nextEff = false;
                        } else if ((isAv1Codec && isAutoUnmuteHost)
                            || (isNonAvcCodec && (isTikTokHost || isInstagramHost || isFacebookHost))) {
                          // Force TikTok/Reels ABR onto hardware H.264 (avc1) instead of CPU software AV1/HEVC/ByteVC1
                          sup = false;
                          nextSmooth = false;
                          nextEff = false;
                        } else if (isNonAvcCodec) {
                          if (isDouyinHost) {
                            // Douyin 1080p HEVC runs at 0.07% drop rate: preserve native hardware flags
                            nextSmooth = !!(sup && info.smooth);
                            nextEff = !!(sup && info.powerEfficient);
                          } else {
                            // Generic media hosts: soft-steer ABR toward hardware H.264 without ever breaking single-codec streams
                            if (sup) window.__permataSoftSteerCodecCount = (window.__permataSoftSteerCodecCount || 0) + 1;
                            nextSmooth = false;
                            nextEff = false;
                          }
                        } else {
                          nextSmooth = sup;
                          nextEff = sup;
                        }
                        return {
                          supported: sup,
                          smooth: nextSmooth,
                          powerEfficient: nextEff,
                          keySystemAccess: info.keySystemAccess,
                          configuration: info.configuration
                        };
                      });
                    };
                  }
                } catch(eMc) {}
                if (isBilibiliHost) {
                  try {
                    var bRaw = localStorage.getItem('bpx_player_profile');
                    var bObj = bRaw ? JSON.parse(bRaw) : {};
                    if (!bObj.media) bObj.media = {};
                    // Quality 80 = 1080p Full HD (Bilibili auto-drops to 64 = 720p if 1080p unavailable)
                    var curBq = Number(bObj.media.quality) || 0;
                    if (!curBq || curBq < 64 || curBq > 80) {
                      bObj.media.quality = 80;
                      localStorage.setItem('bpx_player_profile', JSON.stringify(bObj));
                    }
                  } catch(eBi) {}
                }
              }

              // 1. Always-On Zero-Blur Car GPU Compositor Fast-Path CSS (ALL web sites):
              // - Disables GPU-heavy CSS blur/backdrop-filter, box/text shadows, decorative poster blurs,
              //   and spinning/marquee animations WITHOUT hiding login modals, inputs, or interactive UI.
              // - Cinema Mode UI overlay stripping (ads/notes/comments/avatars/likes/shares/reply/messages)
              //   remains strictly deferred until the user's first steering PREV/NEXT input.
              if (!document.getElementById('permata-video-smooth-css')) {
                var st = document.createElement('style');
                st.id = 'permata-video-smooth-css';
                if (useStaticCarTikTokCss) {
                  // Targeted zero-reflow Car GPU CSS (avoids universal * and case-insensitive substring selectors
                  // that trigger full-tree Blink style recalcs on TikTok's virtualized React feed)
                  st.textContent =
                    'video.permata-active-gpu { transform: translate3d(0,0,0); -webkit-transform: translate3d(0,0,0); backface-visibility: hidden; -webkit-backface-visibility: hidden; }' +
                    'html, body, #column-list-container, [data-e2e="recommend-list-container"] { scroll-behavior: auto !important; }' +
                    '.xgplayer-poster, .poster-bg, [data-e2e="video-poster"] {' +
                    '  filter: none !important; -webkit-filter: none !important; backdrop-filter: none !important; -webkit-backdrop-filter: none !important;' +
                    '}' +
                    '[data-permata-blur-bg="1"] { display: none !important; opacity: 0 !important; visibility: hidden !important; pointer-events: none !important; }' +
                    '[data-permata-nobackdrop="1"] { backdrop-filter: none !important; -webkit-backdrop-filter: none !important; filter: none !important; -webkit-filter: none !important; box-shadow: none !important; }' +
                    '[data-permata-offscreen-card="1"] { content-visibility: hidden !important; contain-intrinsic-size: 100vw 100vh !important; }' +
                    '[data-e2e="video-music"], [data-e2e="browse-music"], [role="progressbar"] {' +
                    '  animation-play-state: paused !important;' +
                    '}';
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
              // Coolwalk Split-Screen Background rAF + IntersectionObserver Pump (TikTok / IG / FB / Douyin):
              // When Android Auto switches to Coolwalk Media/Maps split-screen, MainCarActivity is paused/stopped,
              // causing Chromium to freeze native requestAnimationFrame & IntersectionObserver callbacks.
              // - In foreground (!isPageHidden() && !isBgSkipWindow()), runs 100% natively with zero overhead.
              // - During Coolwalk background skips, races rAF against a 16ms timer and flushes real geometric
              //   IntersectionObserver entries so TikTok/IG/FB React controllers switch active clips AND
              //   trigger infinite-scroll hydration beyond the first 2 preloaded cards.
              var permataTrackedIos = [];
              var permataNativeIO = window.__permataNativeIO || window.IntersectionObserver;
              if (permataNativeIO && !window.__permataNativeIO) window.__permataNativeIO = permataNativeIO;
              if (isAutoUnmuteHost && !window.__permataBgIoRafHooked) {
                window.__permataBgIoRafHooked = true;
                try {
                  var NativeIO = permataNativeIO;
                  if (typeof NativeIO === 'function') {
                    var WrappedIO = function(cb, opts) {
                      var inst = new NativeIO(cb, opts);
                      var rec = { inst: inst, cb: cb, opts: opts || {}, targets: [], prevStates: (typeof WeakMap === 'function') ? new WeakMap() : null };
                      permataTrackedIos.push(rec);
                      var origObs = inst.observe.bind(inst);
                      var origUnobs = inst.unobserve.bind(inst);
                      var origDisc = inst.disconnect.bind(inst);
                      inst.observe = function(el) {
                        if (el && rec.targets.indexOf(el) === -1) rec.targets.push(el);
                        return origObs(el);
                      };
                      inst.unobserve = function(el) {
                        var idx = rec.targets.indexOf(el);
                        if (idx !== -1) rec.targets.splice(idx, 1);
                        return origUnobs(el);
                      };
                      inst.disconnect = function() {
                        rec.targets.length = 0;
                        var ri = permataTrackedIos.indexOf(rec);
                        if (ri !== -1) permataTrackedIos.splice(ri, 1);
                        return origDisc();
                      };
                      return inst;
                    };
                    WrappedIO.prototype = NativeIO.prototype;
                    window.IntersectionObserver = WrappedIO;
                  }
                } catch(eIoHook) {}

                try {
                  var nativeRaf = window.requestAnimationFrame ? window.requestAnimationFrame.bind(window) : null;
                  var nativeCaf = window.cancelAnimationFrame ? window.cancelAnimationFrame.bind(window) : null;
                  if (nativeRaf) {
                    var bgRafFallbackMap = {};
                    var bgRafNextId = 900000;
                    window.requestAnimationFrame = function(cb) {
                      if (typeof cb !== 'function') return nativeRaf(cb);
                      if (!isPageHidden() || !isBgSkipWindow()) {
                        return nativeRaf(cb);
                      }
                      var fired = false;
                      var fakeId = ++bgRafNextId;
                      var realId = 0;
                      var timerId = 0;
                      var runOnce = function(ts) {
                        if (fired) return;
                        fired = true;
                        delete bgRafFallbackMap[fakeId];
                        if (timerId) { clearTimeout(timerId); timerId = 0; }
                        if (realId && nativeCaf) { try { nativeCaf(realId); } catch(e) {} realId = 0; }
                        try { cb(typeof ts === 'number' ? ts : ((window.performance && performance.now) ? performance.now() : Date.now())); } catch(eCb) {}
                      };
                      timerId = setTimeout(function() { timerId = 0; runOnce(); }, 33);
                      try { realId = nativeRaf(runOnce); } catch(eNR) {}
                      bgRafFallbackMap[fakeId] = { realId: realId, timerId: timerId };
                      return fakeId;
                    };
                    if (nativeCaf) {
                      window.cancelAnimationFrame = function(id) {
                        var entry = bgRafFallbackMap[id];
                        if (entry) {
                          delete bgRafFallbackMap[id];
                          if (entry.timerId) clearTimeout(entry.timerId);
                          if (entry.realId) { try { nativeCaf(entry.realId); } catch(e) {} }
                          return;
                        }
                        return nativeCaf(id);
                      };
                    }
                  }
                } catch(eRafHook) {}
              }

              function flushSyntheticIntersections() {
                if (!permataTrackedIos.length) return 0;
                var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                var nowTs = (window.performance && performance.now) ? performance.now() : Date.now();
                var firedCount = 0;
                for (var i = permataTrackedIos.length - 1; i >= 0; i--) {
                  var rec = permataTrackedIos[i];
                  if (!rec || !rec.cb || !rec.targets.length) continue;
                  var rootRect = null;
                  try {
                    if (rec.opts && rec.opts.root && rec.opts.root.getBoundingClientRect) {
                      var rr = rec.opts.root.getBoundingClientRect();
                      rootRect = { left: rr.left, top: rr.top, right: rr.right, bottom: rr.bottom, width: rr.width, height: rr.height, x: rr.left, y: rr.top };
                    }
                  } catch(eR) {}
                  if (!rootRect) {
                    rootRect = { left: 0, top: 0, right: vw, bottom: vh, width: vw, height: vh, x: 0, y: 0 };
                  }
                  // Respect observer's declared threshold and only emit edge-triggered changes so TikTok's
                  // React feed controller never receives overlapping isIntersecting=true bursts (ping-pong fix).
                  var minThresh = 0.01;
                  try {
                    var rawT = rec.opts ? rec.opts.threshold : null;
                    if (typeof rawT === 'number' && isFinite(rawT) && rawT > 0) {
                      minThresh = Math.min(0.65, rawT);
                    } else if (Array.isArray(rawT) && rawT.length) {
                      var hiT = 0;
                      for (var ti = 0; ti < rawT.length; ti++) {
                        if (typeof rawT[ti] === 'number' && isFinite(rawT[ti]) && rawT[ti] <= 0.65 && rawT[ti] > hiT) {
                          hiT = rawT[ti];
                        }
                      }
                      if (hiT > 0) minThresh = hiT;
                    }
                  } catch(eTh) {}
                  var entries = [];
                  for (var j = rec.targets.length - 1; j >= 0; j--) {
                    var el = rec.targets[j];
                    if (!el || !el.isConnected) {
                      rec.targets.splice(j, 1);
                      continue;
                    }
                    try {
                      var br = el.getBoundingClientRect();
                      var ix1 = Math.max(br.left, rootRect.left);
                      var iy1 = Math.max(br.top, rootRect.top);
                      var ix2 = Math.min(br.right, rootRect.right);
                      var iy2 = Math.min(br.bottom, rootRect.bottom);
                      var iw = Math.max(0, ix2 - ix1);
                      var ih = Math.max(0, iy2 - iy1);
                      var isSentinel = (br.width === 0 || br.height === 0);
                      var area = Math.max(1, br.width * br.height);
                      var ratio = !isSentinel ? Math.min(1, (iw * ih) / area) : 0;
                      var isInt = isSentinel
                          ? (br.top >= rootRect.top - 120 && br.top <= rootRect.bottom + 120)
                          : (iw > 0 && ih > 0 && ratio >= minThresh);
                      var effRatio = isInt ? (isSentinel ? 1 : ratio) : 0;
                      var stateKey = (isInt ? '1:' : '0:') + Math.round(effRatio * 4);
                      if (rec.prevStates) {
                        if (rec.prevStates.get(el) === stateKey) continue;
                        rec.prevStates.set(el, stateKey);
                      }
                      entries.push({
                        target: el,
                        boundingClientRect: br,
                        rootBounds: rootRect,
                        intersectionRect: { left: ix1, top: iy1, right: ix2, bottom: iy2, width: iw, height: ih, x: ix1, y: iy1 },
                        intersectionRatio: effRatio,
                        isIntersecting: isInt,
                        time: nowTs
                      });
                    } catch(eE) {}
                  }
                  if (entries.length) {
                    try {
                      rec.cb(entries, rec.inst);
                      firedCount++;
                    } catch(eCb) {}
                  }
                }
                return firedCount;
              }

              var syntheticIoFlushTimer = null;
              function scheduleSyntheticIoFlushes() {
                if (!isAutoUnmuteHost) return;
                if (syntheticIoFlushTimer) { clearTimeout(syntheticIoFlushTimer); syntheticIoFlushTimer = null; }
                // Single settled flush after instant scroll lands (never mid-transition at 60ms)
                syntheticIoFlushTimer = setTimeout(function() {
                  syntheticIoFlushTimer = null;
                  if (isPageHidden() && isBgSkipWindow()) flushSyntheticIntersections();
                }, 280);
              }

              // Force smooth scrolling to instant during background / Coolwalk Split skips so hidden
              // or paused Chromium WebViews never stall mid-card and snap back to the previous clip.
              if (isAutoUnmuteHost && !window.__permataInstantScrollHooked) {
                window.__permataInstantScrollHooked = true;
                try {
                  var patchScrollBehavior = function(proto, fnName) {
                    if (!proto || typeof proto[fnName] !== 'function') return;
                    var origFn = proto[fnName];
                    proto[fnName] = function(arg0) {
                      try {
                        if ((isPageHidden() || isBgSkipWindow()) && arg0 && typeof arg0 === 'object' && arg0.behavior === 'smooth') {
                          var copy = {};
                          for (var k in arg0) { if (Object.prototype.hasOwnProperty.call(arg0, k)) copy[k] = arg0[k]; }
                          copy.behavior = 'instant';
                          return origFn.call(this, copy);
                        }
                      } catch(eSc) {}
                      return origFn.apply(this, arguments);
                    };
                  };
                  patchScrollBehavior(Element.prototype, 'scrollTo');
                  patchScrollBehavior(Element.prototype, 'scrollBy');
                  patchScrollBehavior(Element.prototype, 'scrollIntoView');
                  patchScrollBehavior(window, 'scrollTo');
                  patchScrollBehavior(window, 'scrollBy');
                } catch(eSh) {}
              }

              var lastBgSkipMs = 0;
              var bgSkipSeqJs = 0;
              var bgSkipBeforeVideo = null;
              var bgSkipTargetVideo = null;
              var bgSkipLockedTarget = null;
              var bgSkipAdoptTimer1 = null;
              var bgSkipAdoptTimer2 = null;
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
                return isAutoUnmuteHost && (Date.now() - lastBgSkipMs) < 2200;
              }
              function isBgActiveCardMedia(el) {
                if (!el || !el.isConnected) return false;
                if (bgSkipLockedTarget && bgSkipLockedTarget.isConnected) {
                  return el === bgSkipLockedTarget;
                }
                if (el === bgSkipTargetVideo) return true;
                if (isTikTokHost) {
                  var tc = getTikTokActiveCard();
                  if (tc) return tc.contains(el);
                } else if (isDouyinHost) {
                  var dc = getDouyinActiveContainer();
                  if (dc) return dc.contains(el);
                }
                return (el.tagName === 'VIDEO') ? (getVideoVisibilityScore(el) > 0) : true;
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
              var offscreenCleanupTimer = null;
              var mutObserverAttached = false;

              var lastDroppedCount = 0;
              var lastTotalCount = 0;
              var lastCheckWallMs = 0;
              var rvfcHandle = 0;
              var ultraSmoothActive = !!(isCar && isTikTokHost);
              var surfaceResumeTimer = null;
              var surfaceVerifyTimer = null;
              var surfaceKickUntilMs = 0;
              var lastSurfaceUnfreezeMs = 0;
              var lastQMediaTime = -1;
              var lastQRenderedFrames = -1;
              var clipTelemetrySent = false;
              var clipStartWallMs = 0;
              var lastRvfcWallMs = 0;
              var rvfcCoalesceTimer = null;
              var rvfcBurstLeft = 0;
              var prevRvfcPresMs = 0;
              var ewmaFrameIntMs = 0;
              var clipJitterSpikes = 0;
              var lastLogSyncWallMs = 0;
              var probeLastEmitMs = 0;
              var probeWinDrop = 0;
              var probeWinTotal = 0;
              var probeMaxFrameGapMs = 0;
              var probeGapSpikes = 0;
              var probeWaitCount = 0;
              var probeStallCount = 0;
              var probeWaitStartMs = 0;
              var probeMaxWaitMs = 0;
              var probeLastCompLagMs = 0;
              var probeLastSkewMs = 0;
              var pipelineFlushActive = false;
              var pipelineFlushHoldUntilMs = 0;
              var pipelineFlushSeq = 0;
              var pipelineFlushTimer = null;
              var pipelineFlushSeekTimer = null;
              var pipelineFlushCountdownTimer = null;
              var pipelineFlushDoneToastTimer = null;
              var pipelineFlushGuardTimer1 = null;
              var pipelineFlushGuardTimer2 = null;
              var isInternalFlushResume = false;
              var cinemaFsArmed = false;
              var douyin1080Locked = false;
              var douyinQualityAttempts = 0;
              var lastQualityEnforceMs = 0;
              var fbResizeBound = false;
              var fbResizeTimer = null;
              var isDispatchingFbResize = false;
              var fbReclaimLogged = false;
              var igResizeBound = false;
              var igResizeTimer = null;
              var isDispatchingIgResize = false;
              var igReclaimLogged = false;
              var ttResizeBound = false;
              var ttResizeTimer = null;
              var isDispatchingTtResize = false;
              var lastTopEdgeTapMs = 0;
              var fgSkipBeforeVideo = null;
              var fgSkipBeforeSrc = '';
              var fgSkipBeforeHref = '';
              var fgSkipBeforeScroll = 0;
              var fgSkipBeforeContainer = null;
              var fgSkipBeforeCardKey = '';
              var fgSkipScrollEl = null;
              var metaPushTimer1 = null;
              var metaPushTimer2 = null;
              var metaPeriodicTimer = null;
              var iframeMetaTimer1 = null;
              var iframeMetaTimer2 = null;
              var epClickRefreshTimer1 = null;
              var epClickRefreshTimer2 = null;
              var lastMetaPushMs = 0;
              var lastMetaClipKey = '';
              var metaCapturedClipKey = '';
              var lastPushedMetaSig = '';
              var lastMetaHref = '';
              var metaCanvas = null;
              var metaProbeCanvas = null;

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
                if (!pointerMoved && !isAutoUnmuteHost && !isPageHidden()) {
                  scheduleNonReelsClickMetadataRefresh();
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
                      if (window.__permataFlushPlayLockUntilMs && Date.now() < window.__permataFlushPlayLockUntilMs
                          && !window.__permataInternalFlushResume) {
                        return Promise.resolve();
                      }
                      try {
                        if (this && this.tagName === 'VIDEO' && !this.__permataUserMuted
                            && (!isPageHidden() || isBgSkipWindow())) {
                          var isFgPlay = (this === activeVideo) || (getVideoVisibilityScore(this) > 0) || (isBgSkipWindow() && isBgActiveCardMedia(this));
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
                  var nativePauseFn = HTMLMediaElement.prototype.pause;
                  if (typeof nativePauseFn === 'function') {
                    HTMLMediaElement.prototype.pause = function() {
                      try {
                        if (isInstagramHost && this && this.tagName === 'VIDEO'
                            && !this.__permataAllowPause
                            && isPageHidden() && isBgSkipWindow()
                            && !isUserPausedRecently() && !isPipelineFlushLocked()
                            && !this.ended
                            && (Date.now() - lastUserTapMs) >= 1200
                            && this !== bgSkipBeforeVideo
                            && (this === bgSkipLockedTarget || this === bgSkipTargetVideo)) {
                          return;
                        }
                      } catch(ePg) {}
                      return nativePauseFn.apply(this, arguments);
                    };
                  }
                } catch(e) {}
              }
              if (!isAutoUnmuteHost && !window.__permataFlushPlayHooked) {
                window.__permataFlushPlayHooked = true;
                try {
                  var genericNativePlayFn = HTMLMediaElement.prototype.play;
                  if (typeof genericNativePlayFn === 'function') {
                    HTMLMediaElement.prototype.play = function() {
                      if (window.__permataFlushPlayLockUntilMs && Date.now() < window.__permataFlushPlayLockUntilMs
                          && !window.__permataInternalFlushResume) {
                        return Promise.resolve();
                      }
                      return genericNativePlayFn.apply(this, arguments);
                    };
                  }
                } catch(e) {}
              }

              function isElementOnScreen(el, allowLowOpacity) {
                try {
                  if (!el || !el.isConnected) return false;
                  var cs = window.getComputedStyle(el);
                  var minOp = allowLowOpacity ? 0.005 : 0.05;
                  if (!cs || cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) < minOp) return false;
                  var r = el.getBoundingClientRect();
                  var minDim = allowLowOpacity ? 4 : 8;
                  if (r.width < minDim || r.height < minDim) return false;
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
                if (!v.muted && v.volume >= 0.05) return;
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
                if (isBgSkipWindow() && candidate && !candidate.paused) {
                  // Prevent off-screen preloaded or outgoing TikTok/Douyin/Reels videos from hijacking
                  // activeVideo and pausing the newly started clip (eliminates clip-start audio ping-pong).
                  if (bgSkipLockedTarget && bgSkipLockedTarget.isConnected && candidate !== bgSkipLockedTarget) return false;
                  if (candidate === bgSkipBeforeVideo && (Date.now() - lastBgSkipMs) < 1800) return false;
                  if (isTikTokHost || isDouyinHost) {
                    return isBgActiveCardMedia(candidate);
                  }
                  return (getVideoVisibilityScore(candidate) > 0 || !activeVideo || activeVideo.paused || activeVideo.ended);
                }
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
              function canLogSyncNow(nowMs) {
                return ((nowMs || Date.now()) - lastLogSyncWallMs) >= 3150;
              }
              function logSync(action, skewMs, dropped) {
                try {
                  if (bridge && bridge.onAvSyncEvent) {
                    var nowLog = Date.now();
                    if ((nowLog - lastLogSyncWallMs) >= 3000) {
                      lastLogSyncWallMs = nowLog;
                    }
                    bridge.onAvSyncEvent(ENGINE_VER + ':' + action, Math.round(skewMs || 0), Math.round(dropped || 0));
                  }
                } catch(e) {}
              }
              function getBufferAheadMs(v) {
                try {
                  if (!v || !v.buffered || v.buffered.length === 0) return 0;
                  var ct = v.currentTime || 0;
                  var bestAhead = 0;
                  for (var i = 0; i < v.buffered.length; i++) {
                    var s = v.buffered.start(i);
                    var e = v.buffered.end(i);
                    if (ct >= (s - 0.35) && ct <= (e + 0.35)) {
                      var ahead = Math.max(0, e - ct);
                      if (ahead > bestAhead) bestAhead = ahead;
                    }
                  }
                  return Math.round(bestAhead * 1000);
                } catch(e) { return -1; }
              }
              function getVideoResTag(v) {
                try {
                  var w = (v && v.videoWidth) ? v.videoWidth : 0;
                  var h = (v && v.videoHeight) ? v.videoHeight : 0;
                  return w + 'x' + h;
                } catch(e) { return '0x0'; }
              }

            """);
        jsBuilder.append("""
              function isQualityItemLocked(el, txt, cls) {
                if (!el) return true;
                if (el.disabled || el.getAttribute('aria-disabled') === 'true') return true;
                if (/(vip|svip|lock|disabled|login|member|paid)/i.test(cls)) return true;
                if (/(vip|大会员|登录|付费|专享)/i.test(txt)) return true;
                return false;
              }

              function enforceDefault1080pOr720pQuality(v) {
                if (!isCar || !v || v.tagName !== 'VIDEO' || isPageHidden() || isPipelineFlushLocked()) return;
                if (v.paused || v.readyState < 2) return;
                var now = Date.now();
                if ((now - lastQualityEnforceMs) < 1800) return;

                // Path A: Douyin xgplayer -> prefer 1080p Full HD; smart auto-drop to 720p if clip lacks 1080p
                if (isDouyinHost) {
                  if (douyin1080Locked || v.__permataQDone || douyinQualityAttempts >= 6) return;
                  try {
                    var loginDlg = document.querySelector('[class*="login-dialog"], [id*="login-full-panel"], .dy-account-close');
                    if (loginDlg && isElementOnScreen(loginDlg)) return;
                  } catch(eL) {}
                  lastQualityEnforceMs = now;
                  douyinQualityAttempts++;
                  try {
                    var scopes = [];
                    var dyC = getDouyinActiveContainer();
                    if (dyC) scopes.push(dyC);
                    scopes.push(document);
                    var item1080 = null;
                    var item720 = null;
                    var curActiveTxt = '';
                    for (var s = 0; s < scopes.length && !item1080 && !item720; s++) {
                      var items = scopes[s].querySelectorAll(
                        '.xgplayer-definition .item, .xgplayer-definition li, .xgplayer-clarity .item, [class*="clarity"] [class*="item"], [class*="definition"] [class*="item"], [class*="gear"] [class*="item"]'
                      );
                      if (!items || !items.length) continue;
                      for (var i = 0; i < items.length; i++) {
                        var it = items[i];
                        var txt = (it.textContent || '').replace(/\\s+/g, ' ').trim();
                        if (!txt || txt.length > 28) continue;
                        var cls = String(it.className || '').toLowerCase();
                        var isSelected = (cls.indexOf('selected') !== -1 || cls.indexOf('active') !== -1
                            || it.getAttribute('aria-selected') === 'true' || it.getAttribute('data-active') === 'true');
                        if (isSelected) curActiveTxt = txt;
                        if (isQualityItemLocked(it, txt, cls)) continue;
                        if (!item1080 && /(1080p?|超清|full\\s*hd|fhd)/i.test(txt) && !/(2k|4k|1440|2160|臻彩|hdr)/i.test(txt)) {
                          item1080 = it;
                        } else if (!item720 && /(720p?|高清)/i.test(txt) && !/(1080|2k|4k|超清|原画|蓝光)/i.test(txt)) {
                          item720 = it;
                        }
                      }
                    }
                    var minDim = Math.min(v.videoWidth || 0, v.videoHeight || 0);
                    var maxDim = Math.max(v.videoWidth || 0, v.videoHeight || 0);
                    var isAlready1080 = (curActiveTxt && /(1080p?|超清|full\\s*hd|fhd)/i.test(curActiveTxt) && !/(2k|4k|1440|2160)/i.test(curActiveTxt))
                        || (minDim >= 1000 && minDim <= 1120 && maxDim <= 2000 && !/智能|自动|auto/i.test(curActiveTxt));
                    var isAlready720 = (curActiveTxt && /(720p?|高清)/i.test(curActiveTxt) && !/(1080|2k|4k|超清)/i.test(curActiveTxt));

                    if (item1080) {
                      v.__permataQDone = true;
                      douyin1080Locked = true;
                      if (!isAlready1080) {
                        isSyntheticUnmuteClick = true;
                        try { item1080.click(); } catch(eClk1) {} finally { isSyntheticUnmuteClick = false; }
                        logSync('default_1080p_applied_douyin', v.videoHeight || 0, v.videoWidth || 0);
                      }
                    } else if (item720) {
                      // Clip does not offer 1080p -> smart auto-drop to 720p for this clip (keep douyin1080Locked=false
                      // so future clips that DO offer 1080p will still promote to 1080p automatically).
                      v.__permataQDone = true;
                      if (!isAlready720) {
                        isSyntheticUnmuteClick = true;
                        try { item720.click(); } catch(eClk2) {} finally { isSyntheticUnmuteClick = false; }
                        logSync('fallback_720p_applied_douyin', v.videoHeight || 0, v.videoWidth || 0);
                      }
                    }
                  } catch(eQ) {}
                  return;
                }

                // Path B: Generic web media players (Bilibili, DPlayer, Video.js, Plyr, JWPlayer, streaming sites)
                // TikTok / Instagram / Facebook select renditions via ABR (handled by MediaCapabilities hook above).
                if (isTikTokHost || isInstagramHost || isFacebookHost || v.__permataQDone) return;
                v.__permataQDone = true;
                lastQualityEnforceMs = now;
                try {
                  var qItems = document.querySelectorAll(
                    '.bpx-player-ctrl-quality-menu-item, .dplayer-quality-item, .vjs-menu-item, .jw-settings-content-item, .art-selector-item, [class*="quality" i] li, [class*="quality" i] [role="menuitem"], [class*="resolution" i] li, [class*="definition" i] li'
                  );
                  if (!qItems || !qItems.length) return;
                  var g1080 = null;
                  var g720 = null;
                  var gCurTxt = '';
                  var qLim = Math.min(qItems.length, 48);
                  for (var j = 0; j < qLim; j++) {
                    var qi = qItems[j];
                    var qt = (qi.textContent || '').replace(/\\s+/g, ' ').trim();
                    if (!qt || qt.length > 32) continue;
                    var qc = String(qi.className || '').toLowerCase();
                    var qSel = (qc.indexOf('active') !== -1 || qc.indexOf('selected') !== -1 || qc.indexOf('current') !== -1
                        || qi.getAttribute('aria-checked') === 'true' || qi.getAttribute('aria-selected') === 'true');
                    if (qSel) gCurTxt = qt;
                    if (isQualityItemLocked(qi, qt, qc)) continue;
                    if (!g1080 && /(1080p?|full\\s*hd|fhd)/i.test(qt) && !/(2k|4k|1440|2160|60|高帧|高码|hdr)/i.test(qt)) {
                      g1080 = qi;
                    } else if (!g720 && /(720p?)/i.test(qt) && !/(1080|2k|4k)/i.test(qt)) {
                      g720 = qi;
                    }
                  }
                  if (g1080 && !/(1080p?|full\\s*hd|fhd)/i.test(gCurTxt)) {
                    isSyntheticUnmuteClick = true;
                    try { g1080.click(); } catch(eG1) {} finally { isSyntheticUnmuteClick = false; }
                    logSync('default_1080p_applied_web', v.videoHeight || 0, v.videoWidth || 0);
                  } else if (!g1080 && g720 && !/(720p?)/i.test(gCurTxt)) {
                    isSyntheticUnmuteClick = true;
                    try { g720.click(); } catch(eG2) {} finally { isSyntheticUnmuteClick = false; }
                    logSync('fallback_720p_applied_web', v.videoHeight || 0, v.videoWidth || 0);
                  }
                } catch(eGq) {}
              }

              function stripBackdropFxNode(el) {
                if (!el || !el.isConnected || el.tagName === 'VIDEO') return;
                if (el.getAttribute('data-permata-nobackdrop') === '1' || el.getAttribute('data-permata-blur-bg') === '1') return;
                try {
                  var cs = window.getComputedStyle(el);
                  if (!cs) return;
                  var bf = cs.backdropFilter || cs.webkitBackdropFilter || '';
                  var flt = cs.filter || cs.webkitFilter || '';
                  var bs = cs.boxShadow || '';
                  var hasBackdrop = (bf && bf !== 'none');
                  var hasBlur = (flt && flt.indexOf('blur') !== -1);
                  var hasShadow = (bs && bs !== 'none');
                  if (hasBackdrop || hasBlur || hasShadow) {
                    el.setAttribute('data-permata-nobackdrop', '1');
                  }
                } catch(eFx) {}
              }

              function stripVideoBackdropClutter(v) {
                if (!isCar || !v || v.tagName !== 'VIDEO' || !v.isConnected || isPageHidden()) return;
                try {
                  var vr = v.getBoundingClientRect();
                  if (vr.width < 120 || vr.height < 80) return;
                  var maxLevels = isAutoUnmuteHost ? 5 : 4;
                  var parent = v.parentElement;
                  for (var lvl = 0; lvl < maxLevels && parent && parent !== document.body && parent !== document.documentElement; lvl++, parent = parent.parentElement) {
                    stripBackdropFxNode(parent);
                    var children = parent.children;
                    if (!children || !children.length) continue;
                    var childLimit = Math.min(children.length, 24);
                    for (var i = 0; i < childLimit; i++) {
                      var sib = children[i];
                      if (!sib || sib === v || sib.contains(v) || sib.getAttribute('data-permata-blur-bg') === '1') continue;
                      var tag = sib.tagName;
                      if (lvl < 2 && (tag === 'IMG' || tag === 'CANVAS' || tag === 'DIV')) {
                        if (!(sib.querySelector && sib.querySelector('video, input, form'))) {
                          var cls = String(sib.className || '').toLowerCase();
                          var isPosterOrBlurClass = /(blur|poster|backdrop|ambient|bg-img|bgimg|video-bg)/i.test(cls);
                          var cs = null;
                          var isBlurredStyle = false;
                          if (!isPosterOrBlurClass && (tag === 'IMG' || tag === 'CANVAS')) {
                            cs = window.getComputedStyle(sib);
                            var flt = cs ? (cs.filter || cs.webkitFilter || '') : '';
                            isBlurredStyle = (flt && flt.indexOf('blur') !== -1);
                          }
                          if (tag === 'IMG' || tag === 'CANVAS') {
                            var sr = sib.getBoundingClientRect();
                            var coversVideo = (sr.width >= vr.width * 0.60 && sr.height >= vr.height * 0.55);
                            if ((isPosterOrBlurClass || isBlurredStyle || (coversVideo && !v.paused && v.readyState >= 2))
                                && !sib.closest('button, [role="button"], a[href]')) {
                              sib.setAttribute('data-permata-blur-bg', '1');
                              continue;
                            }
                          } else if (tag === 'DIV' && isPosterOrBlurClass && sib.childElementCount <= 2) {
                            var dr = sib.getBoundingClientRect();
                            if (dr.width >= vr.width * 0.65 && dr.height >= vr.height * 0.55
                                && !sib.querySelector('button, [role="button"], a[href]')) {
                              sib.setAttribute('data-permata-blur-bg', '1');
                              continue;
                            }
                          }
                        }
                      }
                      stripBackdropFxNode(sib);
                    }
                  }
                  var activeScope = null;
                  if (isTikTokHost) {
                    activeScope = v.closest
                        ? v.closest('article[data-e2e="recommend-list-item-container"], [data-e2e="recommend-list-item-container"], article[data-scroll-index], div[id^="column-item-video-container-"]')
                        : null;
                  } else if (isDouyinHost) {
                    activeScope = getDouyinActiveContainer()
                        || (v.closest ? v.closest('[data-e2e="feed-active-video"], .playerContainer') : null);
                  } else if (isInstagramHost) {
                    activeScope = v.closest ? v.closest('article, [role="presentation"]') : null;
                  } else if (isFacebookHost) {
                    activeScope = v.closest ? v.closest('[data-permata-fb-stage="1"], [role="dialog"], [role="main"]') : null;
                  } else if (v.parentElement) {
                    activeScope = v.parentElement.parentElement || v.parentElement;
                  }
                  if (activeScope && activeScope !== document.body && activeScope !== document.documentElement
                      && !activeScope.__permataBackdropStripped) {
                    activeScope.__permataBackdropStripped = true;
                    stripBackdropFxNode(activeScope);
                    var overlays = activeScope.querySelectorAll('div, section, button, aside, span, img, canvas');
                    var oLim = Math.min(overlays.length, 64);
                    for (var oi = 0; oi < oLim; oi++) {
                      var ov = overlays[oi];
                      if (!ov || ov === v || ov.contains(v)) continue;
                      stripBackdropFxNode(ov);
                    }
                  }
                } catch(eB) {}
              }

              function isolateOffscreenTikTokCards(v) {
                if (!isCar || !isTikTokHost || isPageHidden()) return;
                try {
                  var cards = getTikTokOrderedCards();
                  if (!cards || cards.length < 3) return;
                  var activeCard = (v && v.closest)
                      ? v.closest('article[data-e2e="recommend-list-item-container"], [data-e2e="recommend-list-item-container"], article[data-scroll-index], div[id^="column-item-video-container-"]')
                      : null;
                  if (!activeCard) activeCard = getTikTokActiveCard();
                  var activeIdx = -1;
                  for (var i = 0; i < cards.length; i++) {
                    if (cards[i].el === activeCard) { activeIdx = i; break; }
                  }
                  if (activeIdx < 0) return;
                  for (var j = 0; j < cards.length; j++) {
                    var el = cards[j].el;
                    var keepNear = (Math.abs(j - activeIdx) <= 1);
                    if (keepNear) {
                      if (el.getAttribute('data-permata-offscreen-card') === '1') {
                        el.removeAttribute('data-permata-offscreen-card');
                      }
                    } else {
                      if (el.getAttribute('data-permata-offscreen-card') !== '1') {
                        el.setAttribute('data-permata-offscreen-card', '1');
                      }
                    }
                  }
                } catch(eIso) {}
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

              // Normal playback & single skips run 100% untouched.
              // The 5,000ms Staged Deep Audio Pipeline Flush below runs ONLY when explicitly triggered
              // by the car steering PREV -> NEXT (<=2000ms) gesture:
              //   t=0..350ms:     Pause+mute ALL DOM <video>/<audio>, lock play(), STATE_PAUSED, and fire
              //                   native 350ms AUDIOFOCUS_GAIN_TRANSIENT kick to force-suspend Chromium AudioTrack
              //   t=350..4850ms:  4,500ms pure zero-PCM, zero-focus hardware standby drain (clears AOSP 3.0s
              //                   AudioFlinger RemoteSubmix standby & Android Auto MEDIA_AUDIO_STOP FIFO)
              //   t=4850..5000ms: Native pre_resume service sweep + paused -50ms seek flush (150ms settle)
              //                   to purge Chromium MediaCodec & AudioDecoder queues before any audio starts
              //   t=5000ms:       Unlock play(), strict single-producer, unmute, v.play() & clean resume.
              function isPipelineFlushLocked() {
                return !!(pipelineFlushActive && Date.now() < pipelineFlushHoldUntilMs);
              }

              function hidePipelineFlushPill() {
                if (pipelineFlushCountdownTimer) { clearInterval(pipelineFlushCountdownTimer); pipelineFlushCountdownTimer = null; }
                if (pipelineFlushDoneToastTimer) { clearTimeout(pipelineFlushDoneToastTimer); pipelineFlushDoneToastTimer = null; }
                try {
                  var el = document.getElementById('permata-audio-flush-pill');
                  if (el && el.parentNode) el.parentNode.removeChild(el);
                } catch(e) {}
              }

              function showPipelineFlushPill(text, isSuccess) {
                try {
                  if (isPageHidden()) return;
                  var el = document.getElementById('permata-audio-flush-pill');
                  if (!el) {
                    el = document.createElement('div');
                    el.id = 'permata-audio-flush-pill';
                    el.style.cssText =
                      'position:fixed;top:20px;left:50%;transform:translateX(-50%);z-index:2147483646;' +
                      'pointer-events:none;border-radius:999px;padding:8px 18px;' +
                      'font:600 13px/1.2 -apple-system,Roboto,sans-serif;letter-spacing:0.25px;' +
                      'white-space:nowrap;box-shadow:0 4px 16px rgba(0,0,0,0.45);';
                    (document.body || document.documentElement).appendChild(el);
                  }
                  if (isSuccess) {
                    el.style.background = 'rgba(14,42,28,0.90)';
                    el.style.color = '#B7FFCE';
                    el.style.border = '1px solid rgba(74,222,128,0.60)';
                  } else {
                    el.style.background = 'rgba(12,18,28,0.88)';
                    el.style.color = '#E8F4FF';
                    el.style.border = '1px solid rgba(90,190,255,0.55)';
                  }
                  el.textContent = text;
                } catch(e) {}
              }

              function clearPipelineFlushTimers() {
                if (pipelineFlushTimer) { clearTimeout(pipelineFlushTimer); pipelineFlushTimer = null; }
                if (pipelineFlushSeekTimer) { clearTimeout(pipelineFlushSeekTimer); pipelineFlushSeekTimer = null; }
                if (pipelineFlushGuardTimer1) { clearTimeout(pipelineFlushGuardTimer1); pipelineFlushGuardTimer1 = null; }
                if (pipelineFlushGuardTimer2) { clearTimeout(pipelineFlushGuardTimer2); pipelineFlushGuardTimer2 = null; }
              }

              function cancelDeepAudioPipelineFlush(cancelReason) {
                var wasActive = pipelineFlushActive || !!pipelineFlushTimer || !!pipelineFlushSeekTimer;
                pipelineFlushSeq++;
                pipelineFlushActive = false;
                pipelineFlushHoldUntilMs = 0;
                isInternalFlushResume = false;
                window.__permataFlushPlayLockUntilMs = 0;
                window.__permataInternalFlushResume = false;
                clearPipelineFlushTimers();
                hidePipelineFlushPill();
                if (wasActive && cancelReason) {
                  ensureFrame();
                  try {
                    if (window.__permataFrame) {
                      var cleanC = String(cancelReason).replace(/[^a-zA-Z0-9_-]/g, '_');
                      window.__permataFrame.src = 'permata://audio/pipeline_flush_cancel?reason=' + cleanC + '&t=' + Date.now();
                    }
                  } catch(eC) {}
                  logSync('audio_pipeline_flush_cancelled_' + cancelReason, 0, 0);
                }
                return wasActive ? 'CANCELLED' : 'IDLE';
              }

              function resolveFlushTargetVideo(preferred, allowHidden) {
                if (!allowHidden) {
                  if (preferred && preferred.isConnected && preferred.tagName === 'VIDEO' && getVideoVisibilityScore(preferred) > 0) return preferred;
                  if (activeVideo && activeVideo.isConnected && activeVideo.tagName === 'VIDEO' && getVideoVisibilityScore(activeVideo) > 0) return activeVideo;
                  var vids = document.getElementsByTagName('video');
                  var best = null;
                  var bestSc = 0;
                  for (var i = 0; i < vids.length; i++) {
                    var sc = getVideoVisibilityScore(vids[i]);
                    if (sc > bestSc) { bestSc = sc; best = vids[i]; }
                  }
                  if (best) return best;
                }
                var allV = document.getElementsByTagName('video');
                for (var p = 0; p < allV.length; p++) {
                  if (allV[p] && allV[p].isConnected && !allV[p].paused && !allV[p].ended) return allV[p];
                }
                if (preferred && preferred.isConnected) return preferred;
                if (activeVideo && activeVideo.isConnected) return activeVideo;
                if (allV.length) return allV[0];
                // TikTok photo/slideshow posts use <audio> with zero <video> elements in DOM
                var allA = document.getElementsByTagName('audio');
                for (var a = 0; a < allA.length; a++) {
                  if (allA[a] && allA[a].isConnected && !allA[a].paused && !allA[a].ended) return allA[a];
                }
                return allA.length ? allA[0] : null;
              }

              function triggerDeepAudioPipelineFlush(reason, allowHidden) {
                try {
                  var bgOk = !!allowHidden;
                  if (isPageHidden() && !bgOk) return 'HIDDEN';
                  var targetV = resolveFlushTargetVideo(activeVideo, bgOk);
                  if (!targetV || !targetV.isConnected) return 'NO_VIDEO';

                  cancelDeepAudioPipelineFlush(null);
                  var mySeq = ++pipelineFlushSeq;
                  var now = Date.now();
                  // Full 5,000 ms overall timeline:
                  //   t=0..350ms:     Chromium AudioTrack force-suspend kick (native AUDIOFOCUS_GAIN_TRANSIENT)
                  //   t=350..4850ms:  4,500 ms pure uninterrupted zero-PCM AudioFlinger/AA hardware standby drain
                  //   t=4850..5000ms: Pre-resume service sweep + paused MediaCodec seek flush (150ms settle)
                  //   t=5000ms:       Clean unmute & synchronized resume
                  var totalTimelineMs = 5000;
                  var seekSettleMs = 150;
                  var standbyDrainEndMs = totalTimelineMs - seekSettleMs;
                  var cleanReason = String(reason || 'steering_prev_next').replace(/[^a-zA-Z0-9_-]/g, '_');

                  activeVideo = targetV;
                  window.__permataUserPausedMs = 0;
                  pipelineFlushActive = true;
                  pipelineFlushHoldUntilMs = now + totalTimelineMs + 250;
                  window.__permataFlushPlayLockUntilMs = pipelineFlushHoldUntilMs;
                  window.__permataInternalFlushResume = false;
                  surfaceKickUntilMs = Math.max(surfaceKickUntilMs, now + totalTimelineMs + 900);

                  if (pauseDebounce) { clearTimeout(pauseDebounce); pauseDebounce = null; }
                  if (playDebounce) { clearTimeout(playDebounce); playDebounce = null; }
                  if (smoothOffDebounce) { clearTimeout(smoothOffDebounce); smoothOffDebounce = null; }
                  if (reconcileTimer1) { clearTimeout(reconcileTimer1); reconcileTimer1 = null; }
                  if (reconcileTimer2) { clearTimeout(reconcileTimer2); reconcileTimer2 = null; }
                  if (reconcileTimer3) { clearTimeout(reconcileTimer3); reconcileTimer3 = null; }
                  if (autoResumeTimer) { clearTimeout(autoResumeTimer); autoResumeTimer = null; }
                  if (bgSkipPauseResumeTimer) { clearTimeout(bgSkipPauseResumeTimer); bgSkipPauseResumeTimer = null; }
                  if (bgSkipAdoptTimer1) { clearTimeout(bgSkipAdoptTimer1); bgSkipAdoptTimer1 = null; }
                  if (bgSkipAdoptTimer2) { clearTimeout(bgSkipAdoptTimer2); bgSkipAdoptTimer2 = null; }
                  stopFrameClockMonitor(targetV);
                  stopQualityMonitor();

                  // Phase 1 (t=0ms): Pause & internally mute EVERY <video>/<audio> element in DOM (0 PCM writers)
                  try {
                    var allM = document.querySelectorAll('video, audio');
                    for (var i = 0; i < allM.length; i++) {
                      var m = allM[i];
                      try { if (Math.abs((m.playbackRate || 1.0) - 1.0) > 0.01) m.playbackRate = 1.0; } catch(eR) {}
                      try { if (!m.paused) m.pause(); } catch(eP) {}
                      try { if (!m.muted) muteVideoInternally(m); } catch(eM) {}
                    }
                  } catch(eAll) {}

                  // Notify Chromium MediaSession + trigger native Phase-1 focus kick.
                  // Intentionally DO NOT call bridge.onMediaPause() here: UniversalMediaBridge schedules a
                  // 5,000ms delayed REENGAGE_SILENT_ANCHOR timer on pause, which otherwise fires at t=5000ms
                  // and starts a competing Silent AudioTrack right on top of the clean resume.
                  try {
                    if (navigator.mediaSession) navigator.mediaSession.playbackState = 'paused';
                  } catch(eMs) {}
                  ensureFrame();
                  try {
                    if (window.__permataFrame) {
                      window.__permataFrame.src = 'permata://audio/pipeline_flush?phase=start&ms=' + totalTimelineMs + '&reason=' + cleanReason + '&t=' + now;
                    }
                  } catch(eF) {}
                  setSmoothClasses(false, false);
                  try { if (bridge && bridge.onVideoSmoothState) bridge.onVideoSmoothState(false); } catch(eVs) {}

                  logSync('audio_pipeline_flush_start_' + cleanReason + '_' + totalTimelineMs + 'ms', Math.round((targetV.currentTime || 0) * 1000), 0);

                  if (!bgOk && !isPageHidden()) {
                    showPipelineFlushPill('Flushing Audio: Stopping Streams... (5s)', false);
                    pipelineFlushCountdownTimer = setInterval(function() {
                      if (!pipelineFlushActive || pipelineFlushSeq !== mySeq) {
                        hidePipelineFlushPill();
                        return;
                      }
                      var elapsed = Date.now() - now;
                      var remSec = Math.max(0.1, (now + totalTimelineMs - Date.now()) / 1000.0);
                      if (elapsed < 400) {
                        showPipelineFlushPill('Flushing Audio: Stopping Streams... (' + Math.max(1, Math.ceil(remSec)) + 's)', false);
                      } else if (elapsed < standbyDrainEndMs) {
                        showPipelineFlushPill('Flushing Audio: Standby Drain... (' + Math.max(1, Math.ceil(remSec)) + 's)', false);
                      } else {
                        showPipelineFlushPill('Flushing Audio: Clearing Decoders...', false);
                      }
                    }, 300);
                  }

                  // Phase 3 (t=4850ms): After 4.5s pure zero-PCM hardware standby drain, sweep any stray
                  // service anchor and execute a paused -50ms seek flush (150ms settle) to purge Chromium
                  // MediaCodec & AudioDecoder queues before resuming at exact t=5000ms.
                  pipelineFlushTimer = setTimeout(function() {
                    pipelineFlushTimer = null;
                    if (pipelineFlushSeq !== mySeq) return;
                    if (isPageHidden() && !bgOk) {
                      cancelDeepAudioPipelineFlush('hidden_during_flush');
                      return;
                    }
                    var v = resolveFlushTargetVideo(targetV, bgOk);
                    if (!v || !v.isConnected) {
                      cancelDeepAudioPipelineFlush('video_detached');
                      return;
                    }
                    activeVideo = v;

                    if (!bgOk && !isPageHidden()) {
                      showPipelineFlushPill('Flushing Audio: Clearing Decoders...', false);
                    }
                    ensureFrame();
                    try {
                      if (window.__permataFrame) {
                        window.__permataFrame.src = 'permata://audio/pipeline_flush?phase=pre_resume&ms=' + totalTimelineMs + '&reason=' + cleanReason + '&t=' + Date.now();
                      }
                    } catch(ePre) {}

                    // Paused seek flush: discards stale decoded audio+video frames inside Chromium MediaCodec
                    try {
                      if (!isLiveStream(v) && v.readyState >= 1) {
                        var ct = Math.max(0, v.currentTime || 0);
                        var dur = v.duration;
                        var flushT = (ct >= 0.15) ? Math.max(0, ct - 0.05) : (ct + 0.01);
                        if (!isFinite(dur) || flushT < Math.max(0.2, dur - 0.35)) {
                          v.currentTime = flushT;
                        }
                      }
                    } catch(eSeek) {}

                    // Wait 150ms for Chromium PipelineImpl::StartSeeking to finish flushing decoders while silent
                    pipelineFlushSeekTimer = setTimeout(function() {
                      pipelineFlushSeekTimer = null;
                      if (pipelineFlushSeq !== mySeq) return;

                      pipelineFlushActive = false;
                      pipelineFlushHoldUntilMs = 0;
                      window.__permataFlushPlayLockUntilMs = 0;
                      resetVideoTelemetry(v);
                      enforceSingleProducer(v, true);

                      try {
                        if (!v.__permataUserMuted) {
                          // Toggle native mute true -> false right before play() so Chromium's
                          // AudioRendererMixerInput rebinds cleanly to the fresh AudioTrack/AUDIOFOCUS_GAIN.
                          setNativeMuted(v, true);
                          if (v.tagName === 'VIDEO') {
                            forceUnmuteVideo(v);
                            syncSiteUnmuteUi(v);
                          } else {
                            setNativeMuted(v, false);
                            setNativeVolume(v, 1.0);
                          }
                        }
                        try {
                          if (navigator.mediaSession) navigator.mediaSession.playbackState = 'playing';
                        } catch(eMs2) {}
                        isInternalFlushResume = true;
                        window.__permataInternalFlushResume = true;
                        var pr = v.play();
                        if (pr && pr.catch) pr.catch(function(){});
                      } catch(ePlay) {
                      } finally {
                        isInternalFlushResume = false;
                        window.__permataInternalFlushResume = false;
                      }

                      if (!isPageHidden() && v.tagName === 'VIDEO') {
                        armFrameClockMonitor(v);
                        startQualityMonitor();
                        notifySmoothState(true);
                      }
                      try { if (bridge && bridge.onMediaPlay) bridge.onMediaPlay(); } catch(eBp) {}

                      ensureFrame();
                      try {
                        if (window.__permataFrame) {
                          window.__permataFrame.src = 'permata://audio/pipeline_flush_done?reason=' + cleanReason + '&t=' + Date.now();
                        }
                      } catch(eFd) {}
                      logSync('audio_pipeline_flush_done_' + cleanReason + '_' + totalTimelineMs + 'ms', 0, 0);

                      if (pipelineFlushCountdownTimer) { clearInterval(pipelineFlushCountdownTimer); pipelineFlushCountdownTimer = null; }
                      if (!bgOk && !isPageHidden()) {
                        showPipelineFlushPill('Audio Pipeline Synced', true);
                        pipelineFlushDoneToastTimer = setTimeout(function() {
                          pipelineFlushDoneToastTimer = null;
                          hidePipelineFlushPill();
                        }, 1300);
                      } else {
                        hidePipelineFlushPill();
                      }

                      // Dual post-resume verification guards (+260ms & +700ms) so Douyin/TikTok/IG/FB never stall paused or muted
                      var verifyResumed = function() {
                        if (pipelineFlushSeq !== mySeq || pipelineFlushActive || isUserPausedRecently()) return;
                        if (isPageHidden() && !bgOk) return;
                        if (v === activeVideo && v.isConnected && !v.ended && (Date.now() - lastUserTapMs) >= 900) {
                          if (!v.__permataUserMuted && (v.muted || v.volume < 0.05)) {
                            if (v.tagName === 'VIDEO') {
                              forceUnmuteVideo(v);
                              syncSiteUnmuteUi(v);
                            } else {
                              setNativeMuted(v, false);
                              setNativeVolume(v, 1.0);
                            }
                          }
                          if (v.paused) {
                            try {
                              isInternalFlushResume = true;
                              window.__permataInternalFlushResume = true;
                              var pr2 = v.play();
                              if (pr2 && pr2.catch) pr2.catch(function(){});
                            } catch(e2) {
                            } finally {
                              isInternalFlushResume = false;
                              window.__permataInternalFlushResume = false;
                            }
                          }
                        }
                      };
                      pipelineFlushGuardTimer1 = setTimeout(function() { pipelineFlushGuardTimer1 = null; verifyResumed(); }, 260);
                      pipelineFlushGuardTimer2 = setTimeout(function() { pipelineFlushGuardTimer2 = null; verifyResumed(); }, 700);
                    }, seekSettleMs);
                  }, standbyDrainEndMs);

                  return 'ARMED:' + totalTimelineMs;
                } catch(e) {
                  cancelDeepAudioPipelineFlush('error');
                  return 'ERR:' + e.message;
                }
              }

            """);
        jsBuilder.append("""
              function resetVideoTelemetry(v) {
                lastCheckWallMs = 0;
                lastDroppedCount = 0;
                lastTotalCount = 0;
                lastQMediaTime = -1;
                lastQRenderedFrames = -1;
                clipTelemetrySent = false;
                clipStartWallMs = Date.now();
                lastRvfcWallMs = 0;
                prevRvfcPresMs = 0;
                ewmaFrameIntMs = 0;
                clipJitterSpikes = 0;
                rvfcBurstLeft = 0;
                probeLastEmitMs = clipStartWallMs;
                probeWinDrop = 0;
                probeWinTotal = 0;
                probeMaxFrameGapMs = 0;
                probeGapSpikes = 0;
                probeWaitCount = 0;
                probeStallCount = 0;
                probeWaitStartMs = 0;
                probeMaxWaitMs = 0;
                probeLastCompLagMs = 0;
                probeLastSkewMs = 0;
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

              // Passive read-only frame-pacing telemetry observer (Option 1 burst-sampled rVFC):
              // NEVER calls v.pause(), v.currentTime=, or v.playbackRate=.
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
                    if (typeof meta.expectedDisplayTime === 'number') {
                      probeLastCompLagMs = meta.presentationTime - meta.expectedDisplayTime;
                    }
                    if (prevRvfcPresMs > 0) {
                      var dtPres = meta.presentationTime - prevRvfcPresMs;
                      if (dtPres >= 8 && dtPres <= 2500) {
                        if (dtPres > probeMaxFrameGapMs) probeMaxFrameGapMs = dtPres;
                        if (dtPres >= 65) probeGapSpikes++;
                        if (dtPres <= 250) {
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
                    }
                    prevRvfcPresMs = meta.presentationTime;
                  }
                  if (meta && typeof meta.mediaTime === 'number') {
                    probeLastSkewMs = (v.currentTime - meta.mediaTime) * 1000.0;
                    if (lastCheckWallMs === 0 || (nowMs - lastCheckWallMs) >= 550) {
                      lastCheckWallMs = nowMs;
                      if (!clipTelemetrySent && clipStartWallMs > 0
                          && (nowWall - clipStartWallMs) >= 2200 && canLogSyncNow(nowWall)) {
                        clipTelemetrySent = true;
                        var rawSkewMs = probeLastSkewMs;
                        var compLagMs = probeLastCompLagMs;
                        var dropNow = 0;
                        try { if (v.getVideoPlaybackQuality) dropNow = v.getVideoPlaybackQuality().droppedVideoFrames || 0; } catch(e) {}
                        var codecTag = 'na';
                        try {
                          if (window.__permataLastVideoCodec) {
                            codecTag = String(window.__permataLastVideoCodec);
                          } else {
                            var cSrc = v.currentSrc || v.src || '';
                            if (cSrc && cSrc.indexOf('blob:') !== 0) codecTag = 'prog';
                          }
                        } catch(eCd) {}
                        var blkN = 0;
                        var steerN = 0;
                        try { blkN = Number(window.__permataBlockedCodecCount) || 0; } catch(eBk) {}
                        try { steerN = Number(window.__permataSoftSteerCodecCount) || 0; } catch(eSt) {}
                        var codecSeg = '_' + codecTag + (blkN > 0 ? ('b' + blkN) : '') + (steerN > 0 ? ('s' + steerN) : '');
                        logSync('clip_sync_lag' + Math.round(compLagMs) + '_j' + clipJitterSpikes
                            + '_' + getVideoResTag(v) + codecSeg + '_buf' + getBufferAheadMs(v), rawSkewMs, dropNow);
                        probeLastEmitMs = nowWall;
                        probeWinDrop = 0;
                        probeWinTotal = 0;
                        probeMaxFrameGapMs = 0;
                        probeGapSpikes = 0;
                        probeWaitCount = 0;
                        probeStallCount = 0;
                        probeMaxWaitMs = 0;
                      }
                    }
                  }
                  var inInitialSample = !clipTelemetrySent && clipStartWallMs > 0 && (nowWall - clipStartWallMs) < 3800;
                  if (inInitialSample) {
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
                        rvfcBurstLeft = 3;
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

                      // Accumulate read-only mid-clip stutter telemetry
                      if (dDrop > 0) probeWinDrop += dDrop;
                      if (dTotal > 0) probeWinTotal += dTotal;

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

                      // Read-only Stutter Probe:
                      // (1) Emit every >=4s whenever mid-clip drops (>=2), waiting/stalled, or rVFC frame gap >=65ms occur
                      // (2) Emit a clean mid-clip heartbeat every >=15s on clips >=10s so AA-projection stutters
                      //     (where WebView itself shows buf>5000ms, d=0, gap<=36ms) are conclusively distinguished.
                      var clipAgeMs = clipStartWallMs > 0 ? (now - clipStartWallMs) : 0;
                      var sinceProbeMs = now - probeLastEmitMs;
                      var activeWaitMs = (probeWaitStartMs > 0) ? (now - probeWaitStartMs) : 0;
                      var curMaxWaitMs = Math.max(probeMaxWaitMs, activeWaitMs);
                      var hasStutterSignal = (probeWinDrop >= 2) || (probeWaitCount > 0)
                          || (probeStallCount > 0) || (probeMaxFrameGapMs >= 65);
                      var dueStutterEmit = hasStutterSignal && (sinceProbeMs >= 4000);
                      var dueCleanHeartbeat = !hasStutterSignal && (clipAgeMs >= 10000) && (sinceProbeMs >= 15000);

                      if ((dueStutterEmit || dueCleanHeartbeat) && !isPipelineFlushLocked() && canLogSyncNow(now)) {
                        var bufNowMs = getBufferAheadMs(v);
                        var resTag = getVideoResTag(v);
                        var tagPrefix = dueStutterEmit ? 'stutter_probe_' : 'clip_mid_ok_';
                        var probeAction = tagPrefix + resTag
                            + '_buf' + bufNowMs
                            + '_d' + probeWinDrop + 'of' + probeWinTotal
                            + '_gap' + Math.round(probeMaxFrameGapMs)
                            + '_w' + probeWaitCount + 'x' + Math.round(curMaxWaitMs)
                            + '_s' + probeStallCount
                            + '_rs' + (v.readyState || 0)
                            + '_lag' + Math.round(probeLastCompLagMs);
                        logSync(probeAction, probeLastSkewMs, curDrop);
                        probeLastEmitMs = now;
                        probeWinDrop = 0;
                        probeWinTotal = 0;
                        probeMaxFrameGapMs = 0;
                        probeGapSpikes = 0;
                        probeWaitCount = 0;
                        probeStallCount = 0;
                        probeMaxWaitMs = 0;
                      }
                    } catch(e) {}
                  }
                }, 2000);
              }

              function stopQualityMonitor() {
                if (qualityTimer) { clearInterval(qualityTimer); qualityTimer = null; }
                if (autoResumeTimer) { clearTimeout(autoResumeTimer); autoResumeTimer = null; }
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

              function activateMedia(target, isPlayingEvent, strictSingle) {
                if (!target || (target.tagName !== 'VIDEO' && target.tagName !== 'AUDIO')) return;
                if (isPipelineFlushLocked() && !isInternalFlushResume) {
                  if (playDebounce) { clearTimeout(playDebounce); playDebounce = null; }
                  try { if (!target.paused) target.pause(); } catch(eP) {}
                  try { if (!target.muted) muteVideoInternally(target); } catch(eM) {}
                  return;
                }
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
                  var switched = (activeVideo !== target);
                  if (switched) {
                    if (activeVideo) stopFrameClockMonitor(activeVideo);
                    activeVideo = target;
                    resetVideoTelemetry(target);
                  }
                  enforceSingleProducer(target, !!strictSingle);
                  forceUnmuteVideo(target);
                  if (isCar && !isPageHidden() && switched) {
                    stripVideoBackdropClutter(target);
                    if (isTikTokHost) {
                      setTimeout(function() {
                        if (target === activeVideo && !isPageHidden()) isolateOffscreenTikTokCards(target);
                      }, 450);
                    }
                  }
                  if (cinemaFsArmed && !isPageHidden()) {
                    if (isFacebookHost) {
                      reclaimFacebookHeaderGap();
                      setTimeout(function() { if (cinemaFsArmed && !isPageHidden()) reclaimFacebookHeaderGap(); }, 220);
                    } else if (isInstagramHost) {
                      reclaimInstagramReelsStageAndCenter();
                      setTimeout(function() { if (cinemaFsArmed && !isPageHidden()) reclaimInstagramReelsStageAndCenter(); }, 220);
                    } else if (isTikTokHost) {
                      reclaimTikTokCinemaStage(target);
                      setTimeout(function() { if (cinemaFsArmed && !isPageHidden()) reclaimTikTokCinemaStage(target); }, 220);
                    } else if (isDouyinHost) {
                      reclaimDouyinCinemaStage(target);
                      setTimeout(function() { if (cinemaFsArmed && !isPageHidden()) reclaimDouyinCinemaStage(target); }, 220);
                    } else {
                      hideDesktopSidebarsOnce();
                      untrapVideoAncestors(target);
                    }
                    if (!target.__permataCinemaCleaned) {
                      target.__permataCinemaCleaned = true;
                      var cleanTarget = target;
                      setTimeout(function() {
                        if (cinemaFsArmed && !isPageHidden() && cleanTarget === activeVideo && cleanTarget.isConnected) {
                          cleanActiveCinemaCard(cleanTarget);
                        }
                      }, 260);
                    }
                  }
                  if (isPlayingEvent) {
                    if (isAutoUnmuteHost && !target.__permataUserMuted) {
                      syncSiteUnmuteUi(target);
                      scheduleUnmuteSweeps(target);
                    }
                    if (!isPageHidden()) {
                      if (isCar) {
                        if (!switched) stripVideoBackdropClutter(target);
                        enforceDefault1080pOr720pQuality(target);
                      }
                      armFrameClockMonitor(target);
                      startQualityMonitor();
                    }
                    scheduleWebMediaMetadataPush(target, switched ? 'clip_switch' : 'playing', switched);
                  }
                  if (!isPageHidden()) {
                    notifySmoothState(true);
                  }
                } else {
                  if (pauseDebounce) { clearTimeout(pauseDebounce); pauseDebounce = null; }
                }
                if (playDebounce) clearTimeout(playDebounce);
                playDebounce = setTimeout(function() {
                  if (isPipelineFlushLocked()) return;
                  if (bridge && bridge.onMediaPlay) bridge.onMediaPlay();
                }, 120);
              }

              // Document-level capture listeners: catches 100% of videos instantaneously while
              // gating activation strictly on visible foreground media.
              // Pre-unmute visible videos BEFORE play() so Chromium opens real 48kHz AudioTrack on frame 0
              function preUnmuteVisible(e) {
                if (isPipelineFlushLocked()) return;
                var t = e.target;
                if (t && t.tagName === 'VIDEO' && (!isPageHidden() || isBgSkipWindow()) && !t.__permataUserMuted && getVideoVisibilityScore(t) > 0) {
                  forceUnmuteVideo(t);
                }
              }

              function extractVideoIdFromFiber(el) {
                if (!el) return null;
                try {
                  var cur = el;
                  for (var depth = 0; depth < 12 && cur; depth++, cur = cur.parentElement) {
                    var keys = Object.keys(cur);
                    for (var k = 0; k < keys.length; k++) {
                      var kn = keys[k];
                      if (kn.indexOf('__reactFiber$') !== 0 && kn.indexOf('__reactProps$') !== 0 && kn.indexOf('__reactInternalInstance$') !== 0) continue;
                      var node = cur[kn];
                      for (var hops = 0; hops < 10 && node; hops++, node = node.return) {
                        var props = node.memoizedProps || node.pendingProps || node;
                        if (!props || typeof props !== 'object') continue;
                        var cands = [props, props.item, props.awemeInfo, props.aweme, props.videoData, props.data, props.itemInfo && props.itemInfo.itemStruct];
                        for (var ci = 0; ci < cands.length; ci++) {
                          var obj = cands[ci];
                          if (!obj || typeof obj !== 'object') continue;
                          var rawId = obj.awemeId || obj.aweme_id || obj.itemId || obj.item_id || obj.videoId || obj.id || '';
                          var idStr = String(rawId || '');
                          if (/^\\d{15,22}$/.test(idStr)) {
                            var auth = '';
                            try {
                              if (obj.author && (obj.author.uniqueId || obj.author.unique_id)) {
                                auth = String(obj.author.uniqueId || obj.author.unique_id);
                              } else if (typeof obj.author === 'string') {
                                auth = obj.author;
                              }
                            } catch(eA) {}
                            return { id: idStr, author: auth };
                          }
                        }
                      }
                    }
                  }
                } catch(eF) {}
                return null;
              }

              function computeMainFeedUrl() {
                var href = location.href || '';
                if (isTikTokHost) {
                  if (/\\/(video|photo)\\/\\d{15,22}/.test(href)) {
                    return 'https://www.tiktok.com/foryou';
                  }
                  return href || 'https://www.tiktok.com/foryou';
                }
                if (isDouyinHost) {
                  if (/\\/video\\/\\d{15,22}/.test(href)) {
                    return 'https://www.douyin.com/?recommend=1';
                  }
                  try {
                    var u = new URL(href);
                    if (u.searchParams.has('modal_id')) {
                      u.searchParams.delete('modal_id');
                      return u.toString() || 'https://www.douyin.com/?recommend=1';
                    }
                  } catch(eU) {}
                  return href || 'https://www.douyin.com/?recommend=1';
                }
                if (isInstagramHost) {
                  return 'https://www.instagram.com/reels/';
                }
                if (isFacebookHost) {
                  return 'https://www.facebook.com/watch/';
                }
                return href;
              }

              function extractCanonicalVideoUrl(v, scope, creatorHint) {
                var href = location.href || '';
                try {
                  if (isTikTokHost) {
                    if (/\\/@[^\\/]+\\/video\\/\\d{15,22}/.test(href)) return href;
                    var vid = '';
                    var auth = (creatorHint || '').replace(/^@+/, '').trim();
                    if (scope) {
                      var aVid = scope.querySelector('a[href*="/video/"]');
                      if (aVid) {
                        var hV = aVid.getAttribute('href') || '';
                        var mV = hV.match(/\\/@([A-Za-z0-9._-]+)\\/video\\/(\\d{15,22})/);
                        if (mV) return 'https://www.tiktok.com/@' + mV[1] + '/video/' + mV[2];
                        var mV2 = hV.match(/\\/video\\/(\\d{15,22})/);
                        if (mV2) vid = mV2[1];
                      }
                      if (!vid) {
                        var xg = scope.querySelector('[id*="xgwrapper-"], [data-video-id], [data-item-id], [data-aweme-id]');
                        if (xg) {
                          var attrPool = (xg.id || '') + ' ' + (xg.getAttribute('data-video-id') || '') + ' ' + (xg.getAttribute('data-item-id') || '') + ' ' + (xg.getAttribute('data-aweme-id') || '');
                          var mX = attrPool.match(/(\\d{16,22})/);
                          if (mX) vid = mX[1];
                        }
                      }
                    }
                    if (!vid && v) {
                      var fb = extractVideoIdFromFiber(v) || (scope ? extractVideoIdFromFiber(scope) : null);
                      if (fb && fb.id) {
                        vid = fb.id;
                        if (!auth && fb.author) auth = fb.author;
                      }
                    }
                    if (vid) {
                      return 'https://www.tiktok.com/@' + (auth ? auth : 'tiktok') + '/video/' + vid;
                    }
                    return href;
                  }
                  if (isDouyinHost) {
                    var mDyHref = href.match(/(?:\\/video\\/|modal_id=)(\\d{15,22})/);
                    if (mDyHref) return 'https://www.douyin.com/video/' + mDyHref[1];
                    var dyVid = '';
                    var curD = v;
                    for (var dd = 0; dd < 12 && curD && !dyVid; dd++, curD = curD.parentElement) {
                      var candD = (curD.getAttribute && (curD.getAttribute('data-e2e-vid') || curD.getAttribute('data-aweme-id') || curD.getAttribute('data-video-id') || curD.id)) || '';
                      var mD = candD.match(/(\\d{16,22})/);
                      if (mD) dyVid = mD[1];
                    }
                    if (!dyVid && scope) {
                      var dyAttrEl = scope.querySelector('[data-e2e-vid], [data-aweme-id], a[href*="/video/"], a[href*="modal_id="]');
                      if (dyAttrEl) {
                        var poolD = (dyAttrEl.getAttribute('data-e2e-vid') || '') + ' ' + (dyAttrEl.getAttribute('data-aweme-id') || '') + ' ' + (dyAttrEl.getAttribute('href') || '');
                        var mD2 = poolD.match(/(\\d{16,22})/);
                        if (mD2) dyVid = mD2[1];
                      }
                    }
                    if (!dyVid && v) {
                      var fbD = extractVideoIdFromFiber(v) || (scope ? extractVideoIdFromFiber(scope) : null);
                      if (fbD && fbD.id) dyVid = fbD.id;
                    }
                    if (dyVid) return 'https://www.douyin.com/video/' + dyVid;
                    return href;
                  }
                  if (isInstagramHost) {
                    if (/\\/(?:reels?|p)\\/[A-Za-z0-9_-]{6,24}/.test(href)) return href;
                    if (scope) {
                      var igA = scope.querySelector('a[href*="/reel/"], a[href*="/reels/"], a[href*="/p/"]');
                      if (igA) {
                        var igH = igA.getAttribute('href') || '';
                        if (/\\/(?:reels?|p)\\/[A-Za-z0-9_-]{6,24}/.test(igH)) {
                          return new URL(igH, location.origin).toString();
                        }
                      }
                    }
                    return href;
                  }
                  if (isFacebookHost) {
                    if (/(\\/reel\\/\\d+|\\/videos\\/\\d+|[?&]v=\\d+)/.test(href)) return href;
                    if (scope) {
                      var fbA = scope.querySelector('a[href*="/reel/"], a[href*="/videos/"], a[href*="watch/?v="]');
                      if (fbA) {
                        var fbH = fbA.getAttribute('href') || '';
                        if (fbH) return new URL(fbH, location.origin).toString();
                      }
                    }
                    return href;
                  }
                } catch(eCan) {}
                return href;
              }

              function reportExactVideoState(v, scope, platformHint, creatorHint, flushNow) {
                if (!resumeBridge || !resumeBridge.onExactVideoState || !v || !v.isConnected) return;
                // Do NOT overwrite saved position with 0 while cold exact-resume seek is still pending
                if (!exactResumeSeekDone && (Date.now() - exactResumeArmedMs) < 6000) return;
                if (exactResumeReturnFired) return;
                try {
                  var dur = (isFinite(v.duration) && v.duration > 1 && v.duration < 86400) ? Math.round(v.duration * 1000) : -1;
                  var pos = Math.max(0, Math.round((v.currentTime || 0) * 1000));
                  var sc = scope || resolveActiveVideoCardScope(v);
                  var canon = extractCanonicalVideoUrl(v, sc, creatorHint || '');
                  if (!canon || canon.indexOf('http') !== 0) return;
                  var feed = computeMainFeedUrl();
                  var plat = platformHint || getPlatformDisplayName();
                  resumeBridge.onExactVideoState(canon, feed || canon, plat, pos, dur, !!flushNow);
                } catch(eRep) {}
              }

              function tryApplyExactResumeSeek(v) {
                if (exactResumeSeekDone || !v || !v.isConnected) return;
                if (exactResumeSeekTargetSec < 3.0) { exactResumeSeekDone = true; return; }
                if ((Date.now() - exactResumeArmedMs) > 15000) {
                  exactResumeSeekDone = true;
                  return;
                }
                if (v.readyState < 1 || !isFinite(v.duration) || v.duration < 10) return;
                if (exactResumeSeekTargetSec >= (v.duration - 1.8)) {
                  exactResumeSeekDone = true;
                  return;
                }
                var curT = v.currentTime || 0;
                if (Math.abs(curT - exactResumeSeekTargetSec) <= 1.5) {
                  exactResumeSeekDone = true;
                  exactResumeActiveEl = v;
                  exactResumeStartSec = curT;
                  exactResumeMaxTimeSec = curT;
                  try { if (resumeBridge && resumeBridge.onExactSeekApplied) resumeBridge.onExactSeekApplied(Math.round(curT * 1000)); } catch(eS1) {}
                  return;
                }
                try {
                  v.currentTime = exactResumeSeekTargetSec;
                  exactResumeActiveEl = v;
                  exactResumeStartSec = exactResumeSeekTargetSec;
                  exactResumeMaxTimeSec = exactResumeSeekTargetSec;
                  exactResumeSeekRetries++;
                  logSync('exact_resume_seek', Math.round(exactResumeSeekTargetSec * 1000), Math.round(v.duration * 1000));
                  // Verify once after 400ms in case an MSE player resets currentTime back to 0 on first play()
                  setTimeout(function() {
                    try {
                      if (!v || !v.isConnected) return;
                      var tNow = v.currentTime || 0;
                      if (tNow < (exactResumeSeekTargetSec - 2.0) && exactResumeSeekRetries < 3 && (Date.now() - exactResumeArmedMs) < 12000) {
                        v.currentTime = exactResumeSeekTargetSec;
                        exactResumeSeekRetries++;
                      }
                      exactResumeSeekDone = true;
                      exactResumeStartSec = v.currentTime || exactResumeSeekTargetSec;
                      exactResumeMaxTimeSec = Math.max(exactResumeMaxTimeSec, exactResumeStartSec);
                      if (resumeBridge && resumeBridge.onExactSeekApplied) {
                        resumeBridge.onExactSeekApplied(Math.round((v.currentTime || exactResumeSeekTargetSec) * 1000));
                      }
                    } catch(eSv) { exactResumeSeekDone = true; }
                  }, 400);
                } catch(eSk) {
                  exactResumeSeekDone = true;
                }
              }

              function triggerTransparentReturnToMainFeed(v, reason) {
                if (!exactResumeStandaloneReturn || exactResumeReturnFired || !exactResumeMainFeedUrl) return;
                exactResumeReturnFired = true;
                exactResumeStandaloneReturn = false;
                try {
                  if (v && !v.paused) v.pause();
                } catch(eP) {}
                logSync('exact_resume_auto_return_' + reason, Math.round((v && v.currentTime ? v.currentTime : 0) * 1000), 0);
                try {
                  if (resumeBridge && resumeBridge.onResumedClipFinished) {
                    resumeBridge.onResumedClipFinished(exactResumeMainFeedUrl, exactResumePlatform || getPlatformDisplayName(), reason);
                  } else {
                    location.href = exactResumeMainFeedUrl;
                  }
                } catch(eRet) {
                  try { location.href = exactResumeMainFeedUrl; } catch(eL) {}
                }
              }

              function checkExactResumeClipFinish(v, fromEndedEvent) {
                if (!exactResumeStandaloneReturn || exactResumeReturnFired || !v || !v.isConnected) return;
                if (!exactResumeActiveEl && !v.paused) {
                  exactResumeActiveEl = v;
                  exactResumeStartSec = v.currentTime || 0;
                  exactResumeMaxTimeSec = exactResumeStartSec;
                }
                if (exactResumeActiveEl && v !== exactResumeActiveEl) return;
                var dur = v.duration;
                if (!isFinite(dur) || dur < 3.0) return;
                var ct = v.currentTime || 0;
                if (!exactResumeSeekDone && (Date.now() - exactResumeArmedMs) < 4000) return;
                var playedSinceStart = Math.max(0, exactResumeMaxTimeSec - exactResumeStartSec);
                if (fromEndedEvent) {
                  if (playedSinceStart >= 0.8 || ct >= (dur - 1.5)) {
                    triggerTransparentReturnToMainFeed(v, 'ended');
                  }
                  return;
                }
                // Detect loop wrap-around (TikTok / Douyin / IG / FB often loop <video> without firing 'ended')
                if (exactResumeMaxTimeSec >= (dur - 1.8) && ct < 1.5 && (exactResumeMaxTimeSec - ct) >= 2.0) {
                  triggerTransparentReturnToMainFeed(v, 'loop_wrap');
                  return;
                }
                if (ct > exactResumeMaxTimeSec) {
                  exactResumeMaxTimeSec = ct;
                }
                // Pre-loop catch at the final 250ms so looped audio never hiccups at 0:00
                if (ct >= (dur - 0.25) && (exactResumeMaxTimeSec - exactResumeStartSec) >= 1.2) {
                  triggerTransparentReturnToMainFeed(v, 'near_end');
                }
              }

              document.addEventListener('loadstart', preUnmuteVisible, true);
              document.addEventListener('loadedmetadata', function(e) {
                preUnmuteVisible(e);
                var t = e.target;
                if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
                  tryApplyExactResumeSeek(t);
                  if (exactResumeJustReturnedFeed && isAutoUnmuteHost && t.paused && isPageHidden()) {
                    try { forceUnmuteVideo(t); t.play().catch(function(){}); } catch(eBgP) {}
                  }
                }
                if (t && t === activeVideo && !t.paused && !isPipelineFlushLocked()) {
                  scheduleWebMediaMetadataPush(t, 'loadedmetadata', false);
                }
              }, true);
              document.addEventListener('durationchange', function(e) {
                var t = e.target;
                if (t && t === activeVideo && !t.paused && !isPipelineFlushLocked()) {
                  scheduleWebMediaMetadataPush(t, 'durationchange', false);
                }
              }, true);
              document.addEventListener('loadeddata', preUnmuteVisible, true);
              document.addEventListener('canplay', function(e) {
                preUnmuteVisible(e);
                var t = e.target;
                if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
                  tryApplyExactResumeSeek(t);
                  if (exactResumeJustReturnedFeed && isAutoUnmuteHost && t.paused && isPageHidden()) {
                    try { forceUnmuteVideo(t); t.play().catch(function(){}); } catch(eBgP2) {}
                  }
                }
              }, true);

              document.addEventListener('volumechange', function(e) {
                var t = e.target;
                if (pipelineFlushActive && Date.now() < pipelineFlushHoldUntilMs) {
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
                var t = e.target;
                if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
                  if (exactResumeJustReturnedFeed) exactResumeJustReturnedFeed = false;
                  tryApplyExactResumeSeek(t);
                  if (isTikTokDetailPage() && !isPageHidden()) {
                    stripTikTokDetailRightPanel(t, cinemaFsArmed);
                    setTimeout(function() { stripTikTokDetailRightPanel(t, cinemaFsArmed); }, 500);
                  }
                }
                if (t && t === activeVideo && probeWaitStartMs > 0) {
                  var wDur = Date.now() - probeWaitStartMs;
                  probeWaitStartMs = 0;
                  if (wDur > probeMaxWaitMs) probeMaxWaitMs = wDur;
                }
                activateMedia(t, true);
              }, true);

              // Read-only HTML5 buffering/network stutter probe (never mutates playback)
              document.addEventListener('waiting', function(e) {
                var t = e.target;
                if (!t || t !== activeVideo || isPageHidden() || isPipelineFlushLocked()) return;
                var now = Date.now();
                probeWaitCount++;
                if (probeWaitStartMs === 0) probeWaitStartMs = now;
                if (canLogSyncNow(now)) {
                  var dropW = 0;
                  try { if (t.getVideoPlaybackQuality) dropW = t.getVideoPlaybackQuality().droppedVideoFrames || 0; } catch(ex) {}
                  logSync('stutter_waiting_' + getVideoResTag(t)
                      + '_buf' + getBufferAheadMs(t)
                      + '_rs' + (t.readyState || 0)
                      + '_ns' + (t.networkState || 0),
                      Math.round((t.currentTime || 0) * 1000), dropW);
                  probeLastEmitMs = now;
                }
              }, true);

              document.addEventListener('stalled', function(e) {
                var t = e.target;
                if (!t || t !== activeVideo || isPageHidden() || isPipelineFlushLocked()) return;
                var now = Date.now();
                probeStallCount++;
                if (canLogSyncNow(now)) {
                  var dropS = 0;
                  try { if (t.getVideoPlaybackQuality) dropS = t.getVideoPlaybackQuality().droppedVideoFrames || 0; } catch(ex) {}
                  logSync('stutter_stalled_' + getVideoResTag(t)
                      + '_buf' + getBufferAheadMs(t)
                      + '_rs' + (t.readyState || 0)
                      + '_ns' + (t.networkState || 0),
                      Math.round((t.currentTime || 0) * 1000), dropS);
                  probeLastEmitMs = now;
                }
              }, true);

              document.addEventListener('seeked', function(e) {
                if (e.target === activeVideo) {
                  lastCheckWallMs = 0;
                }
              }, true);

              document.addEventListener('pagehide', function() {
                if (activeVideo && activeVideo.isConnected) {
                  reportExactVideoState(activeVideo, null, null, null, true);
                }
              }, true);

              document.addEventListener('pause', function(e) {
                var target = e.target;
                if (target && target === activeVideo && !exactResumeReturnFired) {
                  reportExactVideoState(target, null, null, null, true);
                }
                if (!target || (target.tagName !== 'VIDEO' && target.tagName !== 'AUDIO')) return;
                if (target !== activeVideo) return;

                var now = Date.now();
                if (pipelineFlushActive && now < pipelineFlushHoldUntilMs) {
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
                    // Never resurrect the outgoing clip while a background skip is still mid-transition
                    if (target === bgSkipBeforeVideo && (Date.now() - lastBgSkipMs) < 1100) {
                      return;
                    }
                    bgSkipPauseResumes++;
                    logSync('bg_skip_pause_recover', Math.round((target.currentTime || 0) * 1000), bgSkipPauseResumes);
                    adoptAfterBgSkip();
                  }, (isInstagramHost && target !== bgSkipBeforeVideo && (target === bgSkipLockedTarget || target === bgSkipTargetVideo)) ? 180 : 680);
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

                if (pauseDebounce) clearTimeout(pauseDebounce);
                var pauseWaitMs = (isPageHidden() && isAutoUnmuteHost && !isUserPausedRecently()) ? 700 : 380;
                pauseDebounce = setTimeout(function() {
                  pauseDebounce = null;
                  if (target === activeVideo && target.paused) {
                    // Before reporting PAUSE to native MediaSession, check if a sibling <video>/<audio>
                    // has already started playing (TikTok/Douyin/Reels auto-scroll transition).
                    if (!isUserPausedRecently()) {
                      try {
                        var sibs = document.querySelectorAll('video, audio');
                        for (var si = 0; si < sibs.length; si++) {
                          var sm = sibs[si];
                          if (sm && sm !== target && sm.isConnected && !sm.paused && !sm.ended) {
                            activateMedia(sm, true, false);
                            return;
                          }
                        }
                      } catch(eSib) {}
                    }
                    stopFrameClockMonitor(target);
                    stopQualityMonitor();
                    stopWebMediaMetadataTimers();
                    notifySmoothState(false);
                    if (bridge && bridge.onMediaPause) bridge.onMediaPause();
                  }
                }, pauseWaitMs);
              }, true);

              document.addEventListener('ended', function(e) {
                var t = e.target;
                if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
                  checkExactResumeClipFinish(t, true);
                }
                if (t === activeVideo) {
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
                if (isPipelineFlushLocked()) {
                  if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
                    try { if (!t.paused) t.pause(); } catch(eP) {}
                    try { if (!t.muted) muteVideoInternally(t); } catch(eM) {}
                  }
                  return;
                }
                if (!t || (t.tagName !== 'VIDEO' && t.tagName !== 'AUDIO') || t.paused) return;
                tryApplyExactResumeSeek(t);
                checkExactResumeClipFinish(t, false);
                if (t === activeVideo) {
                  var nowExPos = Date.now();
                  if ((nowExPos - exactResumeLastPosPushMs) >= 3000) {
                    exactResumeLastPosPushMs = nowExPos;
                    reportExactVideoState(t, null, null, null, false);
                  }
                }
                // Background auto-scroll catch-up: when Cockpit is foreground (isPageHidden()==true) and
                // TikTok/Douyin chains into a new clip whose initial 'play' event was missed or coalesced,
                // adopt the playing element immediately so MediaSession returns to PLAYING & metadata updates.
                if (isPageHidden()) {
                  if (t !== activeVideo && (!activeVideo || !activeVideo.isConnected || activeVideo.paused || activeVideo.ended)) {
                    var nowBgTu = Date.now();
                    if ((nowBgTu - lastTimeUpdateCheckMs) >= 450) {
                      lastTimeUpdateCheckMs = nowBgTu;
                      activateMedia(t, true, false);
                    }
                  }
                  return;
                }
                if (t.tagName !== 'VIDEO') return;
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
                if (isPageHidden() || isPipelineFlushLocked()) return;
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
                if (isPipelineFlushLocked()) return;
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

              // Viewport IntersectionObserver: auto-play visible swipe clip & pause off-screen decoders.
              // Always use unhooked permataNativeIO so flushSyntheticIntersections() only notifies site React
              // controllers and never self-triggers PWC's own observer mid-background-skip.
              var IoCtor = (typeof permataNativeIO === 'function') ? permataNativeIO : window.IntersectionObserver;
              var intObserver = new IoCtor(function(entries) {
                if (isPipelineFlushLocked()) return;
                var lostActive = false;
                for (var i = 0; i < entries.length; i++) {
                  var entry = entries[i];
                  var v = entry.target;
                  v.__permataIoRatio = entry.isIntersecting ? entry.intersectionRatio : 0;
                  v.__permataIoVisible = !!(entry.isIntersecting && entry.intersectionRatio >= 0.42);
                  var isValid = (entry.isIntersecting && entry.intersectionRatio >= 0.5);
                  if (isValid) {
                    if (activeVideo !== v && canTakeOverActiveVideo(v)) {
                      if (isTikTokHost && v.paused && (v.readyState || 0) < 2) {
                        forceUnmuteVideo(v);
                        continue;
                      }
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
                if (!isAutoUnmuteHost && !isPageHidden()) {
                  scheduleIframeMetadataFallback('attach');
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
                    if (!activeVideo.paused && !isPipelineFlushLocked()) {
                      var hideClipKey = (activeVideo.currentSrc || activeVideo.src || '') + '|' + Math.round(activeVideo.duration || 0);
                      if (!hideClipKey || hideClipKey !== metaCapturedClipKey || (Date.now() - lastMetaPushMs) >= 6000) {
                        pushWebMediaMetadataNow(activeVideo, true);
                      }
                    }
                    stopFrameClockMonitor(activeVideo);
                    try { activeVideo.classList.remove('permata-active-gpu'); } catch(e) {}
                  } else if (!isAutoUnmuteHost && !isPipelineFlushLocked()) {
                    pushIframePageMetadataFallback('layer_hidden', false);
                  }
                  stopQualityMonitor();
                  cancelDeepAudioPipelineFlush('layer_hidden');
                  if (reconcileTimer1) { clearTimeout(reconcileTimer1); reconcileTimer1 = null; }
                  if (reconcileTimer2) { clearTimeout(reconcileTimer2); reconcileTimer2 = null; }
                  if (reconcileTimer3) { clearTimeout(reconcileTimer3); reconcileTimer3 = null; }
                  setSmoothClasses(false, false);
                } else {
                  ensureAttached();
                  if (isInstagramHost && activeVideo && activeVideo.isConnected) {
                    try { activeVideo.scrollIntoView({ behavior: 'instant', block: 'center' }); } catch(eIgC) {}
                    if (activeVideo.paused && !isUserPausedRecently() && (Date.now() - lastBgSkipMs) < 15000) {
                      try {
                        forceUnmuteVideo(activeVideo);
                        var igPr = activeVideo.play();
                        if (igPr && igPr.catch) igPr.catch(function(){});
                      } catch(eIgP) {}
                    }
                  }
                  if (!activeVideo || !activeVideo.isConnected || getVideoVisibilityScore(activeVideo) <= 0) {
                    reconcileForegroundVideo('fg_return');
                  }
                  if (activeVideo && !activeVideo.paused) {
                    // Reset drop counters on foreground return so hidden background frame drops
                    // never trigger false ultra_smooth_drop, and re-arm surface health check.
                    lastCheckWallMs = 0;
                    lastQMediaTime = -1;
                    lastQRenderedFrames = -1;
                    lastRvfcWallMs = 0;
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
                    ? ['[aria-label="Next Card" i]', '[aria-label*="Next reel" i]', '[aria-label*="Next video" i]']
                    : ['[aria-label="Previous Card" i]', '[aria-label*="Previous reel" i]', '[aria-label*="Previous video" i]'];
                } else if (isInstagramHost) {
                  sels = isNext
                    ? ['button[aria-label*="Next reel" i]', 'button[aria-label*="Next video" i]']
                    : ['button[aria-label*="Previous reel" i]', 'button[aria-label*="Previous video" i]'];
                } else if (isBilibiliHost) {
                  sels = isNext
                    ? ['.bpx-player-ctrl-next', '.bilibili-player-video-btn-next', 'button[aria-label*="下一"]', '[title*="下一"]']
                    : ['.bpx-player-ctrl-prev', '.bilibili-player-video-btn-prev', 'button[aria-label*="上一"]', '[title*="上一"]'];
                } else {
                  sels = isNext
                    ? ['button[aria-label*="next video" i]', 'button[aria-label*="next track" i]', 'button[aria-label*="next episode" i]', '[role="button"][aria-label*="next track" i]', 'button[title*="next" i]', '[class*="btn-next" i]', '[class*="player-next" i]', 'a[rel="next"]']
                    : ['button[aria-label*="previous video" i]', 'button[aria-label*="previous track" i]', 'button[aria-label*="previous episode" i]', '[role="button"][aria-label*="previous track" i]', 'button[title*="previous" i]', '[class*="btn-prev" i]', '[class*="player-prev" i]', 'a[rel="prev"]'];
                }
                for (var i = 0; i < sels.length; i++) {
                  try {
                    var list = document.querySelectorAll(sels[i]);
                    for (var j = 0; j < list.length; j++) {
                      var el = list[j];
                      if (!el || !el.isConnected || el.disabled || el.getAttribute('aria-disabled') === 'true') continue;
                      if (!isElementOnScreen(el, true)) continue;
                      var r = el.getBoundingClientRect();
                      if (r.width >= 4 && r.height >= 4) return el;
                    }
                  } catch(e) {}
                }
                return null;
              }

              function dispatchSyntheticClick(el) {
                if (!el || !el.isConnected) return;
                try {
                  var r = el.getBoundingClientRect();
                  var cx = Math.round(r.left + Math.max(2, r.width * 0.5));
                  var cy = Math.round(r.top + Math.max(2, r.height * 0.5));
                  var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: cx, clientY: cy, button: 0, buttons: 1 };
                  try { if (typeof PointerEvent === 'function') el.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch(e1) {}
                  try { el.dispatchEvent(new MouseEvent('mousedown', opts)); } catch(e2) {}
                  try { if (typeof PointerEvent === 'function') el.dispatchEvent(new PointerEvent('pointerup', opts)); } catch(e3) {}
                  try { el.dispatchEvent(new MouseEvent('mouseup', opts)); } catch(e4) {}
                  // Single native click() only (never fire MouseEvent('click') + el.click() together, which double-skips React buttons!)
                  try { el.click(); } catch(e6) {}
                } catch(e) {}
              }

              function dispatchFeedArrowKey(isNext, targetEl) {
                var keyName = isNext ? 'ArrowDown' : 'ArrowUp';
                var keyCode = isNext ? 40 : 38;
                var targets = [];
                if (targetEl && targetEl.dispatchEvent) targets.push(targetEl);
                if (document.activeElement && document.activeElement !== document.body && targets.indexOf(document.activeElement) === -1) {
                  targets.push(document.activeElement);
                }
                if (targets.indexOf(document) === -1) targets.push(document);
                if (targets.indexOf(window) === -1) targets.push(window);
                for (var i = 0; i < targets.length; i++) {
                  try {
                    var kd = new KeyboardEvent('keydown', { key: keyName, code: keyName, keyCode: keyCode, which: keyCode, bubbles: true, cancelable: true, composed: true });
                    var ku = new KeyboardEvent('keyup', { key: keyName, code: keyName, keyCode: keyCode, which: keyCode, bubbles: true, cancelable: true, composed: true });
                    targets[i].dispatchEvent(kd);
                    targets[i].dispatchEvent(ku);
                  } catch(e) {}
                }
              }

              function getInstagramOrderedReels() {
                if (!isInstagramHost) return [];
                try {
                  var vids = document.querySelectorAll('video');
                  if (!vids || !vids.length) return [];
                  var list = [];
                  for (var i = 0; i < vids.length; i++) {
                    var v = vids[i];
                    if (!v || !v.isConnected) continue;
                    var r = v.getBoundingClientRect();
                    if (r.width < 100 || r.height < 100) continue;
                    var card = v.closest('[data-permata-ig-stage="1"], article, [role="presentation"]') || v.parentElement || v;
                    var cr = card.getBoundingClientRect();
                    list.push({ el: card, video: v, top: cr.top, rect: cr });
                  }
                  list.sort(function(a, b) { return a.top - b.top; });
                  return list;
                } catch(e) { return []; }
              }

              function advanceInstagramReelDirect(isNext) {
                try {
                  var scrollEl = findBgScrollContainer(activeVideo || bgSkipBeforeVideo);
                  bgSkipScrollEl = scrollEl;
                  var reels = getInstagramOrderedReels();
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var curIdx = -1;
                  var bestDist = 1e9;
                  for (var i = 0; i < reels.length; i++) {
                    var cy = reels[i].rect.top + reels[i].rect.height * 0.5;
                    var d = Math.abs(cy - vh * 0.5);
                    if (d < bestDist) { bestDist = d; curIdx = i; }
                  }
                  var nextIdx = (curIdx >= 0) ? (curIdx + (isNext ? 1 : -1)) : -1;
                  var target = (nextIdx >= 0 && nextIdx < reels.length) ? reels[nextIdx] : null;
                  if (target && target.el && target.el.isConnected) {
                    bgSkipTargetVideo = (target.video && target.video.isConnected) ? target.video : null;
                    // Silence outgoing Reel before snapping so audio never bleeds across Instagram transitions
                    if (bgSkipBeforeVideo && bgSkipBeforeVideo !== bgSkipTargetVideo && bgSkipBeforeVideo.isConnected) {
                      try {
                        bgSkipBeforeVideo.__permataAllowPause = true;
                        if (!bgSkipBeforeVideo.paused) bgSkipBeforeVideo.pause();
                        if (!bgSkipBeforeVideo.muted) muteVideoInternally(bgSkipBeforeVideo);
                      } catch(eIgOut) {}
                      finally { try { bgSkipBeforeVideo.__permataAllowPause = false; } catch(eIgOut2) {} }
                    }
                    try {
                      if (scrollEl && scrollEl !== document.body && scrollEl !== document.documentElement) {
                        var sr = scrollEl.getBoundingClientRect();
                        var tr = target.el.getBoundingClientRect();
                        var delta = Math.round(tr.top - sr.top);
                        if (Math.abs(delta) > 36) {
                          scrollEl.scrollTo({ top: Math.max(0, (scrollEl.scrollTop || 0) + delta), behavior: 'instant' });
                        } else {
                          target.el.scrollIntoView({ behavior: 'instant', block: 'center' });
                        }
                      } else {
                        target.el.scrollIntoView({ behavior: 'instant', block: 'center' });
                      }
                    } catch(se) {
                      try { target.el.scrollIntoView(true); } catch(se2) {}
                    }
                    try { (scrollEl || window).dispatchEvent(new Event('scroll', { bubbles: true })); } catch(e) {}
                    try { (scrollEl || window).dispatchEvent(new Event('scrollend', { bubbles: true })); } catch(e2) {}
                    scheduleSyntheticIoFlushes();
                    return 'IG_REEL_SNAP';
                  }
                  var stepH = Math.round(((scrollEl && scrollEl.clientHeight) || vh) * 0.98);
                  if (scrollEl && scrollEl !== document.body && scrollEl !== document.documentElement) {
                    var curTop = scrollEl.scrollTop || 0;
                    scrollEl.scrollTo({ top: Math.max(0, curTop + (isNext ? stepH : -stepH)), behavior: 'instant' });
                    try { scrollEl.dispatchEvent(new Event('scroll', { bubbles: true })); } catch(e) {}
                    try { scrollEl.dispatchEvent(new Event('scrollend', { bubbles: true })); } catch(e2) {}
                    scheduleSyntheticIoFlushes();
                    return 'IG_SCROLL_STEP';
                  }
                  window.scrollBy({ top: isNext ? stepH : -stepH, behavior: 'instant' });
                  scheduleSyntheticIoFlushes();
                  return 'IG_SCROLL_STEP';
                } catch(e) {
                  return 'KEY_WHEEL';
                }
              }

              function advanceFacebookReelDirect(isNext) {
                try {
                  var scrollEl = findBgScrollContainer(activeVideo || bgSkipBeforeVideo);
                  bgSkipScrollEl = scrollEl;
                  var vids = document.querySelectorAll('video');
                  var list = [];
                  for (var i = 0; i < vids.length; i++) {
                    var v = vids[i];
                    if (!v || !v.isConnected) continue;
                    var vr = v.getBoundingClientRect();
                    if (vr.width < 100 || vr.height < 100) continue;
                    var card = v.closest('[data-permata-fb-stage="1"], [role="article"]') || v.parentElement || v;
                    var cr = card.getBoundingClientRect();
                    list.push({ el: card, video: v, top: cr.top, rect: cr });
                  }
                  list.sort(function(a, b) { return a.top - b.top; });
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var curIdx = -1;
                  var bestDist = 1e9;
                  for (var j = 0; j < list.length; j++) {
                    var cy = list[j].rect.top + list[j].rect.height * 0.5;
                    var d = Math.abs(cy - vh * 0.5);
                    if (d < bestDist) { bestDist = d; curIdx = j; }
                  }
                  var nextIdx = (curIdx >= 0) ? (curIdx + (isNext ? 1 : -1)) : -1;
                  var target = (nextIdx >= 0 && nextIdx < list.length) ? list[nextIdx] : null;
                  dispatchFeedArrowKey(!!isNext, document.body || document.documentElement);
                  try {
                    var fbWh = new WheelEvent('wheel', { deltaY: isNext ? 680 : -680, deltaMode: 0, bubbles: true, cancelable: true });
                    (scrollEl || (activeVideo && activeVideo.parentElement) || document.body || document.documentElement).dispatchEvent(fbWh);
                  } catch(eFbWh) {}
                  if (target && target.el && target.el.isConnected) {
                    bgSkipTargetVideo = (target.video && target.video.isConnected) ? target.video : null;
                    try {
                      if (scrollEl && scrollEl !== document.body && scrollEl !== document.documentElement) {
                        var sr = scrollEl.getBoundingClientRect();
                        var tr = target.el.getBoundingClientRect();
                        var delta = Math.round(tr.top - sr.top);
                        if (Math.abs(delta) > 36) {
                          scrollEl.scrollTo({ top: Math.max(0, (scrollEl.scrollTop || 0) + delta), behavior: 'instant' });
                        } else {
                          target.el.scrollIntoView({ behavior: 'instant', block: 'center' });
                        }
                      } else {
                        target.el.scrollIntoView({ behavior: 'instant', block: 'center' });
                      }
                    } catch(se) {
                      try { target.el.scrollIntoView(true); } catch(se2) {}
                    }
                    try { (scrollEl || window).dispatchEvent(new Event('scroll', { bubbles: true })); } catch(e) {}
                    try { (scrollEl || window).dispatchEvent(new Event('scrollend', { bubbles: true })); } catch(e2) {}
                    scheduleSyntheticIoFlushes();
                    return 'FB_REEL_SNAP';
                  }
                  var stepH = Math.round(((scrollEl && scrollEl.clientHeight) || vh) * 0.98);
                  if (scrollEl && scrollEl !== document.body && scrollEl !== document.documentElement) {
                    scrollEl.scrollTo({ top: Math.max(0, (scrollEl.scrollTop || 0) + (isNext ? stepH : -stepH)), behavior: 'instant' });
                    try { scrollEl.dispatchEvent(new Event('scroll', { bubbles: true })); } catch(e) {}
                    try { scrollEl.dispatchEvent(new Event('scrollend', { bubbles: true })); } catch(e2) {}
                    scheduleSyntheticIoFlushes();
                    return 'FB_SCROLL_STEP';
                  }
                  window.scrollBy({ top: isNext ? stepH : -stepH, behavior: 'instant' });
                  scheduleSyntheticIoFlushes();
                  return 'FB_SCROLL_STEP';
                } catch(e) {
                  return 'KEY_WHEEL';
                }
              }

              function adoptAfterBgSkip(expectedSeq, skipIoFlush) {
                try {
                  if (typeof expectedSeq === 'number' && expectedSeq !== bgSkipSeqJs) return 'STALE_SEQ';
                  if (isUserPausedRecently()) return 'USER_PAUSED';
                  if (isPageHidden() && !skipIoFlush) flushSyntheticIntersections();
                  var dyContainer = getDouyinActiveContainer();
                  var dyVid = dyContainer ? dyContainer.querySelector('video') : null;
                  var ttCard = getTikTokActiveCard();
                  var ttMedia = ttCard ? (ttCard.querySelector('video') || ttCard.querySelector('audio')) : null;
                  var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
                  var best = null;
                  // If we already locked onto a newly landed clip for this skip, keep it locked so
                  // follow-up ticks never bounce backward to bgSkipBeforeVideo.
                  if (bgSkipLockedTarget && bgSkipLockedTarget.isConnected && bgSkipLockedTarget !== bgSkipBeforeVideo) {
                    best = bgSkipLockedTarget;
                  }
                  // Honor explicit target video from deterministic IG/FB/TikTok card snap when connected & distinct
                  if (!best && bgSkipTargetVideo && bgSkipTargetVideo.isConnected && bgSkipTargetVideo !== bgSkipBeforeVideo) {
                    var tm = (bgSkipTargetVideo.tagName === 'VIDEO') ? getVideoVisMetrics(bgSkipTargetVideo) : { ratio: 1 };
                    if (tm && tm.ratio >= 0.30) {
                      best = bgSkipTargetVideo;
                    }
                  }
                  // On TikTok Photo/Slideshow cards, audio lives in <audio> with zero <video> inside ttCard:
                  // adopt ttMedia directly so we never fall back to the previous off-screen <video>.
                  if (!best && isTikTokHost && ttMedia && ttMedia.isConnected && ttMedia.tagName === 'AUDIO') {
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
                  if (best !== bgSkipBeforeVideo) {
                    bgSkipLockedTarget = best;
                  }
                  if (best === activeVideo && best !== bgSkipBeforeVideo && !best.paused) {
                    if (!best.__permataUserMuted && (best.muted || best.volume < 0.05)) {
                      if (best.tagName === 'VIDEO') forceUnmuteVideo(best);
                      else { setNativeMuted(best, false); setNativeVolume(best, 1.0); }
                    }
                    var alreadyClipKey = (best.currentSrc || best.src || '') + '|' + Math.round(best.duration || 0);
                    if (!metaPushTimer1 && (!alreadyClipKey || alreadyClipKey !== metaCapturedClipKey)) {
                      scheduleWebMediaMetadataPush(best, 'bg_skip', false);
                    }
                    return 'ALREADY_PLAYING';
                  }
                  if (!best.__permataUserMuted) {
                    if (best.tagName === 'VIDEO') {
                      forceUnmuteVideo(best);
                      if (best.muted || best.volume < 0.05) syncSiteUnmuteUi(best);
                    } else {
                      setNativeMuted(best, false);
                      setNativeVolume(best, 1.0);
                    }
                  }
                  // On TikTok first verify pass (skipIoFlush===true), avoid forcing play() onto an empty
                  // MSE buffer (readyState < 2) so Chromium's AudioTrack does not underrun on frame 0;
                  // TikTok's BTN handler starts cleanly once audio segments attach (fallback pass +480ms still catches stalls).
                  if (best.paused) {
                    var deferEmptyTikTokMse = isTikTokHost && skipIoFlush && best.tagName === 'VIDEO' && (best.readyState || 0) < 2;
                    if (!deferEmptyTikTokMse) {
                      try {
                        var pr = best.play();
                        if (pr && pr.catch) pr.catch(function(){});
                      } catch(eP) {}
                    }
                  }
                  activateMedia(best, !best.paused, true);
                  if (!best.paused) {
                    try { if (!isPipelineFlushLocked() && bridge && bridge.onMediaPlay) bridge.onMediaPlay(); } catch(eBp2) {}
                  }
                  if (!metaPushTimer1) {
                    scheduleWebMediaMetadataPush(best, 'bg_skip', true);
                  }
                  return 'ADOPTED';
                } catch(e) {
                  return 'ERR:' + e.message;
                }
              }

              function skipBackground(isNext) {
                try {
                  window.__permataUserPausedMs = 0;
                  bgSkipSeqJs++;
                  lastBgSkipMs = Date.now();
                  lastSwipeOrScrollMs = lastBgSkipMs;
                  bgSkipWheelRetried = false;
                  bgSkipPauseResumes = 0;
                  bgSkipStep1Mode = '';
                  if (bgSkipPauseResumeTimer) { clearTimeout(bgSkipPauseResumeTimer); bgSkipPauseResumeTimer = null; }
                  if (bgSkipAdoptTimer1) { clearTimeout(bgSkipAdoptTimer1); bgSkipAdoptTimer1 = null; }
                  if (bgSkipAdoptTimer2) { clearTimeout(bgSkipAdoptTimer2); bgSkipAdoptTimer2 = null; }
                  bgSkipTargetVideo = null;
                  bgSkipLockedTarget = null;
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
                  // Single clean click + synthetic IntersectionObserver flushes so paused Coolwalk WebViews hydrate next clip!
                  var btn = findPlatformSkipButton(!!isNext);
                  if (btn) {
                    dispatchSyntheticClick(btn);
                    scheduleSyntheticIoFlushes();
                    bgSkipStep1Mode = 'BTN';
                    return 'BTN';
                  }

                  // Strategy 2: Platform-deterministic vertical card snap for TikTok, Instagram Reels, & Facebook Reels
                  if (isTikTokHost) {
                    var directMode = advanceTikTokFeedDirect(!!isNext);
                    bgSkipStep1Mode = directMode;
                    return directMode;
                  }
                  if (isInstagramHost) {
                    var igMode = advanceInstagramReelDirect(!!isNext);
                    bgSkipStep1Mode = igMode;
                    return igMode;
                  }
                  if (isFacebookHost) {
                    var fbMode = advanceFacebookReelDirect(!!isNext);
                    bgSkipStep1Mode = fbMode;
                    return fbMode;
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
                  if (!isAutoUnmuteHost && bgSkipScrollEl) {
                    try {
                      var stepH = Math.round((bgSkipScrollEl.clientHeight || window.innerHeight || 800) * 0.85);
                      if (stepH > 120) {
                        var curTop = bgSkipScrollEl.scrollTop || 0;
                        bgSkipScrollEl.scrollTop = Math.max(0, curTop + (isNext ? stepH : -stepH));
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
                  // Un-isolate offscreen TikTok cards first so adjacent articles have real layout geometry
                  try {
                    var iso = document.querySelectorAll('[data-permata-offscreen-card="1"]');
                    for (var ii = 0; ii < iso.length; ii++) iso[ii].removeAttribute('data-permata-offscreen-card');
                  } catch(eIso) {}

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

                  // Single deterministic action only: when the adjacent card is already mounted, snap directly
                  // to targetCard without stacking ArrowDown + WheelEvent (which caused 2-clip jumps & bounces).
                  if (targetCard && targetCard.isConnected) {
                    bgSkipTargetVideo = targetCard.querySelector('video') || targetCard.querySelector('audio') || null;
                    try {
                      if (scrollEl && scrollEl !== document.body && scrollEl !== document.documentElement) {
                        var sr = scrollEl.getBoundingClientRect();
                        var tr = targetCard.getBoundingClientRect();
                        var delta = Math.round(tr.top - sr.top);
                        if (Math.abs(delta) > 40) {
                          if (scrollEl.scrollTo) scrollEl.scrollTo({ top: Math.max(0, (scrollEl.scrollTop || 0) + delta), behavior: 'instant' });
                          else scrollEl.scrollTop = Math.max(0, (scrollEl.scrollTop || 0) + delta);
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
                    try { (scrollEl || window).dispatchEvent(new Event('scrollend', { bubbles: true })); } catch(e2) {}
                    scheduleSyntheticIoFlushes();
                    return 'TT_CARD_SNAP';
                  }

                  // Fallback when virtualized list has not mounted the adjacent card yet: single ArrowKey + instant scroll
                  dispatchFeedArrowKey(!!isNext, document.body || document.documentElement);
                  var stepPx = Math.round(((scrollEl && scrollEl.clientHeight) || window.innerHeight || 800) * 0.96);
                  if (scrollEl && scrollEl !== document.body && scrollEl !== document.documentElement) {
                    var nextTop = Math.max(0, (scrollEl.scrollTop || 0) + (isNext ? stepPx : -stepPx));
                    if (scrollEl.scrollTo) scrollEl.scrollTo({ top: nextTop, behavior: 'instant' });
                    else scrollEl.scrollTop = nextTop;
                    try { scrollEl.dispatchEvent(new Event('scroll', { bubbles: true })); } catch(e) {}
                    try { scrollEl.dispatchEvent(new Event('scrollend', { bubbles: true })); } catch(e2) {}
                  } else {
                    window.scrollBy({ top: isNext ? stepPx : -stepPx, behavior: 'instant' });
                  }
                  scheduleSyntheticIoFlushes();
                  return 'TT_SCROLL_STEP';
                } catch(e) {
                  return 'KEY_ONLY';
                }
              }

              function verifyBgSkip(isNext) {
                try {
                  if (isPageHidden()) flushSyntheticIntersections();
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
                  var realMediaSwapped = containerChanged
                      || prevDisconnected
                      || (curVid && curVid !== bgSkipBeforeVideo)
                      || (curSrc && curSrc !== bgSkipBeforeSrc)
                      || durChanged;
                  // On Facebook Reels, clicking a disabled/stale Next Card button or hitting the end of the
                  // mounted DOM pool can momentarily pause or bounce-scroll the SAME video without switching Reels.
                  // Require an actual URL/element/src/duration change so stuck Reels escalate to NEED_TOUCH_SWIPE.
                  var videoChanged = isFacebookHost ? realMediaSwapped : (realMediaSwapped || prevTransitioned);

                  var staleOldStillPlaying = !!(isAutoUnmuteHost && !isDouyinHost && !videoChanged && !hrefChanged
                      && bgSkipBeforeVideo && bgSkipBeforeVideo.isConnected && !bgSkipBeforeVideo.paused
                      && (!curVid || curVid === bgSkipBeforeVideo));
                  var acceptScrollOnly = isFacebookHost ? false : (scrollMoved && !staleOldStillPlaying);
                  if (acceptScrollOnly || hrefChanged || videoChanged) {
                    var snapSeq = bgSkipSeqJs;
                    var adoptRes = adoptAfterBgSkip(snapSeq, true);
                    if (bgSkipAdoptTimer1) { clearTimeout(bgSkipAdoptTimer1); bgSkipAdoptTimer1 = null; }
                    if (bgSkipAdoptTimer2) { clearTimeout(bgSkipAdoptTimer2); bgSkipAdoptTimer2 = null; }
                    // Only run a follow-up adopt pass if the new clip hasn't locked & started playing yet
                    if (adoptRes !== 'ALREADY_PLAYING' && (!bgSkipLockedTarget || bgSkipLockedTarget.paused)) {
                      bgSkipAdoptTimer1 = setTimeout(function() {
                        bgSkipAdoptTimer1 = null;
                        adoptAfterBgSkip(snapSeq, false);
                      }, 480);
                    }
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
                  if (isInstagramHost && !bgSkipWheelRetried) {
                    bgSkipWheelRetried = true;
                    advanceInstagramReelDirect(!!isNext);
                    dispatchFeedArrowKey(!!isNext, document.body || document.documentElement);
                    return 'NEED_JS_RETRY';
                  }
                  if (isFacebookHost && !bgSkipWheelRetried) {
                    bgSkipWheelRetried = true;
                    advanceFacebookReelDirect(!!isNext);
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

            """);
        jsBuilder.append("""
              function untrapVideoAncestors(v, forceRefresh) {
                if (!cinemaFsArmed || isDouyinHost || isFacebookHost || !(isTikTokHost || isInstagramHost)) return;
                if (!v || !v.isConnected) return;
                if (v.__permataFsUntrapped && !forceRefresh) return;
                v.__permataFsUntrapped = true;
                try {
                  var cur = v.parentElement;
                  var depth = 0;
                  var hitScroll = false;
                  while (cur && depth < 12 && cur !== document.body && cur !== document.documentElement) {
                    var role = cur.getAttribute ? (cur.getAttribute('role') || '') : '';
                    var tag = cur.tagName;
                    var cs = window.getComputedStyle(cur);
                    var ov = cs ? (cs.overflowY || cs.overflow || '') : '';
                    var isScrollEl = (ov.indexOf('auto') !== -1 || ov.indexOf('scroll') !== -1 || ov.indexOf('overlay') !== -1)
                        && cur.scrollHeight > cur.clientHeight + 80;
                    if (isScrollEl || role === 'main' || tag === 'MAIN') {
                      hitScroll = true;
                    }
                    if (hitScroll) {
                      cur.setAttribute('data-permata-fs-expand', '1');
                    } else {
                      var r = cur.getBoundingClientRect();
                      if (r.height >= 160 && r.width >= 120) {
                        cur.setAttribute('data-permata-fs-card', '1');
                      }
                    }
                    cur = cur.parentElement;
                    depth++;
                  }
                } catch(e) {}
              }


              function stripTikTokDetailRightPanel(v, forceCinemaExpand) {
                if (!isTikTokDetailPage() || isPageHidden()) return 0;
                var changed = 0;
                try {
                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var targetV = (v && v.isConnected) ? v : ((activeVideo && activeVideo.isConnected) ? activeVideo : document.querySelector('video'));
                  var skipSel = '[aria-label*="Go to next video" i], [aria-label*="Go to previous video" i], [data-e2e="arrow-down"], [data-e2e="arrow-up"]';

                  if (!document.getElementById('permata-tt-detail-clean-css')) {
                    var dStyle = document.createElement('style');
                    dStyle.id = 'permata-tt-detail-clean-css';
                    dStyle.textContent =
                      '[data-permata-tt-detail-hide="1"] { display: none !important; width: 0 !important; min-width: 0 !important; max-width: 0 !important; height: 0 !important; opacity: 0 !important; visibility: hidden !important; pointer-events: none !important; overflow: hidden !important; flex: 0 0 0px !important; }' +
                      '[data-permata-tt-detail-expand="1"] { flex: 1 1 100% !important; width: 100% !important; min-width: 0 !important; max-width: 100vw !important; margin-right: 0 !important; padding-right: 0 !important; right: 0 !important; grid-template-columns: 1fr !important; }' +
                      '[data-permata-tt-detail-expand="1"] video { width: 100% !important; height: 100% !important; max-width: 100% !important; max-height: 100vh !important; object-fit: contain !important; background: #000000 !important; }';
                    (document.head || document.documentElement).appendChild(dStyle);
                  }

                  var hideAttr = forceCinemaExpand ? 'data-permata-fs-hide' : 'data-permata-tt-detail-hide';
                  var expandAttr = forceCinemaExpand ? 'data-permata-fs-expand' : 'data-permata-tt-detail-expand';

                  var markRightPanelHidden = function(panelEl, videoBranchEl) {
                    if (!panelEl || !panelEl.isConnected) return;
                    if (targetV && (panelEl === targetV || panelEl.contains(targetV))) return;
                    if (panelEl.querySelector && (panelEl.querySelector('video') || panelEl.querySelector(skipSel))) return;
                    if (panelEl.getAttribute(hideAttr) !== '1') {
                      panelEl.setAttribute(hideAttr, '1');
                      changed++;
                    }
                    if (panelEl.getAttribute('data-permata-tt-detail-hide') !== '1') {
                      panelEl.setAttribute('data-permata-tt-detail-hide', '1');
                      changed++;
                    }
                    if (videoBranchEl && videoBranchEl.isConnected) {
                      if (videoBranchEl.getAttribute(expandAttr) !== '1') {
                        videoBranchEl.setAttribute(expandAttr, '1');
                        changed++;
                      }
                      if (videoBranchEl.getAttribute('data-permata-tt-detail-expand') !== '1') {
                        videoBranchEl.setAttribute('data-permata-tt-detail-expand', '1');
                        changed++;
                      }
                      var pEl = videoBranchEl.parentElement;
                      if (pEl && pEl !== document.body && pEl !== document.documentElement) {
                        if (pEl.getAttribute(expandAttr) !== '1') {
                          pEl.setAttribute(expandAttr, '1');
                          changed++;
                        }
                        if (pEl.getAttribute('data-permata-tt-detail-expand') !== '1') {
                          pEl.setAttribute('data-permata-tt-detail-expand', '1');
                          changed++;
                        }
                      }
                    }
                  };

                  // Pass A: Walk UP from active <video> and remove any right-hand sibling column (Comments / You may like / Sponsored Ad)
                  if (targetV && targetV.isConnected) {
                    var vr = targetV.getBoundingClientRect();
                    var cur = targetV.parentElement;
                    for (var depth = 0; depth < 16 && cur && cur !== document.body && cur !== document.documentElement; depth++, cur = cur.parentElement) {
                      var par = cur.parentElement;
                      if (!par) break;
                      var sibs = par.children;
                      for (var si = 0; si < sibs.length; si++) {
                        var sib = sibs[si];
                        if (!sib || sib === cur || !sib.isConnected) continue;
                        if (sib.querySelector && (sib.querySelector('video') || sib.querySelector(skipSel))) continue;
                        var sr = sib.getBoundingClientRect();
                        if (sr.width < 150 || sr.height < vh * 0.28) continue;
                        var isRightColumn = (sr.left >= vw * 0.45) && (sr.right >= vw - 40) && (sr.width <= vw * 0.62);
                        var isBesideVideoRight = (vr.width > 80 && sr.left >= vr.right - 40 && sr.width >= 160 && sr.width <= vw * 0.62);
                        if (isRightColumn || isBesideVideoRight) {
                          markRightPanelHidden(sib, cur);
                        }
                      }
                      if (forceCinemaExpand) {
                        var cr = cur.getBoundingClientRect();
                        if (cr.width >= 120 && cr.height >= 120) {
                          if (cur.getAttribute('data-permata-fs-expand') !== '1') {
                            cur.setAttribute('data-permata-fs-expand', '1');
                            changed++;
                          }
                          if (cur.getAttribute('data-permata-fs-card') !== '1') {
                            cur.setAttribute('data-permata-fs-card', '1');
                            changed++;
                          }
                        }
                      }
                    }
                  }

                  // Pass B: Semantic seed scan for right-side "Comments" / "You may like" / "Sponsored" panel
                  var rightSeeds = document.querySelectorAll(
                    '[data-e2e="comment-list"], [data-e2e="browse-comment-list"], [data-e2e="comment-input"], [data-e2e="search-comment-container"], [data-e2e="sponsored-label"], [role="tablist"], [class*="DivContentContainer"], [class*="DivCommentMain"], [class*="DivCommentSidebar"], [class*="DivRightContainer"]'
                  );
                  for (var ri = 0; ri < Math.min(rightSeeds.length, 40); ri++) {
                    var seed = rightSeeds[ri];
                    if (!seed || !seed.isConnected) continue;
                    if (targetV && (seed === targetV || seed.contains(targetV))) continue;
                    var sRect = seed.getBoundingClientRect();
                    if (sRect.width <= 0 || sRect.height <= 0) continue;
                    if (sRect.left < vw * 0.42) continue;
                    var bestCol = seed;
                    var walk = seed.parentElement;
                    for (var up = 0; up < 12 && walk && walk !== document.body && walk !== document.documentElement; up++, walk = walk.parentElement) {
                      if (targetV && walk.contains(targetV)) break;
                      if (walk.querySelector && (walk.querySelector('video') || walk.querySelector(skipSel))) break;
                      var wr = walk.getBoundingClientRect();
                      if (wr.left >= vw * 0.40 && wr.width >= 150 && wr.width <= vw * 0.62 && wr.height >= vh * 0.30) {
                        bestCol = walk;
                      }
                    }
                    var vidSib = null;
                    if (bestCol && bestCol.parentElement && targetV) {
                      var pKids = bestCol.parentElement.children;
                      for (var pk = 0; pk < pKids.length; pk++) {
                        if (pKids[pk] !== bestCol && pKids[pk].contains && pKids[pk].contains(targetV)) {
                          vidSib = pKids[pk];
                          break;
                        }
                      }
                    }
                    markRightPanelHidden(bestCol, vidSib);
                  }

                  // Pass C: Text-tab fallback ("Comments" / "You may like") for fully obfuscated TikTok builds
                  var tabCands = document.querySelectorAll('div, span, button, p');
                  var tabLim = Math.min(tabCands.length, 260);
                  for (var ti = 0; ti < tabLim; ti++) {
                    var tc = tabCands[ti];
                    if (!tc || !tc.isConnected || tc.childElementCount > 1) continue;
                    var tTxt = (tc.textContent || '').trim();
                    if (tTxt !== 'Comments' && tTxt !== 'You may like' && tTxt !== 'Sponsored' && tTxt !== '评论') continue;
                    var tRect = tc.getBoundingClientRect();
                    if (tRect.width <= 0 || tRect.height <= 0 || tRect.left < vw * 0.45) continue;
                    var bestTCol = null;
                    var tw = tc.parentElement;
                    for (var tu = 0; tu < 14 && tw && tw !== document.body && tw !== document.documentElement; tu++, tw = tw.parentElement) {
                      if (targetV && tw.contains(targetV)) break;
                      if (tw.querySelector && (tw.querySelector('video') || tw.querySelector(skipSel))) break;
                      var twr = tw.getBoundingClientRect();
                      if (twr.left >= vw * 0.40 && twr.width >= 160 && twr.width <= vw * 0.62 && twr.height >= vh * 0.30) {
                        bestTCol = tw;
                      }
                    }
                    if (bestTCol) {
                      var tVidSib = null;
                      if (bestTCol.parentElement && targetV) {
                        var tk = bestTCol.parentElement.children;
                        for (var tkI = 0; tkI < tk.length; tkI++) {
                          if (tk[tkI] !== bestTCol && tk[tkI].contains && tk[tkI].contains(targetV)) {
                            tVidSib = tk[tkI];
                            break;
                          }
                        }
                      }
                      markRightPanelHidden(bestTCol, tVidSib);
                      break;
                    }
                  }
                } catch(eTtd) {}
                return changed;
              }

              function reclaimTikTokCinemaStage(v) {
                if (!cinemaFsArmed || !isTikTokHost || isPageHidden()) return 0;
                var changed = 0;
                try {
                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var skipSel = '[aria-label*="Go to next video" i], [aria-label*="Go to previous video" i], [data-e2e="arrow-down"], [data-e2e="arrow-up"]';
                  // 1. Hide semantic & class-based TikTok desktop sidebars/headers safely (never hiding video/skip ancestors)
                  var ttBars = document.querySelectorAll(
                    '#app-header, header, aside, nav, [role="navigation"], [role="banner"], [role="complementary"], [data-e2e="nav-side-bar"], div[data-e2e*="nav"], [class*="SideNav"], [class*="DivSideNav"], [class*="NavContainer"], [class*="DivHeaderContainer"], [class*="DivTopNav"]'
                  );
                  for (var bi = 0; bi < ttBars.length; bi++) {
                    var b = ttBars[bi];
                    if (!b || !b.isConnected || b.getAttribute('data-permata-fs-hide') === '1') continue;
                    if (b.querySelector && (b.querySelector('video') || b.querySelector(skipSel))) continue;
                    var br = b.getBoundingClientRect();
                    if (br.width <= 0 || br.height <= 0) continue;
                    var isLeftOrRightRail = (br.width >= 40 && br.width <= Math.max(400, vw * 0.56) && br.height >= vh * 0.40 && (br.left <= 28 || br.right >= vw - 28));
                    var isTopHeader = (br.top <= 24 && br.height <= 120 && br.width >= vw * 0.45);
                    if (isLeftOrRightRail || isTopHeader) {
                      b.setAttribute('data-permata-fs-hide', '1');
                      changed++;
                    }
                  }
                  // 2. Geometric left-rail seed scan (handles obfuscated TikTok CSS module class names after Back-button reflow)
                  var ttNavSeeds = document.querySelectorAll(
                    '[data-e2e="nav-foryou"], [data-e2e="nav-following"], [data-e2e="nav-explore"], [data-e2e="nav-live"], [data-e2e="nav-profile"], a[href="/foryou"], a[href^="/foryou?"], a[href="/following"], a[href="/explore"], a[href="/live"]'
                  );
                  for (var si = 0; si < ttNavSeeds.length; si++) {
                    var seed = ttNavSeeds[si];
                    if (!seed || !seed.isConnected) continue;
                    var sr = seed.getBoundingClientRect();
                    if (sr.width <= 0 || sr.height <= 0 || sr.left > 280) continue;
                    var bestRail = null;
                    var walk = seed.parentElement;
                    for (var up = 0; up < 10 && walk && walk !== document.body && walk !== document.documentElement; up++, walk = walk.parentElement) {
                      if (walk.querySelector && (walk.querySelector('video') || walk.querySelector(skipSel))) break;
                      var wr = walk.getBoundingClientRect();
                      if (wr.left <= 28 && wr.width >= 44 && wr.width <= 380 && wr.height >= vh * 0.40) {
                        bestRail = walk;
                      }
                    }
                    if (bestRail && bestRail.getAttribute('data-permata-fs-hide') !== '1') {
                      bestRail.setAttribute('data-permata-fs-hide', '1');
                      changed++;
                      if (bestRail.parentElement) {
                        var sibs = bestRail.parentElement.children;
                        for (var sk = 0; sk < sibs.length; sk++) {
                          var sib = sibs[sk];
                          if (sib && sib !== bestRail && sib.querySelector && sib.querySelector('video')) {
                            if (sib.getAttribute('data-permata-fs-expand') !== '1') {
                              sib.setAttribute('data-permata-fs-expand', '1');
                              changed++;
                            }
                          }
                        }
                      }
                    }
                  }
                  // 3. Untrap active video card & expand feed wrapper ancestors to 100vw x 100vh
                  var targetV = (v && v.isConnected) ? v : ((activeVideo && activeVideo.isConnected) ? activeVideo : null);
                  if (!targetV) {
                    var actCard = getTikTokActiveCard();
                    targetV = actCard ? actCard.querySelector('video') : null;
                  }
                  // 2b. One-shot active-card & feed-shell class tagging (replaces live :has(video) and [class*="..."] CSS rules)
                  var ttHideClassRe = /(DivActionItemContainer|ActionItemContainer|DivActionBar|ActionBarContainer|DivVideoInfoContainer|DivDescription|DivAuthorContainer|DivBottomContainer|DivMusicCard|DivCommentListContainer|DivCommentContainer|DivMediaCardBottom|DivAnchor|DivInbox|DivFloating|DivBlurBackground|ImgPoster|DivSeekBarContainer|DivMusicDisc|SideNav|DivSideNav|DivHeaderContainer)/;
                  var ttExpandClassRe = /(DivBodyContainer|DivMainContainer|DivOneColumnContainer)/;
                  var ttScope = (targetV && targetV.closest)
                      ? (targetV.closest('article[data-e2e="recommend-list-item-container"], [data-e2e="recommend-list-item-container"], article[data-scroll-index], div[id^="column-item-video-container-"]') || document.body)
                      : document.body;
                  if (ttScope) {
                    var ttDivs = ttScope.querySelectorAll('div, section, aside, img, canvas');
                    var ttLim = Math.min(ttDivs.length, 160);
                    for (var ti = 0; ti < ttLim; ti++) {
                      var td = ttDivs[ti];
                      if (!td || !td.isConnected || td === targetV) continue;
                      if (td.getAttribute('data-permata-fs-hide') === '1') continue;
                      var tCls = String(td.className || '');
                      if (!tCls) continue;
                      if (ttHideClassRe.test(tCls)) {
                        if (targetV && td.contains(targetV)) continue;
                        if (isProtectedSkipControl(td)) continue;
                        if (td.querySelector && (td.querySelector('video') || td.querySelector(skipSel))) continue;
                        td.setAttribute('data-permata-fs-hide', '1');
                        changed++;
                      }
                    }
                  }
                  if (targetV) {
                    var ttAnc = targetV.parentElement;
                    for (var ta = 0; ta < 10 && ttAnc && ttAnc !== document.body && ttAnc !== document.documentElement; ta++, ttAnc = ttAnc.parentElement) {
                      var aCls = String(ttAnc.className || '');
                      if (aCls && ttExpandClassRe.test(aCls) && ttAnc.getAttribute('data-permata-fs-expand') !== '1') {
                        ttAnc.setAttribute('data-permata-fs-expand', '1');
                        changed++;
                      }
                    }
                    untrapVideoAncestors(targetV, true);
                  }
                  changed += stripTikTokDetailRightPanel(targetV, true);
                  if (changed > 0 && !isDispatchingTtResize) {
                    isDispatchingTtResize = true;
                    try { window.dispatchEvent(new Event('resize')); } catch(eR) {}
                    finally { isDispatchingTtResize = false; }
                  }
                } catch(eTt) {}
                return changed;
              }

              function reclaimDouyinCinemaStage(v) {
                if (!cinemaFsArmed || !isDouyinHost || isPageHidden()) return 0;
                var changed = 0;
                try {
                  var targetV = (v && v.isConnected) ? v : ((activeVideo && activeVideo.isConnected) ? activeVideo : null);
                  var dySel =
                    'xg-controls, .xgplayer-controls, .xg-right-bar, .xg-left-bar, .xg-top-bar, .xgplayer-bottom,' +
                    '.video-info-container, .account-info, .danmaku-container,' +
                    '[data-e2e="video-player-digg"], [data-e2e="feed-comment-icon"],' +
                    '[data-e2e="video-player-collect"], [data-e2e="video-player-share"],' +
                    '[data-e2e="video-desc"], [data-e2e="feed-video-nickname"],' +
                    '[data-e2e="video-music"], [data-e2e="video-author-avatar"],' +
                    '[data-e2e="video-side-bar"], [data-e2e="video-player-danmaku"],' +
                    '.dy-account-close, .login-mask-enter-done';
                  var els = document.querySelectorAll(dySel);
                  var lim = Math.min(els.length, 240);
                  for (var i = 0; i < lim; i++) {
                    var el = els[i];
                    if (!el || !el.isConnected || el.getAttribute('data-permata-fs-hide') === '1') continue;
                    if (targetV && (el === targetV || el.contains(targetV))) continue;
                    if (el.querySelector && el.querySelector('video')) continue;
                    el.setAttribute('data-permata-fs-hide', '1');
                    changed++;
                  }
                } catch(eDy) {}
                return changed;
              }

              function hideDesktopSidebarsOnce() {
                if (!cinemaFsArmed || isDouyinHost || isFacebookHost) return;
                if (!(isTikTokHost || isInstagramHost)) {
                  // Generic media hosts: one-shot tag comments/danmaku/banners/popups/promos/ads without live [class*=] CSS
                  try {
                    var genTarget = (activeVideo && activeVideo.isConnected) ? activeVideo : null;
                    var genHideRe = /(comment|danmaku|barrage|share|like|avatar|reply|message|banner|popup|promo|recommend|google_ads|ad-banner|ad-container|sponsored)/i;
                    var gNodes = document.querySelectorAll('div, section, aside, ul, li, ins, [id], [data-e2e]');
                    var gLim = Math.min(gNodes.length, 220);
                    var gVw = window.innerWidth || 1000;
                    var gVh = window.innerHeight || 800;
                    for (var gi = 0; gi < gLim; gi++) {
                      var gn = gNodes[gi];
                      if (!gn || !gn.isConnected || gn.getAttribute('data-permata-fs-hide') === '1') continue;
                      if (genTarget && (gn === genTarget || gn.contains(genTarget))) continue;
                      if (gn.querySelector && gn.querySelector('video')) continue;
                      var gKey = String(gn.className || '') + ' ' + String(gn.id || '') + ' ' + (gn.getAttribute('data-e2e') || '');
                      if (!genHideRe.test(gKey)) continue;
                      var gr = gn.getBoundingClientRect();
                      if (gr.width <= 0 || gr.height <= 0) continue;
                      if (gr.width > gVw * 0.78 && gr.height > gVh * 0.78) continue;
                      gn.setAttribute('data-permata-fs-hide', '1');
                    }
                  } catch(eGen) {}
                  return;
                }
                try {
                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var skipSel = '[aria-label="Next Card" i], [aria-label="Previous Card" i], [aria-label*="Go to next video" i], [aria-label*="Go to previous video" i], [data-e2e="arrow-down"], [data-e2e="arrow-up"]';
                  var blocks = document.querySelectorAll('aside, nav, [role="navigation"], [role="complementary"], div[data-e2e*="nav"]');
                  for (var i = 0; i < blocks.length; i++) {
                    var b = blocks[i];
                    if (!b || !b.isConnected || b.querySelector('video') || b.querySelector(skipSel)) continue;
                    var r = b.getBoundingClientRect();
                    if (r.width >= 40 && r.width <= 380 && r.height >= vh * 0.45 && (r.left <= 24 || r.right >= vw - 24)) {
                      b.setAttribute('data-permata-fs-hide', '1');
                    }
                  }
                  // Instagram desktop web renders its collapsed left icon rail (72px) & expanded rail (244px)
                  // inside plain <div> wrappers with no <nav>/<aside>/role="navigation". Locate it via
                  // left-docked Instagram nav links/SVGs and sibling columns, then reclaim the horizontal space.
                  if (isInstagramHost) {
                    var igNavSeeds = document.querySelectorAll(
                      'svg[aria-label="Instagram" i], svg[aria-label="Home" i], svg[aria-label="Reels" i], svg[aria-label="Search" i], svg[aria-label="Explore" i], svg[aria-label="Settings" i], svg[aria-label="Notifications" i], a[href="/"], a[href="/reels/"], a[href="/explore/"], a[href="/direct/inbox/"]'
                    );
                    for (var s = 0; s < igNavSeeds.length; s++) {
                      var seed = igNavSeeds[s];
                      if (!seed || !seed.isConnected) continue;
                      var sr = seed.getBoundingClientRect();
                      if (sr.width <= 0 || sr.height <= 0 || sr.left > 260) continue;
                      var bestRail = null;
                      var walk = seed.parentElement;
                      for (var up = 0; up < 12 && walk && walk !== document.body && walk !== document.documentElement; up++, walk = walk.parentElement) {
                        if (walk.querySelector && (walk.querySelector('video') || walk.querySelector(skipSel))) break;
                        var wr = walk.getBoundingClientRect();
                        if (wr.left <= 24 && wr.width >= 40 && wr.width <= 360 && wr.height >= vh * 0.45) {
                          bestRail = walk;
                        }
                      }
                      if (bestRail && bestRail.getAttribute('data-permata-fs-hide') !== '1') {
                        bestRail.setAttribute('data-permata-fs-hide', '1');
                      }
                    }
                    // Also hide any direct left-column non-video sibling of activeVideo / main ancestors
                    var igRef = (activeVideo && activeVideo.isConnected) ? activeVideo : document.querySelector('main, [role="main"]');
                    var igAnc = igRef;
                    for (var ia = 0; ia < 14 && igAnc && igAnc !== document.body && igAnc !== document.documentElement; ia++, igAnc = igAnc.parentElement) {
                      var igPrev = igAnc.previousElementSibling;
                      for (var ip = 0; ip < 3 && igPrev; ip++, igPrev = igPrev.previousElementSibling) {
                        if (igPrev.getAttribute('data-permata-fs-hide') === '1') continue;
                        if (igPrev.querySelector && (igPrev.querySelector('video') || igPrev.querySelector(skipSel))) continue;
                        var ipr = igPrev.getBoundingClientRect();
                        if (ipr.left <= 24 && ipr.width >= 40 && ipr.width <= 360 && ipr.height >= vh * 0.45) {
                          igPrev.setAttribute('data-permata-fs-hide', '1');
                        }
                      }
                      var ics = window.getComputedStyle(igAnc);
                      if (ics) {
                        var iml = parseFloat(ics.marginLeft) || 0;
                        var ipl = parseFloat(ics.paddingLeft) || 0;
                        var ileft = (ics.position !== 'static') ? (parseFloat(ics.left) || 0) : 0;
                        var ir = igAnc.getBoundingClientRect();
                        if ((iml >= 36 && iml <= 380) || (ipl >= 36 && ipl <= 380) || (ileft >= 36 && ileft <= 380)
                            || (ir.left >= 36 && ir.left <= 380 && ir.width >= vw * 0.55)) {
                          igAnc.setAttribute('data-permata-fs-expand', '1');
                        }
                      }
                    }
                  }
                  if (activeVideo && activeVideo.isConnected) {
                    var p = activeVideo.parentElement;
                    for (var d = 0; d < 12 && p && p !== document.body && p !== document.documentElement; d++, p = p.parentElement) {
                      var pcs = window.getComputedStyle(p);
                      var ml = pcs ? parseFloat(pcs.marginLeft) : 0;
                      var pl = pcs ? parseFloat(pcs.paddingLeft) : 0;
                      if ((ml >= 40 && ml <= 380) || (pl >= 40 && pl <= 380)) {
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

                  var fbSkipSel = '[aria-label="Next Card" i], [aria-label="Previous Card" i], [aria-label*="Next reel" i], [aria-label*="Previous reel" i]';

                  // 1a. Hide Facebook Reels banners/sidebars & tag aria-label overlays/seekbars/skip arrows one-shot (zero live :has() / [aria-label*=] CSS)
                  try {
                    var fbNavs = document.querySelectorAll('aside, nav, [role="banner"], [role="navigation"], [role="complementary"]');
                    for (var fn = 0; fn < fbNavs.length; fn++) {
                      var nb = fbNavs[fn];
                      if (!nb || !nb.isConnected || nb.getAttribute('data-permata-fs-hide') === '1') continue;
                      if (nb.querySelector && (nb.querySelector('video') || nb.querySelector(fbSkipSel))) continue;
                      nb.setAttribute('data-permata-fs-hide', '1');
                      fixed++;
                    }
                    var fbHideLblRe = /^(like|unlike|comment|share|mute|unmute)$|(send in messenger|messages|chat|more|volume)/i;
                    var fbProgLblRe = /(seek|video time)/i;
                    var fbDimLblRe = /^(next card|previous card)$|(next reel|previous reel)/i;
                    var fbAriaEls = document.querySelectorAll('[aria-label]');
                    var fbALim = Math.min(fbAriaEls.length, 260);
                    for (var fa = 0; fa < fbALim; fa++) {
                      var ae = fbAriaEls[fa];
                      if (!ae || !ae.isConnected) continue;
                      var al = (ae.getAttribute('aria-label') || '').trim();
                      if (!al) continue;
                      if (fbDimLblRe.test(al)) {
                        if (ae.getAttribute('data-permata-fs-dim') !== '1') {
                          ae.setAttribute('data-permata-fs-dim', '1');
                          fixed++;
                        }
                      } else if (fbProgLblRe.test(al)) {
                        if (ae.getAttribute('data-permata-fs-progress') !== '1') {
                          ae.setAttribute('data-permata-fs-progress', '1');
                          fixed++;
                        }
                      } else if (fbHideLblRe.test(al)) {
                        if (ae.getAttribute('data-permata-fs-hide') === '1') continue;
                        if (curV && (ae === curV || ae.contains(curV))) continue;
                        if (ae.querySelector && (ae.querySelector('video') || ae.querySelector(fbSkipSel))) continue;
                        ae.setAttribute('data-permata-fs-hide', '1');
                        fixed++;
                      }
                    }
                    // Also detect left-rail menu by its exact tab/link labels ("For you", "Following", "Profile")
                    // even when Facebook Comet omits role="navigation" on the sidebar wrapper.
                    var fbMenuItems = document.querySelectorAll('a, [role="link"], [role="tab"], [role="button"], span');
                    var fbLim = Math.min(fbMenuItems.length, 320);
                    for (var fm = 0; fm < fbLim; fm++) {
                      var mi = fbMenuItems[fm];
                      if (!mi || !mi.isConnected || mi.childElementCount > 2) continue;
                      var mt = (mi.textContent || '').trim();
                      if (!/^(for you|following|profile|explore|reels|notifications|为你推荐|关注|个人主页)$/i.test(mt)) continue;
                      var mir = mi.getBoundingClientRect();
                      if (mir.width <= 0 || mir.height <= 0 || mir.left > vw * 0.30 || mir.top > vh * 0.55) continue;
                      var bestSide = null;
                      var sw = mi.parentElement;
                      for (var su = 0; su < 12 && sw && sw !== document.body && sw !== document.documentElement; su++, sw = sw.parentElement) {
                        if (sw.querySelector && (sw.querySelector('video') || sw.querySelector(fbSkipSel))) break;
                        var swr = sw.getBoundingClientRect();
                        if (swr.left <= 32 && swr.width >= 60 && swr.width <= 420 && swr.height >= 90) {
                          bestSide = sw;
                        }
                      }
                      if (bestSide && bestSide.getAttribute('data-permata-fs-hide') !== '1') {
                        bestSide.setAttribute('data-permata-fs-hide', '1');
                        fixed++;
                      }
                    }
                  } catch(eFbNav) {}

                  // 1b. Hide empty top header spacer <div>s AND left-rail sibling columns adjacent to video ancestors
                  for (var s = 0; s < seen.length; s++) {
                    var prev = seen[s].previousElementSibling;
                    for (var pSteps = 0; pSteps < 3 && prev; pSteps++, prev = prev.previousElementSibling) {
                      if (prev.getAttribute('data-permata-fs-hide') === '1') continue;
                      if (prev.querySelector && (prev.querySelector('video') || prev.querySelector(fbSkipSel))) continue;
                      var pr = prev.getBoundingClientRect();
                      if (pr.width >= vw * 0.80 && pr.height >= 28 && pr.height <= 96 && pr.top >= -8 && pr.top <= 24) {
                        var isBanner = (prev.getAttribute('role') === 'banner');
                        var hasInteractive = !!(prev.querySelector && prev.querySelector('button, a, input'));
                        var txtLen = (prev.textContent || '').trim().length;
                        if (isBanner || (!hasInteractive && txtLen === 0)) {
                          prev.setAttribute('data-permata-fs-hide', '1');
                          fixed++;
                        }
                      } else if (pr.left <= 32 && pr.width >= 60 && pr.width <= 420 && pr.height >= vh * 0.30) {
                        prev.setAttribute('data-permata-fs-hide', '1');
                        fixed++;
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
                    var isOuterWideShell = (r.width >= vw * 0.78 && r.height >= vh * 0.35);
                    var isTallCardShell = (r.width >= vw * 0.25 && r.height >= vh * 0.35 && r.height <= vh - 12);
                    if (!isOuterWideShell && !isTallCardShell) continue;

                    var cs = window.getComputedStyle(el);
                    if (!cs) continue;
                    var topPx = parseFloat(cs.top);
                    var ptPx = parseFloat(cs.paddingTop);
                    var pbPx = parseFloat(cs.paddingBottom);
                    var mtPx = parseFloat(cs.marginTop);
                    var mbPx = parseFloat(cs.marginBottom);
                    var mlPx = parseFloat(cs.marginLeft);
                    var plPx = parseFloat(cs.paddingLeft);
                    var mrPx = parseFloat(cs.marginRight);
                    var prPx = parseFloat(cs.paddingRight);
                    var leftPx = (cs.position !== 'static') ? parseFloat(cs.left) : 0;

                    if (((isFinite(mlPx) && mlPx >= 24) || (isFinite(plPx) && plPx >= 24)
                        || (isFinite(mrPx) && mrPx >= 24) || (isFinite(prPx) && prPx >= 24)
                        || (isFinite(leftPx) && leftPx >= 24) || (r.left >= 24 && r.width >= vw * 0.45))
                        && el.getAttribute('data-permata-fb-fullw') !== '1') {
                      el.setAttribute('data-permata-fb-fullw', '1');
                      fixed++;
                    }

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

                  // 3b. Full-Viewport Best-Fit Stage for ALL Facebook Reels (both landscape & portrait):
                  //     Walks every single-video ancestor up to the feed scroller/multi-card stack so no
                  //     intermediate aspect-ratio/padding-top/max-height wrapper clips vertical height,
                  //     and pins <video> to 100% x 100% with object-fit:contain (original aspect ratio).
                  try {
                    if (curV && curV.isConnected) {
                      var vWrap = curV.parentElement;
                      if (vWrap && vWrap !== document.body && vWrap !== document.documentElement) {
                        if (vWrap.getAttribute('data-permata-fb-vwrap') !== '1') {
                          vWrap.setAttribute('data-permata-fb-vwrap', '1');
                          fixed++;
                        }
                      }
                      var stEl = curV.parentElement;
                      var hitMultiOrScroll = false;
                      for (var sd = 0; sd < 14 && stEl && stEl !== document.body && stEl !== document.documentElement; sd++, stEl = stEl.parentElement) {
                        var vidCount = 1;
                        try { vidCount = stEl.querySelectorAll('video').length; } catch(eVc) {}
                        var stCs = window.getComputedStyle(stEl);
                        var stOv = stCs ? (stCs.overflowY || stCs.overflow || '') : '';
                        var isScroller = ((stOv.indexOf('auto') !== -1 || stOv.indexOf('scroll') !== -1 || stOv.indexOf('overlay') !== -1)
                            && stEl.scrollHeight > stEl.clientHeight + 80);
                        var isTallStack = (vidCount > 1 || stEl.scrollHeight > vh * 1.45);

                        if (isScroller) {
                          if (stEl.getAttribute('data-permata-fb-scroll') !== '1') {
                            stEl.setAttribute('data-permata-fb-scroll', '1');
                            fixed++;
                          }
                          hitMultiOrScroll = true;
                          continue;
                        }
                        if (isTallStack) {
                          if (stEl.getAttribute('data-permata-fb-fullw') !== '1') {
                            stEl.setAttribute('data-permata-fb-fullw', '1');
                            fixed++;
                          }
                          hitMultiOrScroll = true;
                          continue;
                        }
                        if (!hitMultiOrScroll) {
                          if (stEl.getAttribute('data-permata-fb-stage') !== '1') {
                            stEl.setAttribute('data-permata-fb-stage', '1');
                            fixed++;
                          }
                          if (stCs && stCs.position !== 'static') {
                            var stTop = parseFloat(stCs.top);
                            if (isFinite(stTop) && stTop >= 1 && stTop <= 260
                                && stEl.getAttribute('data-permata-fb-top0') !== '1') {
                              stEl.setAttribute('data-permata-fb-top0', '1');
                              fixed++;
                            }
                          }
                        } else {
                          if (stEl.getAttribute('data-permata-fb-fullw') !== '1') {
                            stEl.setAttribute('data-permata-fb-fullw', '1');
                            fixed++;
                          }
                          var stR = stEl.getBoundingClientRect();
                          if (stR.height >= vh * 0.35 && stR.height <= vh - 8
                              && stEl.getAttribute('data-permata-fb-fullh') !== '1') {
                            stEl.setAttribute('data-permata-fb-fullh', '1');
                            fixed++;
                          }
                        }
                      }
                      if (curV.getAttribute('data-permata-fb-video') !== '1') {
                        curV.setAttribute('data-permata-fb-video', '1');
                        fixed++;
                      }
                    }
                  } catch(eFbSt) {}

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

              function reclaimInstagramReelsStageAndCenter() {
                if (!cinemaFsArmed || !isInstagramHost || isPageHidden()) return 0;
                try {
                  var vw = window.innerWidth || document.documentElement.clientWidth || 0;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 0;
                  if (vw < 200 || vh < 200) return 0;

                  hideDesktopSidebarsOnce();
                  try {
                    var igHideLblRe = /(like|unlike|comment|share|save|remove|more|direct|messages)/i;
                    var igAriaEls = document.querySelectorAll('[aria-label]');
                    var igALim = Math.min(igAriaEls.length, 220);
                    for (var ia = 0; ia < igALim; ia++) {
                      var iae = igAriaEls[ia];
                      if (!iae || !iae.isConnected || iae.getAttribute('data-permata-fs-hide') === '1') continue;
                      var ial = (iae.getAttribute('aria-label') || '').trim();
                      if (!ial || !igHideLblRe.test(ial)) continue;
                      if (isProtectedSkipControl(iae)) continue;
                      if (iae.querySelector && iae.querySelector('video')) continue;
                      iae.setAttribute('data-permata-fs-hide', '1');
                    }
                  } catch(eIgA) {}
                  var curV = (activeVideo && activeVideo.isConnected) ? activeVideo : null;
                  if (!curV) {
                    var vids = document.getElementsByTagName('video');
                    var bestSc = 0;
                    for (var i = 0; i < vids.length; i++) {
                      var sc = getVideoVisibilityScore(vids[i]);
                      if (sc > bestSc) { bestSc = sc; curV = vids[i]; }
                    }
                  }
                  if (!curV || !curV.isConnected) return 0;
                  var beforeTop = curV.getBoundingClientRect().top;
                  var fixed = 0;

                  // Full-Viewport Best-Fit Stage for Instagram Reels (matching Facebook Reels fb_header_reclaimed):
                  // Walks every single-video ancestor up to the feed scroller/multi-reel stack so no
                  // intermediate card wrapper or aspect-ratio box shrinks vertical height, and pins <video>
                  // to 100% x 100% centered with object-fit:contain (original aspect ratio, zero crop).
                  var vWrap = curV.parentElement;
                  if (vWrap && vWrap !== document.body && vWrap !== document.documentElement) {
                    if (vWrap.getAttribute('data-permata-ig-vwrap') !== '1') {
                      vWrap.setAttribute('data-permata-ig-vwrap', '1');
                      fixed++;
                    }
                  }

                  // Identify the SINGLE outermost Reel card directly below the multi-video stack/scroller
                  // (never stamp 100vw x 100vh on all 16 nested wrappers, which explodes GPU layers on AA VirtualDisplay).
                  var outerCard = null;
                  var stEl = curV.parentElement;
                  var hitMultiOrScroll = false;
                  for (var sd = 0; sd < 16 && stEl && stEl !== document.body && stEl !== document.documentElement; sd++, stEl = stEl.parentElement) {
                    var vidCount = 1;
                    try { vidCount = stEl.querySelectorAll('video').length; } catch(eVc) {}
                    var stCs = window.getComputedStyle(stEl);
                    var stOv = stCs ? (stCs.overflowY || stCs.overflow || '') : '';
                    var isScroller = ((stOv.indexOf('auto') !== -1 || stOv.indexOf('scroll') !== -1 || stOv.indexOf('overlay') !== -1)
                        && stEl.scrollHeight > stEl.clientHeight + 80);
                    var isTallStack = (vidCount > 1 || stEl.scrollHeight > vh * 1.45);

                    if (isScroller) {
                      if (stEl.getAttribute('data-permata-ig-scroll') !== '1') {
                        stEl.setAttribute('data-permata-ig-scroll', '1');
                        fixed++;
                      }
                      hitMultiOrScroll = true;
                      continue;
                    }
                    if (isTallStack) {
                      if (stEl.getAttribute('data-permata-ig-fullw') !== '1') {
                        stEl.setAttribute('data-permata-ig-fullw', '1');
                        fixed++;
                      }
                      hitMultiOrScroll = true;
                      continue;
                    }
                    if (!hitMultiOrScroll) {
                      outerCard = stEl;
                    } else {
                      if (stEl.getAttribute('data-permata-ig-fullw') !== '1') {
                        stEl.setAttribute('data-permata-ig-fullw', '1');
                        fixed++;
                      }
                      var stR = stEl.getBoundingClientRect();
                      if (stR.height >= vh * 0.35 && stR.height <= vh - 8
                          && stEl.getAttribute('data-permata-ig-fullh') !== '1') {
                        stEl.setAttribute('data-permata-ig-fullh', '1');
                        fixed++;
                      }
                    }
                  }
                  if (outerCard && outerCard.getAttribute('data-permata-ig-stage') !== '1') {
                    outerCard.setAttribute('data-permata-ig-stage', '1');
                    fixed++;
                    var ocCs = window.getComputedStyle(outerCard);
                    if (ocCs && ocCs.position !== 'static') {
                      var ocTop = parseFloat(ocCs.top);
                      if (isFinite(ocTop) && ocTop >= 1 && ocTop <= 260
                          && outerCard.getAttribute('data-permata-ig-top0') !== '1') {
                        outerCard.setAttribute('data-permata-ig-top0', '1');
                        fixed++;
                      }
                    }
                  }
                  if (curV.getAttribute('data-permata-ig-video') !== '1') {
                    curV.setAttribute('data-permata-ig-video', '1');
                    fixed++;
                  }

                  // Strip rounded corners from video & immediate clipping card shells
                  try {
                    var rp = curV.parentElement;
                    for (var rd = 0; rd < 10 && rp && rp !== document.body && rp !== document.documentElement; rd++, rp = rp.parentElement) {
                      if (rp.getAttribute('data-permata-ig-noradius') !== '1') {
                        var rcs = window.getComputedStyle(rp);
                        if (rcs && (parseFloat(rcs.borderTopLeftRadius) > 0 || parseFloat(rcs.borderTopRightRadius) > 0
                            || parseFloat(rcs.borderBottomLeftRadius) > 0 || parseFloat(rcs.borderBottomRightRadius) > 0)) {
                          rp.setAttribute('data-permata-ig-noradius', '1');
                        }
                      }
                    }
                  } catch(eIgRad) {}

                  if (fixed > 0 && !igReclaimLogged) {
                    igReclaimLogged = true;
                    var afterTop = curV.getBoundingClientRect().top;
                    logSync('ig_stage_reclaimed_t' + Math.round(beforeTop) + '_to_' + Math.round(afterTop), Math.round(beforeTop - afterTop), fixed);
                  }
                  return fixed;
                } catch(e) { return 0; }
              }

              function isProtectedSkipControl(el) {
                if (!el || el.nodeType !== 1) return false;
                try {
                  var sel = 'button[data-e2e="arrow-down"], button[data-e2e="arrow-up"], button[aria-label*="Go to next video" i], button[aria-label*="Go to previous video" i], [aria-label="Next Card" i], [aria-label="Previous Card" i], [aria-label*="Next reel" i], [aria-label*="Previous reel" i], .xgplayer-playswitch-next, .xgplayer-playswitch-prev, [data-e2e="video-switch-next-arrow"], [data-e2e="video-switch-prev-arrow"]';
                  if ((el.matches && el.matches(sel)) || (el.querySelector && el.querySelector(sel))) return true;
                } catch(e) {}
                return false;
              }

              // Ultra-Clean Cinema Overlay Pass (ONLY runs while cinemaFsArmed === true):
              // Strips ads, notes, comments, avatars, likes, counts, shares, reply, and message overlays
              // around the active <video> without ever touching <video>, its ancestors, or skip controls.
              function cleanActiveCinemaCard(v) {
                if (!cinemaFsArmed || isPageHidden()) return;
                try {
                  var targetV = (v && v.isConnected) ? v : ((activeVideo && activeVideo.isConnected) ? activeVideo : null);
                  if (!targetV) return;
                  var vr = targetV.getBoundingClientRect();
                  if (vr.width < 120 || vr.height < 80) return;

                  var scope = null;
                  if (isDouyinHost) {
                    scope = getDouyinActiveContainer() || targetV.closest('[data-e2e="feed-active-video"], .playerContainer');
                  } else if (isTikTokHost) {
                    scope = targetV.closest('article[data-e2e="recommend-list-item-container"], [data-e2e="recommend-list-item-container"], article[data-scroll-index], div[id^="column-item-video-container-"]');
                  } else if (isInstagramHost) {
                    scope = targetV.closest('article, [role="presentation"], main') || document.body;
                  } else if (isFacebookHost) {
                    scope = targetV.closest('[role="main"], [role="dialog"]') || document.body;
                  } else {
                    scope = targetV.parentElement ? (targetV.parentElement.parentElement || targetV.parentElement) : document.body;
                  }
                  if (!scope) scope = document.body;
                  if (!scope) return;

                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var clutterRe = /(like|unlike|comment|reply|replies|share|send|message|direct|inbox|save|bookmark|favorite|favourite|collect|repost|avatar|profile|follow|subscribe|sponsored|promoted|advert|ad\\b|note|caption|description|music|audio|original audio|sound|more options|options|gift|shop|cart|danmaku|barrage|点赞|评论|回复|收藏|转发|分享|私信|消息|关注|广告|推广|弹幕|原声|音乐|suka|komen|kongsi|simpan|balas|mesej|iklan)/i;

                  var els = scope.querySelectorAll('button, [role="button"], a[href], section, aside, [aria-label], [data-e2e], [class*="action" i], [class*="comment" i], [class*="share" i], [class*="like" i], [class*="avatar" i], [class*="author" i], [class*="caption" i], [class*="desc" i], [class*="note" i], [class*="reply" i], [class*="message" i], [class*="count" i], [class*="sponsor" i], [class*="advert" i]');
                  var limit = Math.min(els.length, 320);
                  for (var i = 0; i < limit; i++) {
                    var el = els[i];
                    if (!el || !el.isConnected || el === targetV || el.contains(targetV)) continue;
                    if (el.getAttribute('data-permata-cinema-clean') === '1') continue;
                    if (isProtectedSkipControl(el)) continue;
                    if (el.querySelector && el.querySelector('video')) continue;

                    var lbl = ((el.getAttribute('aria-label') || '') + ' '
                        + (el.getAttribute('title') || '') + ' '
                        + (el.getAttribute('data-e2e') || '') + ' '
                        + String(el.className || '')).trim();
                    var txt = (el.childElementCount <= 2) ? (el.textContent || '').trim() : '';
                    var isCountText = (txt.length > 0 && txt.length <= 12 && /^\\d[\\d.,]*\\s*[kKmMbB万亿+]?$/.test(txt));
                    var matched = (lbl && clutterRe.test(lbl)) || (txt && txt.length <= 40 && clutterRe.test(txt)) || isCountText;
                    if (!matched) continue;

                    var r = el.getBoundingClientRect();
                    if (r.width <= 0 || r.height <= 0) continue;
                    // Never wipe a giant page container (>75% of both width & height)
                    if (r.width > vw * 0.75 && r.height > vh * 0.75) continue;
                    el.setAttribute('data-permata-cinema-clean', '1');
                  }

                  // Instagram Reels extra Cinema clean pass:
                  // Instagram uses obfuscated StyleX class names on the bottom-left caption/author box
                  // and bottom-right audio thumbnail / floating Messages pill.
                  if (isInstagramHost) {
                    var igExtra = document.querySelectorAll(
                      'a[href*="/reels/audio/"], a[href*="/direct/"], svg[aria-label="Direct" i], svg[aria-label="Messenger" i], svg[aria-label="Audio" i], svg[aria-label="Like" i], svg[aria-label="Unlike" i], svg[aria-label="Comment" i], svg[aria-label="Share" i], svg[aria-label="Save" i], svg[aria-label="More" i]'
                    );
                    for (var igi = 0; igi < igExtra.length; igi++) {
                      var ie = igExtra[igi];
                      if (!ie || !ie.isConnected) continue;
                      var btnWrap = ie.closest('button, [role="button"], a[href]') || ie;
                      if (!btnWrap || btnWrap === targetV || btnWrap.contains(targetV) || isProtectedSkipControl(btnWrap)) continue;
                      if (btnWrap.querySelector && btnWrap.querySelector('video')) continue;
                      var bwr = btnWrap.getBoundingClientRect();
                      if (bwr.width > 0 && bwr.height > 0 && bwr.width <= 320 && bwr.height <= 140) {
                        btnWrap.setAttribute('data-permata-cinema-clean', '1');
                      }
                    }
                    // Hide bottom-left author/caption/translation block & bottom-right floating Messages pill
                    var igLeaf = scope.querySelectorAll('a[href^="/"], span, div');
                    var igLim = Math.min(igLeaf.length, 420);
                    for (var igj = 0; igj < igLim; igj++) {
                      var nl = igLeaf[igj];
                      if (!nl || !nl.isConnected || nl === targetV || nl.contains(targetV)) continue;
                      if (nl.getAttribute('data-permata-cinema-clean') === '1' || isProtectedSkipControl(nl)) continue;
                      if (nl.querySelector && nl.querySelector('video')) continue;
                      var nlr = nl.getBoundingClientRect();
                      if (nlr.width <= 0 || nlr.height <= 0 || nlr.top < vh * 0.60) continue;
                      if (nlr.width > vw * 0.72 || nlr.height > vh * 0.36) continue;
                      var nTxt = (nl.childElementCount <= 3) ? (nl.textContent || '').trim() : '';
                      var isBottomLeftOverlay = (nlr.left < vr.left + vr.width * 0.45 && nlr.right <= vr.right + 40 && nlr.height <= vh * 0.30
                          && (/(see translation|original audio|follow|people|more|…|\\.\\.\\.)/i.test(nTxt) || (nl.tagName === 'A' && nTxt.length > 0 && nTxt.length <= 40)));
                      var isBottomRightCornerPill = (nlr.left >= vw * 0.65 && nlr.bottom >= vh - 120 && nlr.width <= 260 && nlr.height <= 96
                          && (nl.tagName === 'A' || (nl.querySelector && nl.querySelector('img, svg'))));
                      if (isBottomLeftOverlay || isBottomRightCornerPill) {
                        // Hide the immediate small overlay card wrapper if safe, else hide the node itself
                        var hideNode = nl;
                        if (isBottomLeftOverlay && nl.parentElement && nl.parentElement !== scope && !nl.parentElement.contains(targetV)
                            && !(nl.parentElement.querySelector && nl.parentElement.querySelector('video'))) {
                          var prIg = nl.parentElement.getBoundingClientRect();
                          if (prIg.width > 0 && prIg.width <= vw * 0.65 && prIg.height > 0 && prIg.height <= vh * 0.30 && prIg.top >= vh * 0.60) {
                            hideNode = nl.parentElement;
                          }
                        }
                        hideNode.setAttribute('data-permata-cinema-clean', '1');
                      }
                    }
                  }
                } catch(eCl) {}
              }

              function disarmCinemaFullScreen() {
                cinemaFsArmed = false;
                try {
                  var ids = ['permata-cinema-fs-css', 'permata-douyin-fs', 'permata-ig-css', 'permata-tt-css', 'permata-god-mode-css', 'permata-common-css'];
                  for (var idIdx = 0; idIdx < ids.length; idIdx++) {
                    var stEl = document.getElementById(ids[idIdx]);
                    if (stEl && stEl.parentNode) stEl.parentNode.removeChild(stEl);
                  }
                  window.__permataWipeHost = '';
                  var attrs = [
                    'data-permata-cinema-clean', 'data-permata-fs-hide', 'data-permata-fs-expand', 'data-permata-fs-card', 'data-permata-fs-dim', 'data-permata-fs-progress',
                    'data-permata-fb-top0', 'data-permata-fb-pt0', 'data-permata-fb-pb0', 'data-permata-fb-mt0',
                    'data-permata-fb-mb0', 'data-permata-fb-fullh', 'data-permata-fb-fullw', 'data-permata-fb-stage',
                    'data-permata-fb-vwrap', 'data-permata-fb-scroll', 'data-permata-fb-video', 'data-permata-fb-noradius',
                    'data-permata-ig-top0', 'data-permata-ig-fullh', 'data-permata-ig-fullw', 'data-permata-ig-stage',
                    'data-permata-ig-vwrap', 'data-permata-ig-scroll', 'data-permata-ig-video', 'data-permata-ig-noradius'
                  ];
                  var marked = document.querySelectorAll('[data-permata-cinema-clean], [data-permata-fs-hide], [data-permata-fs-expand], [data-permata-fs-card], [data-permata-fs-dim], [data-permata-fs-progress], [data-permata-fb-fullw], [data-permata-fb-stage], [data-permata-fb-vwrap], [data-permata-fb-scroll], [data-permata-fb-video], [data-permata-fb-fullh], [data-permata-fb-top0], [data-permata-fb-pt0], [data-permata-fb-pb0], [data-permata-fb-mt0], [data-permata-fb-mb0], [data-permata-fb-noradius], [data-permata-ig-fullw], [data-permata-ig-stage], [data-permata-ig-vwrap], [data-permata-ig-scroll], [data-permata-ig-video], [data-permata-ig-fullh], [data-permata-ig-top0], [data-permata-ig-noradius]');
                  for (var i = 0; i < marked.length; i++) {
                    for (var a = 0; a < attrs.length; a++) {
                      marked[i].removeAttribute(attrs[a]);
                    }
                  }
                  var vids = document.getElementsByTagName('video');
                  for (var j = 0; j < vids.length; j++) {
                    vids[j].__permataFsUntrapped = false;
                    vids[j].__permataCinemaCleaned = false;
                  }
                  logSync('cinema_fs_disarmed', 0, 0);
                } catch(e) {}
                return 'DISARMED';
              }

            """);
        jsBuilder.append("""
              function armCinemaFullScreen(onlyIfVideo) {
                var curV = (activeVideo && activeVideo.isConnected) ? activeVideo : null;
                if (!curV) {
                  var allV = document.getElementsByTagName('video');
                  var bestSc = 0;
                  for (var k = 0; k < allV.length; k++) {
                    var sc = getVideoVisibilityScore(allV[k]);
                    if (sc > bestSc) { bestSc = sc; curV = allV[k]; }
                  }
                }
                if (onlyIfVideo && !curV) return 'NO_VIDEO';
                if (cinemaFsArmed && !document.getElementById('permata-cinema-fs-css')) {
                  // Recover cleanly if style tag was stripped or page navigated without disarming flag
                  cinemaFsArmed = false;
                }
                if (cinemaFsArmed) {
                  if (isFacebookHost) {
                    reclaimFacebookHeaderGap();
                  } else if (isInstagramHost) {
                    reclaimInstagramReelsStageAndCenter();
                  } else if (isTikTokHost) {
                    reclaimTikTokCinemaStage(curV);
                  } else if (isDouyinHost) {
                    reclaimDouyinCinemaStage(curV);
                  } else {
                    hideDesktopSidebarsOnce();
                    if (curV) untrapVideoAncestors(curV, true);
                  }
                  if (curV) cleanActiveCinemaCard(curV);
                  return 'ALREADY_ARMED';
                }
                cinemaFsArmed = true;
                try {
                  if (!document.getElementById('permata-cinema-fs-css')) {
                    // Universal O(1) Zero-:has() / Zero-Substring Cinema CSS applicable to ALL web media/video sites:
                    // dynamic overlays, banners, and obfuscated chrome are tagged once per clip via data-permata-fs-* attributes.
                    var css =
                      'html, body { background: #000000 !important; margin: 0 !important; padding: 0 !important; }' +
                      '[data-permata-fs-hide="1"], [data-permata-cinema-clean="1"] { display: none !important; width: 0 !important; height: 0 !important; opacity: 0 !important; visibility: hidden !important; pointer-events: none !important; }' +
                      '[data-permata-fs-expand="1"] { margin-left: 0 !important; margin-right: 0 !important; padding-left: 0 !important; padding-right: 0 !important; left: 0 !important; right: 0 !important; width: 100vw !important; min-width: 100vw !important; max-width: 100vw !important; flex: 1 1 100% !important; flex-basis: 100% !important; grid-template-columns: 1fr !important; }' +
                      '[data-permata-fs-card="1"] { width: 100% !important; height: 100vh !important; max-height: 100vh !important; max-width: 100vw !important; margin: 0 !important; padding: 0 !important; border-radius: 0 !important; background: #000000 !important; }' +
                      '[data-permata-fs-card="1"] video { width: 100% !important; height: 100% !important; max-width: 100vw !important; max-height: 100vh !important; object-fit: contain !important; background: #000000 !important; border-radius: 0 !important; }' +
                      '[data-permata-fs-progress="1"] { opacity: 0 !important; pointer-events: none !important; animation-play-state: paused !important; }' +
                      '[data-permata-fs-dim="1"] { opacity: 0.04 !important; }' +
                      'ins.adsbygoogle, [data-ad], [data-e2e="sponsored-label"] { display: none !important; opacity: 0 !important; pointer-events: none !important; }';
                    if (isDouyinHost) {
                      // Zero-:has() Douyin Cinema CSS: player chrome is safely tagged once per clip via reclaimDouyinCinemaStage()
                      // (guaranteeing video ancestors are never hidden without Blink :has() style invalidation overhead).
                      css +=
                        '.xgplayer-playswitch-next, .xgplayer-playswitch-prev, [data-e2e="video-switch-next-arrow"], [data-e2e="video-switch-prev-arrow"] { opacity: 0.02 !important; }';
                    } else if (isTikTokHost) {
                      // Zero-:has() / zero-substring O(1) TikTok Cinema CSS:
                      // obfuscated class chrome is tagged once per clip via data-permata-fs-hide in reclaimTikTokCinemaStage().
                      css +=
                        '#app-header, header, aside, nav, [role="navigation"], [role="banner"], [data-e2e="nav-side-bar"],' +
                        '[data-e2e="nav-login"], [data-e2e="browse-login"], [data-e2e="top-login-button"], [data-e2e="nav-more-menu"],' +
                        '[data-e2e="video-author-avatar"], [data-e2e="feed-avatar"], [data-e2e="video-desc"], [data-e2e="browse-video-desc"],' +
                        '[data-e2e="video-author-uniqueid"], [data-e2e="browse-username"], [data-e2e="video-music"], [data-e2e="browse-music"],' +
                        '[data-e2e="sponsored-label"], [data-e2e="follow-button"],' +
                        '[data-e2e="like-icon"], [data-e2e="like-count"], [data-e2e="browse-like-icon"], [data-e2e="browse-like-count"],' +
                        '[data-e2e="comment-icon"], [data-e2e="comment-count"], [data-e2e="browse-comment-icon"], [data-e2e="browse-comment-count"],' +
                        '[data-e2e="share-icon"], [data-e2e="share-count"], [data-e2e="browse-share-icon"], [data-e2e="browse-share-count"],' +
                        '[data-e2e="undefined-icon"], [data-e2e="undefined-count"], [data-e2e="video-setting"], [data-e2e="video-more"] {' +
                        '  display: none !important; width: 0 !important; height: 0 !important; opacity: 0 !important; visibility: hidden !important; pointer-events: none !important;' +
                        '}' +
                        'main, #main-content-homepage_hot, #column-list-container, [data-e2e="recommend-list-container"] {' +
                        '  margin: 0 !important; padding: 0 !important; width: 100vw !important; max-width: 100vw !important; left: 0 !important; right: 0 !important; background: #000000 !important;' +
                        '}' +
                        'article[data-e2e="recommend-list-item-container"], [data-e2e="recommend-list-item-container"], article[data-scroll-index] {' +
                        '  height: 100vh !important; min-height: 100vh !important; max-height: 100vh !important; width: 100vw !important; max-width: 100vw !important; margin: 0 !important; padding: 0 !important; background: #000000 !important;' +
                        '}' +
                        'article video { width: 100% !important; height: 100% !important; max-width: 100vw !important; max-height: 100vh !important; object-fit: contain !important; background: #000000 !important; border-radius: 0 !important; }' +
                        '[data-e2e="video-progress-bar"], [role="progressbar"] { opacity: 0 !important; pointer-events: none !important; animation-play-state: paused !important; }' +
                        'button[data-e2e="arrow-down"], button[data-e2e="arrow-up"] { opacity: 0.03 !important; }';
                    } else if (isInstagramHost) {
                      // Zero-substring O(1) Full-Viewport Cinema CSS for Instagram Reels:
                      // aria-label overlays are tagged once per clip via data-permata-fs-hide in reclaimInstagramReelsStageAndCenter().
                      css +=
                        'header, nav, aside, [role="navigation"], [role="banner"], [role="complementary"] {' +
                        '  display: none !important; width: 0 !important; height: 0 !important; opacity: 0 !important; visibility: hidden !important; pointer-events: none !important;' +
                        '}' +
                        'main, [role="main"] {' +
                        '  margin: 0 !important; padding: 0 !important; left: 0 !important; width: 100vw !important; max-width: 100vw !important; background: #000000 !important;' +
                        '}' +
                        '[data-permata-ig-top0="1"] { top: 0 !important; bottom: 0 !important; inset-block-start: 0 !important; inset-block-end: 0 !important; }' +
                        '[data-permata-ig-fullh="1"] { height: 100vh !important; min-height: 100vh !important; max-height: 100vh !important; }' +
                        '[data-permata-ig-fullw="1"] { left: 0 !important; margin-left: 0 !important; padding-left: 0 !important; margin-right: 0 !important; padding-right: 0 !important; width: 100vw !important; min-width: 100vw !important; max-width: 100vw !important; }' +
                        '[data-permata-ig-scroll="1"] { left: 0 !important; top: 0 !important; margin: 0 !important; padding: 0 !important; width: 100vw !important; min-width: 100vw !important; max-width: 100vw !important; height: 100vh !important; min-height: 100vh !important; max-height: 100vh !important; background: #000000 !important; }' +
                        '[data-permata-ig-stage="1"] { left: 0 !important; right: 0 !important; margin: 0 !important; padding: 0 !important; width: 100vw !important; min-width: 100vw !important; max-width: 100vw !important; height: 100vh !important; min-height: 100vh !important; max-height: 100vh !important; aspect-ratio: auto !important; flex-shrink: 0 !important; background: #000000 !important; }' +
                        '[data-permata-ig-vwrap="1"] { display: flex !important; align-items: center !important; justify-content: center !important; width: 100% !important; height: 100% !important; max-height: 100vh !important; }' +
                        'video[data-permata-ig-video="1"] { width: 100% !important; height: 100% !important; max-width: 100vw !important; max-height: 100vh !important; aspect-ratio: auto !important; margin: 0 auto !important; padding: 0 !important; object-fit: contain !important; object-position: center center !important; background: #000000 !important; }' +
                        'video, [data-permata-ig-noradius="1"] { border-radius: 0 !important; -webkit-border-radius: 0 !important; }' +
                        '[role="progressbar"] { opacity: 0 !important; pointer-events: none !important; animation-play-state: paused !important; }';
                    } else if (isFacebookHost) {
                      // Zero-:has() / zero-substring O(1) Surgical Facebook Reels Cinema CSS:
                      // banners, sidebars, aria-label overlays, seekbars & skip controls are tagged once per clip in reclaimFacebookHeaderGap().
                      css +=
                        ':root, html, body { --header-height: 0px !important; --topbar-height: 0px !important; background: #000000 !important; }' +
                        '[data-permata-fb-top0="1"] { top: 0 !important; bottom: 0 !important; inset-block-start: 0 !important; inset-block-end: 0 !important; }' +
                        '[data-permata-fb-pt0="1"] { padding-top: 0 !important; }' +
                        '[data-permata-fb-pb0="1"] { padding-bottom: 0 !important; }' +
                        '[data-permata-fb-mt0="1"] { margin-top: 0 !important; }' +
                        '[data-permata-fb-mb0="1"] { margin-bottom: 0 !important; }' +
                        '[data-permata-fb-fullh="1"] { height: 100vh !important; min-height: 100vh !important; max-height: 100vh !important; }' +
                        '[data-permata-fb-fullw="1"] { left: 0 !important; margin-left: 0 !important; padding-left: 0 !important; margin-right: 0 !important; padding-right: 0 !important; width: 100vw !important; min-width: 100vw !important; max-width: 100vw !important; }' +
                        '[data-permata-fb-scroll="1"] { left: 0 !important; top: 0 !important; margin: 0 !important; padding: 0 !important; width: 100vw !important; min-width: 100vw !important; max-width: 100vw !important; height: 100vh !important; min-height: 100vh !important; max-height: 100vh !important; background: #000000 !important; }' +
                        '[data-permata-fb-stage="1"] { left: 0 !important; right: 0 !important; margin: 0 !important; padding: 0 !important; width: 100vw !important; min-width: 100vw !important; max-width: 100vw !important; height: 100vh !important; min-height: 100vh !important; max-height: 100vh !important; aspect-ratio: auto !important; flex-shrink: 0 !important; background: #000000 !important; }' +
                        '[data-permata-fb-vwrap="1"] { position: relative !important; display: flex !important; align-items: center !important; justify-content: center !important; overflow: hidden !important; }' +
                        'video[data-permata-fb-video="1"] { position: absolute !important; top: 0 !important; right: 0 !important; bottom: 0 !important; left: 0 !important; width: 100% !important; height: 100% !important; min-width: 100% !important; min-height: 100% !important; max-width: 100vw !important; max-height: 100vh !important; aspect-ratio: auto !important; margin: 0 !important; padding: 0 !important; object-fit: contain !important; object-position: center center !important; background: #000000 !important; }' +
                        'video, [data-permata-fb-noradius="1"] { border-radius: 0 !important; -webkit-border-radius: 0 !important; }' +
                        '[role="progressbar"] { opacity: 0 !important; pointer-events: none !important; animation-play-state: paused !important; }';
                    } else {
                      // Zero-substring O(1) Generic web media/video Cinema CSS (Bilibili, Reddit, Vimeo, streaming sites):
                      // comments/danmaku/banners/popups are tagged once via hideDesktopSidebarsOnce() + cleanActiveCinemaCard().
                      css +=
                        'header, footer, nav, aside, [role="banner"], [role="navigation"], [role="complementary"] {' +
                        '  display: none !important; opacity: 0 !important; pointer-events: none !important;' +
                        '}';
                    }
                    var fsStyle = document.createElement('style');
                    fsStyle.id = 'permata-cinema-fs-css';
                    fsStyle.textContent = css;
                    (document.head || document.documentElement).appendChild(fsStyle);
                  }
                  if (onlyIfVideo) {
                    ensureFrame();
                    try { if (window.__permataFrame) window.__permataFrame.src = 'permata://cinema/enter'; } catch(eEn) {}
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
                  } else if (isInstagramHost) {
                    reclaimInstagramReelsStageAndCenter();
                    setTimeout(reclaimInstagramReelsStageAndCenter, 240);
                    setTimeout(reclaimInstagramReelsStageAndCenter, 700);
                    if (!igResizeBound) {
                      igResizeBound = true;
                      window.addEventListener('resize', function() {
                        if (isDispatchingIgResize || !cinemaFsArmed || isPageHidden()) return;
                        if (igResizeTimer) clearTimeout(igResizeTimer);
                        igResizeTimer = setTimeout(function() {
                          igResizeTimer = null;
                          reclaimInstagramReelsStageAndCenter();
                        }, 120);
                      });
                    }
                    if (curV) {
                      try { curV.scrollIntoView({ behavior: 'instant', block: 'center' }); } catch(se) {}
                    }
                  } else if (isTikTokHost) {
                    reclaimTikTokCinemaStage(curV);
                    setTimeout(function() { reclaimTikTokCinemaStage(activeVideo || curV); }, 240);
                    setTimeout(function() { reclaimTikTokCinemaStage(activeVideo || curV); }, 700);
                    if (!ttResizeBound) {
                      ttResizeBound = true;
                      window.addEventListener('resize', function() {
                        if (isDispatchingTtResize || !cinemaFsArmed || isPageHidden()) return;
                        if (ttResizeTimer) clearTimeout(ttResizeTimer);
                        ttResizeTimer = setTimeout(function() {
                          ttResizeTimer = null;
                          reclaimTikTokCinemaStage(activeVideo);
                        }, 120);
                      });
                    }
                    if (curV) {
                      try { curV.scrollIntoView({ behavior: 'instant', block: 'center' }); } catch(se) {}
                    }
                  } else if (isDouyinHost) {
                    reclaimDouyinCinemaStage(curV);
                    setTimeout(function() { reclaimDouyinCinemaStage(activeVideo || curV); }, 240);
                    setTimeout(function() { reclaimDouyinCinemaStage(activeVideo || curV); }, 700);
                  } else {
                    hideDesktopSidebarsOnce();
                    setTimeout(hideDesktopSidebarsOnce, 300);
                    if (curV) {
                      untrapVideoAncestors(curV, true);
                      try { curV.scrollIntoView({ behavior: 'instant', block: 'center' }); } catch(se) {}
                    }
                  }
                  if (curV) {
                    stripVideoBackdropClutter(curV);
                    if (isTikTokHost) isolateOffscreenTikTokCards(curV);
                    cleanActiveCinemaCard(curV);
                    setTimeout(function() { if (cinemaFsArmed && curV.isConnected) cleanActiveCinemaCard(curV); }, 350);
                  }
                  logSync('cinema_fs_armed', 0, 0);
                  return 'CINEMA_FS_ARMED';
                } catch(e) {
                  return 'ERR:' + e.message;
                }
              }

              function skipForeground(isNext) {
                if (isDouyinHost || !(isTikTokHost || isInstagramHost)) return 'NEED_TOUCH_SWIPE';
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
                    dispatchSyntheticClick(btn);
                    return 'FG_BTN';
                  }
                  if (isInstagramHost) {
                    return advanceInstagramReelDirect(!!isNext);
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
                    if (cinemaFsArmed) {
                      if (isInstagramHost) reclaimInstagramReelsStageAndCenter();
                      else if (isTikTokHost) reclaimTikTokCinemaStage(curV);
                      else if (curV) untrapVideoAncestors(curV, true);
                    }
                    return 'CHANGED';
                  }
                  return 'NEED_TOUCH_SWIPE';
                } catch(e) {
                  return 'NEED_TOUCH_SWIPE';
                }
              }

              function stopWebMediaMetadataTimers() {
                if (metaPushTimer1) { clearTimeout(metaPushTimer1); metaPushTimer1 = null; }
                if (metaPushTimer2) { clearTimeout(metaPushTimer2); metaPushTimer2 = null; }
                if (metaPeriodicTimer) { clearInterval(metaPeriodicTimer); metaPeriodicTimer = null; }
              }

              function getPlatformDisplayName() {
                if (isDouyinHost) return 'Douyin';
                if (isTikTokHost) return 'TikTok';
                if (isInstagramHost) return 'Instagram Reels';
                if (isFacebookHost) return 'Facebook Reels';
                if (isBilibiliHost) return 'Bilibili';
                try {
                  var h = (location.hostname || '').replace(/^www\\./i, '').replace(/^m\\./i, '');
                  var parts = h.split('.');
                  var core = (parts.length >= 2) ? parts[parts.length - 2] : (parts[0] || 'Web');
                  if (!core) return 'Web Media';
                  return core.charAt(0).toUpperCase() + core.slice(1);
                } catch(e) { return 'Web Media'; }
              }

              function cleanMetaText(s, maxLen) {
                if (!s) return '';
                var t = String(s)
                    .replace(/[\\r\\n\\t]+/g, ' ')
                    .replace(/(?:\\s*[\\u2026.]{0,3}\\s*)(?:hide\\s+translation|see\\s+translation|see\\s+original|see\\s+more|see\\s+less|show\\s+more|show\\s+less)\\s*$/i, '')
                    .replace(/([\\u4e00-\\u9fff])(?:more|展开|收起)\\s*$/i, '$1')
                    .replace(/\\s*[\\u2026.]{1,3}\\s*(?:more|展开|收起)\\s*$/i, '')
                    .replace(/\\s{2,}/g, ' ')
                    .trim();
                if (!t) return '';
                if (maxLen && t.length > maxLen) t = t.slice(0, maxLen - 1).trim() + '\\u2026';
                return t;
              }

              function isGenericOrChromeMetaText(text) {
                if (!text) return true;
                var t = String(text).trim();
                if (t.length < 2) return true;
                if (/^(https?:|blob:|javascript:|data:)/i.test(t)) return true;
                if (/^[\\d.,\\s]+[kKmMbB万亿+]*$/.test(t)) return true;
                if (/^\\d{1,2}:\\d{2}(:\\d{2})?(\\s*\\/\\s*\\d{1,2}:\\d{2}(:\\d{2})?)?$/.test(t)) return true;
                if (/^contains\\s+ai[-\\s]?generated\\s+media$/i.test(t)) return true;
                if (/^\\d+\\s*(s|sec|m|min|h|hr|d|w|mo|y|秒|分|小时|天|周|月|年)(\\s*ago|前)?$/i.test(t)) return true;
                if (/^(douyin|tiktok|tiktok\\s*-\\s*make\\s*your\\s*day|watch\\s+trending\\s+videos.*|instagram|instagram\\s*reels|facebook|facebook\\s*reels|reels|watch|for\\s*you|following|explore|home|profile|friends|live|shop|inbox|notifications|messages|direct|suggested\\s+for\\s+you|log\\s*in|sign\\s*up|open\\s*app|get\\s*app|download|follow|followed|unfollow|like|unlike|comment|comments|share|send|save|saved|more|more\\s*options|see\\s*more|less|see\\s*less|see\\s*translation|see\\s*original|sponsored|promoted|ad|original\\s*audio|original\\s*sound|audio\\s*is\\s*muted|video\\s*is\\s*muted|tap\\s*to\\s*unmute|unmute|mute|play|pause|close|next|previous|back|verified|menu|search|settings|抖音|抖音[-—–\\s]*记录美好生活|推荐|关注|朋友|我的|直播|商城|点赞|评论|收藏|分享|转发|原声|广告|推广|展开|收起|登录|注册|关注作者|suka|komen|kongsi|simpan|ikuti|iklan)$/i.test(t)) {
                  return true;
                }
                return false;
              }

              function findFirstTextIn(root, sels, maxLen, allowShort) {
                if (!root) return '';
                var minLen = allowShort ? 2 : 3;
                for (var i = 0; i < sels.length; i++) {
                  try {
                    var list = root.querySelectorAll(sels[i]);
                    var lim = Math.min(list.length, 16);
                    for (var j = 0; j < lim; j++) {
                      var el = list[j];
                      if (!el) continue;
                      var t = cleanMetaText(el.textContent || el.getAttribute('aria-label') || el.getAttribute('alt') || '', maxLen);
                      if (t && t.length >= minLen && !isGenericOrChromeMetaText(t)) return t;
                    }
                  } catch(e) {}
                }
                return '';
              }

              function resolveActiveVideoCardScope(v) {
                if (!v || !v.isConnected) return null;
                try {
                  if (isDouyinHost) {
                    var dyC = getDouyinActiveContainer();
                    if (dyC && dyC.contains(v)) return dyC;
                    var dySlide = v.closest('[data-e2e="feed-active-video"], .swiper-slide-active, [class*="slider-video"]');
                    if (dySlide) return dySlide;
                  } else if (isTikTokHost) {
                    var ttMetaSel = '[data-e2e="video-desc"], [data-e2e="browse-video-desc"], [data-e2e="new-desc-span"], [data-e2e="video-author-uniqueid"], [data-e2e="browse-username"], [class*="DivDescription"], [class*="DivVideoInfoContainer"], a[href*="/@"]';
                    var ttArticle = v.closest('article[data-e2e="recommend-list-item-container"], [data-e2e="recommend-list-item-container"], article[data-scroll-index], article');
                    if (ttArticle && ttArticle.querySelector(ttMetaSel)) return ttArticle;
                    var actCard = getTikTokActiveCard();
                    if (actCard && actCard.contains(v) && actCard.querySelector(ttMetaSel)) return actCard;
                    var ttOuter = v.closest('[class*="DivItemContainer"], [data-e2e="feed-video"], div[id^="column-item-video-container-"]');
                    if (ttOuter && ttOuter.querySelector(ttMetaSel)) return ttOuter;
                  }
                  // Universal single-video card boundary (crucial for Instagram Reels, Facebook Reels, & TikTok):
                  // always walk up to the outermost ancestor holding only this <video> so Cinema stage markers
                  // on inner player wrappers never trap metadata extraction away from sibling captions/authors.
                  var bestSingle = v.parentElement;
                  var cur = v.parentElement;
                  for (var d = 0; d < 16 && cur && cur !== document.body && cur !== document.documentElement; d++, cur = cur.parentElement) {
                    var tag = cur.tagName;
                    var role = cur.getAttribute ? (cur.getAttribute('role') || '') : '';
                    if (tag === 'MAIN' || role === 'main') break;
                    var vCount = 1;
                    try { vCount = cur.querySelectorAll('video').length; } catch(eVc) {}
                    if (vCount > 1) break;
                    bestSingle = cur;
                    if (tag === 'ARTICLE' && !isTikTokHost) break;
                  }
                  return bestSingle || v.parentElement;
                } catch(e) {
                  return v.parentElement;
                }
              }

              function findBestCaptionInScope(scope, creator, maxLen) {
                if (!scope) return '';
                var creatorLow = creator ? creator.replace(/^@/, '').toLowerCase() : '';
                var best = '';
                var bestScore = -1;
                try {
                  var nodes = scope.querySelectorAll('h1, [data-e2e="video-desc"], [data-e2e="browse-video-desc"], [data-e2e="new-desc-span"], span[dir="auto"], div[dir="auto"], p');
                  var lim = Math.min(nodes.length, 90);
                  for (var i = 0; i < lim; i++) {
                    var el = nodes[i];
                    if (!el) continue;
                    // Avoid container divs holding massive unrelated subtrees
                    if (el.childElementCount > 6) continue;
                    if (el.closest && el.closest('nav, header, [role="navigation"], [role="banner"]')) continue;
                    var raw = cleanMetaText(el.textContent || '', maxLen);
                    if (!raw || raw.length < 3 || isGenericOrChromeMetaText(raw)) continue;
                    var low = raw.replace(/^@/, '').toLowerCase();
                    if (creatorLow && (low === creatorLow || low === (creatorLow + ' · follow') || low === (creatorLow + ' follow'))) continue;
                    var inBtn = !!(el.closest && el.closest('button, [role="button"]'));
                    if (inBtn && raw.length < 18) continue;
                    var score = Math.min(raw.length, 68) + (inBtn ? -12 : 10) + (raw.indexOf('#') !== -1 ? 6 : 0);
                    if (score > bestScore) {
                      bestScore = score;
                      best = raw;
                    }
                  }
                } catch(e) {}
                return best;
              }

              function extractActiveWebMediaInfo(v) {
                var platform = getPlatformDisplayName();
                var title = '';
                var creator = '';
                var artworkUrl = '';
                var msTitle = '';
                var msArtist = '';
                var msArtUrl = '';

                try {
                  if (navigator.mediaSession && navigator.mediaSession.metadata) {
                    var mm = navigator.mediaSession.metadata;
                    if (mm.title) {
                      var cmt = cleanMetaText(mm.title, 72);
                      if (!isGenericOrChromeMetaText(cmt)) msTitle = cmt;
                    }
                    if (mm.artist) {
                      var cma = cleanMetaText(mm.artist, 40);
                      if (!isGenericOrChromeMetaText(cma)) msArtist = cma;
                    }
                    if (mm.artwork && mm.artwork.length) {
                      var bestArt = null;
                      var bestArea = -1;
                      for (var ai = 0; ai < mm.artwork.length; ai++) {
                        var aItem = mm.artwork[ai];
                        if (!aItem || !aItem.src || !/^https?:/i.test(aItem.src)) continue;
                        var sz = String(aItem.sizes || '').split('x');
                        var area = (sz.length === 2) ? ((parseInt(sz[0], 10) || 0) * (parseInt(sz[1], 10) || 0)) : 10000;
                        if (area >= bestArea) { bestArea = area; bestArt = aItem.src; }
                      }
                      if (bestArt) msArtUrl = bestArt;
                    }
                  }
                } catch(eMs) {}

                var scope = resolveActiveVideoCardScope(v);

                // 1. DOM-First Extraction from the active video's OWN card (prevents stale Clip #1 mediaSession/og:title)
                if (scope) {
                  if (isDouyinHost) {
                    creator = findFirstTextIn(scope, ['[data-e2e="feed-video-nickname"]', '.account-name', '[class*="author-name" i]', 'a[href*="/user/"]'], 36, true);
                    title = findFirstTextIn(scope, ['[data-e2e="video-desc"]', '[data-e2e="video-title"]', '.video-info-detail', '[class*="video-desc" i]', '[class*="desc" i]'], 72, false);
                    if (!title) title = findBestCaptionInScope(scope, creator, 72);
                  } else if (isTikTokHost) {
                    var ttCreatorSels = ['[data-e2e="video-author-uniqueid"]', '[data-e2e="browse-username"]', '[data-e2e="browser-nickname"]', '[class*="AuthorTitle"]', '[class*="SpanUniqueId"]', 'h3', 'a[href*="/@"]'];
                    var ttTitleSels = ['[data-e2e="video-desc"]', '[data-e2e="browse-video-desc"]', '[data-e2e="new-desc-span"]', '[class*="DivDescription"]', '[class*="SpanText"]', '[class*="DivVideoInfoContainer"]', 'h1'];
                    creator = findFirstTextIn(scope, ttCreatorSels, 36, true);
                    if (!creator) {
                      try {
                        var aAt = scope.querySelector('a[href*="/@"]');
                        var atHref = (aAt && aAt.getAttribute('href')) || location.pathname || '';
                        var mAt = atHref.match(/\\/@([A-Za-z0-9._-]{2,32})/);
                        if (mAt && mAt[1]) creator = mAt[1];
                      } catch(eAt) {}
                    }
                    title = findFirstTextIn(scope, ttTitleSels, 72, false);
                    if (!title) title = findBestCaptionInScope(scope, creator, 72);
                    // Fallback 1: TikTok embeds the full video caption in the card's cover <img alt="...">
                    if (!title) {
                      try {
                        var ttImgs = scope.querySelectorAll('img[alt]');
                        for (var ti = 0; ti < Math.min(ttImgs.length, 8); ti++) {
                          var altTxt = cleanMetaText(ttImgs[ti].getAttribute('alt') || '', 72);
                          if (altTxt && altTxt.length >= 4 && !isGenericOrChromeMetaText(altTxt) && !/avatar|profile|thumbnail/i.test(altTxt)) {
                            title = altTxt;
                            break;
                          }
                        }
                      } catch(eTtImg) {}
                    }
                    // Fallback 2: Portal/sibling overlay outside the video wrapper (match element closest to viewport center)
                    if (!title || !creator) {
                      try {
                        var ttVh = window.innerHeight || 800;
                        var ttMid = ttVh * 0.5;
                        if (v && v.isConnected) {
                          var vrT = v.getBoundingClientRect();
                          if (vrT.height > 80) ttMid = vrT.top + vrT.height * 0.5;
                        }
                        if (!title) {
                          var docDescs = document.querySelectorAll('[data-e2e="video-desc"], [data-e2e="browse-video-desc"], [data-e2e="new-desc-span"], [class*="DivDescription"]');
                          var bestTd = '';
                          var bestTdDist = 1e9;
                          var activeArt = (v && v.closest) ? v.closest('article') : null;
                          for (var di = 0; di < Math.min(docDescs.length, 16); di++) {
                            var dn = docDescs[di];
                            var dnArt = dn.closest ? dn.closest('article') : null;
                            if (activeArt && dnArt && dnArt !== activeArt) continue;
                            if (dnArt && dnArt.querySelector && dnArt.querySelector('[data-e2e="sponsored-label"]') && (!activeArt || dnArt !== activeArt)) continue;
                            var dtT = cleanMetaText(dn.textContent || '', 72);
                            if (!dtT || dtT.length < 3 || isGenericOrChromeMetaText(dtT)) continue;
                            var dr = dn.getBoundingClientRect();
                            var dist = (dr.height > 0) ? Math.abs((dr.top + dr.height * 0.5) - ttMid) : 400;
                            if (dist < ttVh * 0.65 && dist < bestTdDist) { bestTdDist = dist; bestTd = dtT; }
                          }
                          if (bestTd) title = bestTd;
                        }
                        if (!creator) {
                          var docAuths = document.querySelectorAll('[data-e2e="video-author-uniqueid"], [data-e2e="browse-username"], a[href*="/@"]');
                          var bestTa = '';
                          var bestTaDist = 1e9;
                          for (var ai2 = 0; ai2 < Math.min(docAuths.length, 20); ai2++) {
                            var an = docAuths[ai2];
                            if (an.closest && an.closest('nav, header, aside, [role="navigation"]')) continue;
                            var atT = cleanMetaText(an.textContent || '', 36);
                            if (!atT || isGenericOrChromeMetaText(atT)) {
                              var hA = an.getAttribute('href') || '';
                              var mA2 = hA.match(/\\/@([A-Za-z0-9._-]{2,32})/);
                              if (mA2 && mA2[1]) atT = mA2[1];
                            }
                            if (!atT || isGenericOrChromeMetaText(atT)) continue;
                            var ar = an.getBoundingClientRect();
                            var aDist = (ar.height > 0) ? Math.abs((ar.top + ar.height * 0.5) - ttMid) : 400;
                            if (aDist < ttVh * 0.85 && aDist < bestTaDist) { bestTaDist = aDist; bestTa = atT; }
                          }
                          if (bestTa) creator = bestTa;
                        }
                      } catch(eTtDoc) {}
                    }
                  } else if (isInstagramHost) {
                    try {
                      var igLinks = scope.querySelectorAll('a[href^="/"]');
                      var igLim = Math.min(igLinks.length, 24);
                      for (var il = 0; il < igLim; il++) {
                        var lk = igLinks[il];
                        var href = lk.getAttribute('href') || '';
                        if (/^\\/(reels|explore|direct|p|accounts|legal|audio|tags|stories)\\b/i.test(href)) continue;
                        var mUser = href.match(/^\\/([A-Za-z0-9._]{2,32})\\/?(?:\\?|$)/);
                        var txtU = cleanMetaText(lk.textContent || '', 36);
                        if (txtU && !isGenericOrChromeMetaText(txtU) && txtU.length <= 32) {
                          creator = txtU;
                          break;
                        } else if (mUser && mUser[1] && !isGenericOrChromeMetaText(mUser[1])) {
                          creator = mUser[1];
                          break;
                        }
                      }
                    } catch(eIgU) {}
                    title = findBestCaptionInScope(scope, creator, 72);
                  } else if (isFacebookHost) {
                    creator = findFirstTextIn(scope, ['h2 a', 'h3 a', 'strong a', 'a[role="link"] strong', 'a[role="link"] span', 'h2', 'h3'], 36, true);
                    title = findBestCaptionInScope(scope, creator, 72);
                  } else {
                    title = findFirstTextIn(scope, ['h1', '.video-title', '[class*="video-title" i]', '[class*="title" i]'], 72, false);
                  }
                }

                // 2. Fallback to navigator.mediaSession only when DOM card lacked title/creator
                if (!creator && msArtist) creator = msArtist;
                if (!title && msTitle) title = msTitle;

                // 3. Generic / non-SPA video sites (Bilibili, Reddit, anime/movie/drama streaming pages):
                //    check page h1, og:title, document.title, and append active episode number when present.
                if (!isAutoUnmuteHost) {
                  if (!title) {
                    title = findFirstTextIn(document, ['h1.video-title', 'h1[title]', 'h1', '.film-name', '[class*="anime-title" i]', '[class*="movie-title" i]', '[class*="video-title" i]', '[class*="detail-title" i]'], 72, false);
                  }
                  if (!title) {
                    try {
                      var ogT = document.querySelector('meta[property="og:title"]');
                      if (ogT && ogT.content) {
                        var cog = cleanMetaText(ogT.content, 72);
                        if (!isGenericOrChromeMetaText(cog)) title = cog;
                      }
                    } catch(eOg) {}
                  }
                  if (!title && document.title) {
                    var dt = document.title
                        .replace(/\\s*[-|\\u2013\\u2014_]\\s*(抖音|Douyin|TikTok|Instagram|Facebook|哔哩哔哩|bilibili|watch\\s+online.*|free\\s+anime.*|hd\\s+movies?.*)$/i, '')
                        .replace(/^\\(\\d+\\)\\s*/, '')
                        .replace(/^watch\\s+/i, '');
                    var cdt = cleanMetaText(dt, 72);
                    if (!isGenericOrChromeMetaText(cdt)) title = cdt;
                  }
                  var activeEp = extractActiveEpisodeLabel();
                  if (title && activeEp) {
                    title = appendEpisodeIfMissing(title, activeEp);
                  } else if (!title && activeEp) {
                    title = platform + ' \\u2022 ' + activeEp;
                  }
                }

                // Clean leading @ from creator for clean formatting
                var cleanCreator = creator ? creator.replace(/^@+/, '').trim() : '';
                if (cleanCreator && isGenericOrChromeMetaText(cleanCreator)) cleanCreator = '';

                if (!title || isGenericOrChromeMetaText(title)) {
                  title = cleanCreator ? ('@' + cleanCreator + ' \\u2022 ' + platform) : (platform + ' Live Feed');
                }

                // Poster / thumbnail URL fallback if live canvas frame is CORS-tainted or dark
                // Prefer active video's own poster / card image FIRST (never stale landing-page og:image on SPAs)
                if (v && v.poster && /^https?:/i.test(v.poster)) {
                  artworkUrl = v.poster;
                }
                if (!artworkUrl && scope) {
                  try {
                    var pImgs = scope.querySelectorAll('img[src^="http"]');
                    var bestImgUrl = '';
                    var bestImgArea = 0;
                    var pLim = Math.min(pImgs.length, 12);
                    var minImgDim = isAutoUnmuteHost ? 120 : 64;
                    for (var pi = 0; pi < pLim; pi++) {
                      var im = pImgs[pi];
                      var imMeta = String(im.className || '') + ' ' + String(im.alt || '') + ' ' + String(im.src || '');
                      // Reject blurred ambient backdrops (e.g. Douyin poster-bg), avatars, icons & emojis
                      if (/(blur|gauss|ambient|poster-bg|bg-img|bgimg|avatar|head|icon|logo|emoji)/i.test(imMeta)) continue;
                      if (isDouyinHost) {
                        try {
                          var imCs = window.getComputedStyle(im);
                          var imFlt = imCs ? (imCs.filter || imCs.webkitFilter || '') : '';
                          if (imFlt && imFlt.indexOf('blur') !== -1) continue;
                        } catch(eImF) {}
                      }
                      var iw = im.naturalWidth || im.width || 0;
                      var ih = im.naturalHeight || im.height || 0;
                      if (iw < minImgDim || ih < minImgDim) continue;
                      var areaI = iw * ih;
                      if (areaI > bestImgArea) {
                        bestImgArea = areaI;
                        bestImgUrl = im.src;
                      }
                    }
                    if (bestImgUrl) artworkUrl = bestImgUrl;
                  } catch(eImg) {}
                }
                if (!artworkUrl && msArtUrl) artworkUrl = msArtUrl;
                if (!artworkUrl && !isAutoUnmuteHost) {
                  try {
                    var ogImg = document.querySelector('meta[property="og:image"], meta[name="twitter:image"]');
                    if (ogImg && ogImg.content && /^https?:/i.test(ogImg.content)) artworkUrl = ogImg.content;
                  } catch(eOgI) {}
                  if (!artworkUrl) {
                    try {
                      var coverImgs = document.querySelectorAll('[class*="poster" i] img[src^="http"], [class*="cover" i] img[src^="http"], [class*="thumb" i] img[src^="http"], .film-poster img[src^="http"]');
                      var bestCover = '';
                      var bestCoverArea = 0;
                      var cLim = Math.min(coverImgs.length, 10);
                      for (var ci = 0; ci < cLim; ci++) {
                        var cim = coverImgs[ci];
                        var cw = cim.naturalWidth || cim.width || 0;
                        var ch = cim.naturalHeight || cim.height || 0;
                        if (cw < 80 || ch < 80) continue;
                        if ((cw * ch) > bestCoverArea) {
                          bestCoverArea = cw * ch;
                          bestCover = cim.src;
                        }
                      }
                      if (bestCover) artworkUrl = bestCover;
                    } catch(eCv) {}
                  }
                }

                var resLabel = '';
                try {
                  var minD = Math.min(v ? (v.videoWidth || 0) : 0, v ? (v.videoHeight || 0) : 0);
                  if (minD >= 1000) resLabel = '1080p HD';
                  else if (minD >= 700) resLabel = '720p HD';
                  else if (minD >= 460) resLabel = '480p';
                } catch(eRes) {}

                var subParts = [];
                if (cleanCreator && title.toLowerCase().indexOf(cleanCreator.toLowerCase()) === -1) {
                  subParts.push('@' + cleanCreator);
                }
                subParts.push(platform);
                if (resLabel) subParts.push(resLabel);
                var subtitle = cleanMetaText(subParts.join(' \\u2022 '), 64);

                var durMs = -1;
                var posMs = -1;
                try {
                  if (v && isFinite(v.duration) && v.duration > 1 && v.duration < 86400) {
                    durMs = Math.round(v.duration * 1000);
                    posMs = Math.max(0, Math.round((v.currentTime || 0) * 1000));
                  }
                } catch(eDur) {}

                return {
                  title: title,
                  subtitle: subtitle,
                  creator: cleanCreator || '',
                  platform: platform,
                  artworkUrl: artworkUrl,
                  durationMs: durMs,
                  positionMs: posMs
                };
              }

              function captureVideoFrameBase64(v) {
                if (!v || v.tagName !== 'VIDEO' || !v.isConnected) return '';
                if (v.readyState < 2 || !v.videoWidth || !v.videoHeight) return '';
                try {
                  var vw = v.videoWidth;
                  var vh = v.videoHeight;
                  var side = Math.min(vw, vh);
                  var sx = Math.floor((vw - side) * 0.5);
                  var sy = Math.floor((vh - side) * 0.42);
                  if (sy < 0) sy = 0;
                  if (sy + side > vh) sy = vh - side;

                  if (!metaProbeCanvas) {
                    metaProbeCanvas = document.createElement('canvas');
                    metaProbeCanvas.width = 8;
                    metaProbeCanvas.height = 8;
                  }
                  var pCtx = metaProbeCanvas.getContext('2d', { willReadFrequently: true });
                  if (pCtx) {
                    pCtx.drawImage(v, sx, sy, side, side, 0, 0, 8, 8);
                    var px = pCtx.getImageData(0, 0, 8, 8).data;
                    var lumaSum = 0;
                    for (var i = 0; i < px.length; i += 4) {
                      lumaSum += (px[i] * 0.299 + px[i + 1] * 0.587 + px[i + 2] * 0.114);
                    }
                    if ((lumaSum / 64) < 9.5) return '';
                  }

                  if (!metaCanvas) {
                    metaCanvas = document.createElement('canvas');
                    metaCanvas.width = 384;
                    metaCanvas.height = 384;
                  }
                  var ctx = metaCanvas.getContext('2d');
                  if (!ctx) return '';
                  ctx.drawImage(v, sx, sy, side, side, 0, 0, 384, 384);
                  var dataUrl = metaCanvas.toDataURL('image/jpeg', 0.80);
                  var commaIdx = dataUrl.indexOf(',');
                  return (commaIdx > 0) ? dataUrl.slice(commaIdx + 1) : '';
                } catch(e) {
                  // Cross-origin tainted video stream -> fall back to artworkUrl / platform aurora
                  return '';
                }
              }

              function pushWebMediaMetadataNow(v, forceSnapshot) {
                if (!bridge || !bridge.onWebMediaMetadata || isPipelineFlushLocked()) return false;
                var target = (v && v.isConnected) ? v : ((activeVideo && activeVideo.isConnected) ? activeVideo : null);
                if (!target || target.paused) return false;
                var now = Date.now();
                if (!forceSnapshot && (now - lastMetaPushMs) < 700) return false;
                var info = extractActiveWebMediaInfo(target);
                var clipKey = (target.currentSrc || target.src || '') + '|' + Math.round(target.duration || 0);
                var normTitle = (info.title || '').replace(/\\s+/g, '').toLowerCase();
                var normSub = (info.subtitle || '').replace(/\\s+/g, '').toLowerCase();
                var hasPosterArt = !!(info.artworkUrl && info.artworkUrl.length > 8);
                // Capture a crisp 384x384 live video frame ONCE per clip (always for Douyin Coolwalk Split
                // so left media panel never degrades to blurred poster-bg). On hidden TikTok clips that
                // already have a crisp non-blurred poster URL, prefer async poster to avoid sync glReadPixels
                // GPU thread stalls during clip-start audio buffering.
                var skipGpuReadback = (target.tagName !== 'VIDEO')
                    || (isPageHidden() && isTikTokHost && hasPosterArt)
                    || (clipKey && clipKey === metaCapturedClipKey && !forceSnapshot);
                var snapB64 = skipGpuReadback ? '' : captureVideoFrameBase64(target);
                var hasArt = !!(snapB64 || hasPosterArt);
                var sig = clipKey + '|' + normTitle + '|' + normSub + '|' + (snapB64 ? 'F' : (hasPosterArt ? 'U' : 'N'));
                if (!forceSnapshot && sig === lastPushedMetaSig && (now - lastMetaPushMs) < 12000) {
                  return hasArt;
                }
                if (sig === lastPushedMetaSig && (now - lastMetaPushMs) < 4000) {
                  return hasArt;
                }
                if (isAutoUnmuteHost && info.title && info.title.indexOf('Live Feed') !== -1
                    && lastBgSkipMs > 0 && (now - lastBgSkipMs) < 950) {
                  return false;
                }
                lastMetaPushMs = now;
                lastPushedMetaSig = sig;
                lastMetaHref = location.href || '';
                var artGoodForClip = isDouyinHost ? !!snapB64 : hasArt;
                if (artGoodForClip && info.title && info.title.indexOf('Live Feed') === -1) {
                  metaCapturedClipKey = clipKey;
                }
                try {
                  bridge.onWebMediaMetadata(
                    info.title || '',
                    info.subtitle || '',
                    info.platform || '',
                    info.artworkUrl || '',
                    snapB64 || '',
                    info.durationMs,
                    info.positionMs
                  );
                } catch(eB) {}
                reportExactVideoState(target, null, info.platform || '', info.creator || '', true);
                return hasArt;
              }

              function scheduleWebMediaMetadataPush(v, reason, isNewClip) {
                if (!bridge || !bridge.onWebMediaMetadata || !v || (v.tagName !== 'VIDEO' && v.tagName !== 'AUDIO')) return;
                var clipKey = (v.currentSrc || v.src || '') + '|' + Math.round(v.duration || 0);
                if (!isNewClip && reason !== 'url_change' && reason !== 'loadedmetadata' && reason !== 'durationchange'
                    && clipKey && clipKey === metaCapturedClipKey && (Date.now() - lastMetaPushMs) < 4500) {
                  return;
                }
                lastMetaClipKey = clipKey;
                if (metaPushTimer1) { clearTimeout(metaPushTimer1); metaPushTimer1 = null; }
                if (metaPushTimer2) { clearTimeout(metaPushTimer2); metaPushTimer2 = null; }
                // Wait 550ms in background so MSE demuxer + AudioTrack stabilize before reading DOM/canvas
                var delay1 = isPageHidden() ? 550 : ((reason === 'bg_skip' || reason === 'url_change') ? 400 : 520);
                metaPushTimer1 = setTimeout(function() {
                  metaPushTimer1 = null;
                  if (v === activeVideo && !v.paused) {
                    var gotArt = pushWebMediaMetadataNow(v, true);
                    // Only schedule a follow-up check if first pass lacked artwork or had a generic fallback title
                    if (!gotArt || metaCapturedClipKey !== clipKey) {
                      metaPushTimer2 = setTimeout(function() {
                        metaPushTimer2 = null;
                        if (v === activeVideo && !v.paused) pushWebMediaMetadataNow(v, !gotArt);
                      }, 1500);
                    }
                  }
                }, delay1);
              }

              function normalizeEpisodeLabel(rawText, hasEpisodeContext) {
                if (!rawText) return '';
                var t = cleanMetaText(rawText, 48);
                if (!t || t.length < 1) return '';
                if (/^(https?:|blob:|javascript:|data:)/i.test(t)) return '';
                if (/^(server|hd|sd|cam|sub|dub|raw|auto|1080p|720p|480p|360p|vidplay|megacloud|filemoon|streamtape|mycloud|mp4upload|doodstream|home|movies?|tv\\s*shows?|series|anime|genre|search|login|register|next|prev|previous|play|pause|download|share|report|comment|comments|more|all|full|线路\\d*|高清|超清|标清|流畅|蓝光)$/i.test(t)) {
                  return '';
                }
                // Reject total episode count badges ("全24集", "共12集", "24 Episodes")
                if (/^(全|共)\\s*\\d+\\s*[集话話期回]|^\\d+\\s*(?:episodes?|eps?)\\s*$/i.test(t)) {
                  return '';
                }
                var mSe = t.match(/\\bS0*(\\d{1,2})\\s*[-_. ]?\\s*E0*(\\d{1,4})\\b/i);
                if (mSe) {
                  return 'S' + parseInt(mSe[1], 10) + 'E' + parseInt(mSe[2], 10);
                }
                var mCjk = t.match(/第\\s*0*(\\d{1,4})\\s*(集|话|話|期|回)/);
                if (mCjk) {
                  return '第' + parseInt(mCjk[1], 10) + mCjk[2];
                }
                var mEp = t.match(/\\b(?:episode|ep\\.?|eps\\.?)\\s*#?\\s*0*(\\d{1,4})\\b/i);
                if (mEp) {
                  var epN = parseInt(mEp[1], 10);
                  if (epN >= 1 && epN <= 3000) return 'Ep ' + epN;
                }
                var mPart = t.match(/^P0*(\\d{1,3})(?:\\b|\\s|[-:])/i);
                if (mPart && (hasEpisodeContext || isBilibiliHost)) {
                  var pN = parseInt(mPart[1], 10);
                  if (pN >= 1 && pN <= 999) return 'P' + pN;
                }
                var mOva = t.match(/\\b(OVA|OAD|Special|SP)\\s*0*(\\d{1,2})?\\b/i);
                if (mOva && t.length <= 20) {
                  return mOva[1].toUpperCase() + (mOva[2] ? (' ' + parseInt(mOva[2], 10)) : '');
                }
                if (hasEpisodeContext) {
                  var mNum = t.match(/^#?0*(\\d{1,4})(?:\\s*(?:sub|dub|end|fin|完|新|热|new|话|集))?$/i);
                  if (mNum) {
                    var n = parseInt(mNum[1], 10);
                    // Exclude 4-digit calendar years (1950-2035) so release-year tags never appear as episodes
                    if (n >= 1 && n <= 3000 && !(n >= 1950 && n <= 2035)) {
                      return 'Ep ' + n;
                    }
                  }
                }
                return '';
              }

              function isServerOrChromeControl(el) {
                try {
                  if (!el) return true;
                  if (el.closest && el.closest('header, nav, footer, [role="navigation"], [role="banner"]')) return true;
                  var cur = el;
                  for (var d = 0; d < 3 && cur && cur.nodeType === 1; d++, cur = cur.parentElement) {
                    var meta = (String(cur.className || '') + ' ' + (cur.id || '') + ' ' + (cur.getAttribute('aria-label') || '')).toLowerCase();
                    if (/(server|source|mirror|quality|resolution|definition|clarity|subtitle|audio-track|player-control|线路|清晰度)/i.test(meta)) {
                      return true;
                    }
                  }
                } catch(e) {}
                return false;
              }

              function extractActiveEpisodeLabel() {
                if (isAutoUnmuteHost) return '';
                try {
                  var sels = [
                    '.video-pod__item.active', '.list-box li.on', '.cur-list li.on', '.ep-item.cursor',
                    '.bpx-player-ctrl-eplist-menu-item.bpx-state-active',
                    'a.ssl-item.active', 'a.ep-item.active', '.ep-item.active', '.ep-item.current', '.ep-item.on',
                    '[class*="episode" i].active', '[class*="episode" i].current', '[class*="episode" i].selected', '[class*="episode" i].playing', '[class*="episode" i].on',
                    '[class*="ep-" i].active', '[class*="ep-" i].current', '[class*="ep-" i].selected', '[class*="ep_" i].active',
                    '[data-episode].active', '[data-ep].active', '[data-number].active',
                    '[class*="anthology" i] .active', '[class*="playlist" i] .active', '[class*="playlist" i] .current', '[class*="playlist" i] .on',
                    '[class*="chapter" i].active',
                    'a[aria-current="page"]', 'button[aria-current="true"]'
                  ];
                  for (var i = 0; i < sels.length; i++) {
                    var list = null;
                    try { list = document.querySelectorAll(sels[i]); } catch(eS) {}
                    if (!list || !list.length) continue;
                    var lim = Math.min(list.length, 10);
                    for (var j = 0; j < lim; j++) {
                      var el = list[j];
                      if (!el || !el.isConnected || isServerOrChromeControl(el)) continue;
                      var isAriaGeneric = (sels[i].indexOf('aria-current') !== -1);
                      var hasCtx = !isAriaGeneric || /(ep|episode|part|chapter|playlist|anthology|选集|剧集)/i.test(
                        String(el.className || '') + ' ' + String(el.parentElement ? el.parentElement.className : '')
                      );
                      var attrs = ['data-number', 'data-ep', 'data-episode', 'data-part'];
                      for (var a = 0; a < attrs.length; a++) {
                        var av = el.getAttribute(attrs[a]);
                        if (av) {
                          var normA = normalizeEpisodeLabel(av, true);
                          if (normA) return normA;
                        }
                      }
                      var normTxt = normalizeEpisodeLabel(el.textContent || '', hasCtx);
                      if (normTxt) return normTxt;
                      var normTitle = normalizeEpisodeLabel(el.getAttribute('title') || el.getAttribute('aria-label') || '', hasCtx);
                      if (normTitle) return normTitle;
                    }
                  }
                } catch(eDom) {}

                // Fallback: URL query/path episode pattern (rejecting large database IDs > 1949)
                try {
                  var search = location.search || '';
                  if (isBilibiliHost) {
                    var mBp = search.match(/[?&]p=0*(\\d{1,3})(?:&|$)/i);
                    if (mBp) {
                      var pVal = parseInt(mBp[1], 10);
                      if (pVal >= 1 && pVal <= 999) return 'P' + pVal;
                    }
                  }
                  var mQ = search.match(/[?&](?:ep|episode|num|e)=0*(\\d{1,4})(?:&|$)/i);
                  if (mQ) {
                    var qVal = parseInt(mQ[1], 10);
                    if (qVal >= 1 && qVal <= 1949) return 'Ep ' + qVal;
                  }
                  var path = location.pathname || '';
                  var mPathSe = path.match(/[\\/_-]s0*(\\d{1,2})[-_.]?e0*(\\d{1,4})(?:[\\/._-]|$)/i);
                  if (mPathSe) {
                    return 'S' + parseInt(mPathSe[1], 10) + 'E' + parseInt(mPathSe[2], 10);
                  }
                  var mPathEp = path.match(/[\\/_-](?:episode|ep)[-_.]?0*(\\d{1,4})(?:[\\/._-]|$)/i);
                  if (mPathEp) {
                    var peVal = parseInt(mPathEp[1], 10);
                    if (peVal >= 1 && peVal <= 1949) return 'Ep ' + peVal;
                  }
                } catch(eUrl) {}
                return '';
              }

              function appendEpisodeIfMissing(title, epLabel) {
                if (!title || !epLabel) return title || '';
                try {
                  if (title.toLowerCase().indexOf(epLabel.toLowerCase()) !== -1) return title;
                  var mDig = epLabel.match(/(\\d+)/);
                  if (mDig) {
                    var d = mDig[1];
                    var dupRe = new RegExp('(?:episode|ep\\\\.?|第|\\\\bS\\\\d+E|\\\\bP)\\\\s*0*' + d + '(?:\\\\b|[集话話期回])', 'i');
                    if (dupRe.test(title)) return title;
                  }
                  var maxBase = Math.max(24, 72 - epLabel.length - 3);
                  var base = (title.length > maxBase) ? (title.slice(0, maxBase - 1).trim() + '\\u2026') : title;
                  return base + ' \\u2022 ' + epLabel;
                } catch(e) {
                  return title;
                }
              }

              function findActiveEmbeddedPlayerIframe() {
                if (isAutoUnmuteHost) return null;
                try {
                  var frames = document.getElementsByTagName('iframe');
                  if (!frames || !frames.length) return null;
                  var vw = window.innerWidth || document.documentElement.clientWidth || 1000;
                  var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                  var rejectRe = /(doubleclick|googlesyndication|adservice|adsystem|adnxs|taboola|outbrain|recaptcha|hcaptcha|turnstile|disqus|facebook\\.com\\/plugins|platform\\.twitter|googletagmanager|^about:blank|^javascript:)/i;
                  var playerHintRe = /(embed|player|stream|video|watch|anime|movie|drama|vid|hls|m3u8|play)/i;
                  var best = null;
                  var bestArea = 0;
                  var lim = Math.min(frames.length, 20);
                  for (var i = 0; i < lim; i++) {
                    var f = frames[i];
                    if (!f || !f.isConnected) continue;
                    var src = (f.getAttribute('src') || f.getAttribute('data-src') || '').trim();
                    var metaStr = src + ' ' + (f.id || '') + ' ' + String(f.className || '');
                    if (!src || rejectRe.test(metaStr)) continue;
                    var cs = window.getComputedStyle(f);
                    if (!cs || cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) < 0.05) continue;
                    var r = f.getBoundingClientRect();
                    if (r.width < 260 || r.height < 160) continue;
                    if (r.bottom <= 0 || r.top > vh * 1.45) continue;
                    var allowAttr = (f.getAttribute('allow') || '').toLowerCase();
                    var hasFs = f.hasAttribute('allowfullscreen') || f.hasAttribute('webkitallowfullscreen')
                        || /(fullscreen|autoplay|encrypted-media|picture-in-picture)/i.test(allowAttr);
                    var hasHint = playerHintRe.test(metaStr);
                    var isDominant = (r.width >= vw * 0.45 && r.height >= vh * 0.28);
                    if (!hasFs && !hasHint && !isDominant) continue;
                    var area = r.width * r.height;
                    if (area > bestArea) {
                      bestArea = area;
                      best = { el: f, src: src, w: Math.round(r.width), h: Math.round(r.height) };
                    }
                  }
                  return best;
                } catch(e) {
                  return null;
                }
              }

              function pushIframePageMetadataFallback(reason, forcePush) {
                if (isAutoUnmuteHost || !bridge || !bridge.onWebMediaMetadata || isPipelineFlushLocked()) return false;
                if (activeVideo && activeVideo.isConnected && !activeVideo.paused) return false;
                var emb = findActiveEmbeddedPlayerIframe();
                if (!emb) return false;
                var info = extractActiveWebMediaInfo(null);
                if (!info || !info.title) return false;
                var sig = 'iframe|' + emb.src + '|' + info.title + '|' + info.subtitle + '|' + (info.artworkUrl || '');
                var now = Date.now();
                if (!forcePush && sig === lastPushedMetaSig && (now - lastMetaPushMs) < 10000) return true;
                if (sig === lastPushedMetaSig && (now - lastMetaPushMs) < 1800) return true;
                lastMetaPushMs = now;
                lastPushedMetaSig = sig;
                lastMetaHref = location.href || '';
                try {
                  bridge.onWebMediaMetadata(
                    info.title || '',
                    info.subtitle || '',
                    info.platform || '',
                    info.artworkUrl || '',
                    '',
                    -1,
                    -1
                  );
                } catch(eB) {}
                return true;
              }

              function scheduleIframeMetadataFallback(reason) {
                if (isAutoUnmuteHost || isPageHidden() || isPipelineFlushLocked()) return;
                if (iframeMetaTimer1) { clearTimeout(iframeMetaTimer1); iframeMetaTimer1 = null; }
                if (iframeMetaTimer2) { clearTimeout(iframeMetaTimer2); iframeMetaTimer2 = null; }
                var d1 = (reason === 'url_change' || reason === 'click') ? 550 : 1200;
                iframeMetaTimer1 = setTimeout(function() {
                  iframeMetaTimer1 = null;
                  if (!isPageHidden()) pushIframePageMetadataFallback(reason + '_1', false);
                }, d1);
                iframeMetaTimer2 = setTimeout(function() {
                  iframeMetaTimer2 = null;
                  if (!isPageHidden()) pushIframePageMetadataFallback(reason + '_2', false);
                }, d1 + 1700);
              }

              function scheduleNonReelsClickMetadataRefresh() {
                if (isAutoUnmuteHost || isPageHidden() || isPipelineFlushLocked()) return;
                if (epClickRefreshTimer1) { clearTimeout(epClickRefreshTimer1); epClickRefreshTimer1 = null; }
                if (epClickRefreshTimer2) { clearTimeout(epClickRefreshTimer2); epClickRefreshTimer2 = null; }
                var runRefresh = function(tag) {
                  if (isPageHidden() || isPipelineFlushLocked()) return;
                  if (activeVideo && activeVideo.isConnected && !activeVideo.paused) {
                    pushWebMediaMetadataNow(activeVideo, false);
                  } else {
                    pushIframePageMetadataFallback(tag, false);
                  }
                };
                epClickRefreshTimer1 = setTimeout(function() { epClickRefreshTimer1 = null; runRefresh('click_1'); }, 700);
                epClickRefreshTimer2 = setTimeout(function() { epClickRefreshTimer2 = null; runRefresh('click_2'); }, 2000);
              }

              function onUrlChanged() {
                var curHref = location.href || '';
                if (curHref && curHref !== lastMetaHref) {
                  if (exactResumeStandaloneReturn && !exactResumeReturnFired && exactResumeCfg
                      && curHref !== exactResumeCfg.canonicalUrl && (Date.now() - exactResumeArmedMs) > 2500) {
                    var cfgVidId = extractNumericVideoId(exactResumeCfg.canonicalUrl);
                    var curVidId = extractNumericVideoId(curHref);
                    if (cfgVidId && curVidId && cfgVidId === curVidId) {
                      exactResumeCfg.canonicalUrl = curHref;
                    } else {
                      exactResumeStandaloneReturn = false;
                      try {
                        if (resumeBridge && resumeBridge.onExactResumeCleared) {
                          resumeBridge.onExactResumeCleared('spa_url_changed');
                        }
                      } catch(eClr) {}
                    }
                  }
                  lastMetaHref = curHref;
                  metaCapturedClipKey = '';
                  lastPushedMetaSig = '';
                  if (activeVideo && activeVideo.isConnected && !activeVideo.paused) {
                    scheduleWebMediaMetadataPush(activeVideo, 'url_change', true);
                  } else if (!isAutoUnmuteHost) {
                    scheduleIframeMetadataFallback('url_change');
                  }
                }
              }

              logSync('engine_armed', routeLatencyMs, 0);
              window.__permataMediaEngineV65 = {
                ver: ENGINE_VER,
                ensureAttached: ensureAttached,
                onUrlChanged: onUrlChanged,
                setLayerHidden: setLayerHidden,
                onSurfaceResumed: onSurfaceResumed,
                armCinemaFullScreen: armCinemaFullScreen,
                disarmCinemaFullScreen: disarmCinemaFullScreen,
                triggerDeepAudioPipelineFlush: triggerDeepAudioPipelineFlush,
                cancelDeepAudioPipelineFlush: cancelDeepAudioPipelineFlush,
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
            String path = url.getPath();
            String reason = url.getQueryParameter("reason");
            if (path != null && path.contains("pipeline_flush_done")) {
                WebBrowserFragment.onDeepAudioPipelineFlushCompleted(view, reason);
            } else if (path != null && path.contains("pipeline_flush_cancel")) {
                WebBrowserFragment.cancelDeepAudioPipelineFlushNative(view, reason);
            } else if (path != null && path.contains("pipeline_flush")) {
                long holdMs = 5000L;
                try {
                    String msParam = url.getQueryParameter("ms");
                    if (msParam != null) holdMs = Long.parseLong(msParam);
                } catch (Exception ignored) {}
                String phase = url.getQueryParameter("phase");
                WebBrowserFragment.prepareDeepAudioPipelineFlush(view, holdMs, phase, reason);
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