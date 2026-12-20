package my.app.permata.addon.web;
// [PERMATA_VER] UMB-v3.6 | 2026-12-20 | Log deduplicated Coolwalk Web Meta transitions (platform + title) so background skip metadata updates across Douyin/TikTok/IG/FB are observable in Permata.log

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicLong;

import my.app.permata.PermataApplication;
import my.app.permata.media.service.MediaSessionCallback;
import my.app.permata.media.service.PermataMediaService;
import my.app.permata.ui.activity.CarSmartRenderEngine;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.utils.log.Log;
import my.app.utils.ui.fragment.ActivityFragment;

public class UniversalMediaBridge {
    public static final String MODULE_VER = "UMB-v3.6";
    private static final String TAG = "UniversalMediaBridge";
    private static final long METRIC_LOG_COOLDOWN_MS = 3_000L;

    private static final String PAUSE_HIDDEN_MEDIA_JS =
            "(function() { " +
            "  try { " +
            "    document.querySelectorAll('video, audio').forEach(function(m) { " +
            "      if (!m.paused) m.pause(); " +
            "    }); " +
            "  } catch(e) {} " +
            "})();";

    private final WeakReference<Context> contextRef;
    private final WeakReference<WebView> webViewRef;
    private final Handler mainHandler;

    private static final ExecutorService MEDIA_ART_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PermataWebMetaArt");
        t.setPriority(Thread.MIN_PRIORITY + 1);
        t.setDaemon(true);
        return t;
    });

    private final AtomicLong lastBridgePlayTime = new AtomicLong(0L);
    private final AtomicLong lastMetricLogTime = new AtomicLong(0L);
    private final AtomicLong mediaMetaGen = new AtomicLong(0L);
    @Nullable private volatile String cachedWebUserAgent;
    @Nullable private volatile String lastLoggedMetaKey;

    private final Runnable handlePlayRunnable = this::handleMediaPlayOnMain;
    private final Runnable handlePauseRunnable = this::handleMediaPauseOnMain;
    private final Runnable focusReleaseRunnable = this::doReleaseAudioFocus;

    public UniversalMediaBridge(@NonNull Context context, @NonNull WebView webView) {
        this.contextRef = new WeakReference<>(context);
        this.webViewRef = new WeakReference<>(webView);
        this.mainHandler = new Handler(Looper.getMainLooper());
        try {
            if (webView.getSettings() != null) {
                this.cachedWebUserAgent = webView.getSettings().getUserAgentString();
            }
        } catch (Exception ignored) {}
    }

    private boolean isActiveWebBrowserView(@Nullable WebView wv) {
        if (wv == null || wv.getClass() != PermataWebView.class) return false;
        if (!wv.isAttachedToWindow() || !wv.isShown()) return false;

        try {
            MainActivityDelegate delegate = MainActivityDelegate.getActivityDelegate(wv.getContext()).peek();
            if (delegate != null) {
                ActivityFragment active = delegate.getActiveFragment();
                if (active == null || active.getClass() != WebBrowserFragment.class) {
                    return false;
                }
            }
        } catch (Exception ignored) {
            // Fall back to view visibility boundary if delegate lookup is unavailable
        }

        return true;
    }

    @JavascriptInterface
    public void onMediaPlay() {
        mainHandler.removeCallbacks(handlePlayRunnable);
        mainHandler.post(handlePlayRunnable);
    }

    @JavascriptInterface
    public void onMediaPause() {
        mainHandler.removeCallbacks(handlePauseRunnable);
        mainHandler.post(handlePauseRunnable);
    }

    @JavascriptInterface
    public boolean isCarSession() {
        PermataApplication app = PermataApplication.get();
        return (app != null && (app.isConnectedToAuto() || app.isMirroringMode()))
                || CarSmartRenderEngine.get().isCarSessionActive();
    }

    @JavascriptInterface
    public boolean isThermalOrJankConstrained() {
        return CarSmartRenderEngine.get().isUltraSmoothRecommended();
    }

    /**
     * Estimates active audio route output latency (ms) so the WebBrowser A/V Auto-Sync Engine
     * adapts its tolerance and drift recovery cleanly across Android Auto, BT A2DP, USB, and Speaker.
     */
    @JavascriptInterface
    public int getAudioRouteLatencyMs() {
        Context ctx = contextRef.get();
        if (ctx == null) return 80;
        int baseMs = 45;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int hwBufMs = 20;
                try {
                    String sr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
                    String fb = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER);
                    if (sr != null && fb != null) {
                        int rate = Integer.parseInt(sr);
                        int frames = Integer.parseInt(fb);
                        if (rate > 0 && frames > 0) {
                            hwBufMs = Math.max(10, Math.min(80, (int) ((frames * 1000L * 2L) / rate)));
                        }
                    }
                } catch (Exception ignored) {}

                boolean hasBtA2dp = false;
                boolean hasUsb = false;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    AudioDeviceInfo[] outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                    for (AudioDeviceInfo d : outs) {
                        int t = d.getType();
                        if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                            hasBtA2dp = true;
                        } else if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                            hasUsb = true;
                        }
                    }
                }
                if (isCarSession()) {
                    baseMs = hasBtA2dp ? 220 : 170;
                } else if (hasBtA2dp) {
                    baseMs = 200;
                } else if (hasUsb) {
                    baseMs = 60;
                } else {
                    baseMs = hwBufMs + 25;
                }
            }
        } catch (Exception ignored) {}
        return baseMs;
    }

    @JavascriptInterface
    public void onVideoSmoothState(boolean activeVideoPlaying) {
        mainHandler.post(() -> {
            WebView wv = webViewRef.get();
            boolean valid = activeVideoPlaying && isActiveWebBrowserView(wv);
            CarSmartRenderEngine.get().setVideoPlaybackActive(valid, "web_video");
        });
    }

    @JavascriptInterface
    public void onWebMediaMetadata(String title, String subtitle, String platform,
                                   String artworkUrl, String snapshotBase64,
                                   long durationMs, long positionMs) {
        final long gen = mediaMetaGen.incrementAndGet();
        final String safeTitle = (title != null) ? title.trim() : "";
        final String safeSubtitle = (subtitle != null) ? subtitle.trim() : "";
        final String safePlatform = (platform != null) ? platform.trim() : "";
        final String safeArtUrl = (artworkUrl != null) ? artworkUrl.trim() : "";
        final String safeB64 = (snapshotBase64 != null) ? snapshotBase64 : "";

        mainHandler.post(() -> {
            WebView wv = webViewRef.get();
            Context ctx = contextRef.get();
            if (ctx == null || (!isActiveWebBrowserView(wv) && !isBackgroundWebAudioContinuityAllowed(wv))) {
                return;
            }
            final String pageUrl = (wv != null && wv.isAttachedToWindow()) ? wv.getUrl() : null;
            MEDIA_ART_EXECUTOR.execute(() -> {
                if (gen != mediaMetaGen.get()) return;
                Bitmap decoded = null;
                boolean isLiveFrame = false;
                if (!safeB64.isEmpty() && safeB64.length() <= 600_000) {
                    try {
                        byte[] bytes = Base64.decode(safeB64, Base64.DEFAULT);
                        if (bytes != null && bytes.length > 128) {
                            BitmapFactory.Options opts = new BitmapFactory.Options();
                            opts.inPreferredConfig = Bitmap.Config.RGB_565;
                            decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                            isLiveFrame = (decoded != null);
                        }
                    } catch (Throwable ignored) {}
                }
                if (decoded == null && safeArtUrl.startsWith("http")) {
                    decoded = downloadPosterBitmap(safeArtUrl, pageUrl, cachedWebUserAgent);
                }
                if (gen != mediaMetaGen.get()) {
                    if (decoded != null && !decoded.isRecycled()) decoded.recycle();
                    return;
                }
                String metaLogKey = safePlatform + "|" + safeTitle;
                if (!metaLogKey.equals(lastLoggedMetaKey)) {
                    lastLoggedMetaKey = metaLogKey;
                    Log.i("[" + MODULE_VER + "] Coolwalk Web Meta -> platform=" + safePlatform
                            + ", title=" + safeTitle + ", art=" + (decoded != null ? (isLiveFrame ? "frame" : "poster") : "aurora"));
                }
                PermataMediaService.updateWebMediaMetadata(
                        ctx.getApplicationContext(),
                        safeTitle,
                        safeSubtitle,
                        safePlatform,
                        decoded,
                        isLiveFrame,
                        durationMs,
                        positionMs
                );
            });
        });
    }

    @Nullable
    private static Bitmap downloadPosterBitmap(@NonNull String imageUrl,
                                               @Nullable String refererUrl,
                                               @Nullable String userAgent) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(imageUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(4500);
            conn.setInstanceFollowRedirects(true);
            if (userAgent != null && !userAgent.isEmpty()) {
                conn.setRequestProperty("User-Agent", userAgent);
            }
            if (refererUrl != null && refererUrl.startsWith("http")) {
                conn.setRequestProperty("Referer", refererUrl);
            }
            try {
                String cookie = CookieManager.getInstance().getCookie(imageUrl);
                if (cookie != null && !cookie.isEmpty()) {
                    conn.setRequestProperty("Cookie", cookie);
                }
            } catch (Throwable ignored) {}
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > 2_500_000) return null;
                    bos.write(buf, 0, n);
                }
                byte[] data = bos.toByteArray();
                if (data.length < 128) return null;
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
                int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
                int sample = 1;
                while (maxDim / sample > 640) sample *= 2;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @JavascriptInterface
    public void onAvSyncEvent(String action, int driftMs, int droppedFrames) {
        boolean bypassCooldown = (action != null) && (action.contains("audio_pipeline_flush_")
                || action.contains("default_1080p_") || action.contains("fallback_720p_"));
        long now = SystemClock.uptimeMillis();
        if (!bypassCooldown) {
            long prev = lastMetricLogTime.get();
            if ((now - prev) < METRIC_LOG_COOLDOWN_MS) return;
            if (!lastMetricLogTime.compareAndSet(prev, now)) return;
        } else {
            lastMetricLogTime.set(now);
        }
        Log.i("[WEB_AV_SYNC][" + MODULE_VER + "] action=" + action + ", driftMs=" + driftMs + ", dropped=" + droppedFrames
                + ", car=" + isCarSession());
    }

    private boolean isBackgroundWebAudioContinuityAllowed(@Nullable WebView wv) {
        if (wv == null || !wv.isAttachedToWindow() || wv.getClass() != PermataWebView.class) return false;
        PermataApplication app = PermataApplication.get();
        if (app != null && app.isMirroringMode()) return false;
        if (PermataApplication.getMediaCrown() != PermataApplication.CROWN_WEB) return false;
        try {
            MainActivityDelegate delegate = MainActivityDelegate.getActivityDelegate(wv.getContext()).peek();
            if (delegate != null) {
                MediaSessionCallback cb = delegate.getMediaSessionCallback();
                if (cb != null && cb.isPlaying()) return false;
            }
        } catch (Exception ignored) {}
        return true;
    }

    private void handleMediaPlayOnMain() {
        WebView wv = webViewRef.get();
        boolean fgWeb = isActiveWebBrowserView(wv);
        if (!fgWeb) {
            CarSmartRenderEngine.get().setVideoPlaybackActive(false, "web_video");
            if (isBackgroundWebAudioContinuityAllowed(wv)) {
                // Background WebBrowser media (e.g. Douyin/TikTok looping while user browses
                // Cockpit/YouTube/IPTV or switches Coolwalk): keep playing uninterrupted!
                mainHandler.removeCallbacks(focusReleaseRunnable);
                return;
            }
            mainHandler.removeCallbacks(focusReleaseRunnable);
            if (wv != null && wv.isAttachedToWindow() && wv.getClass() == PermataWebView.class) {
                try {
                    wv.evaluateJavascript(PAUSE_HIDDEN_MEDIA_JS, null);
                } catch (Exception ignored) {}
            }
            return;
        }

        CarSmartRenderEngine.get().setVideoPlaybackActive(true, "web_video");

        long now = SystemClock.uptimeMillis();
        if ((now - lastBridgePlayTime.get() < 2000L)
                && (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB)) {
            return;
        }
        lastBridgePlayTime.set(now);

        Log.i("[JavaBridge][" + MODULE_VER + "]", TAG + ": Universal HTML5 Media PLAY detected.");
        mainHandler.removeCallbacks(focusReleaseRunnable);

        // [FIFO SURGERY] Web Browser takes the Crown
        PermataApplication.setMediaCrown(PermataApplication.CROWN_WEB);

        stealAudioFocus();
    }

    private void handleMediaPauseOnMain() {
        WebView wv = webViewRef.get();
        CarSmartRenderEngine.get().setVideoPlaybackActive(false, "web_video");
        if ((!isActiveWebBrowserView(wv) && !isBackgroundWebAudioContinuityAllowed(wv))
                || (PermataApplication.getMediaCrown() != PermataApplication.CROWN_WEB)) {
            mainHandler.removeCallbacks(focusReleaseRunnable);
            return;
        }

        Log.i("[JavaBridge][" + MODULE_VER + "]", TAG + ": Universal HTML5 Media PAUSE detected.");
        mainHandler.removeCallbacks(focusReleaseRunnable);
        doReleaseAudioFocus();
    }

    private void stealAudioFocus() {
        mainHandler.removeCallbacks(focusReleaseRunnable);

        Context context = contextRef.get();
        if (context == null) return;

        Log.i("[JavaBridge]", TAG + ": Delegating Play State explicitly to PermataMediaService.");

        try {
            Intent intent = new Intent(context, PermataMediaService.class);
            intent.setAction(PermataMediaService.ACTION_WEB_MEDIA_PLAYING);
            context.startService(intent);

            // [SURGICAL FIX] Force Permata to reclaim the MediaSession from Chromium's WebView.
            // This bypasses the "null package" block in the main service, guaranteeing
            // the steering wheel buttons route to Permata while WebBrowser media is playing.
            Intent reclaimIntent = new Intent(context, PermataMediaService.class);
            reclaimIntent.setAction(PermataMediaService.ACTION_RECLAIM_SESSION);
            context.startService(reclaimIntent);
        } catch (Exception e) {
            Log.e(e, "[JavaBridge]", TAG + ": Failed to delegate PLAY state.");
        }
    }

    private void doReleaseAudioFocus() {
        WebView wv = webViewRef.get();
        if ((!isActiveWebBrowserView(wv) && !isBackgroundWebAudioContinuityAllowed(wv))
                || (PermataApplication.getMediaCrown() != PermataApplication.CROWN_WEB)) {
            return;
        }

        Context context = contextRef.get();
        if (context == null) return;

        Log.i("[JavaBridge]", TAG + ": Delegating Pause State explicitly to PermataMediaService.");

        try {
            Intent intent = new Intent(context, PermataMediaService.class);
            intent.setAction(PermataMediaService.ACTION_WEB_MEDIA_PAUSED);
            context.startService(intent);
        } catch (Exception e) {
            Log.e(e, "[JavaBridge]", TAG + ": Failed to delegate PAUSE state.");
        }
    }
}
