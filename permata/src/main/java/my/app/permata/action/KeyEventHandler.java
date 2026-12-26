package my.app.permata.action;
// [PERMATA_VER] KEH-v4.35 | 2026-12-26 | Steering PREV/NEXT immediately returns exact-resumed standalone Web video back to normal main feed page (foreground & background)

import static android.os.SystemClock.uptimeMillis;
import static android.view.KeyEvent.ACTION_DOWN;
import static android.view.KeyEvent.ACTION_MULTIPLE;
import static android.view.KeyEvent.ACTION_UP;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.EditText;

import androidx.annotation.Nullable;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import my.app.permata.PermataApplication;
import my.app.permata.R;
import my.app.permata.auto.AccessibilityEventDispatcherService;
import my.app.permata.auto.EventDispatcher;
import my.app.permata.media.engine.MediaEngine;
import my.app.permata.media.pref.MediaPrefs;
import my.app.permata.media.service.MediaSessionCallback;
import my.app.permata.media.service.PermataMediaService;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.utils.function.IntObjectFunction;
import my.app.utils.log.Log;
import my.app.utils.ui.UiUtils;
import my.app.utils.ui.fragment.ActivityFragment;

public class KeyEventHandler {
    public static final String MODULE_VER = "KEH-v4.35";

    private static final int DBL_CLICK_INTERVAL = 500;
    private static final int LONG_CLICK_INTERVAL = 1000;
    private static final String YOUTUBE_WEBVIEW_CLASS = "my.app.permata.addon.web.yt.YoutubeWebView";

    public static final int TARGET_AUTO = 0;
    public static final int TARGET_MIRROR = 1;
    public static final int TARGET_WEB = 2;
    public static volatile int manualTouchFocus = TARGET_AUTO;

    private static volatile Worker worker;
    
    // Thread-safe lock-free debouncer to prevent input flooding & ANRs
    private static final java.util.concurrent.atomic.AtomicLong lastGlobalActionTime = new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.atomic.AtomicLong lastNonMirrorMediaKeyUptimeMs = new java.util.concurrent.atomic.AtomicLong(0L);

    public static boolean isRecentNonMirrorMediaKey(long windowMs) {
        long last = lastNonMirrorMediaKeyUptimeMs.get();
        return last > 0L && (android.os.SystemClock.uptimeMillis() - last) <= windowMs;
    }
    private static final Object webFlushGestureLock = new Object();
    private static long lastWebSkipKeyTimeMs = 0L;
    private static boolean lastWebSkipKeyWasNext = false;
    private static final java.util.concurrent.atomic.AtomicInteger prevNextAudioFlushSeq = new java.util.concurrent.atomic.AtomicInteger(0);
    private static final long AUDIO_FLUSH_GESTURE_WINDOW_MS = 2000L;
    private static final java.util.concurrent.atomic.AtomicLong lastWebPauseKeyTimeMs = new java.util.concurrent.atomic.AtomicLong(0L);
    private static final long REDUNDANT_WEB_PAUSE_SUPPRESS_MS = 3000L;
    
    // Reusable Main Thread Handler to prevent UI thread crashes
    private static final android.os.Handler mainThreadHandler = new android.os.Handler(Looper.getMainLooper());
    
    private static final AtomicBoolean isHardwareSwiping = new AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicInteger bgSkipSeq = new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger fgSkipSeq = new java.util.concurrent.atomic.AtomicInteger(0);
    
    // GROUP 1: The Bullies. These apps ignore BT keys and steal the media session.
    private static final Set<String> STUBBORN_SCROLLERS = new HashSet<>(Arrays.asList(
            "com.zhiliaoapp.musically", // TikTok Global
            "com.ss.android.ugc.trill", // TikTok Asia
            "com.instagram.android",    // Instagram
            "com.snapchat.android"      // Snapchat
    ));

    // GROUP 2: The Good Citizens. These apps natively support BT Next/Prev keys.
    private static final Set<String> NATIVE_BT_SCROLLERS = new HashSet<>(Arrays.asList(
            "com.ss.android.ugc.aweme",     // Douyin (CN)
            "com.facebook.katana",          // Facebook
            "app.revanced.android.youtube", // YouTube Vanced
            "com.google.android.youtube",   // YouTube
            "com.reddit.frontpage",         // Reddit
            "com.twitter.android",          // X/Twitter
            "tv.danmaku.bili"               // Bilibili
    ));
    
    public static boolean isStubbornScroller(String pkgName) {
        return pkgName != null && STUBBORN_SCROLLERS.contains(pkgName);
    }

    public static boolean isNativeBtScroller(String pkgName) {
        return pkgName != null && NATIVE_BT_SCROLLERS.contains(pkgName);
    }
    
    public static boolean isScrollerPackage(String pkgName) {
        return isStubbornScroller(pkgName) || isNativeBtScroller(pkgName);
    }

    private static boolean isYoutubeWebView(@Nullable View view) {
        return view != null && YOUTUBE_WEBVIEW_CLASS.equals(view.getClass().getName());
    }

    private static boolean isPermataUiForeground() {
        return (my.app.permata.auto.MainCarActivity.activeInstance != null)
                || (my.app.permata.ui.activity.MainActivity.getActiveInstance() != null);
    }

    private static String sessionTag(@Nullable MainActivityDelegate a) {
        if (PermataApplication.get().isMirroringMode()) return "[MIRROR]";
        return (a != null && a.isCarActivity()) ? "[CAR]" : "[PHONE]";
    }

    private static String crownName(int crown) {
        return crown == PermataApplication.CROWN_WEB ? "WEB"
                : crown == PermataApplication.CROWN_NATIVE ? "NATIVE" : "IPTV";
    }
    
    private static final Map<Class<?>, Method> webViewMethodCache = new ConcurrentHashMap<>();
    private static final Map<String, Method> reflectedMethodCache = new ConcurrentHashMap<>();
    private static final Map<View, Long> scrollTimestamps = Collections.synchronizedMap(new WeakHashMap<>());

    private static final String JS_UNIVERSAL_PAYLOAD = "(function(){" +
            "let res = 'Discovery [Layer 2]: JS Registry Miss (No custom formatting applied)'; " +
            "const observeDom = function(fn, delay) { " +
            "  let t = null; let lastRun = 0; let activeUntil = Date.now() + 4500; const minGap = Math.max(delay || 800, 2500); " +
            "  const run = function() { t = null; if (document.hidden || window.__permataLayerHidden) return; lastRun = Date.now(); try { fn(); } catch(e){} }; " +
            "  const schedule = function(force) { " +
            "    if (force) activeUntil = Date.now() + 4500; " +
            "    if (t || document.hidden || window.__permataLayerHidden) return; " +
            "    if (!force && Date.now() > activeUntil) return; " +
            "    const wait = Math.max(delay || 500, minGap - (Date.now() - lastRun)); " +
            "    t = setTimeout(run, wait); " +
            "  }; " +
            "  run(); " +
            "  if (document.body) { " +
            "    new MutationObserver(function(muts) { " +
            "      if (t || document.hidden || window.__permataLayerHidden || Date.now() > activeUntil) return; " +
            "      for (var i = 0; i < muts.length; i++) { " +
            "        var added = muts[i].addedNodes; " +
            "        for (var j = 0; added && j < added.length; j++) { " +
            "          if (added[j].nodeType === 1 && added[j].childElementCount > 0) { schedule(false); return; } " +
            "        } " +
            "      } " +
            "    }).observe(document.body, { childList: true, subtree: true }); " +
            "  } " +
            "  window.addEventListener('scroll', function() { schedule(true); }, { passive: true }); " +
            "  document.addEventListener('play', function() { schedule(true); }, true); " +
            "  return function() { schedule(true); }; " +
            "}; " +
            "const injectGlobalWipe = function() { " +
            "  if(!document.getElementById('permata-god-mode-css')) { " +
            "    const style = document.createElement('style'); " +
            "    style.id = 'permata-god-mode-css'; " +
            "    style.innerHTML = ` " +
            "      xg-controls, .xgplayer-controls, " +
            "      .xg-right-bar, .xg-left-bar, " +
            "      .video-info-container, .right-container, " +
            "      .bottom-container, .xgplayer-bottom, " +
            "      [class*=\"sidebar\"], [class*=\"video-info\"], " +
            "      [class*=\"action-bar\"], [class*=\"author-info\"], " +
            "      [class*=\"comment\"], .account-info, .danmaku-container, " +
            "      .login-mask-enter-done, .dy-account-close, " +
            "      [class*=\"bottom-bar\"], [class*=\"Prompt\"], " +
            "      [class*=\"download-btn\"], [class*=\"app-open\"], " +
            "      .XPromoPopup, .AppBanner, [class*=\"Banner\"], " +
            "      .UnauthBox, .box_layout, [id*=\"login\"], " +
            "      .open-app-bar, .login-dialog { " +
            "          display: none !important; " +
            "          opacity: 0 !important; " +
            "          visibility: hidden !important; " +
            "          pointer-events: none !important; " +
            "          height: 0 !important; " +
            "          width: 0 !important; " +
            "      } " +
            "    `; " +
            "    document.head.appendChild(style); " +
            "    return 'Global CSS Stylesheet Injected Successfully.'; " +
            "  } " +
            "  return 'Global CSS Stylesheet Already Exists.'; " +
            "  }; " +
            "const injectSpecificWipe = function(customCss, id) { " +
            "  if(!document.getElementById(id)) { " +
            "    const style = document.createElement('style'); " +
            "    style.id = id; " +
            "    style.innerHTML = customCss; " +
            "    document.head.appendChild(style); " +
            "    return 'Custom CSS (' + id + ') Injected.'; " +
            "  } " +
            "  return 'Custom CSS (' + id + ') Already Exists.'; " +
            "}; " +
            "const registry=[" +
            "    {name:\"douyin\",match:/douyin/,execute:function(){" +
            "      return 'DOUYIN: Standard media UI wipe executed.'; " +
            "    }}," +
            "    {name:\"tiktok\",match:/tiktok/,execute:function(){" +
            "      var ttCss = ' [data-e2e=\"video-author-avatar\"], [data-e2e=\"nav-login\"], [data-e2e=\"video-desc\"], [data-e2e=\"video-music\"], [data-e2e=\"sponsored-label\"], [data-e2e=\"follow-button\"], [data-e2e=\"browse-login\"], [data-e2e=\"top-login-button\"], [data-e2e=\"nav-more-menu\"] { display: none !important; opacity: 0 !important; pointer-events: none !important; width: 0 !important; height: 0 !important; } '; " +
            "      return 'TIKTOK: Lightweight 60Hz CSS (' + injectSpecificWipe(ttCss, 'permata-tt-css') + ')'; " +
            "    }}," +
            "    {name:\"instagram\",match:/instagram/,execute:function(){" +
            "      var igCss = ' header, nav, [role=\"navigation\"] { display: none !important; pointer-events: none !important; opacity: 0 !important; visibility: hidden !important; } body, html { overflow: auto !important; touch-action: pan-y !important; } '; " +
            "      if (!window.__igAudioFix) { " +
            "        window.__igAudioFix = true; " +
            "        var igRun = function(){ " +
            "          var halfW = window.innerWidth * 0.5; " +
            "          var toHide = []; " +
            "          var els = document.querySelectorAll('button, [role=\"button\"]'); " +
            "          for (var m = 0; m < els.length; m++) { " +
            "            var e = els[m]; " +
            "            if (e.__permataHidden || e.childElementCount > 1) continue; " +
            "            var t = e.textContent ? e.textContent.trim() : ''; " +
            "            if (t === 'Follow' && e.getBoundingClientRect().left < halfW) toHide.push(e); " +
            "          } " +
            "          for (var j = 0; j < toHide.length; j++) { " +
            "            toHide[j].__permataHidden = true; " +
            "            toHide[j].style.display = 'none'; " +
            "          } " +
            "        }; " +
            "        observeDom(igRun, 4000); " +
            "      } " +
            "      return 'INSTAGRAM: ' + injectSpecificWipe(igCss, 'permata-ig-css') + ' | Lightweight UI Surgery Armed.'; " +
            "    }}," +
            "    {name:\"facebook\",match:/facebook/,execute:function(){" +
            "      if (!window.__fbUISurgery) { " +
            "        window.__fbUISurgery = true; " +
            "        var fbRun = function(){ " +
            "          if (window.__permataLayerHidden) return; " +
            "          var wh = window.innerHeight; var ww = window.innerWidth; " +
            "          if (!window.__permataMediaEngineV65) { " +
            "            var vids = document.getElementsByTagName('video'); " +
            "            var maxH = 0; var primary = null; " +
            "            for (var i = 0; i < vids.length; i++) { " +
            "              var v = vids[i]; " +
            "              var r = v.getBoundingClientRect(); " +
            "              var vis = Math.max(0, Math.min(r.bottom, wh) - Math.max(r.top, 0)); " +
            "              if (vis > maxH) { maxH = vis; primary = v; } " +
            "            } " +
            "            if (primary && primary.muted) { primary.muted = false; primary.volume = 1.0; } " +
            "          } " +
            "          var toFade = []; " +
            "          var els = document.querySelectorAll('button, [role=\"button\"], a, span[dir=\"auto\"], div[dir=\"auto\"]'); " +
            "          for (var m = 0; m < els.length; m++) { " +
            "            var e = els[m]; " +
            "            if (e.__permataHidden || e.childElementCount > 1) continue; " +
            "            var isDirAuto = (e.getAttribute('dir') === 'auto'); " +
            "            var t = e.textContent ? e.textContent.trim() : ''; " +
            "            if (!t) continue; " +
            "            var isTargetTxt = (t === 'Follow' || t === 'Sponsored' || t.indexOf('Original audio') !== -1); " +
            "            if (!isTargetTxt && !isDirAuto) continue; " +
            "            var er = e.getBoundingClientRect(); " +
            "            if (er.width <= 0 || er.height <= 0 || er.width > ww * 0.3 || er.height > wh * 0.3) continue; " +
            "            if ((isTargetTxt && er.left < ww * 0.5 && er.top > wh * 0.3) " +
            "                || (isDirAuto && er.left >= 0 && er.left < ww * 0.4 && er.top > wh * 0.5)) { " +
            "              toFade.push(e); " +
            "            } " +
            "          } " +
            "          var imgs = document.querySelectorAll('image, img'); " +
            "          for (var n = 0; n < imgs.length; n++) { " +
            "            var img = imgs[n]; " +
            "            if (img.__permataHidden) continue; " +
            "            var ir = img.getBoundingClientRect(); " +
            "            if (ir.width >= 20 && ir.width <= 60 && ir.left < 100 && ir.top > wh * 0.5) toFade.push(img); " +
            "          } " +
            "          for (var j = 0; j < toFade.length; j++) { " +
            "            toFade[j].__permataHidden = true; " +
            "            toFade[j].style.opacity = '0'; " +
            "            toFade[j].style.pointerEvents = 'none'; " +
            "          } " +
            "        }; " +
            "        var fbSchedule = observeDom(fbRun, 3000); " +
            "        document.addEventListener('play', function(){ if (!window.__permataLayerHidden) setTimeout(fbSchedule, 900); }, true); " +
            "      } " +
            "      return 'FACEBOOK: Surgery precision UI wipe & Auto-Unmute armed.'; " +
            "    }}," +
            "    {name:\"youtube\",match:/(youtube|youtu)/,execute:function(){" +
            "      let ad=document.querySelector('.ytp-skip-ad-button,.ytp-ad-skip-button,.ytp-skip-button');if(ad)ad.click();" +
            "      let dm=document.querySelectorAll('yt-button-renderer[id=\"dismiss-button\"],[aria-label=\"No thanks\"],[aria-label=\"Dismiss\"],.yt-spec-button-shape-next--text');" +
            "      dm.forEach(b=>{if(b.textContent&&(b.textContent.includes('No thanks')||b.textContent.includes('Skip')||b.textContent.includes('Dismiss')))b.click();});" +
            "      return 'YOUTUBE: Handled standard media skip.'; " +
            "    }}," +
            "    {name:\"bilibili\",match:/bilibili/,execute:function(){" +
            "      let pl=document.querySelector('.mplayer-play');if(pl&&pl.classList.contains('play'))pl.click();" +
            "      return 'BILIBILI: ' + injectGlobalWipe(); " +
            "    }}," +
            "    {name:\"reddit\",match:/reddit/,execute:function(){" +
            "      if(document.body&&window.getComputedStyle(document.body).overflow==='hidden') document.body.style.overflow='auto';" +
            "      return 'REDDIT: ' + injectGlobalWipe(); " +
            "    }}," +
            "    {name:\"moj\",match:/(mojapp|sharechat)/,execute:function(){" +
            "      if(document.body) document.body.style.overflow='auto';" +
            "      return 'MOJ: ' + injectGlobalWipe(); " +
            "    }}" +
            "  ];" +
            "  window.__permataActive = registry.find(p=>p.match.test(window.location.hostname));" +
            "  if (window.__permataActive) { " +
            "    res = 'Discovery [Layer 2]: Match -> ' + window.__permataActive.name; " +
            "    try { res += ' || ' + window.__permataActive.execute(); } catch(e){} " +
            "    if (window.__permataActive.name !== 'youtube') window.__permataWipeHost = window.location.hostname; " +
            "  } else { " +
            "    res = 'Discovery [Layer 2]: Generic Host'; " +
            "    var commonCss = ' header, footer, nav, aside, #cookie-notice, .cookie-banner, [id*=\"cookie\"], [class*=\"cookie\"], [id*=\"popup\"], [class*=\"popup\"], .floating-action-button { display: none !important; } '; " +
            "    try { let execRes = injectSpecificWipe(commonCss, 'permata-common-css'); res += ' || COMMON: ' + execRes; } catch(e){} " +
            "    window.__permataWipeHost = window.location.hostname; " +
            "  } " +
            "  return res;" +
            "})();";

    public static boolean handleKeyEvent(MediaSessionCallback cb, KeyEvent event,
                                             IntObjectFunction<KeyEvent, Boolean> defaultHandler) {
        return handleKeyEvent(cb, null, event, defaultHandler);
    }

    public static boolean handleKeyEvent(MainActivityDelegate activity, KeyEvent event,
                                             IntObjectFunction<KeyEvent, Boolean> defaultHandler) {
        return handleKeyEvent(activity.getMediaSessionCallback(), activity, event, defaultHandler);
    }

    private static boolean handleKeyEvent(MediaSessionCallback cb,
                                                @Nullable MainActivityDelegate activity, KeyEvent event,
                                                IntObjectFunction<KeyEvent, Boolean> defaultHandler) {
        
        if (event.isCanceled()) {
            worker = null;
            return defaultHandler.apply(event.getKeyCode(), event);
        }

        if (worker != null) {
            if (worker.handle(event)) return true;
            worker = null;
            return false;
        }

        var code = event.getKeyCode();

        if (code == KeyEvent.KEYCODE_BACK) {
            if (AccessibilityEventDispatcherService.isInjectingBack) {
                return defaultHandler.apply(code, event);
            }
            if (PermataApplication.get().isMirroringMode()) {
                long currentUptime = android.os.SystemClock.uptimeMillis();
                if (currentUptime - lastGlobalActionTime.get() < 500) {
                    return true; 
                }
                lastGlobalActionTime.set(currentUptime);
                Log.i("[MIRROR][INPUT] KeyEvent | key=KEYCODE_BACK, decision=DISPATCH_UNIVERSAL_BACK");
                AccessibilityEventDispatcherService.dispatchUniversalBack();
                return true; 
            }
            return defaultHandler.apply(code, event);
        }

        MainActivityDelegate targetActivity = activity;
        if (targetActivity == null && cb != null) {
            if (cb.getAssistant() instanceof MainActivityDelegate) {
                targetActivity = (MainActivityDelegate) cb.getAssistant();
            }
        }

        boolean isUiDead = (targetActivity == null || targetActivity.getAppActivity() == null || 
                           (targetActivity.getAppActivity() instanceof Activity && ((Activity) targetActivity.getAppActivity()).isDestroyed()));

        if (isUiDead) {
            if (my.app.permata.auto.MainCarActivity.activeInstance != null) {
                var f = my.app.permata.auto.MainCarActivity.activeInstance.getActivityDelegate();
                if (f.isDone() && !f.isFailed()) {
                    MainActivityDelegate carDelegate = f.peek();
                    if (carDelegate != null) targetActivity = carDelegate;
                }
            }
            if (targetActivity == null && my.app.permata.ui.activity.MainActivity.getActiveInstance() != null) {
                var f = my.app.permata.ui.activity.MainActivity.getActiveInstance().getActivityDelegate();
                if (f.isDone() && !f.isFailed()) {
                    MainActivityDelegate phoneDelegate = f.peek();
                    if (phoneDelegate != null) targetActivity = phoneDelegate;
                }
            }
        }

        final MainActivityDelegate finalTargetActivity = targetActivity;
        final String sTag = sessionTag(finalTargetActivity);
        final boolean isMirroring = PermataApplication.get().isMirroringMode();
        final boolean isCarActive = PermataApplication.get().isConnectedToAuto();
        final boolean isPermataUiFg = isPermataUiForeground();
        final String activePkg = AccessibilityEventDispatcherService.getLastActivePackage();
        final boolean isPermataPkg = activePkg != null && activePkg.startsWith("my.app.permata");

        // Record non-mirroring steering/media keys so unsolicited Coolwalk MirrorServiceFS/MirrorActivity binds are blocked
        if (!isMirroring && (code == KeyEvent.KEYCODE_MEDIA_NEXT
                || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                || code == KeyEvent.KEYCODE_MEDIA_PLAY
                || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
            lastNonMirrorMediaKeyUptimeMs.set(android.os.SystemClock.uptimeMillis());
        }

        // === [TRANSPORT PLAY/PAUSE GUARD FOR WEBBROWSER, YOUTUBE & NATIVE/MIRROR ANCHOR] ===
        if (code == KeyEvent.KEYCODE_MEDIA_PLAY
                || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            int crown = resolveEffectiveCrown(cb, finalTargetActivity, isMirroring, isCarActive,
                    isPermataUiFg, isPermataPkg, activePkg, sTag, false);
            int activeFragId = (finalTargetActivity != null)
                    ? finalTargetActivity.getActiveFragmentId()
                    : UiUtils.ID_NULL;

            // 1. WebBrowser Douyin / HTML5 active (foreground OR playing in background): toggle primary <video> via JS
            if (!isMirroring && (cb == null || !cb.isPlaying())
                    && (crown == PermataApplication.CROWN_WEB
                        || (isPermataUiFg && activeFragId == R.id.web_browser_fragment))) {
                WebView webView = resolveVisibleWebBrowserView(finalTargetActivity);
                if (webView == null && crown == PermataApplication.CROWN_WEB) {
                    webView = resolveBackgroundBrowserWebView();
                }
                if (webView != null) {
                    if (event.getAction() == ACTION_DOWN) {
                        long now = android.os.SystemClock.uptimeMillis();
                        if (now - lastGlobalActionTime.get() >= 250) {
                            lastGlobalActionTime.set(now);
                            if (code == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                                long prevPauseMs = lastWebPauseKeyTimeMs.getAndSet(now);
                                if (prevPauseMs > 0L && (now - prevPauseMs) < REDUNDANT_WEB_PAUSE_SUPPRESS_MS) {
                                    // Swallow 1Hz Android Auto redundant PAUSE storm while already paused / during LOSS_TRANSIENT
                                    return true;
                                }
                            } else {
                                lastWebPauseKeyTimeMs.set(0L);
                                if (isCarActive) {
                                    PermataMediaService.prepareWebMediaAudio(webView.getContext());
                                }
                            }
                            if (crown != PermataApplication.CROWN_WEB) {
                                PermataApplication.setMediaCrown(PermataApplication.CROWN_WEB);
                            }
                            synchronized (webFlushGestureLock) {
                                lastWebSkipKeyTimeMs = 0L;
                            }
                            prevNextAudioFlushSeq.incrementAndGet();
                            cancelWebDeepAudioFlush(webView, "transport_key");
                            Log.i(sTag + "[DECISION][" + MODULE_VER + "] WebBrowser Transport Route | key=" + KeyEvent.keyCodeToString(code));
                            dispatchWebVideoPlayPause(webView, code);
                        }
                    }
                    return true;
                }
            }

            // 2. Native scroller (BT-only TikTok/Douyin) or Mirroring with no Permata engine:
            //    do NOT fall through to MediaSessionCallback.play() and resurrect old MP3/IPTV.
            if ((isMirroring || crown == PermataApplication.CROWN_NATIVE)
                    && (cb == null || cb.getEngine() == null)) {
                if (event.getAction() == ACTION_DOWN) {
                    Log.i(sTag + "[DECISION] Transport Blocked | key=" + KeyEvent.keyCodeToString(code)
                            + ", crown=" + crownName(crown) + ", reason=NO_PERMATA_ENGINE_ACTIVE");
                }
                return true;
            }

            // 3. Foreground YouTube video page when no engine is attached: toggle YouTube <video> directly
            if (!isMirroring && isPermataUiFg && (activeFragId == R.id.youtube_fragment)
                    && (cb == null || cb.getEngine() == null)) {
                WebView ytWeb = resolveYoutubeWebView(finalTargetActivity);
                if (ytWeb != null && invokeYoutubeBool(ytWeb, "isVideoUiVisible")
                        && invokeYoutubeBool(ytWeb, "isOnVideoPage")) {
                    if (event.getAction() == ACTION_DOWN) {
                        long now = android.os.SystemClock.uptimeMillis();
                        if (now - lastGlobalActionTime.get() >= 250) {
                            lastGlobalActionTime.set(now);
                            Log.i(sTag + "[DECISION][" + MODULE_VER + "] Foreground YouTube Transport Route | key=" + KeyEvent.keyCodeToString(code));
                            dispatchWebVideoPlayPause(ytWeb, code);
                        }
                    }
                    return true;
                }
            }
        }

        // === [STEERING NEXT / PREVIOUS ROUTING] ===
        if (code == KeyEvent.KEYCODE_MEDIA_NEXT || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            if (event.getAction() == ACTION_UP) {
                return true;
            }
            if (event.getAction() == ACTION_DOWN) {
                long currentUptime = android.os.SystemClock.uptimeMillis();
                long lastTime = lastGlobalActionTime.get();
                if (currentUptime - lastTime < 250) {
                    return true;
                }
                lastGlobalActionTime.set(currentUptime);
                boolean isNext = (code == KeyEvent.KEYCODE_MEDIA_NEXT);
                String keyLabel = isNext ? "MEDIA_NEXT" : "MEDIA_PREVIOUS";

                int currentCrown = PermataApplication.getMediaCrown();
                Log.i(sTag + "[INPUT][" + MODULE_VER + "] Steering/Media Key | key=" + keyLabel + ", crown=" + crownName(currentCrown)
                        + ", activePkg=" + activePkg + ", mirroring=" + isMirroring);

                currentCrown = resolveEffectiveCrown(cb, finalTargetActivity, isMirroring, isCarActive,
                        isPermataUiFg, isPermataPkg, activePkg, sTag, true);

                // === [STRICT FIFO ROUTING: THE SNIPER RIFLE] ===
                Log.i(sTag + "[DECISION] Steering Route | key=" + keyLabel + ", target=" + crownName(currentCrown));

                if (currentCrown == PermataApplication.CROWN_WEB) {
                    final boolean wasWebPaused = (lastWebPauseKeyTimeMs.getAndSet(0L) > 0L);
                    final boolean triggerPrevNextFlush;
                    final long prevNextGapMs;
                    final String flushGestureLabel;
                    final String flushReasonBase;
                    synchronized (webFlushGestureLock) {
                        long prevKeyMs = lastWebSkipKeyTimeMs;
                        boolean prevWasNext = lastWebSkipKeyWasNext;
                        long gapMs = (prevKeyMs > 0L) ? (currentUptime - prevKeyMs) : -1L;
                        boolean isOppositeDirection = (prevKeyMs > 0L) && (prevWasNext != isNext);
                        if (isOppositeDirection && gapMs >= 0L && gapMs <= AUDIO_FLUSH_GESTURE_WINDOW_MS) {
                            triggerPrevNextFlush = true;
                            prevNextGapMs = gapMs;
                            flushGestureLabel = isNext ? "PREV->NEXT" : "NEXT->PREV";
                            flushReasonBase = isNext ? "steering_prev_next" : "steering_next_prev";
                            // Clear state so a 3rd key cannot chain a duplicate flush immediately
                            lastWebSkipKeyTimeMs = 0L;
                        } else {
                            triggerPrevNextFlush = false;
                            prevNextGapMs = -1L;
                            flushGestureLabel = "";
                            flushReasonBase = "";
                            lastWebSkipKeyTimeMs = currentUptime;
                            lastWebSkipKeyWasNext = isNext;
                        }
                    }
                    if (!triggerPrevNextFlush) {
                        prevNextAudioFlushSeq.incrementAndGet();
                    }
                    final int myFlushSeq = triggerPrevNextFlush ? prevNextAudioFlushSeq.incrementAndGet() : prevNextAudioFlushSeq.get();

                    mainThreadHandler.post(() -> {
                        try {
                            boolean webHandled = false;
                            if (finalTargetActivity != null) {
                                WebView resolvedWebView = resolveVisibleWebBrowserView(finalTargetActivity);
                                if (resolvedWebView != null) {
                                    webHandled = true;
                                    if (isCarActive && wasWebPaused) {
                                        PermataMediaService.prepareWebMediaAudio(resolvedWebView.getContext());
                                    }
                                    cancelWebDeepAudioFlush(resolvedWebView, isNext ? "steering_next" : "steering_prev");
                                    String currentUrl = resolvedWebView.getUrl();
                                    String host = "unknown";
                                    boolean isMediaHost = false;
                                    boolean isDouyin = false;
                                    boolean isTikTok = false;
                                    
                                    if (currentUrl != null) {
                                        try {
                                            host = Uri.parse(currentUrl).getHost();
                                            if (host != null) {
                                                if (host.startsWith("www.")) host = host.substring(4);
                                                String h = host.toLowerCase();
                                                isTikTok = h.contains("tiktok");
                                                isDouyin = h.contains("douyin");
                                                isMediaHost = isTikTok || isDouyin || h.contains("instagram") || h.contains("youtube") || h.contains("facebook") || h.contains("bilibili");
                                            }
                                        } catch (Exception ignored) {}
                                    }
                                    if (tryReturnFromExactResumeToMainFeed(resolvedWebView, keyLabel)) {
                                        return;
                                    }
                                    View touchTargetView = isMediaHost ? resolvedWebView : findTopmostTouchTarget(finalTargetActivity, resolvedWebView);
                                    smartScrollWebView(resolvedWebView, touchTargetView, !isNext, "[Host: " + host + "] ", isMediaHost, isDouyin, isTikTok, triggerPrevNextFlush);
                                    if (triggerPrevNextFlush) {
                                        Log.i(sTag + "[DECISION][" + MODULE_VER + "] Steering Gesture " + flushGestureLabel + " (" + prevNextGapMs
                                                + "ms <= " + AUDIO_FLUSH_GESTURE_WINDOW_MS + "ms) -> Scheduling Deep Audio Pipeline Flush | host=" + host);
                                        scheduleWebDeepAudioFlush(resolvedWebView, myFlushSeq, 750L, flushReasonBase, false, sTag);
                                    }
                                }
                            }
                            
                            // [v4.4] Cockpit/Background WebBrowser Steering Prev/Next:
                            // Forward steering wheel Next/Prev to background Douyin/TikTok/IG/FB Reels while at Cockpit Homepage.
                            if (!webHandled) {
                                WebView bgWebView = resolveBackgroundBrowserWebView();
                                if (bgWebView != null) {
                                    webHandled = true;
                                    if (isCarActive && wasWebPaused) {
                                        PermataMediaService.prepareWebMediaAudio(bgWebView.getContext());
                                    }
                                    cancelWebDeepAudioFlush(bgWebView, isNext ? "steering_next_bg" : "steering_prev_bg");
                                    String bgUrl = bgWebView.getUrl();
                                    String bgHost = "unknown";
                                    boolean bgMediaHost = false;
                                    boolean bgDouyin = false;
                                    boolean bgTikTok = false;
                                    if (bgUrl != null) {
                                        try {
                                            bgHost = Uri.parse(bgUrl).getHost();
                                            if (bgHost != null) {
                                                if (bgHost.startsWith("www.")) bgHost = bgHost.substring(4);
                                                String h = bgHost.toLowerCase();
                                                bgTikTok = h.contains("tiktok");
                                                bgDouyin = h.contains("douyin") || h.contains("iesdouyin");
                                                bgMediaHost = bgTikTok || bgDouyin
                                                        || h.contains("instagram") || h.contains("facebook")
                                                        || h.contains("fb.watch") || h.contains("bilibili");
                                            }
                                        } catch (Exception ignored) {}
                                    }
                                    if (tryReturnFromExactResumeToMainFeed(bgWebView, keyLabel + "_BG")) {
                                        return;
                                    }
                                    Log.i(sTag + "[DECISION][" + MODULE_VER + "] Background WebBrowser Skip | key=" + keyLabel
                                            + ", host=" + bgHost + ", mediaHost=" + bgMediaHost);
                                    dispatchBackgroundWebSkip(bgWebView, isNext, "[BG-Host: " + bgHost + "] ", bgMediaHost, bgDouyin, bgTikTok, triggerPrevNextFlush);
                                    if (triggerPrevNextFlush) {
                                        Log.i(sTag + "[DECISION][" + MODULE_VER + "] BG Steering Gesture " + flushGestureLabel + " (" + prevNextGapMs
                                                + "ms <= " + AUDIO_FLUSH_GESTURE_WINDOW_MS + "ms) -> Scheduling Deep Audio Pipeline Flush | host=" + bgHost);
                                        scheduleWebDeepAudioFlush(bgWebView, myFlushSeq, 950L, flushReasonBase + "_bg", true, sTag);
                                    }
                                }
                            }
                            if (!webHandled) {
                                Log.i(sTag + "[DECISION] Ghost Web Crown Reclaim | from=WEB -> to=IPTV, reason=NO_VISIBLE_WEBVIEW");
                                PermataApplication.setMediaCrown(PermataApplication.CROWN_IPTV);
                                
                                Key k = Key.get(code);
                                if (k != null && k.getClickAction() != null && k.getClickAction() != Action.NONE) {
                                    performAction(k.getClickAction(), cb, finalTargetActivity, currentUptime);
                                } else if (defaultHandler != null) {
                                    defaultHandler.apply(code, event);
                                    KeyEvent upEvent = new KeyEvent(event.getDownTime(), currentUptime + 10, KeyEvent.ACTION_UP, code, 0);
                                    defaultHandler.apply(code, upEvent);
                                }
                            }
                        } catch (Exception e) {
                            Log.e("KeyEventHandler", "[ROUTING_ERROR] Web payload failed.", e);
                        }
                    });
                    
                    return true; 
                }

                if (currentCrown == PermataApplication.CROWN_NATIVE) {
                    boolean handledByAccessibility = false;
                    
                    if (activePkg != null && isScrollerPackage(activePkg)) {
                        Log.i(sTag + "[DECISION] Native Route | action=SCROLLER_SWIPE, pkg=" + activePkg);
                        executeNativeAppSwipe(!isNext, activePkg);
                        handledByAccessibility = true;
                    } else if (activePkg == null && !isPermataPkg) {
                        Log.i(sTag + "[DECISION] Native Route | action=FALLBACK_SWIPE, pkg=null");
                        executeNativeAppSwipe(!isNext, "unknown_native");
                        handledByAccessibility = true;
                    }

                    if (!handledByAccessibility) {
                        Log.i(sTag + "[DECISION] Native Route | action=OS_PASSTHROUGH, pkg=" + activePkg);
                        if (defaultHandler != null) {
                            defaultHandler.apply(code, event);
                            KeyEvent upEvent = new KeyEvent(event.getDownTime(), currentUptime + 10, KeyEvent.ACTION_UP, code, 0);
                            defaultHandler.apply(code, upEvent);
                        }
                    }
                    
                    if (isMirroring) executeMirrorSwipe(!isNext, finalTargetActivity);
                    return true; 
                }

                // Foreground YouTube takeover when user is viewing a YouTube video page,
                // but cb.getEngine() is null or still points to a stale non-YT engine.
                if (!isMirroring && isPermataUiFg && finalTargetActivity != null
                        && finalTargetActivity.getActiveFragmentId() == R.id.youtube_fragment) {
                    MediaEngine activeEngine = (cb != null) ? cb.getEngine() : null;
                    boolean isYtEngineActive = (activeEngine != null)
                            && (activeEngine.getId() == MediaPrefs.MEDIA_ENG_YT)
                            && (activeEngine.getSource() != null);
                    if (!isYtEngineActive) {
                        WebView ytWeb = resolveYoutubeWebView(finalTargetActivity);
                        if (ytWeb != null && invokeYoutubeBool(ytWeb, "isVideoUiVisible")
                                && invokeYoutubeBool(ytWeb, "isOnVideoPage")) {
                            Log.i(sTag + "[DECISION] Foreground YouTube Skip Takeover | action="
                                    + (isNext ? "NEXT" : "PREV") + ", staleEngine="
                                    + (activeEngine != null ? activeEngine.getClass().getSimpleName() : "null"));
                            if (cb != null && activeEngine != null) {
                                cb.setEngine(null);
                            }
                            final String methodName = isNext ? "skipNext" : "skipPrev";
                            mainThreadHandler.post(() -> invokeYoutubeVoid(ytWeb, methodName));
                            PermataMediaService.onYoutubeSkipDispatched();
                            return true;
                        }
                    }
                }

                // IF WE REACH HERE, CROWN_IPTV IS ACTIVE. FIRE TO NATIVE MEDIA.
                try {
                    Key k = Key.get(code);
                    if (k != null && k.getClickAction() != null && k.getClickAction() != Action.NONE) {
                        Log.i(sTag + "[DECISION] IPTV Route | action=" + k.getClickAction().name());
                        performAction(k.getClickAction(), cb, finalTargetActivity, currentUptime);
                        PermataMediaService.onYoutubeSkipDispatched();
                    } else if (defaultHandler != null) {
                        defaultHandler.apply(code, event);
                        KeyEvent upEvent = new KeyEvent(event.getDownTime(), android.os.SystemClock.uptimeMillis() + 10, KeyEvent.ACTION_UP, code, 0);
                        defaultHandler.apply(code, upEvent);
                        PermataMediaService.onYoutubeSkipDispatched();
                    }
                } catch (Exception e) {
                    Log.e("KeyEventHandler", "[ROUTING_ERROR] Media payload failed.", e);
                }

                return true; 
            }
        }

        var k = Key.get(code);
        if (k == null) return defaultHandler.apply(code, event);

        if (!k.isMedia() && (finalTargetActivity != null) && (finalTargetActivity.getCurrentFocus() instanceof EditText)) {
            return defaultHandler.apply(code, event);
        }

        var dblClickAction = k.getDblClickAction();
        if (dblClickAction == null) return defaultHandler.apply(code, event);

        var action = event.getAction();
        if (action == ACTION_MULTIPLE) {
            performAction(dblClickAction, cb, finalTargetActivity, uptimeMillis());
            return true;
        }
        
        if (action != ACTION_DOWN) return defaultHandler.apply(code, event);

        var clickAction = k.getClickAction();
        if (clickAction == null) return defaultHandler.apply(code, event);
        
        var longClickAction = k.getLongClickAction();
        if (longClickAction == null) return defaultHandler.apply(code, event);

        if (((clickAction == dblClickAction) && (clickAction == longClickAction)) ||
                ((dblClickAction == Action.NONE) && (longClickAction == Action.NONE))) {
            performAction(clickAction, cb, finalTargetActivity, uptimeMillis());
            return true;
        }

        worker = new Worker(cb, finalTargetActivity, k, clickAction, dblClickAction, longClickAction);
        return true;
    }

    private static int resolveEffectiveCrown(@Nullable MediaSessionCallback cb,
                                             @Nullable MainActivityDelegate finalTargetActivity,
                                             boolean isMirroring,
                                             boolean isCarActive,
                                             boolean isPermataUiFg,
                                             boolean isPermataPkg,
                                             @Nullable String activePkg,
                                             String sTag,
                                             boolean logChanges) {
        int currentCrown = PermataApplication.getMediaCrown();

        if (isPermataPkg || (!isMirroring && (isCarActive || isPermataUiFg))) {
            if (currentCrown == PermataApplication.CROWN_NATIVE) {
                String reason = isPermataPkg ? "RETURNED_TO_PERMATA"
                        : (isCarActive ? "CAR_ACTIVE_NOT_MIRRORING" : "PERMATA_UI_FOREGROUND");
                if (logChanges) {
                    Log.i(sTag + "[DECISION] Crown Correction | from=NATIVE -> to=IPTV, reason=" + reason);
                }
                PermataApplication.setMediaCrown(PermataApplication.CROWN_IPTV);
                currentCrown = PermataApplication.CROWN_IPTV;
            }
        } else if (activePkg != null && isScrollerPackage(activePkg)) {
            if (currentCrown != PermataApplication.CROWN_NATIVE) {
                if (logChanges) {
                    Log.i(sTag + "[DECISION] Crown Correction | from=" + crownName(currentCrown)
                            + " -> to=NATIVE, reason=SCROLLER_ACTIVE(" + activePkg + ")");
                }
                PermataApplication.setMediaCrown(PermataApplication.CROWN_NATIVE);
                currentCrown = PermataApplication.CROWN_NATIVE;
            }
        }

        if (!isMirroring && isPermataUiFg && finalTargetActivity != null) {
            int activeFragId = finalTargetActivity.getActiveFragmentId();
            boolean isYoutubeTab = (activeFragId == R.id.youtube_fragment);
            boolean isWebBrowserTab = (activeFragId == R.id.web_browser_fragment);

            if (currentCrown == PermataApplication.CROWN_WEB) {
                MediaEngine activeEngine = (cb != null) ? cb.getEngine() : null;
                boolean isAnyEnginePlaying = (activeEngine != null) && cb.isPlaying();

                if (isAnyEnginePlaying) {
                    if (logChanges) {
                        Log.i(sTag + "[DECISION][" + MODULE_VER + "] Crown Correction | from=WEB -> to=IPTV, reason=ENGINE_PLAYING");
                    }
                    PermataApplication.setMediaCrown(PermataApplication.CROWN_IPTV);
                    currentCrown = PermataApplication.CROWN_IPTV;
                }
            } else if (currentCrown == PermataApplication.CROWN_IPTV && isWebBrowserTab
                    && (cb == null || !cb.isPlaying())) {
                WebView visibleWeb = resolveVisibleWebBrowserView(finalTargetActivity);
                if (visibleWeb != null) {
                    if (logChanges) {
                        Log.i(sTag + "[DECISION] Crown Correction | from=IPTV -> to=WEB, reason=WEBBROWSER_VISIBLE_IDLE");
                    }
                    PermataApplication.setMediaCrown(PermataApplication.CROWN_WEB);
                    currentCrown = PermataApplication.CROWN_WEB;
                }
            }
        }

        return currentCrown;
    }

    private static void cancelWebDeepAudioFlush(@Nullable final WebView wv, final String reason) {
        if (wv == null || !wv.isAttachedToWindow()) return;
        String safeR = (reason != null) ? reason.replace("'", "") : "cancel";
        try {
            wv.evaluateJavascript(
                    "(function(){var e=window.__permataMediaEngineV65;if(e&&e.cancelDeepAudioPipelineFlush)e.cancelDeepAudioPipelineFlush('" + safeR + "');})();",
                    null);
        } catch (Exception ignored) {}
    }

    private static void scheduleWebDeepAudioFlush(final WebView wv, final int expectedSeq,
                                                  final long settleDelayMs, final String reason,
                                                  final boolean allowHidden, final String sTag) {
        scheduleWebDeepAudioFlushAttempt(wv, expectedSeq, settleDelayMs, reason, allowHidden, sTag, 0);
    }

    private static void scheduleWebDeepAudioFlushAttempt(final WebView wv, final int expectedSeq,
                                                         final long delayMs, final String reason,
                                                         final boolean allowHidden, final String sTag,
                                                         final int attempt) {
        if (wv == null) return;
        mainThreadHandler.postDelayed(() -> {
            if (expectedSeq != prevNextAudioFlushSeq.get() || !wv.isAttachedToWindow()) return;
            String safeR = (reason != null) ? reason.replace("'", "") : "steering_prev_next";
            String js = "(function(){" +
                    "var e = window.__permataMediaEngineV65;" +
                    "if (e && typeof e.triggerDeepAudioPipelineFlush === 'function') {" +
                    "  return e.triggerDeepAudioPipelineFlush('" + safeR + "', " + allowHidden + ");" +
                    "}" +
                    "return 'NO_ENGINE';" +
                    "})();";
            try {
                wv.evaluateJavascript(js, val -> {
                    if (expectedSeq != prevNextAudioFlushSeq.get() || !wv.isAttachedToWindow()) return;
                    String r = (val != null) ? val.replace("\"", "") : "";
                    if (("NO_VIDEO".equals(r) || "NO_ENGINE".equals(r)) && attempt < 2) {
                        Log.i(sTag + "[REACTION][" + MODULE_VER + "] Deep Audio Pipeline Flush Trigger -> " + r
                                + " (retrying " + (attempt + 2) + "/3 in 350ms)");
                        scheduleWebDeepAudioFlushAttempt(wv, expectedSeq, 350L, reason, allowHidden, sTag, attempt + 1);
                    } else {
                        Log.i(sTag + "[REACTION][" + MODULE_VER + "] Deep Audio Pipeline Flush Trigger -> " + r);
                    }
                });
            } catch (Exception ex) {
                Log.w(ex, "[KEH] Failed to trigger Deep Audio Pipeline Flush");
            }
        }, Math.max(250L, delayMs));
    }

    private static void dispatchWebVideoPlayPause(final WebView wv, final int keyCode) {
        final String mode = (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) ? "PLAY"
                : (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ? "PAUSE" : "TOGGLE");
        mainThreadHandler.post(() -> {
            if (wv == null || !wv.isAttachedToWindow()) return;
            String js = "(function(){" +
                    "const vids = Array.from(document.querySelectorAll('video, audio'));" +
                    "if (!vids.length) return 'NO_VIDEO';" +
                    "const wh = window.innerHeight || 1000;" +
                    "let primary = null; let bestVis = -1;" +
                    "vids.forEach(function(v){" +
                    "  const r = v.getBoundingClientRect();" +
                    "  const vis = Math.max(0, Math.min(r.bottom, wh) - Math.max(r.top, 0));" +
                    "  if (vis > bestVis) { bestVis = vis; primary = v; }" +
                    "});" +
                    "if (!primary) primary = vids.find(v => !v.paused) || vids[0];" +
                    "const mode = '" + mode + "';" +
                    "if (mode === 'PAUSE' || (mode === 'TOGGLE' && !primary.paused)) {" +
                    "  window.__permataUserPausedMs = Date.now();" +
                    "  if (primary.paused) return 'ALREADY_PAUSED';" +
                    "  primary.pause(); return 'PAUSED';" +
                    "} else {" +
                    "  window.__permataUserPausedMs = 0;" +
                    "  primary.muted = false;" +
                    "  const p = primary.play(); if (p && p.catch) p.catch(function(){});" +
                    "  return 'PLAYING';" +
                    "}" +
                    "})();";
            try {
                wv.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        });
    }

    private static boolean isCockpitStandbyFragment(@Nullable ActivityFragment frag) {
        if (frag == null || frag.getFragmentId() != R.id.web_browser_fragment) return false;
        try {
            String key = frag.getClass().getName() + "#isShowingCockpit";
            Method m = reflectedMethodCache.get(key);
            if (m == null) {
                m = frag.getClass().getMethod("isShowingCockpit");
                reflectedMethodCache.put(key, m);
            }
            return Boolean.TRUE.equals(m.invoke(frag));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isCockpitStandbyUrl(@Nullable String url) {
        return url != null && url.contains("permata.local");
    }

    @Nullable
    private static boolean tryReturnFromExactResumeToMainFeed(WebView wv, String trigger) {
        if (wv == null) return false;
        try {
            Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
            Object res = cls.getMethod("consumeExactResumeReturnToMainFeed", WebView.class, String.class)
                    .invoke(null, wv, trigger);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static WebView resolveBackgroundBrowserWebView() {
        try {
            Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
            String key = cls.getName() + "#getActiveBrowserWebView";
            Method m = reflectedMethodCache.get(key);
            if (m == null) {
                m = cls.getMethod("getActiveBrowserWebView");
                reflectedMethodCache.put(key, m);
            }
            Object res = m.invoke(null);
            if (res instanceof WebView wv && wv.isAttachedToWindow()) {
                if (Looper.myLooper() == Looper.getMainLooper() && isCockpitStandbyUrl(wv.getUrl())) {
                    return null;
                }
                return wv;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @Nullable
    private static WebView resolveVisibleWebBrowserView(@Nullable MainActivityDelegate activity) {
        if (activity == null) return null;
        ActivityFragment activeFrag = activity.getActiveFragment();
        if (isCockpitStandbyFragment(activeFrag)) return null;
        WebView wv = scanFragmentsForWebView(activeFrag);
        if (wv != null && wv.isShown()) {
            if (Looper.myLooper() == Looper.getMainLooper() && isCockpitStandbyUrl(wv.getUrl())) {
                return null;
            }
            return wv;
        }
        WebView top = findTopVisibleWebView(activity);
        if (top != null && Looper.myLooper() == Looper.getMainLooper() && isCockpitStandbyUrl(top.getUrl())) {
            return null;
        }
        return top;
    }

    @Nullable
    private static WebView resolveYoutubeWebView(@Nullable MainActivityDelegate activity) {
        if (activity == null) return null;
        ActivityFragment activeFragment = activity.getActiveFragment();
        if (activeFragment == null || activeFragment.getFragmentId() != R.id.youtube_fragment) {
            return null;
        }
        try {
            Class<?> fragClass = activeFragment.getClass();
            Method getWebViewMethod = webViewMethodCache.get(fragClass);
            if (getWebViewMethod == null) {
                getWebViewMethod = fragClass.getMethod("getWebView");
                webViewMethodCache.put(fragClass, getWebViewMethod);
            }
            Object result = getWebViewMethod.invoke(activeFragment);
            if (result instanceof WebView wv && isYoutubeWebView(wv)) return wv;
        } catch (NoSuchMethodException ignored) {
        } catch (Exception e) {
            Log.d(e, "Failed to resolve YoutubeWebView via getWebView()");
        }
        View root = activeFragment.getView();
        if (root != null) {
            WebView wv = findYoutubeWebViewRecursively(root);
            if (wv != null) return wv;
        }
        if (activity.getWindow() != null) {
            return findYoutubeWebViewRecursively(activity.getWindow().getDecorView());
        }
        return null;
    }

    @Nullable
    private static WebView findYoutubeWebViewRecursively(@Nullable View view) {
        if (view == null) return null;
        if (view instanceof WebView wv && isYoutubeWebView(wv)) {
            return wv;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                WebView res = findYoutubeWebViewRecursively(vg.getChildAt(i));
                if (res != null) return res;
            }
        }
        return null;
    }

    private static boolean invokeYoutubeBool(@Nullable WebView wv, String methodName) {
        if (wv == null) return false;
        try {
            String key = wv.getClass().getName() + "#" + methodName;
            Method m = reflectedMethodCache.get(key);
            if (m == null) {
                m = wv.getClass().getMethod(methodName);
                reflectedMethodCache.put(key, m);
            }
            Object res = m.invoke(wv);
            return Boolean.TRUE.equals(res);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void invokeYoutubeVoid(@Nullable WebView wv, String methodName) {
        if (wv == null || !wv.isAttachedToWindow()) return;
        try {
            String key = wv.getClass().getName() + "#" + methodName;
            Method m = reflectedMethodCache.get(key);
            if (m == null) {
                m = wv.getClass().getMethod(methodName);
                reflectedMethodCache.put(key, m);
            }
            m.invoke(wv);
        } catch (Exception e) {
            Log.w(e, "Failed invoking YoutubeWebView." + methodName);
        }
    }

    private static void executeMirrorSwipe(boolean up, MainActivityDelegate finalTargetActivity) {
        try {
            // Never call MirrorDisplay.get() here: get() increments refCounter and leaks the session!
            my.app.permata.auto.MirrorDisplay md = my.app.permata.auto.MirrorDisplay.getActiveInstance();
            if (md != null && !md.isDestroyed()) {
                int width = 1000;
                int height = 1000;
                try {
                    if (finalTargetActivity != null && finalTargetActivity.getResources() != null) {
                        android.util.DisplayMetrics metrics = finalTargetActivity.getResources().getDisplayMetrics();
                        width = metrics.widthPixels;
                        height = metrics.heightPixels;
                    }
                } catch (Exception ignored) {}

                float actionX = width * 0.50f;
                float centerY = height * 0.50f;
                float span = height * 0.20f; 
                
                float yStart = up ? (centerY - span / 2f) : (centerY + span / 2f);
                float yEnd = up ? (centerY + span / 2f) : (centerY - span / 2f);

                final long startTime = android.os.SystemClock.uptimeMillis();
                
                md.motionEvent(startTime, startTime, MotionEvent.ACTION_DOWN, actionX, yStart);
                
                final int stepCount = 5; 
                final long flingDuration = 70; 
                
                for (int i = 1; i <= stepCount; i++) {
                    final float linearT = (float) i / stepCount;
                    final float currentY = yStart + (yEnd - yStart) * linearT;
                    
                    mainThreadHandler.postDelayed(() -> {
                        try {
                            my.app.permata.auto.MirrorDisplay currentMd = my.app.permata.auto.MirrorDisplay.getActiveInstance();
                            if (currentMd != null && !currentMd.isDestroyed()) {
                                currentMd.motionEvent(startTime, android.os.SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, actionX, currentY);
                            }
                        } catch (Exception ignored) {}
                    }, (long) (flingDuration * linearT));
                }
                
                mainThreadHandler.postDelayed(() -> {
                    try {
                        my.app.permata.auto.MirrorDisplay currentMd = my.app.permata.auto.MirrorDisplay.getActiveInstance();
                        if (currentMd != null && !currentMd.isDestroyed()) {
                            currentMd.motionEvent(startTime, android.os.SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, actionX, yEnd);
                        }
                    } catch (Exception e) {}
                }, flingDuration + 5);
            }
        } catch (Exception e) {
            Log.e("KeyEventHandler", "[ROUTING_ERROR] Mirror payload failed.", e);
        }
    }

    private static WebView scanFragmentsForWebView(ActivityFragment activeFragment) {
        if (activeFragment == null || activeFragment.getFragmentId() != R.id.web_browser_fragment) {
            return null;
        }
        try {
            Class<?> fragClass = activeFragment.getClass();
            Method getWebViewMethod = webViewMethodCache.get(fragClass);
            if (getWebViewMethod == null) {
                getWebViewMethod = fragClass.getMethod("getWebView");
                webViewMethodCache.put(fragClass, getWebViewMethod);
            }
            
            Object result = getWebViewMethod.invoke(activeFragment);
            if (result instanceof WebView wv && !isYoutubeWebView(wv)) return wv;
        } catch (NoSuchMethodException ignored) {
        } catch (Exception e) {
            Log.e(e, "[REACTION] Discovery: Failed to scan for WebView.");
        }
        return null;
    }

    private static WebView findTopVisibleWebView(MainActivityDelegate activity) {
        if (activity == null || activity.getWindow() == null) return null;
        if (activity.getActiveFragmentId() != R.id.web_browser_fragment) return null;
        View decorView = activity.getWindow().getDecorView();
        return findWebViewRecursively(decorView);
    }

    private static WebView findWebViewRecursively(View view) {
        if (view instanceof WebView && !isYoutubeWebView(view) && view.isShown() && view.getVisibility() == View.VISIBLE && view.getWidth() > 0) {
            if (view.getAlpha() > 0.1f) {
                return (WebView) view;
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = vg.getChildCount() - 1; i >= 0; i--) { 
                WebView res = findWebViewRecursively(vg.getChildAt(i));
                if (res != null) return res;
            }
        }
        return null;
    }

    private static View findTopmostTouchTarget(MainActivityDelegate activity, WebView baseWebView) {
        if (activity == null || activity.getWindow() == null) return baseWebView;
        
        View decorView = activity.getWindow().getDecorView();
        int screenWidth = decorView.getWidth();
        int screenHeight = decorView.getHeight();
        
        if (screenWidth == 0 || screenHeight == 0) return baseWebView;
        
        long totalScreenArea = (long) screenWidth * screenHeight;
        long minValidArea = (long) (totalScreenArea * 0.20f);
        int minValidHeight = (int) (screenHeight * 0.80f);
        
        View topCandidate = scanHighestVisibleChild(decorView, minValidArea, minValidHeight);
        
        if (topCandidate != null && topCandidate.isShown()) {
            long viewArea = (long) topCandidate.getWidth() * topCandidate.getHeight();
            float areaPercentage = ((float) viewArea / totalScreenArea) * 100f;
            
            String layerName = topCandidate.getClass().getName();
            if (layerName.startsWith("android.widget.") || layerName.startsWith("android.view.")) {
                layerName = topCandidate.getClass().getSimpleName();
            }
            
            Log.i("[SURGERY] Target Locked -> Layer: [" + layerName + "]" + 
                    " | Size: " + topCandidate.getWidth() + "x" + topCandidate.getHeight() +
                    " | Area: " + String.format("%.1f", areaPercentage) + "%" +
                    " | Alpha: " + topCandidate.getAlpha());
            
            return topCandidate;
        }
        
        Log.i("[SURGERY] Target Locked -> Layer: [Fallback Base WebView] | No overlay passed the filters.");
        return baseWebView;
    }

    private static View scanHighestVisibleChild(View parent, long minValidArea, int minValidHeight) {
        if (parent == null || !parent.isShown() || parent.getVisibility() != View.VISIBLE || parent.getAlpha() < 0.1f) {
            return null;
        }
        
        if (parent instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) parent;
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                View child = vg.getChildAt(i);
                View target = scanHighestVisibleChild(child, minValidArea, minValidHeight);
                
                if (target != null) {
                    return target;
                }
            }
        }
        
        long viewArea = (long) parent.getWidth() * parent.getHeight();
        if (viewArea >= minValidArea || parent.getHeight() >= minValidHeight) {
            String className = parent.getClass().getSimpleName();
            boolean isGenericWrapper = className.equals("FrameLayout") || 
                                       className.equals("LinearLayout") || 
                                       className.equals("RelativeLayout") || 
                                       className.equals("DecorView") ||
                                       className.equals("ViewGroup") ||
                                       className.equals("ViewStub");
                                       
            if (!isGenericWrapper) {
                return parent;
            }
        }
        
        return null;
    }

    private static void executeNativeAppSwipe(boolean up, String pkgName) {
        if (!isHardwareSwiping.compareAndSet(false, true)) {
            Log.w("[NATIVE_SWIPE] Sequence already in progress. Dropping overlapping dispatch.");
            return;
        }
        try {
            Log.i("[NATIVE_SWIPE] Dispatching Accessibility Gesture for " + pkgName);
            boolean success = AccessibilityEventDispatcherService.dispatchGodModeSwipe(up);
            if (!success) {
                Log.w("[NATIVE_SWIPE] Accessibility Gesture failed or service unavailable.");
            }
        } finally {
            mainThreadHandler.postDelayed(() -> {
                isHardwareSwiping.set(false);
            }, 150);
        }
    }

    private static void executeHardwareTouchSwipe(final View touchTarget, boolean up, final String hostTag, final String contextLog, boolean isTikTok) {
        if (touchTarget == null || !touchTarget.isAttachedToWindow()) return;
        
        if (!isHardwareSwiping.compareAndSet(false, true)) {
            Log.w(hostTag + " Swipe sequence already in progress. Dropping overlapping dispatch.");
            return;
        }
        
        final float actionX = touchTarget.getWidth() * 0.50f; 
        float centerY = touchTarget.getHeight() * 0.50f;
        
        float span = touchTarget.getHeight() * 0.30f; 
        
        final float yStart = up ? (centerY - span / 2f) : (centerY + span / 2f);
        final float yEnd = up ? (centerY + span / 2f) : (centerY - span / 2f);

        try {
            final long startTime = android.os.SystemClock.uptimeMillis();
            
            MotionEvent eventDown = null;
            try {
                eventDown = MotionEvent.obtain(startTime, startTime, MotionEvent.ACTION_DOWN, actionX, yStart, 0);
                eventDown.setSource(InputDevice.SOURCE_TOUCHSCREEN); 
                touchTarget.dispatchTouchEvent(eventDown);
            } finally {
                if (eventDown != null) eventDown.recycle();
            }

            final int stepCount = 8; 
            final long swipeDuration = up ? 95 : 90; 
            
            for (int i = 1; i <= stepCount; i++) {
                final float linearT = (float) i / stepCount;
                // Gentle accelerating fling curve increases release velocity at ACTION_UP for reliable 1-clip snaps
                final float easedT = linearT * (0.65f + 0.35f * linearT);
                final float currentY = yStart + (yEnd - yStart) * easedT;
                final long moveTime = startTime + (long) (swipeDuration * linearT);
                
                mainThreadHandler.postDelayed(() -> {
                    MotionEvent eventMove = null;
                    try {
                        if (touchTarget.isAttachedToWindow() && touchTarget.getVisibility() == View.VISIBLE) {
                            eventMove = MotionEvent.obtain(startTime, moveTime, MotionEvent.ACTION_MOVE, actionX, currentY, 0);
                            eventMove.setSource(InputDevice.SOURCE_TOUCHSCREEN); 
                            touchTarget.dispatchTouchEvent(eventMove);
                        }
                    } finally {
                        if (eventMove != null) eventMove.recycle();
                    }
                }, (long) (swipeDuration * linearT));
            }

            mainThreadHandler.postDelayed(() -> {
                MotionEvent eventUp = null;
                try {
                    long endTime = startTime + swipeDuration + 10;
                    int action = (touchTarget.isAttachedToWindow() && touchTarget.getVisibility() == View.VISIBLE) ? MotionEvent.ACTION_UP : MotionEvent.ACTION_CANCEL;
                    eventUp = MotionEvent.obtain(startTime, endTime, action, actionX, yEnd, 0);
                    eventUp.setSource(InputDevice.SOURCE_TOUCHSCREEN); 
                    touchTarget.dispatchTouchEvent(eventUp);
                    Log.i("[REACTION] " + hostTag + contextLog + " Concluded.");
                } finally {
                    if (eventUp != null) eventUp.recycle();
                    isHardwareSwiping.set(false);
                }
            }, swipeDuration + 10);

        } catch (Exception e) {
            Log.e(e, "[REACTION] " + hostTag + contextLog + " failed with Exception.");
            isHardwareSwiping.set(false); 
        }
    }

    private static void smartScrollWebView(final WebView wv, final View touchTarget, boolean up, final String hostTag, boolean isMediaHost, boolean isDouyin, boolean isTikTok, boolean isPrevNextGesture) {
        if (wv == null || touchTarget == null || !touchTarget.isAttachedToWindow() || touchTarget.getWidth() <= 0 || touchTarget.getHeight() <= 0) return;
        if ((hostTag != null && hostTag.contains("permata.local")) || isCockpitStandbyUrl(wv.getUrl())) return;

        long now = android.os.SystemClock.uptimeMillis();
        Long lastClickTime = scrollTimestamps.get(wv);
        if (lastClickTime == null) lastClickTime = 0L;
        
        final String lowerHost = (hostTag != null) ? hostTag.toLowerCase(java.util.Locale.US) : "";
        final boolean isInstagram = lowerHost.contains("instagram");
        final boolean isFacebook = lowerHost.contains("facebook") || lowerHost.contains("fb.watch") || lowerHost.contains("fb.com");
        final boolean isNativeCinemaBarHost = isDouyin || isTikTok || isInstagram || isFacebook || isMediaHost;
        final boolean isCinemaCssTarget = true;
        final boolean onlyIfVideoCinema = !isNativeCinemaBarHost;
        final boolean isVerifiedBtnFgHost = !isDouyin && isTikTok;
        boolean isHeavyFeed = isTikTok || isInstagram;
        long minScrollGapMs = isPrevNextGesture ? 240L : (isHeavyFeed ? 420L : 250L);
        if (now - lastClickTime < minScrollGapMs) {
            Log.w("[CHECK] " + hostTag + "Scroll [Anti-Spam]: Event dropped (Throttle window < " + minScrollGapMs + "ms).");
            return;
        }
        scrollTimestamps.put(wv, now); 
        touchTarget.requestFocus();
        
        if (wv.getSettings().getJavaScriptEnabled()) {

            if (isDouyin) {
                wv.evaluateJavascript("!!document.getElementById('permata-douyin-fs')", armed -> {
                    if ("true".equals(armed) || !wv.isAttachedToWindow()) return;
                    String expDouyinFsJs = "(function() {" +
                            "  try {" +
                            "    if (document.getElementById('permata-douyin-fs')) return null;" +
                            "    var style = document.createElement('style');" +
                            "    style.id = 'permata-douyin-fs';" +
                            "    style.innerHTML = `" +
                            "      [data-e2e=\"douyin-header\"], #douyin-header, .douyin-header, " +
                            "      [data-e2e=\"douyin-navigation\"], .douyin-navigation, #douyin-navigation {" +
                            "        display: none !important; width: 0 !important; height: 0 !important;" +
                            "        opacity: 0 !important; pointer-events: none !important; position: absolute !important;" +
                            "      }" +
                            "      body, html, #root, #app, [data-e2e=\"main-content\"], .douyin-right-container, [id*=\"right-container\"] {" +
                            "        margin: 0 !important; padding: 0 !important;" +
                            "        width: 100vw !important; max-width: 100vw !important;" +
                            "        min-width: 0 !important; " +
                            "        left: 0 !important; right: 0 !important;" +
                            "      }" +
                            "      .playerContainer, .xgplayer, .xg-video-container, [data-e2e=\"feed-active-video\"], .xgplayer-video-wrap {" +
                            "        height: 100vh !important; width: 100vw !important;" +
                            "        max-height: 100vh !important; max-width: 100vw !important;" +
                            "        background-color: #000000 !important;" +
                            "        pointer-events: none !important; touch-action: pan-y !important;" +
                            "        border-radius: 0 !important; margin: 0 !important;" +
                            "      }" +
                            "      .xgplayer video, video {" +
                            "        height: 100% !important; width: 100% !important;" +
                            "        object-fit: contain !important; background-color: transparent !important;" +
                            "        pointer-events: none !important;" +
                            "      }" +
                            "      .xgplayer-poster, .poster-bg {" +
                            "        display: none !important; opacity: 0 !important;" +
                            "      }" +
                            "    `;" +
                            "    document.head.appendChild(style);" +
                            "    return 'TELEMETRY_CHECK: FullScreen State ARMED_SUCCESS. Precision CSS Injected.';" +
                            "  } catch(e) { return 'TELEMETRY_ERROR: ' + e.message; }" +
                            "})();";
                    wv.evaluateJavascript(expDouyinFsJs, value -> {
                        if (value != null && !value.equals("null")) {
                            Log.i(hostTag + "[EXP_FS] " + value.replace("\"", ""));
                        }
                    });
                });
            }

            final boolean newlyEnteredCinema = isNativeCinemaBarHost && setWebCinemaMode(wv, true);
            if (isCinemaCssTarget) {
                final String armJs = "(function(){var e=window.__permataMediaEngineV65;return (e&&e.armCinemaFullScreen)?e.armCinemaFullScreen(" + onlyIfVideoCinema + "):'NO_ENGINE';})();";
                wv.evaluateJavascript(armJs, val -> {
                    if (val != null && val.contains("CINEMA_FS_ARMED")) {
                        Log.i(hostTag + "[CINEMA_FS][" + MODULE_VER + "] Ultra-Clean Cinema Stage ARMED (native bars hidden + ads/comments/social chrome stripped).");
                    }
                });
                if (newlyEnteredCinema) {
                    wv.postDelayed(() -> {
                        if (wv.isAttachedToWindow()) {
                            wv.evaluateJavascript(armJs, null);
                        }
                    }, 280L);
                }
            }

            wv.postDelayed(() -> {
                if (!wv.isAttachedToWindow()) return;
                wv.evaluateJavascript("window.__permataWipeHost===window.location.hostname", already -> {
                    if ("true".equals(already) || !wv.isAttachedToWindow()) return;
                    wv.evaluateJavascript(JS_UNIVERSAL_PAYLOAD, value -> {
                        if (value != null && !value.equals("null")) Log.i(hostTag + "[REACTION] " + value.replace("\"", ""));
                    });
                });
            }, 220); 

            if (isVerifiedBtnFgHost) {
                final boolean isNext = !up;
                final int seq = fgSkipSeq.incrementAndGet();
                long startDelayMs = newlyEnteredCinema ? 120L : 25L;
                wv.postDelayed(() -> {
                    if (!wv.isAttachedToWindow() || seq != fgSkipSeq.get()) return;
                    String fgJs = "(function(){var e=window.__permataMediaEngineV65;return (e&&e.skipForeground)?e.skipForeground(" + isNext + "):'NEED_TOUCH_SWIPE';})();";
                    wv.evaluateJavascript(fgJs, resRaw -> {
                        if (!wv.isAttachedToWindow() || seq != fgSkipSeq.get()) return;
                        String res = (resRaw != null) ? resRaw.replace("\"", "") : "";
                        if ("FG_BTN".equals(res) || "IG_REEL_SNAP".equals(res) || "IG_SCROLL_STEP".equals(res)) {
                            wv.postInvalidateOnAnimation();
                            Log.i("[REACTION][" + MODULE_VER + "] " + hostTag + "FG Skip Step-1 -> " + res);
                            wv.postDelayed(() -> {
                                if (!wv.isAttachedToWindow() || seq != fgSkipSeq.get()) return;
                                String vJs = "(function(){var e=window.__permataMediaEngineV65;return (e&&e.verifyFgSkip)?e.verifyFgSkip(" + isNext + "):'NEED_TOUCH_SWIPE';})();";
                                wv.evaluateJavascript(vJs, vRaw -> {
                                    if (!wv.isAttachedToWindow() || seq != fgSkipSeq.get()) return;
                                    String vr = (vRaw != null) ? vRaw.replace("\"", "") : "";
                                    Log.i("[REACTION][" + MODULE_VER + "] " + hostTag + "FG Skip Verify -> " + vr);
                                    if (!"CHANGED".equals(vr) && touchTarget.isAttachedToWindow()) {
                                        executeHardwareTouchSwipe(touchTarget, up, hostTag, "FG Fallback Hardware Swipe", isTikTok);
                                    }
                                });
                            }, 320L);
                        } else if (touchTarget.isAttachedToWindow()) {
                            executeHardwareTouchSwipe(touchTarget, up, hostTag, "Global Hardware Swipe", isTikTok);
                        }
                    });
                }, startDelayMs);
                return;
            }

            if (isMediaHost) {
                Log.i(hostTag + "[ACTION] Media Host Detected: Bypassing JS Scroll entirely. Relying purely on God-Mode Hardware Swipe.");
            } else {
                String generalJsScript = "(function() {" +
                        "  try {" +
                        "    var amount = " + (!up) + " ? window.innerHeight * 0.85 : -window.innerHeight * 0.85;" +
                        "    window.scrollBy({ top: amount, behavior: 'smooth' });" +
                        "    return 'Scroll: General Webpage Smooth Scroll Executed.';" +
                        "  } catch (err) { return 'Scroll Error: ' + err.message; }" +
                        "})();";
                wv.evaluateJavascript(generalJsScript, value -> {
                    if (value != null && !value.equals("null")) Log.i(hostTag + "[REACTION] " + value.replace("\"", ""));
                });
                
                int backupKey = up ? KeyEvent.KEYCODE_PAGE_UP : KeyEvent.KEYCODE_PAGE_DOWN;
                wv.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, backupKey));
                wv.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, backupKey));
            }
            long swipeDelayMs = newlyEnteredCinema ? 140L : 100L;
            wv.postDelayed(() -> {
                if (!wv.isAttachedToWindow() || touchTarget == null || !touchTarget.isAttachedToWindow()) return;
                if (isMediaHost) {
                    executeHardwareTouchSwipe(touchTarget, up, hostTag, "Global Hardware Swipe", isTikTok);
                    if (isInstagram) {
                        wv.postDelayed(() -> {
                            if (!wv.isAttachedToWindow()) return;
                            wv.invalidate();
                            wv.postInvalidateOnAnimation();
                            if (wv.getParent() instanceof View pv) {
                                pv.invalidate();
                            }
                        }, 220L);
                    }
                }
            }, swipeDelayMs);
            return;
        }

        wv.postDelayed(() -> {
            if (!wv.isAttachedToWindow() || touchTarget == null || !touchTarget.isAttachedToWindow()) return;
            
            if (isMediaHost) {
                executeHardwareTouchSwipe(touchTarget, up, hostTag, "Global Hardware Swipe", isTikTok);
            }
        }, 100);
    }

    private static boolean setWebCinemaMode(@Nullable WebView wv, boolean enable) {
        if (wv == null) return false;
        try {
            Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
            String key = cls.getName() + "#setWebCinemaMode";
            Method m = reflectedMethodCache.get(key);
            if (m == null) {
                m = cls.getMethod("setWebCinemaMode", WebView.class, boolean.class);
                reflectedMethodCache.put(key, m);
            }
            return Boolean.TRUE.equals(m.invoke(null, wv, enable));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void prepareHiddenBrowserForBgSkip(@Nullable WebView bgWv) {
        if (bgWv == null) return;
        try {
            Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
            String key = cls.getName() + "#notifyBgBrowserSkipPrepare";
            Method m = reflectedMethodCache.get(key);
            if (m == null) {
                m = cls.getMethod("notifyBgBrowserSkipPrepare", WebView.class);
                reflectedMethodCache.put(key, m);
            }
            m.invoke(null, bgWv);
        } catch (Throwable ignored) {}
    }

    private static boolean wakeHiddenBrowserForBgSkip(@Nullable WebView bgWv) {
        if (bgWv == null) return false;
        try {
            Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
            String key = cls.getName() + "#beginBgBrowserCompositorWake";
            Method m = reflectedMethodCache.get(key);
            if (m == null) {
                m = cls.getMethod("beginBgBrowserCompositorWake", WebView.class);
                reflectedMethodCache.put(key, m);
            }
            return Boolean.TRUE.equals(m.invoke(null, bgWv));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void endHiddenBrowserForBgSkip(@Nullable WebView bgWv, long delayMs) {
        if (bgWv == null) return;
        try {
            Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
            String key = cls.getName() + "#scheduleEndBgBrowserCompositorWake";
            Method m = reflectedMethodCache.get(key);
            if (m == null) {
                m = cls.getMethod("scheduleEndBgBrowserCompositorWake", WebView.class, long.class);
                reflectedMethodCache.put(key, m);
            }
            m.invoke(null, bgWv, delayMs);
        } catch (Throwable ignored) {}
    }

    private static void dispatchBackgroundWebSkip(final WebView bgWv, final boolean isNext, final String hostTag,
                                                  final boolean isMediaHost, final boolean isDouyin, final boolean isTikTok,
                                                  final boolean isPrevNextGesture) {
        if (bgWv == null || !bgWv.isAttachedToWindow()) return;
        if ((hostTag != null && hostTag.contains("permata.local")) || isCockpitStandbyUrl(bgWv.getUrl())) return;

        // Guard against injecting JS Step-1 on top of an active fallback touch swipe
        if (isHardwareSwiping.get()) {
            Log.w("[CHECK] " + hostTag + "BG Skip [Busy]: Touch swipe in progress ��� dropping overlapping key.");
            return;
        }

        final String hostLower = (hostTag != null) ? hostTag.toLowerCase(java.util.Locale.US) : "";
        final boolean isFacebook = hostLower.contains("facebook") || hostLower.contains("fb.watch") || hostLower.contains("fb.com");
        long now = android.os.SystemClock.uptimeMillis();
        Long lastTime = scrollTimestamps.get(bgWv);
        if (lastTime == null) lastTime = 0L;
        long minGapMs = isPrevNextGesture ? 240L : (isFacebook ? 600L : (isTikTok ? 400L : 300L));
        if (now - lastTime < minGapMs) {
            Log.w("[CHECK] " + hostTag + "BG Skip [Anti-Spam]: Event dropped (< " + minGapMs + "ms).");
            return;
        }
        scrollTimestamps.put(bgWv, now);

        // TikTok Step-1 BTN skips succeed reliably while View.INVISIBLE; avoid toggling
        // INVISIBLE -> VISIBLE -> INVISIBLE on TikTok so Chromium's WebMediaPlayerImpl::OnHidden()
        // never detaches the video track & glitches audio ~1.1s into every clip.
        // Keep short compositor wake for Douyin/Reels (where KEY_ONLY/swipe needs a live compositor)
        // and reserve wakeHiddenBrowserForBgSkip() on TikTok strictly for NEED_TOUCH_SWIPE fallback.
        final boolean wokeCompositor;
        if (isTikTok) {
            prepareHiddenBrowserForBgSkip(bgWv);
            wokeCompositor = false;
        } else {
            wokeCompositor = wakeHiddenBrowserForBgSkip(bgWv);
            if (wokeCompositor) {
                endHiddenBrowserForBgSkip(bgWv, 1800L);
            }
        }

        if (!bgWv.getSettings().getJavaScriptEnabled()) {
            if (isMediaHost) {
                bgWv.postDelayed(() -> executeBackgroundTouchSwipe(bgWv, !isNext, hostTag, "BG No-JS Swipe", isTikTok), wokeCompositor ? 40L : 0L);
                if (wokeCompositor) endHiddenBrowserForBgSkip(bgWv, 850L);
            }
            return;
        }

        final int seq = bgSkipSeq.incrementAndGet();
        final String skipJs = "(function(){" +
                "var eng = window.__permataMediaEngineV65;" +
                "if (eng && typeof eng.skipBackground === 'function') return eng.skipBackground(" + isNext + ");" +
                "return 'NO_ENGINE';" +
                "})();";

        Runnable runStep1 = () -> {
            if (!bgWv.isAttachedToWindow() || seq != bgSkipSeq.get()) return;
            bgWv.evaluateJavascript(skipJs, result -> {
                if (!bgWv.isAttachedToWindow() || seq != bgSkipSeq.get()) return;
                String res = (result != null) ? result.replace("\"", "") : "";
                Log.i("[REACTION][" + MODULE_VER + "] " + hostTag + "BG Skip Step-1 -> " + res);

                if ("NO_ENGINE".equals(res) || res.startsWith("ERR:")) {
                    if (isMediaHost) {
                        boolean errWake = wokeCompositor || wakeHiddenBrowserForBgSkip(bgWv);
                        long errDelayMs = (!wokeCompositor && errWake) ? 40L : 0L;
                        bgWv.postDelayed(() -> executeBackgroundTouchSwipe(bgWv, !isNext, hostTag, "BG Fallback Swipe", isTikTok), errDelayMs);
                        if (errWake) endHiddenBrowserForBgSkip(bgWv, 850L);
                    } else {
                        String fallJs = "window.scrollBy({ top: " + (isNext ? 1 : -1) + " * (window.innerHeight * 0.85), behavior: 'smooth' });";
                        bgWv.evaluateJavascript(fallJs, null);
                    }
                    return;
                }

                // Step 2: Verify whether platform button / ArrowKey / Direct Snap actually advanced the clip.
                // Both Douyin and TikTok vertical feed transitions take ~350-420ms; wait long enough
                // so we never fire a redundant fallback swipe mid-animation (which triggers tap-to-pause).
                long verifyDelayMs = isDouyin ? 520L : ((isTikTok || isFacebook) ? 540L : 320L);
                scheduleBackgroundSkipVerify(bgWv, seq, isNext, hostTag, isMediaHost, isTikTok, verifyDelayMs, true, wokeCompositor);
            });
        };
        // Give Chromium ~35ms (2 VSyncs) to commit a compositor frame when waking from INVISIBLE/GONE
        if (wokeCompositor) {
            bgWv.postDelayed(runStep1, 35L);
        } else {
            runStep1.run();
        }
    }

    private static void scheduleBackgroundSkipVerify(final WebView bgWv, final int seq, final boolean isNext,
                                                     final String hostTag, final boolean isMediaHost,
                                                     final boolean isTikTok,
                                                     final long delayMs, final boolean allowJsRetry,
                                                     final boolean wokeCompositor) {
        bgWv.postDelayed(() -> {
            if (!bgWv.isAttachedToWindow() || seq != bgSkipSeq.get()) return;
            String verifyJs = "(function(){" +
                    "var eng = window.__permataMediaEngineV65;" +
                    "if (eng && typeof eng.verifyBgSkip === 'function') return eng.verifyBgSkip(" + isNext + ");" +
                    "return 'NEED_TOUCH_SWIPE';" +
                    "})();";
            bgWv.evaluateJavascript(verifyJs, vRes -> {
                if (!bgWv.isAttachedToWindow() || seq != bgSkipSeq.get()) return;
                String vr = (vRes != null) ? vRes.replace("\"", "") : "";
                Log.i("[REACTION][" + MODULE_VER + "] " + hostTag + "BG Skip Verify -> " + vr);
                if ("CHANGED".equals(vr)) {
                    if (wokeCompositor) endHiddenBrowserForBgSkip(bgWv, 550L);
                    return;
                }
                if (("NEED_WHEEL_RETRY".equals(vr) || "NEED_JS_RETRY".equals(vr)) && allowJsRetry) {
                    long retryDelayMs = isTikTok ? 360L : 460L;
                    if (wokeCompositor) endHiddenBrowserForBgSkip(bgWv, 1250L);
                    scheduleBackgroundSkipVerify(bgWv, seq, isNext, hostTag, isMediaHost, isTikTok, retryDelayMs, false, wokeCompositor);
                    return;
                }
                if ("NEED_TOUCH_SWIPE".equals(vr) && isMediaHost && bgWv.isAttachedToWindow()) {
                    boolean swipeWake = wokeCompositor || wakeHiddenBrowserForBgSkip(bgWv);
                    long preSwipeDelayMs = (!wokeCompositor && swipeWake) ? 40L : 0L;
                    bgWv.postDelayed(() -> {
                        if (!bgWv.isAttachedToWindow() || seq != bgSkipSeq.get()) return;
                        executeBackgroundTouchSwipe(bgWv, !isNext, hostTag, "BG Hidden-WebView Swipe", isTikTok);
                    }, preSwipeDelayMs);
                    bgWv.postDelayed(() -> {
                        if (bgWv.isAttachedToWindow() && seq == bgSkipSeq.get()) {
                            bgWv.evaluateJavascript(
                                    "if(window.__permataMediaEngineV65&&window.__permataMediaEngineV65.adoptAfterBgSkip){window.__permataMediaEngineV65.adoptAfterBgSkip();}",
                                    null);
                        }
                    }, 380 + preSwipeDelayMs);
                    bgWv.postDelayed(() -> {
                        if (bgWv.isAttachedToWindow() && seq == bgSkipSeq.get()) {
                            bgWv.evaluateJavascript(
                                    "if(window.__permataMediaEngineV65&&window.__permataMediaEngineV65.adoptAfterBgSkip){window.__permataMediaEngineV65.adoptAfterBgSkip();}",
                                    null);
                        }
                    }, 850 + preSwipeDelayMs);
                    if (swipeWake) endHiddenBrowserForBgSkip(bgWv, 850L + preSwipeDelayMs);
                } else if (wokeCompositor) {
                    endHiddenBrowserForBgSkip(bgWv, 900L);
                }
            });
        }, delayMs);
    }

    /**
     * Dispatches a synthetic vertical swipe directly into the hidden (View.INVISIBLE) browserWebView
     * without touching cockpitWebView or window decorView.
     */
    private static void executeBackgroundTouchSwipe(final WebView bgWv, boolean up, final String hostTag, final String contextLog, boolean isTikTok) {
        if (bgWv == null || !bgWv.isAttachedToWindow()) return;
        int w = bgWv.getWidth();
        int h = bgWv.getHeight();
        if (w <= 0 || h <= 0) {
            Log.w(hostTag + " " + contextLog + " skipped: WebView bounds collapsed (" + w + "x" + h + ")");
            return;
        }
        if (!isHardwareSwiping.compareAndSet(false, true)) {
            Log.w(hostTag + " BG Swipe already in progress. Dropping overlapping dispatch.");
            return;
        }

        final float actionX = w * 0.50f;
        final float centerY = h * 0.50f;
        final float span = h * (isTikTok ? 0.48f : 0.44f);
        final float yStart = up ? (centerY - span / 2f) : (centerY + span / 2f);
        final float yEnd = up ? (centerY + span / 2f) : (centerY - span / 2f);

        try {
            final long startTime = android.os.SystemClock.uptimeMillis();
            MotionEvent eventDown = null;
            try {
                eventDown = MotionEvent.obtain(startTime, startTime, MotionEvent.ACTION_DOWN, actionX, yStart, 0);
                eventDown.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                bgWv.dispatchTouchEvent(eventDown);
            } finally {
                if (eventDown != null) eventDown.recycle();
            }

            final int stepCount = 10;
            final long swipeDuration = up ? 110 : (isTikTok ? 105 : 100);
            for (int i = 1; i <= stepCount; i++) {
                final float linearT = (float) i / stepCount;
                // Accelerating release curve matches executeHardwareTouchSwipe so TikTok/IG cross 50% snap threshold
                final float easedT = linearT * (0.65f + 0.35f * linearT);
                final float currentY = yStart + (yEnd - yStart) * easedT;
                final long moveTime = startTime + (long) (swipeDuration * linearT);
                mainThreadHandler.postDelayed(() -> {
                    MotionEvent eventMove = null;
                    try {
                        if (bgWv.isAttachedToWindow()) {
                            eventMove = MotionEvent.obtain(startTime, moveTime, MotionEvent.ACTION_MOVE, actionX, currentY, 0);
                            eventMove.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                            bgWv.dispatchTouchEvent(eventMove);
                        }
                    } finally {
                        if (eventMove != null) eventMove.recycle();
                    }
                }, (long) (swipeDuration * linearT));
            }

            mainThreadHandler.postDelayed(() -> {
                MotionEvent eventUp = null;
                try {
                    long endTime = startTime + swipeDuration + 10;
                    int action = bgWv.isAttachedToWindow() ? MotionEvent.ACTION_UP : MotionEvent.ACTION_CANCEL;
                    eventUp = MotionEvent.obtain(startTime, endTime, action, actionX, yEnd, 0);
                    eventUp.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                    bgWv.dispatchTouchEvent(eventUp);
                    Log.i("[REACTION][" + MODULE_VER + "] " + hostTag + contextLog + " Concluded (" + w + "x" + h + ").");
                } finally {
                    if (eventUp != null) eventUp.recycle();
                    isHardwareSwiping.set(false);
                }
            }, swipeDuration + 10);
        } catch (Exception e) {
            Log.e(e, "[REACTION] " + hostTag + contextLog + " failed.");
            isHardwareSwiping.set(false);
        }
    }

    private static void performAction(Action action, MediaSessionCallback cb,
                                        @Nullable MainActivityDelegate activity, long timestamp) {
        worker = null;
        Log.i(sessionTag(activity) + "[INPUT] Mapped Key Action | action=" + action.name());
        action.getHandler().handle(cb, activity, timestamp);
    }

    private static final class Worker implements Runnable {
        private final MediaSessionCallback cb;
        private final java.lang.ref.WeakReference<MainActivityDelegate> activityRef;
        private final Key key;
        private final Action clickAction;
        private final Action dblClickAction;
        private final Action longClickAction;
        private final long time;
        private long longClickTime;
        private boolean up;

        Worker(MediaSessionCallback cb, @Nullable MainActivityDelegate activity, Key key,
                     Action clickAction, Action dblClickAction, Action longClickAction) {
            this.cb = cb;
            this.activityRef = new java.lang.ref.WeakReference<>(activity);
            this.key = key;
            this.clickAction = clickAction;
            this.dblClickAction = dblClickAction;
            this.longClickAction = longClickAction;
            time = longClickTime = uptimeMillis();
            sched(DBL_CLICK_INTERVAL);
        }

        @Override
        public void run() {
            if (worker != this) return;
            if (up) {
                handle(clickAction);
                return;
            }

            long now = uptimeMillis();
            long diff = now - longClickTime;

            if (diff < LONG_CLICK_INTERVAL) {
                sched(LONG_CLICK_INTERVAL - diff);
            } else if (diff > 15000) { 
                worker = null;
            } else {
                longClickTime = time;
                handle(longClickAction);
                worker = this;
                sched(LONG_CLICK_INTERVAL);
            }
        }

        boolean handle(KeyEvent e) {
            if (e.getKeyCode() != key.getCode()) return false;

            switch (e.getAction()) {
                case ACTION_DOWN -> {
                    if (!up) {
                        if ((longClickAction == clickAction) || (longClickAction == Action.NONE)) {
                            handle(clickAction);
                        }
                    }
                    return true;
                }
                case ACTION_UP -> {
                    long holdTime = uptimeMillis() - time;

                    if (holdTime <= DBL_CLICK_INTERVAL) {
                        if (up) {
                            handle(dblClickAction);
                        } else if (dblClickAction == clickAction) {
                            handle(clickAction);
                        } else {
                            up = true;
                        }
                    } else if (holdTime >= LONG_CLICK_INTERVAL) {
                        worker = null;
                    } else {
                        worker = null;
                        if (longClickTime == time) {
                            handle(clickAction);
                        }
                    }
                    return true;
                }
                case ACTION_MULTIPLE -> {
                    handle(dblClickAction);
                    return true;
                }
            }
            return false;
        }

        private void handle(Action action) {
            MainActivityDelegate activity = activityRef.get();
            performAction(action, cb, activity, time);
        }

        private void sched(long delay) {
            MainActivityDelegate activity = activityRef.get();
            var handler = (activity == null) ? cb.getHandler() : activity.getHandler();
            handler.postDelayed(this, delay);
        }
    }
}