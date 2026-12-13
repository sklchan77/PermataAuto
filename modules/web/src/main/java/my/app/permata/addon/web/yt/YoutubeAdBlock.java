package my.app.permata.addon.web.yt;
// [PERMATA_VER] YTAB-v3.1 | 2026-12-13 | Document-start YouTube player/feed ad stripper & active Shorts/pre-roll skipper

import android.net.Uri;
import android.webkit.WebResourceResponse;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Multi-layer YouTube Ad-Blocker & Active Ad-Skipper for Permata Auto:
 * 1) Document-Start Hook (before YouTube boots): strips adPlacements/playerAds/adSlots from
 *    ytInitialPlayerResponse, ytInitialData, fetch(), XHR, and JSON.parse without triggering
 *    YouTube anti-adblock walls.
 * 2) Safe Network Filter (YoutubeWebClient.shouldInterceptRequest): neutralizes dedicated ad
 *    hosts and /youtubei/v1/ad_break while preserving video streaming & watch history.
 * 3) Event-Driven Active Ad-Skipper + Cosmetic CSS (backup for SSAI / stitched ads): mutes
 *    instantly, clicks modern Skip buttons, safely end-seeks, fast-forwards unskippable ad slots
 *    at 16x, auto-skips Shorts ads, and restores normal audio/speed immediately when content resumes.
 */
final class YoutubeAdBlock {
	public static final String MODULE_VER = "YTAB-v3.1";
	private static final String[] BLOCKED_HOSTS = {
			"doubleclick.net",
			"googlesyndication.com",
			"googleadservices.com",
			"2mdn.net",
			"google-analytics.com",
			"googletagmanager.com",
			"googletagservices.com",
			"imasdk.googleapis.com"
	};

	private static final String[] BLOCKED_YT_PATH_PREFIXES = {
			"/pagead/",
			"/ptracking",
			"/api/stats/ads",
			"/api/stats/atr",
			"/get_midroll_info",
			"/pcs/activeview",
			"/youtubei/v1/ad_break"
	};

	private static final byte[] EMPTY_JSON_BYTES = "{}".getBytes(StandardCharsets.UTF_8);
	private static final byte[] EMPTY_BYTES = new byte[0];

	private YoutubeAdBlock() {
	}

	static boolean shouldBlockRequest(@Nullable Uri uri) {
		if (uri == null) return false;
		String host = uri.getHost();
		if (host == null || host.isEmpty()) return false;
		String h = host.toLowerCase(Locale.US);

		if (h.startsWith("adservice.google.")) return true;
		for (String blocked : BLOCKED_HOSTS) {
			if (h.equals(blocked) || h.endsWith("." + blocked)) return true;
		}

		if (h.equals("youtube.com") || h.endsWith(".youtube.com")
				|| h.equals("youtube-nocookie.com") || h.endsWith(".youtube-nocookie.com")) {
			String path = uri.getPath();
			if (path == null || path.isEmpty()) return false;
			for (String prefix : BLOCKED_YT_PATH_PREFIXES) {
				if (path.startsWith(prefix)) return true;
			}
		}
		return false;
	}

	@NonNull
	static WebResourceResponse emptyResponseFor(@NonNull Uri uri) {
		String path = uri.getPath();
		Map<String, String> headers = new HashMap<>(2);
		headers.put("Cache-Control", "no-store");
		if (path != null && (path.startsWith("/youtubei/v1/ad_break") || path.startsWith("/get_midroll_info"))) {
			return new WebResourceResponse(
					"application/json",
					"UTF-8",
					200,
					"OK",
					headers,
					new ByteArrayInputStream(EMPTY_JSON_BYTES));
		}
		return new WebResourceResponse(
				"text/plain",
				"UTF-8",
				204,
				"No Content",
				headers,
				new ByteArrayInputStream(EMPTY_BYTES));
	}

	@NonNull
	static String getDocumentStartScript(boolean initialEnabled) {
		return """
				(function() {
				  window.__permataAdSkipEnabled = %s;
				  if (window.__permataYtDocStartInstalled) return;
				  window.__permataYtDocStartInstalled = true;

				  var AD_RENDERER_KEYS = {
				    adSlotRenderer: 1,
				    promotedSparklesWebRenderer: 1,
				    promotedSparklesTextSearchRenderer: 1,
				    compactPromotedVideoRenderer: 1,
				    compactPromotedItemRenderer: 1,
				    inFeedAdLayoutRenderer: 1,
				    displayAdRenderer: 1,
				    bannerPromoRenderer: 1,
				    statementBannerRenderer: 1,
				    mealbarPromoRenderer: 1,
				    brandVideoShelfRenderer: 1,
				    brandVideoSingletonRenderer: 1,
				    adPlacementRenderer: 1,
				    playerLegacyDesktopWatchAdsRenderer: 1,
				    promotedVideoRenderer: 1,
				    searchPyvRenderer: 1,
				    reelAdRenderer: 1
				  };

				  var lastStrippedLogKey = '';
				  function logEarly(msg) {
				    if (typeof window.__permataYtLog === 'function') {
				      try { window.__permataYtLog(msg); } catch (e) {}
				    } else {
				      if (!window.__permataPendingLogs) window.__permataPendingLogs = [];
				      if (window.__permataPendingLogs.length < 25) window.__permataPendingLogs.push(msg);
				    }
				  }

				  function isAdItem(item) {
				    if (!item || typeof item !== 'object') return false;
				    for (var k in AD_RENDERER_KEYS) {
				      if (k in item) return true;
				    }
				    var ric = item.richItemRenderer && item.richItemRenderer.content;
				    if (ric && typeof ric === 'object') {
				      for (var k2 in AD_RENDERER_KEYS) {
				        if (k2 in ric) return true;
				      }
				    }
				    var isr = item.itemSectionRenderer;
				    if (isr && Array.isArray(isr.contents) && isr.contents.length === 1 && isAdItem(isr.contents[0])) {
				      return true;
				    }
				    return false;
				  }

				  function stripPlayerAds(obj, sourceTag) {
				    if (!obj || typeof obj !== 'object') return false;
				    var stripped = false;
				    if (Array.isArray(obj.adPlacements) && obj.adPlacements.length > 0) { obj.adPlacements = []; stripped = true; }
				    else if ('adPlacements' in obj) { obj.adPlacements = []; }
				    if (Array.isArray(obj.playerAds) && obj.playerAds.length > 0) { obj.playerAds = []; stripped = true; }
				    else if ('playerAds' in obj) { obj.playerAds = []; }
				    if (Array.isArray(obj.adSlots) && obj.adSlots.length > 0) { obj.adSlots = []; stripped = true; }
				    else if ('adSlots' in obj) { obj.adSlots = []; }
				    if (obj.adBreakHeartbeatParams) { delete obj.adBreakHeartbeatParams; stripped = true; }
				    if (obj.adBreakParams) { delete obj.adBreakParams; stripped = true; }
				    if (obj.adSafetyReason) { delete obj.adSafetyReason; stripped = true; }
				    if (obj.auxiliaryUi && obj.auxiliaryUi.messageRenderers
				        && obj.auxiliaryUi.messageRenderers.bkaEnforcementMessageViewModel) {
				      delete obj.auxiliaryUi.messageRenderers.bkaEnforcementMessageViewModel;
				    }
				    if (stripped) {
				      var vid = (obj.videoDetails && obj.videoDetails.videoId) || '';
				      var logKey = vid + '|' + (sourceTag || 'player');
				      if (logKey !== lastStrippedLogKey) {
				        lastStrippedLogKey = logKey;
				        logEarly('[YT][ADBLOCK][__YTAB_VER__] Stripped player ad payload before playback (src='
				            + (sourceTag || 'player') + (vid ? ', vid=' + vid : '') + ')');
				      }
				    }
				    return stripped;
				  }

				  function deepStripPlayerAds(obj, depth, sourceTag) {
				    if (!obj || typeof obj !== 'object' || depth > 4) return false;
				    var any = false;
				    if (Array.isArray(obj)) {
				      var maxLen = Math.min(obj.length, 16);
				      for (var i = 0; i < maxLen; i++) {
				        if (obj[i] && typeof obj[i] === 'object') {
				          if (deepStripPlayerAds(obj[i], depth + 1, sourceTag)) any = true;
				        }
				      }
				      return any;
				    }
				    if (stripPlayerAds(obj, sourceTag)) any = true;
				    if (obj.playerResponse && typeof obj.playerResponse === 'object') {
				      if (deepStripPlayerAds(obj.playerResponse, depth + 1, sourceTag)) any = true;
				    }
				    if (obj.response && typeof obj.response === 'object') {
				      if (deepStripPlayerAds(obj.response, depth + 1, sourceTag)) any = true;
				    }
				    if (obj.data && typeof obj.data === 'object') {
				      if (deepStripPlayerAds(obj.data, depth + 1, sourceTag)) any = true;
				    }
				    return any;
				  }

				  function pruneFeedAds(obj, depth) {
				    if (!obj || typeof obj !== 'object' || depth > 14) return obj;
				    if (Array.isArray(obj)) {
				      for (var i = obj.length - 1; i >= 0; i--) {
				        var el = obj[i];
				        if (isAdItem(el)) {
				          obj.splice(i, 1);
				        } else if (el && typeof el === 'object') {
				          pruneFeedAds(el, depth + 1);
				        }
				      }
				      return obj;
				    }
				    if ('adPlacements' in obj || 'playerAds' in obj || 'adSlots' in obj || 'playerResponse' in obj) {
				      deepStripPlayerAds(obj, 0, 'feed');
				    }
				    var keys = Object.keys(obj);
				    for (var j = 0; j < keys.length; j++) {
				      var key = keys[j];
				      if (key in AD_RENDERER_KEYS) {
				        delete obj[key];
				        continue;
				      }
				      var val = obj[key];
				      if (val && typeof val === 'object') {
				        pruneFeedAds(val, depth + 1);
				      }
				    }
				    return obj;
				  }

				  function hookGlobalProp(propName, isFeed) {
				    try {
				      var currentVal = window[propName];
				      if (currentVal && window.__permataAdSkipEnabled !== false) {
				        isFeed ? pruneFeedAds(currentVal, 0) : deepStripPlayerAds(currentVal, 0, propName);
				      }
				      Object.defineProperty(window, propName, {
				        configurable: true,
				        enumerable: true,
				        get: function() { return currentVal; },
				        set: function(v) {
				          if (v && typeof v === 'object' && window.__permataAdSkipEnabled !== false) {
				            try { isFeed ? pruneFeedAds(v, 0) : deepStripPlayerAds(v, 0, propName); } catch (e) {}
				          }
				          currentVal = v;
				        }
				      });
				    } catch (e) {}
				  }

				  hookGlobalProp('ytInitialPlayerResponse', false);
				  hookGlobalProp('ytInitialData', true);

				  try {
				    var origParse = JSON.parse;
				    JSON.parse = function(text, reviver) {
				      var res = origParse.apply(this, arguments);
				      if (window.__permataAdSkipEnabled !== false && res && typeof res === 'object'
				          && typeof text === 'string' && text.length > 64
				          && (text.indexOf('adPlacements') !== -1 || text.indexOf('playerAds') !== -1
				              || text.indexOf('adSlots') !== -1 || text.indexOf('adBreakParams') !== -1
				              || text.indexOf('adBreakHeartbeatParams') !== -1)) {
				        try { deepStripPlayerAds(res, 0, 'json_parse'); } catch (e) {}
				      }
				      return res;
				    };
				  } catch (e) {}

				  try {
				    if (typeof Response !== 'undefined' && Response.prototype && typeof Response.prototype.json === 'function') {
				      var origRespJson = Response.prototype.json;
				      Response.prototype.json = function() {
				        return origRespJson.apply(this, arguments).then(function(data) {
				          if (window.__permataAdSkipEnabled !== false && data && typeof data === 'object') {
				            try { deepStripPlayerAds(data, 0, 'resp_json'); } catch (e) {}
				          }
				          return data;
				        });
				      };
				    }
				  } catch (e) {}

				  function isPlayerUrl(url) {
				    return !!(url && (url.indexOf('/youtubei/v1/player') !== -1
				        || url.indexOf('/youtubei/v1/reel/reel_item_watch') !== -1
				        || (url.indexOf('/watch') !== -1 && url.indexOf('pbj=') !== -1)));
				  }

				  try {
				    var origFetch = window.fetch;
				    if (typeof origFetch === 'function') {
				      window.fetch = function(input, init) {
				        if (window.__permataAdSkipEnabled === false) {
				          return origFetch.apply(this, arguments);
				        }
				        var url = '';
				        try {
				          url = (typeof input === 'string') ? input : ((input && input.url) ? String(input.url) : '');
				        } catch (e) {}

				        if (url && (url.indexOf('/youtubei/v1/ad_break') !== -1 || url.indexOf('/get_midroll_info') !== -1)) {
				          return Promise.resolve(new Response('{}', {
				            status: 200,
				            statusText: 'OK',
				            headers: { 'Content-Type': 'application/json' }
				          }));
				        }

				        var isPlayer = isPlayerUrl(url);
				        var isFeed = !isPlayer && url && (url.indexOf('/youtubei/v1/next') !== -1
				            || url.indexOf('/youtubei/v1/browse') !== -1
				            || url.indexOf('/youtubei/v1/search') !== -1
				            || url.indexOf('/watch') !== -1);

				        if (!isPlayer && !isFeed) {
				          return origFetch.apply(this, arguments);
				        }

				        return origFetch.apply(this, arguments).then(function(res) {
				          try {
				            if (!res || !res.ok) return res;
				            var ct = (res.headers && res.headers.get('content-type')) || '';
				            if (ct.indexOf('json') === -1) return res;
				            var cloned = res.clone();
				            return cloned.json().then(function(data) {
				              if (isPlayer) deepStripPlayerAds(data, 0, 'fetch');
				              else pruneFeedAds(data, 0);
				              var hdrs = new Headers(res.headers);
				              hdrs.delete('content-length');
				              hdrs.delete('content-encoding');
				              return new Response(JSON.stringify(data), {
				                status: res.status,
				                statusText: res.statusText,
				                headers: hdrs
				              });
				            }).catch(function() { return res; });
				          } catch (e) {
				            return res;
				          }
				        });
				      };
				    }
				  } catch (e) {}

				  try {
				    var origOpen = XMLHttpRequest.prototype.open;
				    var origSend = XMLHttpRequest.prototype.send;
				    XMLHttpRequest.prototype.open = function(method, url) {
				      this.__permataUrl = (typeof url === 'string') ? url : '';
				      return origOpen.apply(this, arguments);
				    };
				    XMLHttpRequest.prototype.send = function() {
				      var u = this.__permataUrl || '';
				      if (window.__permataAdSkipEnabled !== false && isPlayerUrl(u)) {
				        var xhr = this;
				        xhr.addEventListener('readystatechange', function() {
				          if (xhr.readyState === 4 && xhr.status === 200) {
				            try {
				              var rt = xhr.responseType || '';
				              if (rt === '' || rt === 'text') {
				                var txt = xhr.responseText;
				                if (txt && (txt.indexOf('adPlacements') !== -1 || txt.indexOf('playerAds') !== -1
				                    || txt.indexOf('adSlots') !== -1 || txt.indexOf('adBreakParams') !== -1)) {
				                  var parsed = JSON.parse(txt);
				                  deepStripPlayerAds(parsed, 0, 'xhr');
				                  var clean = JSON.stringify(parsed);
				                  Object.defineProperty(xhr, 'responseText', { configurable: true, get: function() { return clean; } });
				                  Object.defineProperty(xhr, 'response', { configurable: true, get: function() { return clean; } });
				                }
				              } else if (rt === 'json' && xhr.response && typeof xhr.response === 'object') {
				                deepStripPlayerAds(xhr.response, 0, 'xhr_json');
				              }
				            } catch (e) {}
				          }
				        });
				      }
				      return origSend.apply(this, arguments);
				    };
				  } catch (e) {}
				})();
				""".formatted(initialEnabled ? "true" : "false").replace("__YTAB_VER__", MODULE_VER);
	}

	@NonNull
	static String getActiveSkipperScript(boolean enabled) {
		return """
				(function() {
				  window.__permataAdSkipEnabled = %s;

				  var CSS_ID = 'permata-yt-adblock-css';
				  var AD_CSS =
				      'ytm-promoted-sparkles-web-renderer,' +
				      'ytm-promoted-sparkles-text-search-renderer,' +
				      'ytm-companion-ad-renderer,' +
				      'ytm-ad-slot-renderer,' +
				      'ad-slot-renderer,' +
				      'ytm-in-feed-ad-layout-renderer,' +
				      'ytm-compact-promoted-video-renderer,' +
				      'ytm-statement-banner-renderer,' +
				      'ytm-mealbar-promo-renderer,' +
				      'ytm-brand-video-shelf-renderer,' +
				      'ytm-brand-video-singleton-renderer,' +
				      'ytm-enforcement-message-view-model,' +
				      'ytd-ad-slot-renderer,' +
				      'ytd-promoted-sparkles-web-renderer,' +
				      'ytd-companion-slot-renderer,' +
				      'ytd-in-feed-ad-layout-renderer,' +
				      'ytd-enforcement-message-view-model,' +
				      '.ytp-ad-overlay-container,' +
				      '.ytp-ad-text-overlay,' +
				      '.ytp-ad-message-container,' +
				      '.ytp-ad-action-interstitial,' +
				      '.video-ads .ytp-ad-overlay-slot,' +
				      'ytm-reel-player-overlay-renderer[is-ad] {' +
				      '  display: none !important;' +
				      '  visibility: hidden !important;' +
				      '  opacity: 0 !important;' +
				      '  pointer-events: none !important;' +
				      '}';

				  function applyCosmeticCss(on) {
				    try {
				      var existing = document.getElementById(CSS_ID);
				      if (on) {
				        if (!existing) {
				          var st = document.createElement('style');
				          st.id = CSS_ID;
				          st.textContent = AD_CSS;
				          (document.head || document.documentElement).appendChild(st);
				        }
				      } else if (existing && existing.parentNode) {
				        existing.parentNode.removeChild(existing);
				      }
				    } catch (e) {}
				  }

				  if (window.PermataAdSkip) {
				    window.PermataAdSkip.setEnabled(window.__permataAdSkipEnabled);
				    return;
				  }

				  var enabled = !!window.__permataAdSkipEnabled;
				  var inAd = false;
				  var savedMuted = false;
				  var savedRate = 1.0;
				  var adRetryTimer = null;
				  var adStartMs = 0;
				  var lastSkipMethod = '';
				  var lastAdDur = 0;
				  var lastShortsSkipMs = 0;
				  var observedPlayer = null;
				  var playerClassObserver = null;

				  function log(msg) {
				    if (typeof window.__permataYtLog === 'function') {
				      try { window.__permataYtLog(msg); } catch (e) {}
				    }
				  }

				  function getPlayer() {
				    return document.getElementById('movie_player') || document.querySelector('.html5-video-player');
				  }

				  function getVideo() {
				    var p = getPlayer();
				    return (p && p.querySelector('video')) || document.querySelector('video');
				  }

				  function isVisible(el) {
				    if (!el) return false;
				    var r = el.getBoundingClientRect();
				    return r.width > 0 && r.height > 0;
				  }

				  function isAdActiveFast() {
				    if (inAd) return true;
				    var p = getPlayer();
				    return !!(p && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting')));
				  }

				  function isAdActive() {
				    var p = getPlayer();
				    if (p && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting'))) {
				      return true;
				    }
				    var adEl = document.querySelector(
				        '.ytp-ad-player-overlay, .ytp-ad-player-overlay-layout, .ytp-ad-simple-ad-badge, .ytp-ad-preview-container, .ytp-ad-duration-remaining');
				    return !!(adEl && isVisible(adEl));
				  }

				  function clickSkipButton() {
				    var selectors = [
				      'button.ytp-skip-ad-button',
				      '.ytp-skip-ad-button',
				      '.ytp-skip-ad-button__text',
				      'button.ytp-ad-skip-button-modern',
				      '.ytp-ad-skip-button-modern',
				      'button.ytp-ad-skip-button',
				      '.ytp-ad-skip-button',
				      '.ytp-ad-skip-button-slot button',
				      '.video-ads button[class*="skip"]',
				      '[id^="skip-button"] button',
				      '.videoAdUiSkipButton',
				      'button[aria-label="Skip Ad"]',
				      'button[aria-label="Skip Ads"]',
				      'button[aria-label="Skip"]'
				    ];
				    for (var i = 0; i < selectors.length; i++) {
				      var btn = document.querySelector(selectors[i]);
				      if (btn && !btn.disabled && isVisible(btn)) {
				        try { btn.click(); } catch (e) {}
				        try {
				          btn.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
				        } catch (e) {}
				        return true;
				      }
				    }
				    return false;
				  }

				  function dismissPromoDialogs() {
				    var btns = document.querySelectorAll(
				        'ytm-mealbar-promo-renderer button, tp-yt-paper-dialog button, ytm-enforcement-message-view-model button');
				    for (var i = 0; i < btns.length; i++) {
				      var b = btns[i];
				      var txt = (b.textContent || '').trim().toLowerCase();
				      if (txt === 'no thanks' || txt === 'dismiss' || txt === 'skip trial' || txt === 'not now') {
				        try { b.click(); } catch (e) {}
				      }
				    }
				  }

				  function checkShortsAd() {
				    if (!/^\\/shorts\\//.test(location.pathname)) return false;
				    var now = Date.now();
				    if (now - lastShortsSkipMs < 1500) return false;
				    var adBadge = document.querySelector(
				        'ytm-reel-player-overlay-renderer[is-ad], ytm-ad-badge-view-model, ad-badge-view-model, .ytp-ad-badge');
				    if (!adBadge || !isVisible(adBadge)) return false;
				    lastShortsSkipMs = now;
				    var nextBtn = document.querySelector('#navigation-button-down button, button[aria-label*="Next"]');
				    if (nextBtn && !nextBtn.disabled) {
				      nextBtn.click();
				    } else {
				      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', keyCode: 40, which: 40, bubbles: true }));
				    }
				    log('[YT][ADBLOCK][__YTAB_VER__] Auto-skipped Shorts ad');
				    return true;
				  }

				  function stopAdRetry() {
				    if (adRetryTimer) {
				      clearTimeout(adRetryTimer);
				      adRetryTimer = null;
				    }
				  }

				  function restoreAfterAd() {
				    stopAdRetry();
				    if (!inAd) return;
				    inAd = false;
				    var v = getVideo();
				    if (v) {
				      try {
				        if (v.playbackRate > 4 || v.playbackRate !== savedRate) {
				          v.playbackRate = savedRate;
				        }
				        if (v.muted && !savedMuted) {
				          v.muted = false;
				        }
				        if (v.paused && !v.ended && !document.hidden) {
				          var pr = v.play();
				          if (pr && pr.catch) pr.catch(function() {});
				        }
				      } catch (e) {}
				    }
				    var elapsedMs = adStartMs ? (Date.now() - adStartMs) : 0;
				    log('[YT][ADBLOCK][__YTAB_VER__] Ad cleared (method=' + (lastSkipMethod || 'ended')
				        + ', adDur=' + (lastAdDur ? lastAdDur.toFixed(1) + 's' : 'n/a')
				        + ', elapsed=' + elapsedMs + 'ms)');
				    adStartMs = 0;
				    lastSkipMethod = '';
				    lastAdDur = 0;
				  }

				  function handleAdTick() {
				    stopAdRetry();
				    if (!enabled || document.hidden) {
				      if (inAd) restoreAfterAd();
				      return;
				    }

				    dismissPromoDialogs();
				    if (checkShortsAd()) return;

				    if (!isAdActive()) {
				      if (inAd) restoreAfterAd();
				      return;
				    }

				    var v = getVideo();
				    if (!inAd) {
				      inAd = true;
				      adStartMs = Date.now();
				      savedMuted = !!(v && v.muted);
				      savedRate = (v && Number.isFinite(v.playbackRate) && v.playbackRate > 0 && v.playbackRate <= 4)
				          ? v.playbackRate : 1.0;
				    }

				    if (v) {
				      try {
				        if (!v.muted) v.muted = true;
				        if (Number.isFinite(v.duration) && v.duration > 0) {
				          lastAdDur = v.duration;
				        }
				      } catch (e) {}
				    }

				    if (clickSkipButton()) {
				      lastSkipMethod = 'skip_btn';
				    }

				    if (v && Number.isFinite(v.duration) && v.duration > 0.1 && v.duration < 3600) {
				      if (v.currentTime < v.duration - 0.12) {
				        var targetEnd = Math.max(0, v.duration - 0.04);
				        try {
				          var mp = getPlayer();
				          if (mp && typeof mp.seekTo === 'function') mp.seekTo(targetEnd, true);
				        } catch (e) {}
				        try {
				          v.currentTime = targetEnd;
				          if (!lastSkipMethod) lastSkipMethod = 'end_seek';
				        } catch (e) {}
				      }
				      try {
				        if (v.playbackRate < 16) {
				          v.playbackRate = 16;
				          if (!lastSkipMethod) lastSkipMethod = 'fast_16x';
				        }
				        if (v.paused && !v.ended) {
				          var p = v.play();
				          if (p && p.catch) p.catch(function() {});
				        }
				      } catch (e) {}
				    }

				    adRetryTimer = setTimeout(handleAdTick, 80);
				  }

				  function bindPlayerObserver() {
				    var p = getPlayer();
				    if (p && p !== observedPlayer) {
				      if (playerClassObserver) {
				        try { playerClassObserver.disconnect(); } catch (e) {}
				      }
				      observedPlayer = p;
				      playerClassObserver = new MutationObserver(function() {
				        if (enabled) handleAdTick();
				      });
				      try {
				        playerClassObserver.observe(p, { attributes: true, attributeFilter: ['class'] });
				      } catch (e) {}
				    }
				    var v = getVideo();
				    if (v && !v.__permataAdBound) {
				      v.__permataAdBound = true;
				      var onEvt = function() { if (enabled) handleAdTick(); };
				      v.addEventListener('play', onEvt);
				      v.addEventListener('playing', onEvt);
				      v.addEventListener('loadedmetadata', onEvt);
				      v.addEventListener('durationchange', onEvt);
				      v.addEventListener('timeupdate', function() {
				        if (enabled && isAdActiveFast()) handleAdTick();
				      });
				    }
				  }

				  document.addEventListener('yt-navigate-finish', function() {
				    if (!enabled) return;
				    bindPlayerObserver();
				    handleAdTick();
				  });
				  document.addEventListener('visibilitychange', function() {
				    if (document.hidden) stopAdRetry();
				    else if (enabled) { bindPlayerObserver(); handleAdTick(); }
				  });

				  applyCosmeticCss(enabled);
				  bindPlayerObserver();
				  if (enabled) handleAdTick();

				  window.PermataAdSkip = {
				    setEnabled: function(on) {
				      enabled = !!on;
				      window.__permataAdSkipEnabled = enabled;
				      applyCosmeticCss(enabled);
				      if (!enabled) {
				        restoreAfterAd();
				      } else {
				        bindPlayerObserver();
				        handleAdTick();
				      }
				    },
				    checkNow: function() {
				      bindPlayerObserver();
				      if (enabled) handleAdTick();
				    },
				    isAdActive: isAdActiveFast,
				    isAdActiveFull: isAdActive
				  };
				})();
				""".formatted(enabled ? "true" : "false").replace("__YTAB_VER__", MODULE_VER);
	}
}
