// [PERMATA_VER] YTSB-JS-v2.1 | 2026-12-13 | YouTube SponsorBlock in-page segment skipper & bar overlay
(function() {
  var MODULE_VER = 'YTSB-JS-v2.1';
  if (window.PermataSponsorBlock) return;

  var CATEGORY_META = {
    sponsor:        { label: 'Sponsor',      color: '#00d400' },
    selfpromo:      { label: 'Self-Promo',   color: '#ffff00' },
    interaction:    { label: 'Reminder',     color: '#cc00ff' },
    intro:          { label: 'Intro',        color: '#00ffff' },
    outro:          { label: 'Outro',        color: '#0202ed' },
    preview:        { label: 'Preview',      color: '#008fd6' },
    hook:           { label: 'Hook',         color: '#395699' },
    music_offtopic: { label: 'Non-Music',    color: '#ff9900' },
    filler:         { label: 'Filler',       color: '#7300ff' }
  };

  var cfg = {
    enabled: false,
    categories: [],
    actionTypes: ['skip', 'mute']
  };

  var currentVideoId = '';
  var currentSegments = [];
  var fetchingVideoId = '';
  var fetchToken = 0;
  var fetchResetTimer = null;
  var lastConfigLog = '';
  var checkedLogged = Object.create(null);
  var segmentCache = Object.create(null);

  var boundaryTimer = null;
  var armedTargetTime = Infinity;
  var armedVideoId = '';
  var toastTimer = null;
  var skippedKeys = Object.create(null);
  var undoneKeys = Object.create(null);
  var sbMuted = false;
  var sbMutedEnd = 0;
  var boundVideo = null;
  var lastHref = location.href;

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

  function isAdPlaying() {
    if (window.PermataAdSkip && typeof window.PermataAdSkip.isAdActive === 'function') {
      if (window.PermataAdSkip.isAdActive()) return true;
    }
    var p = getPlayer();
    return !!(p && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting')));
  }

  function extractVideoId(urlStr) {
    var raw = urlStr || location.href;
    try {
      var u = new URL(raw, location.origin);
      var p = u.pathname || '';
      if (p === '/watch') {
        var v = u.searchParams.get('v');
        if (v && /^[A-Za-z0-9_-]{6,20}$/.test(v)) return v;
      }
      var m = p.match(/^\/(?:shorts|live|embed)\/([A-Za-z0-9_-]{6,20})/);
      if (m && m[1]) return m[1];
    } catch (e) {}

    try {
      var mp = getPlayer();
      var d = mp && mp.getVideoData && mp.getVideoData();
      if (d && d.video_id && /^[A-Za-z0-9_-]{6,20}$/.test(d.video_id)) {
        return d.video_id;
      }
    } catch (e) {}
    return '';
  }

  function formatDuration(sec) {
    var s = Math.max(1, Math.round(sec));
    var m = Math.floor(s / 60);
    var r = s % 60;
    return m > 0 ? (m + ':' + (r < 10 ? '0' : '') + r) : (r + 's');
  }

  function clearBoundaryTimer() {
    if (boundaryTimer) {
      clearTimeout(boundaryTimer);
      boundaryTimer = null;
    }
    armedTargetTime = Infinity;
    armedVideoId = '';
  }

  function restoreSbMute(v) {
    if (!sbMuted) return;
    sbMuted = false;
    sbMutedEnd = 0;
    if (v && !isAdPlaying()) {
      try { v.muted = false; } catch (e) {}
    }
  }

  function seekToTime(v, sec) {
    var p = getPlayer();
    try {
      if (p && typeof p.seekTo === 'function') {
        p.seekTo(sec, true);
        return;
      }
    } catch (e) {}
    try {
      v.currentTime = sec;
    } catch (e) {}
  }

  function hideToast() {
    if (toastTimer) {
      clearTimeout(toastTimer);
      toastTimer = null;
    }
    var el = document.getElementById('permata-sb-toast');
    if (el && el.parentNode) el.parentNode.removeChild(el);
  }

  function showSkipToast(seg, fromSec, toSec) {
    try {
      hideToast();
      var meta = CATEGORY_META[seg.category] || { label: seg.category || 'Segment', color: '#00d400' };
      var saved = Math.max(0.5, toSec - fromSec);

      var box = document.createElement('div');
      box.id = 'permata-sb-toast';
      box.style.cssText =
          'position:fixed;right:18px;bottom:78px;z-index:2147483647;' +
          'display:flex;align-items:center;gap:10px;' +
          'padding:9px 14px;border-radius:999px;' +
          'background:rgba(14,18,28,0.88);color:#f4f7fc;' +
          'border:1px solid rgba(255,255,255,0.16);' +
          'box-shadow:0 6px 20px rgba(0,0,0,0.45);' +
          'font-family:Roboto,Arial,sans-serif;font-size:13px;font-weight:500;' +
          'backdrop-filter:blur(8px);pointer-events:auto;';

      var dot = document.createElement('span');
      dot.style.cssText = 'width:8px;height:8px;border-radius:50%;flex:0 0 auto;background:' + meta.color + ';';

      var txt = document.createElement('span');
      txt.textContent = 'Skipped ' + meta.label + ' (' + formatDuration(saved) + ')';

      var undoBtn = document.createElement('button');
      undoBtn.type = 'button';
      undoBtn.textContent = 'Undo';
      undoBtn.style.cssText =
          'margin-left:4px;padding:4px 10px;border-radius:999px;border:none;' +
          'background:rgba(255,255,255,0.18);color:#ffffff;font-size:12px;font-weight:600;' +
          'cursor:pointer;pointer-events:auto;';
      undoBtn.addEventListener('click', function(ev) {
        ev.stopPropagation();
        ev.preventDefault();
        undoneKeys[seg.key] = Date.now();
        var v = getVideo();
        if (v) seekToTime(v, Math.max(0, fromSec));
        hideToast();
        log('[YT][SB] Undo skip -> restored ' + fromSec.toFixed(1) + 's');
      });

      box.appendChild(dot);
      box.appendChild(txt);
      box.appendChild(undoBtn);
      (document.fullscreenElement || document.body || document.documentElement).appendChild(box);
      toastTimer = setTimeout(hideToast, 4200);
    } catch (e) {}
  }

  function renderProgressMarkers() {
    try {
      var old = document.getElementById('permata-sb-markers');
      if (old && old.parentNode) old.parentNode.removeChild(old);
      if (!cfg.enabled || !currentSegments.length) return;

      var v = getVideo();
      if (!v || !Number.isFinite(v.duration) || v.duration <= 0) return;

      var bar = document.querySelector('.ytp-progress-list, .progress-bar-line, .ytProgressBarLineProgressBarLine');
      if (!bar) return;

      var wrap = document.createElement('div');
      wrap.id = 'permata-sb-markers';
      wrap.style.cssText =
          'position:absolute;inset:0;width:100%;height:100%;pointer-events:none;z-index:35;overflow:hidden;';

      var dur = v.duration;
      for (var i = 0; i < currentSegments.length; i++) {
        var s = currentSegments[i];
        var leftPct = Math.max(0, Math.min(100, (s.start / dur) * 100));
        var widthPct = Math.max(0.4, Math.min(100 - leftPct, ((s.end - s.start) / dur) * 100));
        var meta = CATEGORY_META[s.category] || { color: '#00d400' };
        var segEl = document.createElement('div');
        segEl.style.cssText =
            'position:absolute;top:0;bottom:0;left:' + leftPct.toFixed(3) + '%;' +
            'width:' + widthPct.toFixed(3) + '%;background:' + meta.color + ';opacity:0.85;';
        wrap.appendChild(segEl);
      }
      if (getComputedStyle(bar).position === 'static') {
        bar.style.position = 'relative';
      }
      bar.appendChild(wrap);
    } catch (e) {}
  }

  function normalizeSegments(rawList) {
    if (!Array.isArray(rawList) || !rawList.length) return [];
    var allowedCats = Object.create(null);
    for (var c = 0; c < cfg.categories.length; c++) allowedCats[cfg.categories[c]] = 1;

    var skips = [];
    var mutes = [];
    for (var i = 0; i < rawList.length; i++) {
      var item = rawList[i];
      if (!item || !Array.isArray(item.segment) || item.segment.length < 2) continue;
      var cat = String(item.category || '');
      if (cfg.categories.length > 0 && !allowedCats[cat]) continue;
      var action = String(item.actionType || 'skip');
      if (action !== 'skip' && action !== 'mute') continue;
      var start = Number(item.segment[0]);
      var end = Number(item.segment[1]);
      if (!Number.isFinite(start) || !Number.isFinite(end) || end - start < 0.35) continue;
      var segObj = {
        start: Math.max(0, start),
        end: end,
        category: cat,
        actionType: action,
        key: String(item.UUID || (cat + ':' + start.toFixed(2) + '-' + end.toFixed(2)))
      };
      if (action === 'mute') mutes.push(segObj);
      else skips.push(segObj);
    }

    skips.sort(function(a, b) { return a.start - b.start; });
    var merged = [];
    for (var j = 0; j < skips.length; j++) {
      var cur = skips[j];
      if (!merged.length) {
        merged.push(cur);
      } else {
        var prev = merged[merged.length - 1];
        if (cur.start <= prev.end + 0.25) {
          if (cur.end > prev.end) prev.end = cur.end;
        } else {
          merged.push(cur);
        }
      }
    }
    return merged.concat(mutes).sort(function(a, b) { return a.start - b.start; });
  }

  function checkAndSchedule() {
    clearBoundaryTimer();
    if (!cfg.enabled || !currentSegments.length) return;
    var v = getVideo();
    if (!v || isAdPlaying()) return;

    var t = v.currentTime;
    if (!Number.isFinite(t)) return;

    if (sbMuted && (t >= sbMutedEnd - 0.05 || t < 0)) {
      restoreSbMute(v);
    }

    var now = Date.now();
    var nextStart = Infinity;

    for (var i = 0; i < currentSegments.length; i++) {
      var seg = currentSegments[i];
      if (undoneKeys[seg.key]) continue;

      if (seg.actionType === 'mute') {
        if (t >= seg.start && t < seg.end - 0.1) {
          if (!v.muted) {
            try { v.muted = true; } catch (e) {}
            sbMuted = true;
            sbMutedEnd = seg.end;
            log('[YT][SB] Muted ' + seg.category + ' (' + seg.start.toFixed(1) + 's -> ' + seg.end.toFixed(1) + 's) on ' + currentVideoId);
          }
          if (seg.end < nextStart) nextStart = seg.end;
        } else if (seg.start > t && seg.start < nextStart) {
          nextStart = seg.start;
        }
        continue;
      }

      if (t >= seg.start - 0.08 && t < seg.end - 0.25) {
        var lastSkip = skippedKeys[seg.key] || 0;
        if (now - lastSkip < 8000) continue;

        skippedKeys[seg.key] = now;
        var targetEnd = seg.end;
        if (Number.isFinite(v.duration) && v.duration > 1 && targetEnd >= v.duration - 0.45) {
          targetEnd = Math.max(0, v.duration - 0.12);
        }
        seekToTime(v, targetEnd);
        showSkipToast(seg, t, targetEnd);
        log('[YT][SB][' + MODULE_VER + '] Skipped ' + seg.category + ' (' + seg.start.toFixed(1) + 's -> ' + targetEnd.toFixed(1) + 's) on ' + currentVideoId);
        // Re-check soon in case another segment immediately follows
        if (!v.paused && !v.ended) {
          boundaryTimer = setTimeout(checkAndSchedule, 180);
        }
        return;
      }

      if (seg.start > t && seg.start < nextStart) {
        nextStart = seg.start;
      }
    }

    if (!v.paused && !v.ended && !document.hidden && Number.isFinite(nextStart)) {
      var rate = (Number.isFinite(v.playbackRate) && v.playbackRate > 0.1) ? v.playbackRate : 1.0;
      var delayMs = Math.max(25, Math.min(15000, Math.floor(((nextStart - t) / rate) * 1000) - 20));
      armedTargetTime = nextStart;
      armedVideoId = currentVideoId;
      boundaryTimer = setTimeout(checkAndSchedule, delayMs);
    }
  }

  function onTimeUpdateFast() {
    if (!cfg.enabled || !currentSegments.length || document.hidden) return;
    if (boundaryTimer && !sbMuted && armedVideoId === currentVideoId) {
      var v = boundVideo || getVideo();
      if (v && Number.isFinite(v.currentTime) && v.currentTime < armedTargetTime - 1.2) {
        return;
      }
    }
    checkAndSchedule();
  }

  function applyFetchedSegments(videoId, raw) {
    if (fetchResetTimer) {
      clearTimeout(fetchResetTimer);
      fetchResetTimer = null;
    }
    var cacheKey = videoId + '|' + cfg.categories.join(',');
    var norm = normalizeSegments(raw);
    segmentCache[cacheKey] = norm;
    if (fetchingVideoId === cacheKey) fetchingVideoId = '';
    if (videoId !== currentVideoId) return;
    currentSegments = norm;
    renderProgressMarkers();
    if (norm.length > 0) {
      log('[YT][SB] Armed ' + norm.length + ' segment(s) for ' + videoId);
      checkAndSchedule();
    } else if (!checkedLogged[cacheKey]) {
      checkedLogged[cacheKey] = 1;
      log('[YT][SB] Checked ' + videoId + ' (0 segments)');
    }
  }

  function fetchSegmentsForVideo(videoId) {
    if (!cfg.enabled || !videoId || !cfg.categories.length) {
      currentSegments = [];
      clearBoundaryTimer();
      renderProgressMarkers();
      return;
    }

    var cacheKey = videoId + '|' + cfg.categories.join(',');
    if (segmentCache[cacheKey]) {
      currentSegments = segmentCache[cacheKey];
      renderProgressMarkers();
      checkAndSchedule();
      return;
    }

    if (fetchingVideoId === cacheKey) return;
    fetchingVideoId = cacheKey;
    var myToken = ++fetchToken;

    if (fetchResetTimer) clearTimeout(fetchResetTimer);
    fetchResetTimer = setTimeout(function() {
      fetchResetTimer = null;
      if (fetchingVideoId === cacheKey) fetchingVideoId = '';
    }, 5500);

    // Primary path: direct Java bridge (completely immune to m.youtube.com Service Worker & CSP)
    if (typeof window.__permataFetchSb === 'function') {
      try {
        window.__permataFetchSb(videoId);
        return;
      } catch (e) {}
    }

    var proxyUrl = '/__permata_sb?vid=' + encodeURIComponent(videoId)
        + '&cats=' + encodeURIComponent(JSON.stringify(cfg.categories));

    function fallbackDirect() {
      var directUrl = 'https://sponsor.ajay.app/api/skipSegments?videoID='
          + encodeURIComponent(videoId)
          + '&categories=' + encodeURIComponent(JSON.stringify(cfg.categories))
          + '&actionTypes=' + encodeURIComponent(JSON.stringify(cfg.actionTypes));
      fetch(directUrl, { mode: 'cors' })
          .then(function(r) { return r.ok ? r.json() : []; })
          .then(function(raw) {
            if (myToken !== fetchToken || videoId !== currentVideoId) return;
            applyFetchedSegments(videoId, raw);
          })
          .catch(function() {
            if (myToken === fetchToken) fetchingVideoId = '';
          });
    }

    fetch(proxyUrl)
        .then(function(r) {
          if (!r.ok) throw new Error('proxy_' + r.status);
          return r.json();
        })
        .then(function(raw) {
          if (myToken !== fetchToken || videoId !== currentVideoId) return;
          applyFetchedSegments(videoId, raw);
        })
        .catch(function() {
          if (myToken !== fetchToken || videoId !== currentVideoId) return;
          fallbackDirect();
        });
  }

  function bindVideoEvents() {
    var v = getVideo();
    if (!v || v === boundVideo) return;
    boundVideo = v;
    v.addEventListener('timeupdate', onTimeUpdateFast);
    v.addEventListener('playing', function() {
      syncVideoId(location.href);
      renderProgressMarkers();
      checkAndSchedule();
    });
    v.addEventListener('loadedmetadata', function() {
      syncVideoId(location.href);
      renderProgressMarkers();
      checkAndSchedule();
    });
    v.addEventListener('ratechange', checkAndSchedule);
    v.addEventListener('seeked', checkAndSchedule);
    v.addEventListener('pause', clearBoundaryTimer);
    v.addEventListener('ended', function() {
      clearBoundaryTimer();
      restoreSbMute(v);
    });
  }

  function syncVideoId(hintUrl) {
    bindVideoEvents();
    var vid = extractVideoId(hintUrl);
    if (!vid) {
      if (currentVideoId) {
        currentVideoId = '';
        currentSegments = [];
        clearBoundaryTimer();
        hideToast();
        restoreSbMute(getVideo());
      }
      return;
    }
    if (vid !== currentVideoId) {
      currentVideoId = vid;
      currentSegments = [];
      skippedKeys = Object.create(null);
      undoneKeys = Object.create(null);
      clearBoundaryTimer();
      hideToast();
      restoreSbMute(getVideo());
      fetchSegmentsForVideo(vid);
    } else if (cfg.enabled && !currentSegments.length) {
      fetchSegmentsForVideo(vid);
    }
  }

  function hookSpaNavigation() {
    try {
      var origPush = history.pushState;
      if (typeof origPush === 'function') {
        history.pushState = function() {
          var r = origPush.apply(this, arguments);
          setTimeout(function() { syncVideoId(location.href); }, 60);
          return r;
        };
      }
      var origReplace = history.replaceState;
      if (typeof origReplace === 'function') {
        history.replaceState = function() {
          var r = origReplace.apply(this, arguments);
          setTimeout(function() { syncVideoId(location.href); }, 60);
          return r;
        };
      }
    } catch (e) {}

    window.addEventListener('popstate', function() { setTimeout(function() { syncVideoId(location.href); }, 60); });
    document.addEventListener('yt-navigate-finish', function() { syncVideoId(location.href); });
    document.addEventListener('yt-page-data-updated', function() { syncVideoId(location.href); });
    document.addEventListener('visibilitychange', function() {
      if (document.hidden) {
        clearBoundaryTimer();
      } else if (cfg.enabled) {
        if (location.href !== lastHref) {
          lastHref = location.href;
          syncVideoId(lastHref);
        } else {
          bindVideoEvents();
          checkAndSchedule();
        }
      }
    });
  }

  hookSpaNavigation();

  window.PermataSponsorBlock = {
    configure: function(newCfg) {
      if (!newCfg || typeof newCfg !== 'object') return;
      var prevCats = cfg.categories.join(',');
      cfg.enabled = !!newCfg.enabled;
      cfg.categories = Array.isArray(newCfg.categories) ? newCfg.categories.slice() : [];
      cfg.actionTypes = Array.isArray(newCfg.actionTypes) && newCfg.actionTypes.length
          ? newCfg.actionTypes.slice() : ['skip', 'mute'];

      if (!cfg.enabled) {
        clearBoundaryTimer();
        hideToast();
        restoreSbMute(getVideo());
        currentSegments = [];
        renderProgressMarkers();
        return;
      }

      if (cfg.categories.join(',') !== prevCats) {
        currentSegments = [];
        skippedKeys = Object.create(null);
      }
      var cfgKey = (cfg.enabled ? '1' : '0') + '|' + cfg.categories.join(',');
      if (cfgKey !== lastConfigLog) {
        lastConfigLog = cfgKey;
        log('[YT][SB][' + MODULE_VER + '] Configured (enabled=true, cats=' + cfg.categories.length + ', bridge='
            + (typeof window.__permataFetchSb === 'function') + ')');
      }
      syncVideoId(location.href);
      if (currentVideoId) fetchSegmentsForVideo(currentVideoId);
    },
    onSegmentsLoaded: function(videoId, rawSegments) {
      if (!videoId) return;
      applyFetchedSegments(String(videoId), Array.isArray(rawSegments) ? rawSegments : []);
    },
    onUrlChanged: function(url) {
      lastHref = url || location.href;
      if (cfg.enabled) syncVideoId(lastHref);
    },
    getSegments: function() {
      return currentSegments.slice();
    }
  };
})();
