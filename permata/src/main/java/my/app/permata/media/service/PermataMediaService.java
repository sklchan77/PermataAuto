package my.app.permata.media.service;
// [PERMATA_VER] PMS-v6.26 | 2026-12-26 | Persist exact web video canonical URL, main feed URL, and live playback timestamp for seamless cold-start exact-video resume & return-to-feed

import static android.Manifest.permission.POST_NOTIFICATIONS;
import static android.app.PendingIntent.FLAG_IMMUTABLE;
import static android.app.PendingIntent.FLAG_UPDATE_CURRENT;
import static android.content.pm.PackageManager.PERMISSION_GRANTED;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_ERROR;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_NONE;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_PAUSED;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_PLAYING;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_STOPPED;
import static java.util.Objects.requireNonNull;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.net.Uri;
import android.os.HandlerThread;
import android.view.KeyEvent;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.support.v4.media.MediaBrowserCompat.MediaItem;
import android.support.v4.media.MediaDescriptionCompat;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.RatingCompat;
import android.support.v4.media.session.MediaControllerCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationCompat.Action;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.media.MediaBrowserServiceCompat;
import androidx.media.app.NotificationCompat.MediaStyle;
import androidx.media.session.MediaButtonReceiver;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import my.app.permata.BuildConfig;
import my.app.permata.PermataApplication;
import my.app.permata.R;
import my.app.permata.addon.AddonManager;
import my.app.permata.addon.PermataAddon;
import my.app.permata.addon.PermataMediaServiceAddon;
import my.app.permata.auto.AccessibilityEventDispatcherService;
import my.app.permata.auto.MainCarActivity;
import my.app.permata.auto.MirrorDisplay;
import my.app.permata.media.lib.DefaultMediaLib;
import my.app.permata.media.lib.MediaLib;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.pref.PlaybackControlPrefs;
import my.app.permata.ui.activity.MainActivity;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.util.Utils;
import my.app.utils.app.App;
import my.app.utils.log.Log;
import my.app.utils.ui.UiUtils;

public class PermataMediaService extends MediaBrowserServiceCompat {
    public static final String MODULE_VER = "PMS-v6.26";
	public static final String ACTION_AA_AUDIO_FLUSH = "my.app.permata.action.AA_AUDIO_FLUSH";
	public static final String ACTION_AA_CINEMA_TOGGLE = "my.app.permata.action.AA_CINEMA_TOGGLE";
	public static final String ACTION_MEDIA_SERVICE = "my.app.permata.action.MediaService";
	public static final String ACTION_HIJACK_FOCUS = "my.app.permata.action.HIJACK_FOCUS";
	public static final String ACTION_FORCE_SHUTDOWN = "my.app.permata.action.FORCE_SHUTDOWN";
	public static final String ACTION_PREPARE_WEB_MEDIA_AUDIO = "my.app.permata.action.PREPARE_WEB_MEDIA_AUDIO";
	public static final String ACTION_WEB_MEDIA_PLAYING = "my.app.permata.action.WEB_MEDIA_PLAYING";
	public static final String ACTION_WEB_MEDIA_PAUSED = "my.app.permata.action.WEB_MEDIA_PAUSED";
	public static final String ACTION_RECLAIM_SESSION = "my.app.permata.action.RECLAIM_SESSION";
	public static final String ACTION_AGGRESSIVE_RECLAIM = "my.app.permata.action.AGGRESSIVE_RECLAIM";

	public static final String INTENT_ATTR_NOTIF_COLOR = "my.app.permata.notif.color";
	public static final String DEFAULT_NOTIF_COLOR = "#3D2562";
	private static final String ANCHOR_METADATA_TITLE = "IHU Web Mode Active";
	private static final String WEB_ANCHOR_MEDIA_ID = "permata_web_anchor";
	private static final int COOLWALK_CARD_PX = 440;
	private static final long NATIVE_VIDEO_SNAP_INTERVAL_MS = 14_000L;
	private static final String ACTION_CAR_CONNECTION_UPDATED =
			"androidx.car.app.connection.action.CAR_CONNECTION_UPDATED";
	private static final String CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED";
	private static final String CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT";
	private static final String CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT";
	private static final int CONTENT_STYLE_LIST_ITEM_HINT_VALUE = 1;
	private static final String INTENT_PREV = "my.app.permata.action.prev";
	private static final String INTENT_RW = "my.app.permata.action.rw";
	private static final String INTENT_STOP = "my.app.permata.action.stop";
	private static final String INTENT_PLAY = "my.app.permata.action.play";
	private static final String INTENT_PAUSE = "my.app.permata.action.pause";
	private static final String INTENT_FF = "my.app.permata.action.ff";
	private static final String INTENT_NEXT = "my.app.permata.action.next";
	private static final String INTENT_FAVORITE_ADD = "my.app.permata.action.favorite.add";
	private static final String INTENT_FAVORITE_REMOVE = "my.app.permata.action.favorite.remove";
	private static final String EXTRA_MEDIA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED";
	private static final int NOTIF_ID = 1;
	private static final String NOTIF_CHANNEL_ID = "Permata";
	private static final long AGGRESSIVE_RECLAIM_COOLDOWN_MS = 2500L;
	private static final long HIJACK_FOCUS_DEBOUNCE_MS = 1500L;

	private DefaultMediaLib lib;
	private MediaSessionCompat session;
	MediaSessionCallback callback;
	private BroadcastReceiver intentReceiver;
	private int notifColor;
	private PendingIntent notifContentIntent;
	private MediaStyle notifStyle;

	private Action actionPrev;
	private Action actionRw;
	private Action actionPlay;
	private Action actionPause;
	private Action actionFf;
	private Action actionNext;
	private Action actionFavAdd;
	private Action actionFavRm;
	private Bitmap defaultAudioIcon;
	private Bitmap defaultVideoIcon;

	private ExecutorService audioHardwareExecutor;
	private ExecutorService coolwalkArtExecutor;
	@Nullable private HandlerThread pixelCopyThread;
	@Nullable private Handler pixelCopyHandler;
	private final AtomicReference<AudioTrack> silentAudioTrackRef = new AtomicReference<>(null);
	private final AtomicLong anchorGeneration = new AtomicLong(0L);
	private final AtomicLong lastAggressiveReclaimTime = new AtomicLong(0L);
	private final AtomicLong lastHijackFocusTime = new AtomicLong(0L);

	private final Object audioLock = new Object();
	private volatile boolean anchorDesired = false;
	private volatile boolean resumeAnchorOnFocusGain = false;
	private volatile boolean audioFocusHeldByMirroredApp = false;
	private volatile boolean serviceHoldsAudioFocus = false;
	private static volatile WeakReference<PermataMediaService> activeServiceRef;
	private static final AtomicReference<WebMediaSnapshot> latestWebMediaSnapshotRef = new AtomicReference<>(null);
	private final AtomicReference<WebMediaSnapshot> lastPublishedWebSnapRef = new AtomicReference<>(null);
	private static volatile String lastWebHost = "";
	private static volatile String lastWebFullUrl = "";
	private static volatile String lastWebExactUrl = "";
	private static volatile String lastWebFeedUrl = "";
	private static volatile String lastWebExactPlatform = "";
	private static volatile long lastWebPositionMs = 0L;
	private static volatile long lastWebExactDurationMs = -1L;
	private static volatile long lastWebExactPersistUptimeMs = 0L;
	private static final String PREF_LAST_CARD = "permata_coolwalk_last_card";
	private static final String KEY_CARD_TYPE = "source_type";
	private static final String KEY_CARD_TITLE = "title";
	private static final String KEY_CARD_SUBTITLE = "subtitle";
	private static final String KEY_CARD_PLATFORM = "platform";
	private static final String KEY_CARD_MEDIA_ID = "media_id";
	private static final String KEY_CARD_TARGET_URL = "target_url";
	private static final String KEY_CARD_EXACT_URL = "exact_url";
	private static final String KEY_CARD_FEED_URL = "feed_url";
	private static final String KEY_CARD_POSITION = "position_ms";
	private static final String KEY_CARD_DURATION = "duration_ms";
	private static final String LAST_CARD_FILENAME = "coolwalk_last_card.jpg";
	private static final long AA_STARTUP_AUTOPLAY_SHIELD_MS = 12_000L;
	private volatile boolean startupStandbyCardActive = false;
	private volatile boolean startupStandbyCardApplied = false;
	private volatile boolean restoringStandbyCard = false;
	private volatile long startupStandbyArmedUptimeMs = 0L;
	@Nullable private volatile String standbyRestoredSourceType = null;
	@Nullable private volatile MediaMetadataCompat lastPublishedStandbyMeta = null;
	@Nullable private volatile String lastPublishedStandbySig = null;

	public static final class LastPlayedCardInfo {
		@NonNull public final String sourceType;
		@NonNull public final String title;
		@NonNull public final String subtitle;
		@NonNull public final String platform;
		@NonNull public final String mediaId;
		@NonNull public final String targetUrl;
		@NonNull public final String exactUrl;
		@NonNull public final String feedUrl;
		public final long positionMs;
		public final long durationMs;

		LastPlayedCardInfo(@NonNull String sourceType, @NonNull String title,
						   @NonNull String subtitle, @NonNull String platform,
						   @NonNull String mediaId, @NonNull String targetUrl,
						   @NonNull String exactUrl, @NonNull String feedUrl,
						   long positionMs, long durationMs) {
			this.sourceType = sourceType;
			this.title = title;
			this.subtitle = subtitle;
			this.platform = platform;
			this.mediaId = mediaId;
			this.targetUrl = targetUrl;
			this.exactUrl = exactUrl;
			this.feedUrl = feedUrl;
			this.positionMs = positionMs;
			this.durationMs = durationMs;
		}
	}
	private final AtomicLong webTrackSeq = new AtomicLong(0L);
	@Nullable private volatile String lastWebTrackIdentity = null;
	@Nullable private volatile String currentWebMediaId = null;
	private static final long WEB_META_COALESCE_MS = 320L;
	private static final long WEB_PAUSE_DEBOUNCE_MS = 750L;
	private static final long POST_CAR_DESTROY_PAUSE_GUARD_MS = 2500L;
	private static volatile long lastCarActivityDestroyUptimeMs = 0L;
	private final AtomicLong coolwalkArtSeq = new AtomicLong(0L);
	@Nullable private WebMediaSnapshot pendingCoalescedWebSnap = null;
	private volatile boolean webPausePending = false;
	private volatile boolean isSelfMetadataUpdate = false;
	@Nullable private volatile String lastEnhancedMetaSignature = null;
	@Nullable private volatile String lastNativeMediaKey = null;
	@Nullable private volatile Bitmap cachedNativeVideoSnap = null;
	@Nullable private volatile String cachedNativeVideoSnapKey = null;
	@Nullable private volatile MediaMetadataCompat lastRawNativeMetadata = null;
	@Nullable private volatile String lastYoutubeBannerVid = null;
	@Nullable private volatile String lastYoutubeBannerTitle = null;
	@Nullable private volatile String lastAppliedYoutubeBannerKey = null;
	@Nullable private volatile String lastPendingYoutubeBannerKey = null;
	@Nullable private volatile Bitmap lastRenderedYoutubeCard = null;
	@Nullable private volatile String lastRenderedYoutubeCardVid = null;
	@Nullable private volatile WeakReference<Bitmap> lastPublishedEnhancedArtRef = null;
	@Nullable private volatile WeakReference<WebView> cachedYoutubeWebViewRef = null;
	private final AtomicLong youtubeSkipProbeSeq = new AtomicLong(0L);
	@Nullable private Runnable youtubeBannerRecheckRunnable = null;
	@Nullable private Runnable youtubeSkipProbeRunnable = null;
	@Nullable private MediaControllerCompat.Callback coolwalkMetadataObserver = null;
	private static final Pattern YT_VIDEO_ID_PATTERN = Pattern.compile(
			"(?:[?&]v=|youtu\\.be/|/shorts/|/embed/|/live/|/vi/)([A-Za-z0-9_-]{11})(?:[^A-Za-z0-9_-]|$)");
	private static final Pattern YT_RAW_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{11}$");
	private final Map<String, Bitmap> youtubeBannerCache = Collections.synchronizedMap(
			new LinkedHashMap<String, Bitmap>(8, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) {
					return size() > 6;
				}
			});

	private static final class WebMediaSnapshot {
		final String title;
		final String subtitle;
		final String platform;
		@Nullable final Bitmap bitmap;
		final boolean isLiveFrame;
		final long durationMs;
		final long positionMs;
		final long timestampMs;

		WebMediaSnapshot(String title, String subtitle, String platform,
						 @Nullable Bitmap bitmap, boolean isLiveFrame,
						 long durationMs, long positionMs) {
			this.title = title;
			this.subtitle = subtitle;
			this.platform = platform;
			this.bitmap = bitmap;
			this.isLiveFrame = isLiveFrame;
			this.durationMs = durationMs;
			this.positionMs = positionMs;
			this.timestampMs = SystemClock.uptimeMillis();
		}
	}
	private volatile boolean webAudioPipelinePrimed = false;
	private volatile boolean webMediaPaused = false;
	private volatile boolean hasActiveRuntimeWork = false;
	private volatile boolean isTeardownActive = false;
	private volatile boolean isForYouBrowseSession = false;
	private boolean sessionReleased = false;

	private AudioManager.OnAudioFocusChangeListener focusChangeListener;
	private AudioFocusRequest audioFocusRequestOreo;

	// === [ABSOLUTE ZERO TIMERS & BT SINK MONITOR] ===
	private final Handler lifecycleHandler = new Handler(Looper.getMainLooper());
	private volatile boolean hasEstablishedSession = false;
	private boolean wasCarConnected = false;
	private boolean isHardwareDropCountdownActive = false;
	private boolean lastKnownBtSinkState = false;
	private BroadcastReceiver disconnectReceiver;
	@Nullable private AudioDeviceCallback btSinkMonitorCallback;

	private final Runnable manualSwipeRunnable = () -> {
		Log.w(sessionTag() + "[DECISION] Absolute Zero 6s Manual Swipe Timeout | action=NUCLEAR_TEARDOWN");
		executeNuclearTeardown();
	};

	private final Runnable hardwareDropRunnable = () -> {
		isHardwareDropCountdownActive = false;
		Log.w(sessionTag() + "[DECISION] Absolute Zero 10s Hardware Drop Timeout | action=NUCLEAR_TEARDOWN");
		executeNuclearTeardown();
	};

	private final Runnable becomingNoisyRecheckRunnable = () -> {
		if (!isTeardownActive) {
			evaluateConnectionState();
		}
	};

	private final Runnable unbindRecheckRunnable = () -> {
		if (!isTeardownActive) {
			evaluateConnectionState();
		}
	};

	private final Runnable delayedWebAnchorRunnable = () -> {
		if (!isTeardownActive && webAudioPipelinePrimed && isCarOrBluetoothActive()
				&& !isActiveEnginePlayingForCar() && !isCallOrRingtoneActive()) {
			ensureSilentAudioAnchorRunning();
		}
	};

	private final Runnable delayedPausedAnchorRunnable = () -> {
		if (isTeardownActive || !webMediaPaused || isActiveEnginePlayingForCar() || isCallOrRingtoneActive()) {
			return;
		}
		if (PermataApplication.getMediaCrown() != PermataApplication.CROWN_WEB) return;
		PermataApplication app = PermataApplication.get();
		boolean autoConnected = (app != null && app.isConnectedToAuto())
				|| (callback != null && callback.isCarConnected());
		boolean mirroring = (app != null && app.isMirroringMode());
		// On Android Auto (non-mirroring), active MediaSessionCompat in STATE_PAUSED already keeps
		// steering keys routed cleanly with 0 Silent AudioTrack contention. Only re-engage Silent
		// Anchor on pause for BT-only A2DP or Mirroring sessions.
		if (autoConnected && !mirroring) return;
		if (!isCarOrBluetoothActive()) return;
		Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] WebMedia PAUSED (5s BT/Mirror hold) -> action=KEEP_SILENT_ANCHOR_PAUSED");
		ensureSilentAudioAnchorRunning();
	};

	private final Runnable webMetaCoalesceRunnable = () -> {
		WebMediaSnapshot snap = pendingCoalescedWebSnap;
		pendingCoalescedWebSnap = null;
		if (snap == null || isTeardownActive || session == null) return;
		if (isActiveEnginePlayingForCar() || (callback != null && callback.isPlaying())) return;
		applyWebMediaSnapshotAsync(snap);
	};

	private final Runnable webPauseDebounceRunnable = () -> {
		webPausePending = false;
		applyWebMediaPausedStateNow();
	};

	private final Runnable nativeVideoSnapshotRunnable = new Runnable() {
		@Override
		public void run() {
			if (isTeardownActive || session == null || callback == null) return;
			if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB || isWebAnchorMetadataActive()) {
				return;
			}
			if (!callback.isPlaying()) return;
			if (isActiveEngineYoutube()) {
				probeActiveYoutubeMetadataOnMain(false);
				lifecycleHandler.postDelayed(this, 6_000L);
				return;
			}
			captureNativeVideoSnapshotIfVisible();
			lifecycleHandler.postDelayed(this, NATIVE_VIDEO_SNAP_INTERVAL_MS);
		}
	};
	// ================================================

	private void clearTeardownTimers() {
		isHardwareDropCountdownActive = false;
		lifecycleHandler.removeCallbacks(manualSwipeRunnable);
		lifecycleHandler.removeCallbacks(hardwareDropRunnable);
		lifecycleHandler.removeCallbacks(becomingNoisyRecheckRunnable);
		lifecycleHandler.removeCallbacks(unbindRecheckRunnable);
	}

	private boolean isBluetoothA2dpActive() {
		try {
			AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
			return am != null && (AccessibilityEventDispatcherService.hasActiveBluetoothMediaSink(am)
					|| am.isBluetoothA2dpOn());
		} catch (Exception ignored) {
			return false;
		}
	}

	private boolean isCallOrRingtoneActive() {
		try {
			AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
			return AccessibilityEventDispatcherService.isCallOrRingtoneActive(am);
		} catch (Exception ignored) {
			return false;
		}
	}

	private boolean isWebAnchorMetadataActive() {
		if (session == null) return false;
		try {
			MediaControllerCompat controller = session.getController();
			if (controller == null) return false;
			MediaMetadataCompat meta = controller.getMetadata();
			if (meta == null) return false;
			String mediaId = meta.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID);
			if (mediaId != null && mediaId.startsWith(WEB_ANCHOR_MEDIA_ID)) return true;
			String title = meta.getString(MediaMetadataCompat.METADATA_KEY_TITLE);
			return ANCHOR_METADATA_TITLE.equals(title);
		} catch (Exception ignored) {
			return false;
		}
	}

	private void applyAnchorMetadataIfNeeded() {
		if (session == null || isWebAnchorMetadataActive()) return;
		WebMediaSnapshot snap = latestWebMediaSnapshotRef.get();
		if (snap != null) {
			applyWebMediaSnapshotAsync(snap);
		} else {
			applyWebMediaSnapshotAsync(new WebMediaSnapshot(
					"Permata Web Media",
					"Web Cinema Active",
					"Web",
					null,
					false,
					-1L,
					-1L
			));
		}
	}

	private boolean isCarUiForeground() {
		return MainCarActivity.activeInstance != null;
	}

	private boolean isPhoneUiForeground() {
		return MainActivity.getActiveInstance() != null;
	}

	private boolean isWebBrowserTabForegroundInCar() {
		MainCarActivity car = MainCarActivity.activeInstance;
		if (car == null) return false;
		MainActivityDelegate d = car.getActivityDelegate().peek();
		return (d != null) && (d.getActiveFragmentId() == R.id.web_browser_fragment);
	}

	private boolean isExternalWebPageForegroundInCar() {
		MainCarActivity car = MainCarActivity.activeInstance;
		if (car == null) return false;
		MainActivityDelegate d = car.getActivityDelegate().peek();
		if (d == null || d.getActiveFragmentId() != R.id.web_browser_fragment) return false;
		try {
			Object frag = d.getActiveFragment();
			if (frag != null && "my.app.permata.addon.web.WebBrowserFragment".equals(frag.getClass().getName())) {
				Object showingCockpit = frag.getClass().getMethod("isShowingCockpit").invoke(frag);
				return Boolean.FALSE.equals(showingCockpit);
			}
		} catch (Throwable ignored) {}
		return false;
	}

	private boolean isActiveEnginePlayingForCar() {
		PermataApplication app = PermataApplication.get();
		boolean mirroring = (app != null) && app.isMirroringMode();
		return (callback != null) && (callback.getEngine() != null) && callback.isPlaying()
				&& (!mirroring || isCarUiForeground());
	}

	private String sessionTag() {
		var app = PermataApplication.get();
		if (app != null && app.isMirroringMode()) return "[MIRROR]";
		if (app != null && app.isConnectedToAuto()) return "[CAR]";
		if (callback != null && callback.isCarConnected()) return "[CAR]";
		if (isBluetoothA2dpActive()) return "[BT]";
		if (isForYouBrowseSession) return "[FOR_YOU]";
		return "[SVC]";
	}

	private String connectionSnapshot() {
		var app = PermataApplication.get();
		boolean auto = (app != null && app.isConnectedToAuto())
				|| (callback != null && callback.isCarConnected());
		boolean mirror = app != null && app.isMirroringMode();
		boolean bt = isBluetoothA2dpActive();
		return "auto=" + auto + ", mirror=" + mirror + ", bt=" + bt;
	}

	public MediaLib getLib() {
		return lib;
	}

	@SuppressLint("UnspecifiedRegisterReceiverFlag")
	@Override
	public void onCreate() {
		super.onCreate();
		activeServiceRef = new WeakReference<>(this);
		PermataApplication app = PermataApplication.get();
		if (app != null && app.isConnectedToAuto()) {
			wasCarConnected = true;
		}
		isCarOrBluetoothActive();
		Log.i(sessionTag() + "[LIFECYCLE][" + MODULE_VER + "] PermataMediaService.onCreate | " + connectionSnapshot());
		Context ctx = this;
		audioHardwareExecutor = Executors.newSingleThreadExecutor();
		coolwalkArtExecutor = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "PermataCoolwalkArt");
			t.setPriority(Thread.MIN_PRIORITY + 1);
			t.setDaemon(true);
			return t;
		});

		lib = new DefaultMediaLib(PermataApplication.get());
		session = new MediaSessionCompat(this, "PermataMediaService");
		setSessionToken(session.getSessionToken());
		callback = new MediaSessionCallback(this, session, lib,
				PlaybackControlPrefs.create(PermataApplication.get().getDefaultSharedPreferences()),
				PermataApplication.get().getHandler());
		callback.onPrepare();

		session.setFlags(
				MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS |
						MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
		);
		session.setCallback(new AaBetaSessionCallbackWrapper(callback));
		session.setActive(false);
		registerCoolwalkMetadataObserver();
		if (isCarOrBluetoothActive()) {
			restoreStartupStandbyCardIfIdle("service_onCreate");
		}

		Intent mediaButtonIntent = new Intent(Intent.ACTION_MEDIA_BUTTON, null, ctx, MediaButtonReceiver.class);
		session.setMediaButtonReceiver(PendingIntent.getBroadcast(ctx, 0, mediaButtonIntent, FLAG_IMMUTABLE));
		notifColor = Color.parseColor(DEFAULT_NOTIF_COLOR);
		App.get().getScheduler().schedule(lib::cleanUpPrefs, 1, TimeUnit.HOURS);

		for (PermataAddon a : AddonManager.get().getAddons()) {
			if (a instanceof PermataMediaServiceAddon)
				((PermataMediaServiceAddon) a).onServiceCreate(callback);
		}

		// [ABSOLUTE ZERO] Register Global Disconnect & BT Monitor (RECEIVER_EXPORTED for Android Auto broadcasts)
		disconnectReceiver = new BroadcastReceiver() {
			@Override
			public void onReceive(Context context, Intent intent) {
				String action = intent != null ? intent.getAction() : null;
				if (action != null) {
					boolean isBtEvent = android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
							|| android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action);
					String tag = isBtEvent ? "[BT]" : sessionTag();
					Log.i(tag + "[LIFECYCLE] OS Connection Broadcast | action=" + action + ", " + connectionSnapshot());
					if (ACTION_CAR_CONNECTION_UPDATED.equals(action) && callback != null) {
						callback.refreshCarConnection();
					} else {
						evaluateConnectionState();
					}
					if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(action)) {
						lifecycleHandler.removeCallbacks(becomingNoisyRecheckRunnable);
						lifecycleHandler.postDelayed(becomingNoisyRecheckRunnable, 450L);
					}
				}
			}
		};
		IntentFilter disconnectFilter = new IntentFilter();
		disconnectFilter.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
		disconnectFilter.addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED);
		disconnectFilter.addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED);
		disconnectFilter.addAction(ACTION_CAR_CONNECTION_UPDATED);

		ContextCompat.registerReceiver(this, disconnectReceiver, disconnectFilter, ContextCompat.RECEIVER_EXPORTED);

		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
			try {
				AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
				if (am != null) {
					lastKnownBtSinkState = isBluetoothA2dpActive();
					btSinkMonitorCallback = new AudioDeviceCallback() {
						@Override
						public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
							boolean btNow = isBluetoothA2dpActive();
							if (btNow != lastKnownBtSinkState) {
								lastKnownBtSinkState = btNow;
								Log.i("[BT][LIFECYCLE] Audio Sink Connected | " + connectionSnapshot());
								evaluateConnectionState();
							}
						}

						@Override
						public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
							boolean btNow = isBluetoothA2dpActive();
							if (btNow != lastKnownBtSinkState) {
								lastKnownBtSinkState = btNow;
								Log.i("[BT][LIFECYCLE] Audio Sink Disconnected | " + connectionSnapshot());
								evaluateConnectionState();
							}
						}
					};
					am.registerAudioDeviceCallback(btSinkMonitorCallback, lifecycleHandler);
				}
			} catch (Exception ignored) {}
		}
	}

	void onCarConnectionChanged(boolean connected) {
		if (connected) {
			if (isTeardownActive && session != null && !sessionReleased) {
				isTeardownActive = false;
			}
			if (isTeardownActive) return;
			wasCarConnected = true;
			hasEstablishedSession = true;
			if (isHardwareDropCountdownActive) {
				Log.i("[CAR][DECISION] Car Connection Active | " + connectionSnapshot()
						+ " -> action=CANCEL_TEARDOWN_TIMERS");
			}
			clearTeardownTimers();
			restoreStartupStandbyCardIfIdle("car_connected");
		} else {
			if (isTeardownActive) return;
			boolean realDisconnect = wasCarConnected;
			wasCarConnected = false;
			audioFocusHeldByMirroredApp = false;
			PermataApplication app = PermataApplication.get();
			if (realDisconnect && app != null && app.isMirroringMode()) {
				Log.w("[CAR][DECISION] Car Connection Lost During Mirroring | action=FORCE_CLOSE_MIRROR_DISPLAY");
				try {
					MirrorDisplay.close();
				} catch (Exception ignored) {}
			} else if (!realDisconnect && app != null && app.isMirroringMode()) {
				Log.i("[CAR][DECISION] Cold-Start CarConnection=false Ignored During Active Mirroring");
			}
			if (hasEstablishedSession) {
				lifecycleHandler.removeCallbacks(unbindRecheckRunnable);
				lifecycleHandler.postDelayed(unbindRecheckRunnable, 500L);
			}
		}
	}

	// [ABSOLUTE ZERO] Evaluates if the phone has an active Car UI / Mirror Surface / CarConnection / BT link
	private boolean isCarOrBluetoothActive() {
		boolean active = false;
		PermataApplication app = PermataApplication.get();
		if (app != null && app.isConnectedToAuto()) {
			active = true;
		} else if (MirrorDisplay.hasActiveSurface()) {
			active = true;
		} else if (callback != null && callback.isCarConnected()) {
			active = true;
		} else if (isBluetoothA2dpActive()) {
			active = true;
		}

		if (active) hasEstablishedSession = true;
		return active;
	}

	// [ABSOLUTE ZERO] Triggers the 10-second death timer if the hardware connection drops
	private void evaluateConnectionState() {
		boolean activeLink = isCarOrBluetoothActive();
		if (activeLink) {
			hasEstablishedSession = true;
			if (isHardwareDropCountdownActive) {
				Log.i(sessionTag() + "[DECISION] Connection Active | " + connectionSnapshot()
						+ " -> action=CANCEL_TEARDOWN_TIMERS");
			}
			clearTeardownTimers();
		} else {
			if (isPhoneUiForeground()) {
				clearTeardownTimers();
				return;
			}
			if (callback != null && callback.isPlaying()) {
				clearTeardownTimers();
				return;
			}
			// Only trigger the 10-second hardware drop if a session was actually established first
			if (hasEstablishedSession && !isHardwareDropCountdownActive) {
				isHardwareDropCountdownActive = true;
				Log.w(sessionTag() + "[DECISION] Hardware/BT Session Lost | " + connectionSnapshot()
						+ " -> action=START_10S_ABSOLUTE_ZERO_COUNTDOWN");
				lifecycleHandler.removeCallbacks(manualSwipeRunnable);
				lifecycleHandler.removeCallbacks(hardwareDropRunnable);
				lifecycleHandler.postDelayed(hardwareDropRunnable, 10_000);
			}
		}
	}

	void onUiClientAttached() {
		hasActiveRuntimeWork = true;
		isForYouBrowseSession = false;
		if (isTeardownActive) {
			Log.i(sessionTag() + "[LIFECYCLE] PermataMediaService revived for UI client | clearing teardown state");
			isTeardownActive = false;
		}
		clearTeardownTimers();
	}

	// [ABSOLUTE ZERO] The Maximum Destructive Cleanup Protocol
	private void executeNuclearTeardown() {
		executeNuclearTeardown(false);
	}

	private void executeNuclearTeardown(boolean fromOnDestroy) {
		if (!isTeardownActive) {
			isTeardownActive = true;
			wasCarConnected = false;
			anchorDesired = false;
			resumeAnchorOnFocusGain = false;
			audioFocusHeldByMirroredApp = false;
			serviceHoldsAudioFocus = false;
			webAudioPipelinePrimed = false;
			webMediaPaused = false;
			startupStandbyCardActive = false;
			startupStandbyCardApplied = false;
			restoringStandbyCard = false;
			startupStandbyArmedUptimeMs = 0L;
			standbyRestoredSourceType = null;
			lastPublishedStandbyMeta = null;
			lastPublishedStandbySig = null;
			anchorGeneration.incrementAndGet();
			lifecycleHandler.removeCallbacksAndMessages(null);
			isHardwareDropCountdownActive = false;
			Log.w(sessionTag() + "[LIFECYCLE] Nuclear Teardown Executing | " + connectionSnapshot());

			// 1. Force restore physical phone attributes (Brightness, Orientation, Overlays)
			try {
				MirrorDisplay.close();
			} catch (Exception ignored) {}

			// 1b. Finalize any active Cockpit driving trip immediately on car disconnect
			//     so trip history & Car Widget reflect the completed drive right away.
			finalizeActiveTripOnDisconnectReflective(getApplicationContext());

			// 2. Stop any active media engine non-blockingly & release Audio hardware hooks
			if (callback != null) {
				try {
					callback.stopImmediate();
				} catch (Exception ignored) {}
			}
			stopSilentAudioAnchorInternal();
			releaseAudioFocus();

			// 3. Deactivate MediaSession while Service may still be bound.
			// NEVER call session.release() before onDestroy(): releasing a MediaSessionCompat while
			// a client still holds a bound Service kills MediaControllerCompat callbacks permanently.
			if (session != null && !sessionReleased) {
				try {
					session.setPlaybackState(new PlaybackStateCompat.Builder().setState(PlaybackStateCompat.STATE_NONE, 0, 0.0f).build());
					session.setActive(false);
				} catch (Exception ignored) {}
			}

			// 4. Kill auxiliary child services
			try {
				stopService(new Intent(this, my.app.permata.auto.ProjectionService.class));
				stopService(new Intent(this, my.app.permata.auto.XposedEventDispatcherService.class));
			} catch (Exception ignored) {}

			// 5. Purge Foreground State and Notifications
			try {
				stopForeground(true);
			} catch (Exception ignored) {}
			try {
				NotificationManagerCompat.from(this).cancel(NOTIF_ID);
			} catch (Exception ignored) {}

			// 6. Release any stale preserved MainActivity bridge if Phone UI is already destroyed,
			// so stopSelf() can reach onDestroy() cleanly instead of lingering bound in memory.
			if (!fromOnDestroy) {
				MainActivity.releasePreservedServiceBridgeIfInactive();
				stopSelf();
			}
		}

		if (fromOnDestroy && session != null && !sessionReleased) {
			try {
				// [SURGICAL FIX]: Ghost Session Bypass
				// If the car is still physically connected, DO NOT release the session.
				// This prevents the OS from routing steering wheel clicks into a black hole.
				if (!isCarOrBluetoothActive()) {
					session.release();
					sessionReleased = true;
				} else {
					Log.w(sessionTag() + "[DECISION] Ghost Session Bypass | " + connectionSnapshot()
							+ " -> action=KEEP_MEDIASESSION_ALIVE");
				}
			} catch (Exception ignored) {}
		}
	}

	@Override
	public void onDestroy() {
		WeakReference<PermataMediaService> ref = activeServiceRef;
		if (ref != null && ref.get() == this) {
			activeServiceRef = null;
		}
		webAudioPipelinePrimed = false;
		webMediaPaused = false;
		Log.i(sessionTag() + "[LIFECYCLE] PermataMediaService.onDestroy | " + connectionSnapshot());
		isForYouBrowseSession = false;
		clearTeardownTimers();
		lifecycleHandler.removeCallbacksAndMessages(null);
		unregisterCoolwalkMetadataObserver();

		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && btSinkMonitorCallback != null) {
			try {
				AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
				if (am != null) {
					am.unregisterAudioDeviceCallback(btSinkMonitorCallback);
				}
			} catch (Exception ignored) {}
			btSinkMonitorCallback = null;
		}

		if (disconnectReceiver != null) {
			try { unregisterReceiver(disconnectReceiver); } catch (Exception ignored) {}
			disconnectReceiver = null;
		}

		boolean hasEngineOrAudio = (callback != null && (callback.getEngine() != null || callback.isPlaying()))
				|| (silentAudioTrackRef.get() != null) || serviceHoldsAudioFocus;
		if (!hasActiveRuntimeWork && !hasEngineOrAudio) {
			// Lightweight cleanup for passive MediaBrowserService browse probes (both phone & AA):
			// zero Nuclear Teardown IPC churn (skips MirrorDisplay.close(), child stopService(), stopForeground()).
			isTeardownActive = true;
			if (session != null && !sessionReleased) {
				try {
					if (!isCarOrBluetoothActive()) {
						session.setActive(false);
						session.release();
						sessionReleased = true;
					}
				} catch (Exception ignored) {}
			}
			Log.i("[FOR_YOU][LIFECYCLE][" + MODULE_VER + "] Lightweight Idle Browse Cleanup | " + connectionSnapshot());
		} else {
			executeNuclearTeardown(true);
		}
		session = null;

		if (intentReceiver != null) {
			try { unregisterReceiver(intentReceiver); } catch (Exception ignored) {}
			intentReceiver = null;
		}
		if (audioHardwareExecutor != null) {
			audioHardwareExecutor.shutdownNow();
			audioHardwareExecutor = null;
		}
		if (coolwalkArtExecutor != null) {
			coolwalkArtExecutor.shutdownNow();
			coolwalkArtExecutor = null;
		}
		if (pixelCopyThread != null) {
			try { pixelCopyThread.quitSafely(); } catch (Throwable ignored) {}
			pixelCopyThread = null;
			pixelCopyHandler = null;
		}
		PermataApplication.get().getHandler().removeCallbacksAndMessages(null);
		for (PermataAddon a : AddonManager.get().getAddons()) {
			if (a instanceof PermataMediaServiceAddon)
				((PermataMediaServiceAddon) a).onServiceDestroy(callback);
		}
		if (callback != null) {
			callback.close();
			callback = null;
		}
		lib = null;
		focusChangeListener = null;
		super.onDestroy();
	}

	@Override
	public void onTaskRemoved(Intent rootIntent) {
		super.onTaskRemoved(rootIntent);

		// If swiped away but still connected to car/BT or actively playing, survive!
		if (isCarOrBluetoothActive()
				|| (callback != null && callback.isPlaying())) {
			Log.i(sessionTag() + "[DECISION] onTaskRemoved | " + connectionSnapshot()
					+ " -> action=PRESERVE_AUDIO_SESSION");
			return;
		}

		Log.w("[SVC][DECISION] onTaskRemoved | " + connectionSnapshot()
				+ " -> action=START_6S_ABSOLUTE_ZERO_COUNTDOWN");
		clearTeardownTimers();
		lifecycleHandler.postDelayed(manualSwipeRunnable, 6_000);
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		if (intent != null) {
			String action = intent.getAction();
			if (action != null && !ACTION_FORCE_SHUTDOWN.equals(action)) {
				hasActiveRuntimeWork = true;
			}

			if (ACTION_HIJACK_FOCUS.equals(action)) {
				boolean wasTeardown = isTeardownActive;
				isCarOrBluetoothActive();
				// Cancel Absolute Zero shutdown and revive session if focus is requested again
				isTeardownActive = false;
				clearTeardownTimers();

				long nowHijack = SystemClock.uptimeMillis();
				long prevHijack = lastHijackFocusTime.get();
				boolean alreadyAnchored = anchorDesired || webAudioPipelinePrimed || isActiveEnginePlayingForCar();
				if (!wasTeardown && alreadyAnchored && prevHijack > 0L
						&& (nowHijack - prevHijack) < HIJACK_FOCUS_DEBOUNCE_MS) {
					Log.i(sessionTag() + "[LIFECYCLE][" + MODULE_VER + "] onStartCommand | action=HIJACK_FOCUS_COALESCED("
							+ (nowHijack - prevHijack) + "ms), " + connectionSnapshot());
				} else {
					lastHijackFocusTime.set(nowHijack);
					if (callback != null) {
						callback.cancelPendingPrepare();
					}
					Log.i(sessionTag() + "[LIFECYCLE] onStartCommand | action=HIJACK_FOCUS, " + connectionSnapshot());
					hijackCarAudioAndSteering();
				}
			} else if (!isTeardownActive) {
				if (ACTION_FORCE_SHUTDOWN.equals(action)) {
					// Prevent accidental suicide if a Car UI / Mirror / CarConnection / BT session is still active
					if (isCarOrBluetoothActive()) {
						Log.i(sessionTag() + "[DECISION] FORCE_SHUTDOWN Blocked | " + connectionSnapshot()
								+ " -> action=PRESERVE_CAR_BT_SESSION");
						return START_NOT_STICKY;
					}
					Log.i("[SVC][DECISION] FORCE_SHUTDOWN Accepted | " + connectionSnapshot()
							+ " -> action=NUCLEAR_TEARDOWN");
					executeNuclearTeardown();
					return START_NOT_STICKY;
				} else if (ACTION_RECLAIM_SESSION.equals(action)) {
					if (isCallOrRingtoneActive() || isActiveEnginePlayingForCar()) {
						Log.i(sessionTag() + "[AUDIO] onStartCommand | action=RECLAIM_SESSION_SKIPPED");
					} else if (!isWebAnchorSessionPlaying()) {
						if (callback != null) {
							callback.cancelPendingPrepare();
						}
						Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] onStartCommand | action=RECLAIM_SESSION");
						ensureWebAnchorSessionPlaying();
					}
				} else if (ACTION_AGGRESSIVE_RECLAIM.equals(action)) {
					if (isCallOrRingtoneActive()) {
						Log.i(sessionTag() + "[DECISION] Aggressive Reclaim Blocked | reason=CALL_OR_RINGTONE_ACTIVE");
					} else {
						if (callback != null) {
							if (callback.getEngine() != null) {
								callback.stopEngineForAnchorTransfer();
							} else {
								callback.cancelPendingPrepare();
							}
						}
						if (isCarOrBluetoothActive()) {
							clearTeardownTimers();
						}
						Log.i(sessionTag() + "[AUDIO] onStartCommand | action=AGGRESSIVE_RECLAIM");
						if (session != null) {
							applyAnchorMetadataIfNeeded();
							session.setActive(true);
							updatePlaybackState(STATE_PLAYING);
						}
						forceAggressiveReclaim();
					}
				} else if (ACTION_PREPARE_WEB_MEDIA_AUDIO.equals(action)) {
					onPrepareWebMediaAudio();
				} else if (ACTION_WEB_MEDIA_PLAYING.equals(action)) {
					onWebMediaPlaying();
				} else if (ACTION_WEB_MEDIA_PAUSED.equals(action)) {
					onWebMediaPaused();
				}
			}
		}
		if (session != null) {
			MediaButtonReceiver.handleIntent(session, intent);
		}
		return super.onStartCommand(intent, flags, startId);
	}

	public static void requestFocusAndAnchor(Context context) {
		try {
			Intent hijackIntent = new Intent(context, PermataMediaService.class);
			hijackIntent.setAction(ACTION_HIJACK_FOCUS);
			context.startService(hijackIntent);
		} catch (Exception e) {
			Log.e(e, "PermataMediaService: Failed static requestFocusAndAnchor.");
		}
	}

	/**
	 * Releases any pre-existing Cockpit silent AudioTrack & AUDIOFOCUS_GAIN before an external
	 * web page (e.g. Douyin/TikTok) starts playback, so Chromium opens its 48kHz hardware audio
	 * sink FIRST without focus-loss collision or Android Auto buffer desync.
	 */
	public static void prepareWebMediaAudio(Context context) {
		try {
			Intent intent = new Intent(context, PermataMediaService.class);
			intent.setAction(ACTION_PREPARE_WEB_MEDIA_AUDIO);
			context.startService(intent);
		} catch (Exception e) {
			Log.w(e, "PermataMediaService: Failed static prepareWebMediaAudio.");
		}
	}

	/**
	 * Yields the 16kHz Silent AudioTrack off the main thread while a native PCM engine
	 * (e.g., ExoPlayerEngine for IPTV/radio/local MP3) streams real audio and owns MediaSessionCompat.
	 */
	void clearWebAudioPipelinePrimedForNativePlayback() {
		lifecycleHandler.removeCallbacks(delayedWebAnchorRunnable);
		lifecycleHandler.removeCallbacks(delayedPausedAnchorRunnable);
		webAudioPipelinePrimed = false;
		webMediaPaused = false;
		latestWebMediaSnapshotRef.set(null);
	}

	/**
	 * Called by WebBrowserFragment.onDestroyView() when the active browserWebView is torn down
	 * (e.g., Android Auto disconnect), preventing stale WEB_PLAYBACK_ACTIVE from blocking the
	 * Silent Anchor on the next cold Car reconnect.
	 */
	public static void onWebHostNavigated(@Nullable String url) {
		if (url == null) return;
		try {
			String host = Uri.parse(url).getHost();
			if (host == null || host.isEmpty()) return;
			host = host.toLowerCase(java.util.Locale.US);
			if (host.startsWith("www.")) host = host.substring(4);
			if (host.startsWith("m.")) host = host.substring(2);
			String prev = lastWebHost;
			if (!prev.isEmpty() && !prev.equals(host)) {
				latestWebMediaSnapshotRef.set(null);
				WeakReference<PermataMediaService> ref = activeServiceRef;
				PermataMediaService svc = (ref != null) ? ref.get() : null;
				if (svc != null) {
					svc.lastPublishedWebSnapRef.set(null);
					svc.lastWebTrackIdentity = null;
				}
			}
			String prevFam = extractHostFamilySimple(lastWebHost);
			String nextFam = extractHostFamilySimple(host);
			if (!prevFam.isEmpty() && !nextFam.isEmpty() && !prevFam.equals(nextFam)) {
				lastWebExactUrl = "";
				lastWebFeedUrl = "";
				lastWebExactPlatform = "";
				lastWebPositionMs = 0L;
				lastWebExactDurationMs = -1L;
			}
			lastWebHost = host;
			if (url.startsWith("http://") || url.startsWith("https://")) {
				lastWebFullUrl = url;
			}
		} catch (Throwable ignored) {}
	}

	public static void clearWebMediaStateOnDestroy() {
		latestWebMediaSnapshotRef.set(null);
		lastWebHost = "";
		WeakReference<PermataMediaService> ref = activeServiceRef;
		PermataMediaService svc = (ref != null) ? ref.get() : null;
		if (svc != null) {
			svc.lifecycleHandler.removeCallbacks(svc.delayedWebAnchorRunnable);
			svc.lifecycleHandler.removeCallbacks(svc.delayedPausedAnchorRunnable);
			svc.webAudioPipelinePrimed = false;
			svc.webMediaPaused = false;
		}
	}

	/**
	 * Returns true when Permata Auto has active Car playback (WebBrowser Douyin/TikTok/IG/FB,
	 * YouTube, or ExoPlayer/IPTV) running in Coolwalk split-screen or background.
	 */
	public static boolean isActiveCarMediaPlaying() {
		WeakReference<PermataMediaService> ref = activeServiceRef;
		PermataMediaService svc = (ref != null) ? ref.get() : null;
		if (svc == null || svc.isTeardownActive) return false;
		if (svc.isActiveEnginePlayingForCar()) return true;
		return svc.webAudioPipelinePrimed && !svc.webMediaPaused
				&& PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB
				&& hasLiveBrowserWebPage();
	}

	private static boolean hasLiveBrowserWebPage() {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			Object res = cls.getMethod("hasLiveBrowserWebPage").invoke(null);
			return Boolean.TRUE.equals(res);
		} catch (Throwable ignored) {
			return false;
		}
	}

	void pauseSilentAudioAnchorForNativePlayback() {
		if (isTeardownActive) return;
		lifecycleHandler.removeCallbacks(delayedWebAnchorRunnable);
		lifecycleHandler.removeCallbacks(delayedPausedAnchorRunnable);
		anchorDesired = false;
		resumeAnchorOnFocusGain = false;
		audioFocusHeldByMirroredApp = false;
		serviceHoldsAudioFocus = false;
		webAudioPipelinePrimed = false;
		webMediaPaused = false;
		final long gen = anchorGeneration.incrementAndGet();
		AudioTrack existing = silentAudioTrackRef.get();
		if (existing == null) return;
		if (audioHardwareExecutor == null || audioHardwareExecutor.isShutdown()) return;

		try {
			audioHardwareExecutor.execute(() -> {
				if (anchorGeneration.get() != gen) return;
				stopSilentAudioAnchorInternal();
			});
		} catch (Exception ignored) {}
	}

	/**
	 * Starts or keeps the 16kHz Silent AudioTrack alive off the main thread WITHOUT requesting
	 * OS AUDIOFOCUS_GAIN, so active WebView or mirrored-app playback is never muted or ducked.
	 */
	private void ensureSilentAudioAnchorRunning() {
		if (isTeardownActive) return;
		if (audioHardwareExecutor == null || audioHardwareExecutor.isShutdown()) return;
		anchorDesired = true;
		resumeAnchorOnFocusGain = false;
		final long gen = anchorGeneration.incrementAndGet();

		try {
			audioHardwareExecutor.execute(() -> {
				if (isTeardownActive || !anchorDesired || anchorGeneration.get() != gen) return;
				startSilentAudioAnchorInternal(gen);
			});
		} catch (Exception ignored) {}
	}

	private void stopSilentAudioAnchorAsync() {
		anchorDesired = false;
		final long gen = anchorGeneration.incrementAndGet();
		AudioTrack existing = silentAudioTrackRef.get();
		if (existing == null) return;
		if (audioHardwareExecutor == null || audioHardwareExecutor.isShutdown()) return;

		try {
			audioHardwareExecutor.execute(() -> {
				if (anchorGeneration.get() != gen) return;
				stopSilentAudioAnchorInternal();
			});
		} catch (Exception ignored) {}
	}

	/**
	 * Keeps Android Auto latched onto the USAGE_MEDIA bus and preserves steering-wheel
	 * MediaSession routing for stubborn mirrored apps (e.g. TikTok) WITHOUT pulsing
	 * AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, which causes IHU volume controls to treat
	 * audio as Navigation/Guidance or duck playback.
	 */
	private void forceAggressiveReclaim() {
		if (audioHardwareExecutor == null || audioHardwareExecutor.isShutdown()) return;
		if (isTeardownActive) return;

		long now = SystemClock.uptimeMillis();
		long prev = lastAggressiveReclaimTime.get();
		long elapsed = now - prev;
		if (elapsed < AGGRESSIVE_RECLAIM_COOLDOWN_MS) {
			Log.i(sessionTag() + "[AUDIO] Aggressive Reclaim Skipped | reason=COOLDOWN_ACTIVE(" + elapsed + "ms)");
			return;
		}
		if (!lastAggressiveReclaimTime.compareAndSet(prev, now)) {
			return;
		}

		anchorDesired = true;
		resumeAnchorOnFocusGain = false;
		final long gen = anchorGeneration.incrementAndGet();

		try {
			audioHardwareExecutor.execute(() -> {
				if (isTeardownActive || !anchorDesired || anchorGeneration.get() != gen) return;
				Log.i(sessionTag() + "[AUDIO] Aggressive Reclaim | action=ENSURE_MEDIA_ANCHOR_NO_DUCK");
				startSilentAudioAnchorInternal(gen);
			});
		} catch (Exception rejectedExecution) {
			Log.e(rejectedExecution, "Aggressive execution queue rejected task.");
		}
	}

	private boolean isPermataForegroundForWebMedia() {
		if (isCarUiForeground() || isPhoneUiForeground()) return true;
		PermataApplication app = PermataApplication.get();
		if (app != null && app.isConnectedToAuto() && !app.isMirroringMode()) return true;
		String activePkg = AccessibilityEventDispatcherService.getLastActivePackage();
		return activePkg != null && (activePkg.startsWith("my.app.permata")
				|| activePkg.equals("com.google.android.projection.gearhead"));
	}

	private void onPrepareWebMediaAudio() {
		if (isTeardownActive || isCallOrRingtoneActive()) return;
		if (isActiveEnginePlayingForCar()) return;
		if (!isCarOrBluetoothActive()) return;

		lifecycleHandler.removeCallbacks(delayedWebAnchorRunnable);
		lifecycleHandler.removeCallbacks(delayedPausedAnchorRunnable);
		boolean hadFocusOrTrack = serviceHoldsAudioFocus || (silentAudioTrackRef.get() != null);
		if (!webMediaPaused) {
			webAudioPipelinePrimed = true;
		}
		if (!hadFocusOrTrack) return;

		Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] Preparing Clean WebView Audio Sink | " + connectionSnapshot()
				+ " -> action=YIELD_PRE_WEB_ANCHOR_AND_FOCUS");
		resumeAnchorOnFocusGain = false;
		stopSilentAudioAnchorAsync();
		releaseAudioFocus();
		if (session != null) {
			applyAnchorMetadataIfNeeded();
			session.setActive(true);
			updatePlaybackState(webMediaPaused ? STATE_PAUSED : STATE_PLAYING);
		}
	}

	private void onWebMediaPlaying() {
		if (isTeardownActive || isCallOrRingtoneActive()) return;

		if (!isPermataForegroundForWebMedia()) {
			String activePkg = AccessibilityEventDispatcherService.getLastActivePackage();
			Log.i(sessionTag() + "[DECISION] WebMedia PLAY Blocked | activePkg=" + activePkg);
			return;
		}

		audioFocusHeldByMirroredApp = false;

		// Enforce single active in-app audio producer: stop any background ExoPlayer or YouTube
		// engine cleanly without deactivating MediaSessionCompat.
		if (callback != null) {
			if (callback.getEngine() != null) {
				Log.i(sessionTag() + "[AUDIO] Stopping Background Engine Before WebMedia | reason=SINGLE_PRODUCER_ENFORCED");
				callback.stopEngineForAnchorTransfer();
			} else {
				callback.cancelPendingPrepare();
			}
		}

		PermataApplication app = PermataApplication.get();
		if (app != null && app.isMirroringMode() && app.isConnectedToAuto()) {
			MirrorDisplay.shutdownForCarMedia();
		}

		lifecycleHandler.removeCallbacks(delayedPausedAnchorRunnable);
		lifecycleHandler.removeCallbacks(webPauseDebounceRunnable);
		webPausePending = false;
		webMediaPaused = false;
		startupStandbyCardActive = false;
		standbyRestoredSourceType = null;
		lastPublishedStandbyMeta = null;
		lastPublishedStandbySig = null;

		if (isCarOrBluetoothActive()) {
			lifecycleHandler.removeCallbacks(delayedWebAnchorRunnable);
			// Keep Chromium WebView as the SOLE active USAGE_MEDIA AudioTrack during active playback
			// (same single-producer architecture as ExoPlayerEngine): opening a second Silent AudioTrack
			// mid-stream triggers AudioFlinger mixer reconfiguration and permanent Douyin A/V desync.
			// MediaSessionCompat remains active in STATE_PLAYING for steering-wheel routing.
			webAudioPipelinePrimed = true;
			resumeAnchorOnFocusGain = false;
			boolean hadStaleAnchor = serviceHoldsAudioFocus || (silentAudioTrackRef.get() != null);
			if (hadStaleAnchor) {
				Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] WebMedia PLAYING | " + connectionSnapshot()
						+ " -> action=YIELD_ANCHOR_TO_WEB_PLAYBACK");
				stopSilentAudioAnchorAsync();
				releaseAudioFocus();
			} else {
				Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] WebMedia PLAYING | " + connectionSnapshot()
						+ " -> action=SOLE_WEB_AUDIO_STREAM_ACTIVE");
			}
		} else {
			Log.i("[PHONE][AUDIO] WebMedia PLAYING | " + connectionSnapshot()
					+ " -> action=YIELD_AUDIO_FOCUS_TO_WEBVIEW");
			resumeAnchorOnFocusGain = false;
			stopSilentAudioAnchorAsync();
			releaseAudioFocus();
		}

		if (isCarOrBluetoothActive()) {
			notifyCockpitBgMediaYieldReflective(2000L);
		}
		ensureWebAnchorSessionPlaying();
		WebMediaSnapshot pendingSnap = latestWebMediaSnapshotRef.get();
		if (pendingSnap != null && pendingSnap != lastPublishedWebSnapRef.get()) {
			scheduleCoalescedWebMediaSnapshot(pendingSnap);
		}
	}

	private void onWebMediaPaused() {
		if (isTeardownActive || isCallOrRingtoneActive()) return;

		if (!isPermataForegroundForWebMedia()) {
			String activePkg = AccessibilityEventDispatcherService.getLastActivePackage();
			Log.i(sessionTag() + "[DECISION] WebMedia PAUSE Blocked | activePkg=" + activePkg);
			return;
		}

		lifecycleHandler.removeCallbacks(delayedWebAnchorRunnable);
		lifecycleHandler.removeCallbacks(delayedPausedAnchorRunnable);
		lifecycleHandler.removeCallbacks(webPauseDebounceRunnable);

		// Debounce brief TikTok/Douyin/Reels auto-scroll transitions where the outgoing <video>
		// fires pause 150-650ms before the incoming <video> starts playing.
		if (isCarOrBluetoothActive() && !isActiveEnginePlayingForCar()
				&& PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB
				&& hasLiveBrowserWebPage()) {
			webPausePending = true;
			lifecycleHandler.postDelayed(webPauseDebounceRunnable, WEB_PAUSE_DEBOUNCE_MS);
			return;
		}

		webPausePending = false;
		applyWebMediaPausedStateNow();
	}

	private void applyWebMediaPausedStateNow() {
		if (isTeardownActive || isCallOrRingtoneActive()) return;
		webAudioPipelinePrimed = false;
		webMediaPaused = true;
		if (!isCarOrBluetoothActive() || isActiveEnginePlayingForCar()
				|| PermataApplication.getMediaCrown() != PermataApplication.CROWN_WEB) {
			return;
		}

		// Report genuine STATE_PAUSED (0.0f speed) on the active MediaSessionCompat so Android Auto
		// stops retrying KEYCODE_MEDIA_PAUSE every 1s during genuine pauses or Google Maps prompts.
		if (session != null) {
			applyAnchorMetadataIfNeeded();
			session.setActive(true);
			updatePlaybackState(STATE_PAUSED);
		}

		PermataApplication app = PermataApplication.get();
		boolean autoConnected = (app != null && app.isConnectedToAuto())
				|| (callback != null && callback.isCarConnected());
		boolean mirroring = (app != null && app.isMirroringMode());

		if (autoConnected && !mirroring) {
			// On Android Auto, active MediaSession in STATE_PAUSED already keeps steering keys routed.
			// Leaving Silent AudioTrack off prevents LOSS_TRANSIENT thrash & Focus LOSS on web resume.
			resumeAnchorOnFocusGain = false;
			if (silentAudioTrackRef.get() != null) stopSilentAudioAnchorAsync();
			if (serviceHoldsAudioFocus) releaseAudioFocus();
			Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] WebMedia PAUSED | action=STATE_PAUSED_NO_SILENT_ANCHOR");
		} else {
			Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] WebMedia PAUSED | action=STATE_PAUSED_SCHEDULE_BT_ANCHOR(5s)");
			lifecycleHandler.postDelayed(delayedPausedAnchorRunnable, 5000L);
		}
	}

	private void hijackCarAudioAndSteering() {
		if (audioHardwareExecutor == null || audioHardwareExecutor.isShutdown()) return;
		if (isTeardownActive || isCallOrRingtoneActive()) return;

		if (isActiveEnginePlayingForCar()) {
			Log.i(sessionTag() + "[DECISION] Silent Anchor Skipped | reason=ACTIVE_ENGINE_PLAYING");
			return;
		}

		PermataApplication app = PermataApplication.get();
		boolean mirroring = (app != null) && app.isMirroringMode();
		if (!mirroring) {
			audioFocusHeldByMirroredApp = false;
		}

		// Protect active WebBrowser playback (Douyin/TikTok/Reels) from MainCarActivity.onResume HIJACK_FOCUS
		// even when user navigated to Cockpit/YouTube/IPTV or switched Coolwalk layout — ONLY while web audio
		// is actively primed/playing AND a real web page is still alive (so onWebMediaPaused() can re-engage
		// Silent Anchor on genuine pause while preventing stale state from blocking cold-boot anchor).
		if (!mirroring && webAudioPipelinePrimed) {
			if (hasLiveBrowserWebPage()) {
				Log.i(sessionTag() + "[DECISION][" + MODULE_VER + "] Silent Anchor Skipped | reason=WEB_PLAYBACK_ACTIVE");
				ensureWebAnchorSessionPlaying();
				return;
			}
			Log.i(sessionTag() + "[DECISION][" + MODULE_VER + "] Clearing Stale Web Playback State | reason=NO_LIVE_WEB_PAGE");
			lifecycleHandler.removeCallbacks(delayedWebAnchorRunnable);
			webAudioPipelinePrimed = false;
			if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB) {
				PermataApplication.setMediaCrown(PermataApplication.CROWN_IPTV);
			}
		} else if (!mirroring && PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB && !hasLiveBrowserWebPage()) {
			Log.i(sessionTag() + "[DECISION][" + MODULE_VER + "] Clearing Stale Web Crown | reason=NO_LIVE_WEB_PAGE");
			PermataApplication.setMediaCrown(PermataApplication.CROWN_IPTV);
		}

		// Protect a paused external webpage (Douyin/TikTok/IG/FB) when returning to Car UI:
		// keep MediaSession active in STATE_PAUSED without starting Silent AudioTrack, so resuming
		// playback never triggers Focus LOSS overlap or AA 1Hz PAUSE retries.
		if (!mirroring && webMediaPaused && hasLiveBrowserWebPage() && isExternalWebPageForegroundInCar()) {
			Log.i(sessionTag() + "[DECISION][" + MODULE_VER + "] Silent Anchor Skipped | reason=PAUSED_WEB_MEDIA_PRESERVED");
			if (session != null) {
				applyAnchorMetadataIfNeeded();
				session.setActive(true);
				updatePlaybackState(STATE_PAUSED);
			}
			return;
		}
		if (!isExternalWebPageForegroundInCar()) {
			webMediaPaused = false;
		}

		// Protect a paused native/YouTube engine when returning to Car UI (not WebBrowser)
		if (!mirroring && isCarUiForeground() && (callback != null) && (callback.getEngine() != null)
				&& !isWebBrowserTabForegroundInCar()) {
			Log.i(sessionTag() + "[DECISION] Silent Anchor Skipped | reason=PAUSED_ENGINE_PRESERVED");
			return;
		}

		if (mirroring && !isCarUiForeground() && (callback != null) && (callback.getEngine() != null)) {
			Log.i(sessionTag() + "[AUDIO] Stopping Active Engine Before Mirror Anchor | reason=PREVENT_ASYNC_SESSION_DEACTIVATE");
			try {
				callback.stopEngineForAnchorTransfer();
			} catch (Exception ignored) {}
		} else if (callback != null) {
			callback.cancelPendingPrepare();
		}

		if (!mirroring && startupStandbyCardActive && !isActiveEnginePlayingForCar()
				&& !webAudioPipelinePrimed && !hasLiveBrowserWebPage()) {
			Log.i(sessionTag() + "[DECISION][" + MODULE_VER + "] Silent Anchor Skipped | reason=STANDBY_CARD_PRESERVED");
			if (session != null && !sessionReleased) {
				session.setActive(true);
				updatePlaybackStateStandbyPaused();
			}
			return;
		}

		if (session != null) {
			applyAnchorMetadataIfNeeded();
			session.setActive(true);
			updatePlaybackState(STATE_PLAYING);
		}

		// Prevent permanent auto-ducking during FS <-> Split mirror handoffs when a mirrored app
		// is already playing: keep the USAGE_MEDIA silent anchor alive without stealing OS focus.
		if (mirroring && !isCarUiForeground() && audioFocusHeldByMirroredApp && MirrorDisplay.hasActiveSurface()) {
			Log.i(sessionTag() + "[DECISION] Focus Request Skipped | reason=MIRRORED_APP_PLAYING_PREVENT_DUCK"
					+ " -> action=KEEP_MEDIA_ANCHOR_ONLY");
			ensureSilentAudioAnchorRunning();
			return;
		}

		lifecycleHandler.removeCallbacks(delayedWebAnchorRunnable);
		webAudioPipelinePrimed = false;
		AudioTrack liveTrack = silentAudioTrackRef.get();
		if (serviceHoldsAudioFocus && anchorDesired && liveTrack != null
				&& liveTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
			return;
		}
		anchorDesired = true;
		resumeAnchorOnFocusGain = false;
		final long gen = anchorGeneration.incrementAndGet();

		try {
			audioHardwareExecutor.execute(() -> {
				if (isTeardownActive || !anchorDesired || anchorGeneration.get() != gen) return;
				try {
					AudioManager audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
					if (audioManager != null) {
						if (focusChangeListener == null) {
							focusChangeListener = focusChange -> {
								if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
									serviceHoldsAudioFocus = false;
									resumeAnchorOnFocusGain = false;
									PermataApplication currentApp = PermataApplication.get();
									boolean bgMirroring = (currentApp != null && currentApp.isMirroringMode() && !isCarUiForeground());
									if (bgMirroring) {
										audioFocusHeldByMirroredApp = true;
									} else if (silentAudioTrackRef.get() != null) {
										// Never leave a zombie Silent AudioTrack streaming after OS focus loss
										stopSilentAudioAnchorAsync();
									}
									Log.w(sessionTag() + "[AUDIO] Focus Changed | state=LOSS");
								} else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
									PermataApplication currentApp = PermataApplication.get();
									boolean keepForStubbornMirror = !isCallOrRingtoneActive()
											&& currentApp != null && currentApp.isMirroringMode()
											&& AccessibilityEventDispatcherService.isStubbornAppStrictlyVisible();
									if (keepForStubbornMirror) {
										Log.i(sessionTag() + "[AUDIO] Focus Changed | state=LOSS_TRANSIENT"
												+ " -> action=KEEP_MEDIA_ANCHOR_FOR_STUBBORN_APP");
									} else {
										Log.i(sessionTag() + "[AUDIO] Focus Changed | state=LOSS_TRANSIENT"
												+ " -> action=PAUSE_SILENT_ANCHOR");
										resumeAnchorOnFocusGain = anchorDesired && !webMediaPaused;
										stopSilentAudioAnchorAsync();
										if (session != null && !isTeardownActive && isWebAnchorMetadataActive()) {
											updatePlaybackState(STATE_PAUSED);
										}
									}
								} else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
									Log.i(sessionTag() + "[AUDIO] Focus Changed | state=LOSS_TRANSIENT_CAN_DUCK");
								} else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
									audioFocusHeldByMirroredApp = false;
									if (isTeardownActive || isCallOrRingtoneActive()) return;
									if (isActiveEnginePlayingForCar()) {
										resumeAnchorOnFocusGain = false;
										Log.i(sessionTag() + "[AUDIO] Focus Changed | state=GAIN -> action=SKIP_REANCHOR_ENGINE_PLAYING");
										return;
									}
									if (webMediaPaused) {
										resumeAnchorOnFocusGain = false;
										Log.i(sessionTag() + "[AUDIO] Focus Changed | state=GAIN -> action=KEEP_PAUSED_WEB_STATE");
										if (session != null && !isTeardownActive && isWebAnchorMetadataActive()) {
											session.setActive(true);
											updatePlaybackState(STATE_PAUSED);
										}
										return;
									}
									Log.i(sessionTag() + "[AUDIO] Focus Changed | state=GAIN -> action=REANCHOR_SESSION");
									if (resumeAnchorOnFocusGain && isCarOrBluetoothActive()) {
										resumeAnchorOnFocusGain = false;
										ensureSilentAudioAnchorRunning();
									}
									if (session != null && !isTeardownActive && isWebAnchorMetadataActive()) {
										session.setActive(true);
										updatePlaybackState(STATE_PLAYING);
									}
								}
							};
						}

						if (!serviceHoldsAudioFocus) {
							Log.i(sessionTag() + "[AUDIO] Requesting AUDIOFOCUS_GAIN for Silent Anchor | " + connectionSnapshot());
							if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
								if (audioFocusRequestOreo == null) {
									AudioAttributes playbackAttributes = new AudioAttributes.Builder()
											.setUsage(AudioAttributes.USAGE_MEDIA)
											.setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
											.build();
									audioFocusRequestOreo = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
											.setAudioAttributes(playbackAttributes)
											.setAcceptsDelayedFocusGain(true)
											.setWillPauseWhenDucked(false)
											.setOnAudioFocusChangeListener(focusChangeListener)
											.build();
								}
								int res = audioManager.requestAudioFocus(audioFocusRequestOreo);
								serviceHoldsAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
							} else {
								//noinspection deprecation
								int res = audioManager.requestAudioFocus(
										focusChangeListener,
										AudioManager.STREAM_MUSIC,
										AudioManager.AUDIOFOCUS_GAIN
								);
								serviceHoldsAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
							}
						}
					}

					if (isTeardownActive || !anchorDesired || anchorGeneration.get() != gen) return;
					startSilentAudioAnchorInternal(gen);
				} catch (Exception t) {
					Log.e(t, "PermataMediaService: Audio Hardware thread encountered an exception.");
				}
			});
		} catch (Exception rejectedExecution) {
			Log.e(rejectedExecution, "PermataMediaService: Audio execution queue rejected task.");
		}
	}

	private void startSilentAudioAnchorInternal(long expectedGen) {
		try {
			if (isTeardownActive || !anchorDesired || anchorGeneration.get() != expectedGen) return;

			synchronized (audioLock) {
				AudioTrack existing = silentAudioTrackRef.get();
				if (existing != null && existing.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
					return;
				}
			}

			// Match Chromium WebView & Android Auto native mixer rate (48kHz Stereo)
			// to eliminate AudioFlinger resampling jitter and A/V sync drift.
			int sampleRate = 48000;
			try {
				AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
				if (am != null) {
					String rateProp = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
					if (rateProp != null) {
						int parsed = Integer.parseInt(rateProp);
						if (parsed >= 16000 && parsed <= 48000) sampleRate = parsed;
					}
				}
			} catch (Exception ignored) {}

			int frameCount = sampleRate / 2; // 500ms static silent loop
			int bufferSize = frameCount * 4; // 16-bit stereo = 4 bytes/frame (96 KB @ 48kHz)

			AudioAttributes attrs = new AudioAttributes.Builder()
					.setUsage(AudioAttributes.USAGE_MEDIA)
					.setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
					.build();
			AudioFormat format = new AudioFormat.Builder()
					.setSampleRate(sampleRate)
					.setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
					.setEncoding(AudioFormat.ENCODING_PCM_16BIT)
					.build();

			AudioTrack newTrack = new AudioTrack(
					attrs,
					format,
					bufferSize,
					AudioTrack.MODE_STATIC,
					AudioManager.AUDIO_SESSION_ID_GENERATE
			);

			byte[] silentBuffer = new byte[bufferSize];
			newTrack.write(silentBuffer, 0, silentBuffer.length);
			newTrack.setLoopPoints(0, frameCount, -1);

			synchronized (audioLock) {
				if (isTeardownActive || !anchorDesired || anchorGeneration.get() != expectedGen) {
					try { newTrack.release(); } catch (Exception ignored) {}
					return;
				}

				AudioTrack existing = silentAudioTrackRef.get();
				if (existing != null && existing.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
					try { newTrack.release(); } catch (Exception ignored) {}
					return;
				}

				newTrack.play();
				AudioTrack oldTrack = silentAudioTrackRef.getAndSet(newTrack);
				if (oldTrack != null) {
					try { oldTrack.stop(); } catch (Exception ignored) {}
					try { oldTrack.release(); } catch (Exception ignored) {}
				}
				Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] Silent AudioTrack Started (" + (sampleRate / 1000) + "kHz Stereo USAGE_MEDIA)");
			}
		} catch (Exception ignored) {}
	}

	private void releaseAudioFocus() {
		audioFocusHeldByMirroredApp = false;
		serviceHoldsAudioFocus = false;
		if (focusChangeListener != null) {
			try {
				AudioManager audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
				if (audioManager != null) {
					if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequestOreo != null) {
						audioManager.abandonAudioFocusRequest(audioFocusRequestOreo);
					} else {
						//noinspection deprecation
						audioManager.abandonAudioFocus(focusChangeListener);
					}
					Log.i(sessionTag() + "[AUDIO] OS Audio Focus Abandoned");
				}
			} catch (Exception ignored) {}
		}
	}

	private void stopSilentAudioAnchorInternal() {
		synchronized (audioLock) {
			AudioTrack track = silentAudioTrackRef.getAndSet(null);
			if (track != null) {
				try {
					track.stop();
				} catch (Exception ignored) {}
				try {
					track.release();
					Log.i(sessionTag() + "[AUDIO] Silent AudioTrack Stopped");
				} catch (Exception ignored) {}
			}
		}
	}

	private boolean isWebAnchorSessionPlaying() {
		if (session == null || !session.isActive() || !isWebAnchorMetadataActive()) return false;
		try {
			MediaControllerCompat ctrl = session.getController();
			PlaybackStateCompat pb = (ctrl != null) ? ctrl.getPlaybackState() : null;
			return pb != null && pb.getState() == STATE_PLAYING;
		} catch (Exception ignored) {
			return false;
		}
	}

	private void ensureWebAnchorSessionPlaying() {
		if (session == null || isWebAnchorSessionPlaying()) return;
		applyAnchorMetadataIfNeeded();
		session.setActive(true);
		updatePlaybackState(STATE_PLAYING);
	}

	private void updatePlaybackState(int state) {
		WebMediaSnapshot snap = latestWebMediaSnapshotRef.get();
		long pos = PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN;
		if (snap != null && snap.durationMs > 0L && snap.positionMs >= 0L) {
			long elapsed = (state == STATE_PLAYING) ? Math.max(0L, SystemClock.uptimeMillis() - snap.timestampMs) : 0L;
			pos = Math.min(snap.durationMs, snap.positionMs + elapsed);
		}
		updatePlaybackState(state, pos);
	}

	private void updatePlaybackState(int state, long positionMs) {
		if (session == null) return;
		boolean cinemaActive = isWebCinemaModeActiveReflective();
		PlaybackStateCompat.CustomAction audioFlushAction = new PlaybackStateCompat.CustomAction.Builder(
				ACTION_AA_AUDIO_FLUSH, "Audio Sync", R.drawable.refresh).build();
		PlaybackStateCompat.CustomAction cinemaAction = new PlaybackStateCompat.CustomAction.Builder(
				ACTION_AA_CINEMA_TOGGLE,
				cinemaActive ? "Exit Cinema" : "Cinema Mode",
				cinemaActive ? R.drawable.fullscreen_exit : R.drawable.fullscreen).build();

		PlaybackStateCompat.Builder stateBuilder = new PlaybackStateCompat.Builder()
				.setActions(PlaybackStateCompat.ACTION_PLAY |
						PlaybackStateCompat.ACTION_PAUSE |
						PlaybackStateCompat.ACTION_SKIP_TO_NEXT |
						PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS |
						PlaybackStateCompat.ACTION_STOP)
				.addCustomAction(audioFlushAction)
				.addCustomAction(cinemaAction)
				.setState(state, positionMs, (state == STATE_PLAYING) ? 1.0f : 0.0f);
		session.setPlaybackState(stateBuilder.build());
	}

	public static void refreshMediaCardActions() {
		WeakReference<PermataMediaService> ref = activeServiceRef;
		PermataMediaService svc = (ref != null) ? ref.get() : null;
		if (svc == null) return;
		svc.lifecycleHandler.post(() -> {
			if (svc.session == null) return;
			try {
				MediaControllerCompat ctrl = svc.session.getController();
				PlaybackStateCompat cur = (ctrl != null) ? ctrl.getPlaybackState() : null;
				int curState = (cur != null) ? cur.getState() : STATE_NONE;
				if (curState == STATE_PLAYING || curState == STATE_PAUSED) {
					svc.updatePlaybackState(curState);
				}
			} catch (Throwable ignored) {}
		});
	}

	private static boolean isWebCinemaModeActiveReflective() {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			Object res = cls.getMethod("isWebCinemaModeActive").invoke(null);
			return Boolean.TRUE.equals(res);
		} catch (Throwable ignored) {
			return false;
		}
	}

	private static void invokeWebBrowserStaticNoArg(@NonNull String methodName) {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			cls.getMethod(methodName).invoke(null);
		} catch (Throwable ex) {
			Log.w(ex, "[AA_MEDIA_CARD][" + MODULE_VER + "] Failed invoking WebBrowserFragment." + methodName);
		}
	}

	private static void notifyCockpitBgMediaYieldReflective(long durationMs) {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.StandbyBridge");
			cls.getMethod("notifyBgMediaLoadYieldIfCockpitVisible", long.class).invoke(null, durationMs);
		} catch (Throwable ignored) {}
	}

	private static void finalizeActiveTripOnDisconnectReflective(@Nullable Context ctx) {
		if (ctx == null) return;
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.CockpitTelemetryEngine");
			cls.getMethod("finalizeActiveTripOnCarDisconnect", Context.class).invoke(null, ctx);
		} catch (Throwable ignored) {}
	}

	public static void markCarActivityDestroyed() {
		lastCarActivityDestroyUptimeMs = SystemClock.uptimeMillis();
	}

	private boolean shouldSuppressPostCarDestroyPause() {
		long elapsed = SystemClock.uptimeMillis() - lastCarActivityDestroyUptimeMs;
		if (elapsed < 0L || elapsed >= POST_CAR_DESTROY_PAUSE_GUARD_MS) return false;
		if (callback != null && callback.isPlaying()) return false;
		if (hasLiveBrowserWebPage()) return false;
		return true;
	}

	private boolean handleAaBetaCustomAction(@Nullable String action) {
		if (ACTION_AA_AUDIO_FLUSH.equals(action)) {
			Log.i(sessionTag() + "[AA_MEDIA_CARD][" + MODULE_VER + "] CustomAction -> Audio Sync Flush");
			invokeWebBrowserStaticNoArg("triggerManualDeepAudioFlushFromMediaCard");
			return true;
		}
		if (ACTION_AA_CINEMA_TOGGLE.equals(action)) {
			Log.i(sessionTag() + "[AA_MEDIA_CARD][" + MODULE_VER + "] CustomAction -> Cinema Mode Toggle");
			invokeWebBrowserStaticNoArg("toggleWebCinemaModeFromMediaCard");
			return true;
		}
		return false;
	}

	private final class AaBetaSessionCallbackWrapper extends MediaSessionCompat.Callback {
		private final MediaSessionCallback delegate;

		AaBetaSessionCallbackWrapper(@NonNull MediaSessionCallback delegate) {
			this.delegate = delegate;
		}

		@Override
		public void onCommand(String command, Bundle extras, ResultReceiver cb) {
			delegate.onCommand(command, extras, cb);
		}

		@Override
		public boolean onMediaButtonEvent(Intent mediaButtonEvent) {
			if (mediaButtonEvent != null) {
				try {
					KeyEvent ke = (Build.VERSION.SDK_INT >= 33)
							? mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class)
							: mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
					if (ke != null) {
						int kc = ke.getKeyCode();
						if (shouldSuppressPostCarDestroyPause()
								&& (kc == KeyEvent.KEYCODE_MEDIA_PAUSE || kc == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
							Log.i("[CAR][DECISION][" + MODULE_VER + "] Suppressed post-disconnect stray media key | keyCode=" + kc);
							return true;
						}
						if ((kc == KeyEvent.KEYCODE_MEDIA_PLAY
								|| kc == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
								|| kc == KeyEvent.KEYCODE_MEDIA_NEXT
								|| kc == KeyEvent.KEYCODE_MEDIA_PREVIOUS)
								&& shouldIgnoreStandbyAutoPlay("MediaKey(" + kc + ")")) {
							return true;
						}
					}
				} catch (Throwable ignored) {}
			}
			return delegate.onMediaButtonEvent(mediaButtonEvent);
		}

		@Override
		public void onPrepare() {
			delegate.onPrepare();
		}

		@Override
		public void onPrepareFromMediaId(String mediaId, Bundle extras) {
			delegate.onPrepareFromMediaId(mediaId, extras);
		}

		@Override
		public void onPrepareFromSearch(String query, Bundle extras) {
			delegate.onPrepareFromSearch(query, extras);
		}

		@Override
		public void onPrepareFromUri(Uri uri, Bundle extras) {
			delegate.onPrepareFromUri(uri, extras);
		}

		@Override
		public void onPlay() {
			if (shouldIgnoreStandbyAutoPlay("Play")) {
				return;
			}
			startupStandbyCardActive = false;
			standbyRestoredSourceType = null;
			lastPublishedStandbyMeta = null;
			lastPublishedStandbySig = null;
			delegate.onPlay();
		}

		@Override
		public void onPlayFromMediaId(String mediaId, Bundle extras) {
			delegate.onPlayFromMediaId(mediaId, extras);
		}

		@Override
		public void onPlayFromSearch(String query, Bundle extras) {
			delegate.onPlayFromSearch(query, extras);
		}

		@Override
		public void onPlayFromUri(Uri uri, Bundle extras) {
			delegate.onPlayFromUri(uri, extras);
		}

		@Override
		public void onSkipToQueueItem(long id) {
			delegate.onSkipToQueueItem(id);
		}

		@Override
		public void onPause() {
			if (shouldSuppressPostCarDestroyPause()) {
				Log.i("[CAR][DECISION][" + MODULE_VER + "] Suppressed post-disconnect stray onPause()");
				return;
			}
			delegate.onPause();
		}

		@Override
		public void onSkipToNext() {
			if (shouldIgnoreStandbyAutoPlay("SkipNext")) {
				return;
			}
			startupStandbyCardActive = false;
			standbyRestoredSourceType = null;
			delegate.onSkipToNext();
		}

		@Override
		public void onSkipToPrevious() {
			if (shouldIgnoreStandbyAutoPlay("SkipPrev")) {
				return;
			}
			startupStandbyCardActive = false;
			standbyRestoredSourceType = null;
			delegate.onSkipToPrevious();
		}

		@Override
		public void onFastForward() {
			delegate.onFastForward();
		}

		@Override
		public void onRewind() {
			delegate.onRewind();
		}

		@Override
		public void onStop() {
			delegate.onStop();
		}

		@Override
		public void onSeekTo(long pos) {
			delegate.onSeekTo(pos);
		}

		@Override
		public void onSetRating(RatingCompat rating) {
			delegate.onSetRating(rating);
		}

		@Override
		public void onSetRating(RatingCompat rating, Bundle extras) {
			delegate.onSetRating(rating, extras);
		}

		@Override
		public void onSetPlaybackSpeed(float speed) {
			delegate.onSetPlaybackSpeed(speed);
		}

		@Override
		public void onSetCaptioningEnabled(boolean enabled) {
			delegate.onSetCaptioningEnabled(enabled);
		}

		@Override
		public void onSetRepeatMode(int repeatMode) {
			delegate.onSetRepeatMode(repeatMode);
		}

		@Override
		public void onSetShuffleMode(int shuffleMode) {
			delegate.onSetShuffleMode(shuffleMode);
		}

		@Override
		public void onCustomAction(String action, Bundle extras) {
			if (handleAaBetaCustomAction(action)) return;
			delegate.onCustomAction(action, extras);
		}

		@Override
		public void onAddQueueItem(MediaDescriptionCompat description) {
			delegate.onAddQueueItem(description);
		}

		@Override
		public void onAddQueueItem(MediaDescriptionCompat description, int index) {
			delegate.onAddQueueItem(description, index);
		}

		@Override
		public void onRemoveQueueItem(MediaDescriptionCompat description) {
			delegate.onRemoveQueueItem(description);
		}
	}


	// =========================================================================
	// === [VIBRANT COOLWALK MEDIA CARD ENGINE (PMS-v6.11)] ====================
	// =========================================================================

	public static void updateWebMediaMetadata(@Nullable Context context,
											  @Nullable String title,
											  @Nullable String subtitle,
											  @Nullable String platform,
											  @Nullable Bitmap snapshotOrPoster,
											  boolean isLiveFrame,
											  long durationMs,
											  long positionMs) {
		String cleanTitle = (title != null && !title.trim().isEmpty())
				? title.trim()
				: ((platform != null && !platform.trim().isEmpty()) ? (platform.trim() + " Live Feed") : "Permata Web Media");
		String cleanSub = (subtitle != null && !subtitle.trim().isEmpty())
				? subtitle.trim()
				: ((platform != null && !platform.trim().isEmpty()) ? platform.trim() : "Permata");
		String cleanPlatform = (platform != null) ? platform.trim() : "";

		WebMediaSnapshot prev = latestWebMediaSnapshotRef.get();
		Bitmap effectiveBmp = snapshotOrPoster;
		boolean effectiveLive = isLiveFrame;
		if (effectiveBmp == null && prev != null && prev.bitmap != null && !prev.bitmap.isRecycled()
				&& cleanTitle.equals(prev.title) && cleanPlatform.equals(prev.platform)) {
			effectiveBmp = prev.bitmap;
			effectiveLive = prev.isLiveFrame;
		}
		final WebMediaSnapshot snap = new WebMediaSnapshot(
				cleanTitle, cleanSub, cleanPlatform, effectiveBmp, effectiveLive, durationMs, positionMs);
		latestWebMediaSnapshotRef.set(snap);

		WeakReference<PermataMediaService> ref = activeServiceRef;
		PermataMediaService svc = (ref != null) ? ref.get() : null;
		if (svc != null && !svc.isTeardownActive) {
			svc.lifecycleHandler.post(() -> svc.onWebMediaSnapshotDelivered(snap));
		}
	}

	private void scheduleCoalescedWebMediaSnapshot(@NonNull WebMediaSnapshot snap) {
		if (lastPublishedWebSnapRef.get() == null) {
			lifecycleHandler.removeCallbacks(webMetaCoalesceRunnable);
			pendingCoalescedWebSnap = null;
			applyWebMediaSnapshotAsync(snap);
			return;
		}
		pendingCoalescedWebSnap = snap;
		lifecycleHandler.removeCallbacks(webMetaCoalesceRunnable);
		lifecycleHandler.postDelayed(webMetaCoalesceRunnable, WEB_META_COALESCE_MS);
	}

	private void onWebMediaSnapshotDelivered(@NonNull WebMediaSnapshot snap) {
		if (isTeardownActive || session == null) return;
		if (isActiveEnginePlayingForCar() || (callback != null && callback.isPlaying())) return;
		boolean allowWebUpdate = (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB)
				|| (isWebAnchorMetadataActive() && hasLiveBrowserWebPage())
				|| (webAudioPipelinePrimed && hasLiveBrowserWebPage());
		if (!allowWebUpdate) return;

		// Auto-recover from TikTok/Douyin background auto-scroll false PAUSE:
		// If a brand-new clip delivers a live video frame while paused (or during pause debounce),
		// cancel the false pause and restore STATE_PLAYING immediately so AA never sticks in PAUSED.
		String incomingIdentity = (snap.platform != null ? snap.platform : "") + "|" + snap.title;
		boolean isNewClip = (lastWebTrackIdentity == null) || !incomingIdentity.equals(lastWebTrackIdentity);
		if (snap.isLiveFrame && isNewClip && (webPausePending || webMediaPaused)
				&& PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB) {
			lifecycleHandler.removeCallbacks(webPauseDebounceRunnable);
			lifecycleHandler.removeCallbacks(delayedPausedAnchorRunnable);
			webPausePending = false;
			if (webMediaPaused) {
				webMediaPaused = false;
				webAudioPipelinePrimed = true;
				Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] WebMedia AUTO-RECOVER PLAY (new clip live frame) | title="
						+ snap.title);
				if (isCarOrBluetoothActive()) {
					notifyCockpitBgMediaYieldReflective(2000L);
				}
				ensureWebAnchorSessionPlaying();
			} else {
				Log.i(sessionTag() + "[AUDIO][" + MODULE_VER + "] WebMedia Auto-Scroll PAUSE Cancelled (new clip live frame)");
			}
		}

		scheduleCoalescedWebMediaSnapshot(snap);
	}

	private void applyWebMediaSnapshotAsync(@NonNull WebMediaSnapshot snap) {
		if (session == null || isTeardownActive) return;
		ExecutorService exec = coolwalkArtExecutor;
		if (exec == null || exec.isShutdown()) return;
		final long seq = coolwalkArtSeq.incrementAndGet();
		String trackIdentity = (snap.platform != null ? snap.platform : "") + "|" + snap.title;
		if (!trackIdentity.equals(lastWebTrackIdentity) || currentWebMediaId == null) {
			lastWebTrackIdentity = trackIdentity;
			currentWebMediaId = WEB_ANCHOR_MEDIA_ID + ":" + webTrackSeq.incrementAndGet();
		}
		final String mediaIdForTrack = currentWebMediaId;
		exec.execute(() -> {
			try {
				Bitmap card = renderCoolwalkCardBitmap(
						snap.bitmap,
						snap.isLiveFrame,
						false,
						null,
						snap.title,
						snap.subtitle,
						snap.platform
				);
				if (seq != coolwalkArtSeq.get() || isTeardownActive) return;
				MediaMetadataCompat.Builder mb = new MediaMetadataCompat.Builder()
						.putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, mediaIdForTrack)
						.putString(MediaMetadataCompat.METADATA_KEY_TITLE, snap.title)
						.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, snap.title)
						.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, snap.subtitle)
						.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, snap.subtitle)
						.putString(MediaMetadataCompat.METADATA_KEY_ALBUM,
								(snap.platform != null && !snap.platform.isEmpty()) ? snap.platform : "Permata Web");
				if (snap.durationMs > 0L) {
					mb.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, snap.durationMs);
				}
				if (card != null) {
					mb.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, card);
					mb.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, card);
				}
				final MediaMetadataCompat built = mb.build();
				final String sig = buildMetadataSignature(built);
				lifecycleHandler.post(() -> {
					if (seq != coolwalkArtSeq.get() || session == null || isTeardownActive) return;
					if (isActiveEnginePlayingForCar() || (callback != null && callback.isPlaying())) return;
					if (PermataApplication.getMediaCrown() != PermataApplication.CROWN_WEB
							&& !isWebAnchorMetadataActive()
							&& !webAudioPipelinePrimed) {
						return;
					}
					lastPublishedWebSnapRef.set(snap);
					startupStandbyCardActive = false;
					standbyRestoredSourceType = null;
					lastPublishedStandbyMeta = null;
					lastPublishedStandbySig = null;
					publishEnhancedMetadataOnMain(built, sig);
					String webUrl = getActiveBrowserUrlReflective();
					if (webUrl.isEmpty() && lastWebFullUrl != null && lastWebFullUrl.startsWith("http")) {
						webUrl = lastWebFullUrl;
					}
					persistCoolwalkCardAsync("WEB", snap.title, snap.subtitle,
							(snap.platform != null && !snap.platform.isEmpty()) ? snap.platform : "Web",
							mediaIdForTrack, webUrl, snap.durationMs, card);
					if (snap.durationMs > 0L && snap.positionMs >= 0L && !webMediaPaused) {
						updatePlaybackState(STATE_PLAYING, snap.positionMs);
					}
				});
			} catch (Throwable t) {
				Log.w(t, "[" + MODULE_VER + "] Coolwalk web card render failed");
			}
		});
	}

	private void registerCoolwalkMetadataObserver() {
		if (session == null) return;
		try {
			MediaControllerCompat ctrl = session.getController();
			if (ctrl == null) return;
			unregisterCoolwalkMetadataObserver();
			coolwalkMetadataObserver = new MediaControllerCompat.Callback() {
				@Override
				public void onMetadataChanged(MediaMetadataCompat metadata) {
					handleObservedSessionMetadata(metadata);
				}

				@Override
				public void onPlaybackStateChanged(PlaybackStateCompat state) {
					if (isTeardownActive) return;
					boolean nativePlaying = (state != null && state.getState() == STATE_PLAYING)
							&& (PermataApplication.getMediaCrown() != PermataApplication.CROWN_WEB)
							&& !isWebAnchorMetadataActive();
					lifecycleHandler.removeCallbacks(nativeVideoSnapshotRunnable);
					if (nativePlaying) {
						if (isActiveEngineYoutube()) {
							probeActiveYoutubeMetadataOnMain(false);
							lifecycleHandler.postDelayed(nativeVideoSnapshotRunnable, 3500L);
						} else {
							lifecycleHandler.postDelayed(nativeVideoSnapshotRunnable, 1600L);
						}
					}
				}
			};
			ctrl.registerCallback(coolwalkMetadataObserver, lifecycleHandler);
		} catch (Throwable t) {
			Log.w(t, "[" + MODULE_VER + "] Failed to register Coolwalk metadata observer");
		}
	}

	private void unregisterCoolwalkMetadataObserver() {
		lifecycleHandler.removeCallbacks(nativeVideoSnapshotRunnable);
		if (youtubeBannerRecheckRunnable != null) {
			lifecycleHandler.removeCallbacks(youtubeBannerRecheckRunnable);
			youtubeBannerRecheckRunnable = null;
		}
		if (youtubeSkipProbeRunnable != null) {
			lifecycleHandler.removeCallbacks(youtubeSkipProbeRunnable);
			youtubeSkipProbeRunnable = null;
		}
		if (session != null && coolwalkMetadataObserver != null) {
			try {
				MediaControllerCompat ctrl = session.getController();
				if (ctrl != null) ctrl.unregisterCallback(coolwalkMetadataObserver);
			} catch (Throwable ignored) {}
		}
		coolwalkMetadataObserver = null;
	}

	/**
	 * Triggered by KeyEventHandler when steering NEXT/PREV routes to YouTube/IPTV so
	 * Coolwalk background SPA transitions (which take 4-7s in paused WebView) always
	 * update the left panel title, channel, and 1280x720 HD YouTube banner.
	 */
	public static void onYoutubeSkipDispatched() {
		WeakReference<PermataMediaService> ref = activeServiceRef;
		PermataMediaService svc = (ref != null) ? ref.get() : null;
		if (svc == null || svc.isTeardownActive) return;
		svc.lifecycleHandler.post(svc::scheduleYoutubeSkipProbeSequenceOnMain);
	}

	/**
	 * Optional direct push hook for YouTube bridge layers when a video_id changes.
	 */
	public static void onYoutubeVideoChanged(@Nullable String videoId,
											 @Nullable String title,
											 @Nullable String author) {
		String cleanVid = extractYoutubeVideoId(videoId, true);
		if (cleanVid == null) return;
		WeakReference<PermataMediaService> ref = activeServiceRef;
		PermataMediaService svc = (ref != null) ? ref.get() : null;
		if (svc == null || svc.isTeardownActive) return;
		svc.lifecycleHandler.post(() -> svc.applyProbedYoutubeVideoOnMain(cleanVid, title, author, -1L, false));
	}

	private void scheduleYoutubeSkipProbeSequenceOnMain() {
		if (isTeardownActive || session == null) return;
		if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB || isWebAnchorMetadataActive()) return;
		if (!isActiveEngineYoutube() && findActiveYoutubeWebViewOnMain() == null) return;
		final long seq = youtubeSkipProbeSeq.incrementAndGet();
		final long[] delaysMs = new long[] { 500L, 1250L, 2400L, 4200L, 6400L };
		scheduleYoutubeSkipProbeStep(seq, delaysMs, 0, lastYoutubeBannerVid, lastYoutubeBannerTitle);
	}

	private void scheduleYoutubeSkipProbeStep(final long seq, final long[] delaysMs,
											  final int idx, @Nullable final String prevVid,
											  @Nullable final String prevTitle) {
		if (youtubeSkipProbeRunnable != null) {
			lifecycleHandler.removeCallbacks(youtubeSkipProbeRunnable);
			youtubeSkipProbeRunnable = null;
		}
		if (idx >= delaysMs.length) return;
		final long waitMs = (idx == 0) ? delaysMs[0] : Math.max(400L, delaysMs[idx] - delaysMs[idx - 1]);
		Runnable step = () -> {
			youtubeSkipProbeRunnable = null;
			if (isTeardownActive || session == null || seq != youtubeSkipProbeSeq.get()) return;
			if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB || isWebAnchorMetadataActive()) return;
			if (!isActiveEngineYoutube()) return;
			probeActiveYoutubeMetadataOnMain(false);
			if (idx + 1 < delaysMs.length) {
				String curVid = lastYoutubeBannerVid;
				String curTitle = lastYoutubeBannerTitle;
				boolean titleStillGeneric = (curTitle == null || curTitle.isEmpty() || "YouTube".equalsIgnoreCase(curTitle));
				boolean vidUnchanged = (prevVid == null || prevVid.equals(curVid));
				boolean titleStale = (prevTitle != null && prevTitle.equals(curTitle) && !vidUnchanged);
				if (vidUnchanged || titleStillGeneric || titleStale) {
					scheduleYoutubeSkipProbeStep(seq, delaysMs, idx + 1, prevVid, prevTitle);
				}
			}
		};
		youtubeSkipProbeRunnable = step;
		lifecycleHandler.postDelayed(step, waitMs);
	}

	private static boolean isPlaceholderUrlTitle(@Nullable String s) {
		if (s == null) return true;
		String t = s.trim();
		if (t.isEmpty()) return true;
		String lower = t.toLowerCase(java.util.Locale.US);
		return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("blob:");
	}

	private void probeActiveYoutubeMetadataOnMain(final boolean forceApply) {
		if (isTeardownActive || session == null) return;
		if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB || isWebAnchorMetadataActive()) return;
		if (!isActiveEngineYoutube()) return;

		WebView ytWv = findActiveYoutubeWebViewOnMain();
		if (ytWv == null || !ytWv.isAttachedToWindow()) {
			MediaMetadataCompat raw = lastRawNativeMetadata;
			if (raw != null) {
				String vid = resolveYoutubeVideoIdOnMain(raw, true);
				if (vid != null) {
					applyProbedYoutubeVideoOnMain(vid, null, null, -1L, forceApply);
				}
			}
			return;
		}
		// Query live player video_id + title + author atomically via JS so we never flash a new videoId paired with the previous video's stale title.
		final String js = "(function(){try{"
				+ "var p=document.getElementById('movie_player');"
				+ "var d=(p&&p.getVideoData)?p.getVideoData():null;"
				+ "var v=(d&&d.video_id)||'';"
				+ "var t=(d&&d.title)||'';"
				+ "var a=(d&&d.author)||'';"
				+ "var dur=(p&&p.getDuration)?Math.round((Number(p.getDuration())||0)*1000):-1;"
				+ "var pr=(p&&p.getPlayerResponse)?p.getPlayerResponse():null;"
				+ "if(pr&&pr.videoDetails){if(!v)v=pr.videoDetails.videoId||'';if(!t&&(!v||pr.videoDetails.videoId===v))t=pr.videoDetails.title||'';if(!a&&(!v||pr.videoDetails.videoId===v))a=pr.videoDetails.author||'';}"
				+ "if(!v){var m=(location.href||'').match(/(?:[?&]v=|youtu\\.be\\/|\\/shorts\\/|\\/live\\/)([A-Za-z0-9_-]{11})/);if(m)v=m[1];}"
				+ "if(!t&&navigator.mediaSession&&navigator.mediaSession.metadata){t=navigator.mediaSession.metadata.title||'';if(!a)a=navigator.mediaSession.metadata.artist||'';}"
				+ "if(!t){var h=document.querySelector('h2.slim-video-information-title,.slim-video-information-title,h1.title,h1');if(h)t=(h.textContent||'').trim();}"
				+ "if(!a){var c=document.querySelector('.slim-owner-channel-name,ytm-slim-owner-renderer .slim-owner-icon-and-title,[class*=\"channel-name\"]');if(c)a=(c.textContent||'').trim();}"
				+ "if(!t&&document.title){var dt=document.title.replace(/\\s*-\\s*YouTube\\s*$/i,'').trim();if(dt&&!/^youtube$/i.test(dt))t=dt;}"
				+ "return JSON.stringify({vid:v,title:t,author:a,dur:dur});"
				+ "}catch(e){return '';}})();";
		try {
			ytWv.evaluateJavascript(js, rawResult -> {
				if (isTeardownActive || session == null) return;
				if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB || isWebAnchorMetadataActive()) return;
				if (!isActiveEngineYoutube()) return;
				if (rawResult == null || "null".equals(rawResult) || rawResult.length() < 4) return;
				try {
					String unquoted = rawResult;
					if (unquoted.startsWith("\"") && unquoted.endsWith("\"")) {
						unquoted = new JSONObject("{\"s\":" + unquoted + "}").optString("s", "");
					}
					if (unquoted.isEmpty()) return;
					JSONObject obj = new JSONObject(unquoted);
					String jsVid = extractYoutubeVideoId(obj.optString("vid", ""), true);
					String jsTitle = obj.optString("title", "").trim();
					String jsAuthor = obj.optString("author", "").trim();
					long jsDur = obj.optLong("dur", -1L);
					if (jsVid != null) {
						applyProbedYoutubeVideoOnMain(jsVid, jsTitle, jsAuthor, jsDur, forceApply);
					}
				} catch (Throwable ignored) {}
			});
		} catch (Throwable ignored) {}
	}

	private void applyProbedYoutubeVideoOnMain(@NonNull String videoId,
											   @Nullable String probedTitle,
											   @Nullable String probedAuthor,
											   long probedDurMs,
											   boolean forceApply) {
		if (isTeardownActive || session == null) return;
		if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB || isWebAnchorMetadataActive()) return;

		MediaMetadataCompat baseMeta = lastRawNativeMetadata;
		if (baseMeta == null) {
			try {
				MediaControllerCompat ctrl = session.getController();
				if (ctrl != null) baseMeta = ctrl.getMetadata();
			} catch (Throwable ignored) {}
		}

		String cleanProbedTitle = (isPlaceholderUrlTitle(probedTitle) || "YouTube".equalsIgnoreCase(probedTitle != null ? probedTitle.trim() : ""))
				? null : probedTitle.trim();
		String baseDisp = baseMeta != null ? baseMeta.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE) : null;
		String baseTitle = baseMeta != null ? baseMeta.getString(MediaMetadataCompat.METADATA_KEY_TITLE) : null;
		String baseVid = (baseMeta != null) ? extractYoutubeVideoId(
				firstNonEmpty(baseMeta.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_URI),
						baseMeta.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID), ""), true) : null;
		// Only inherit baseMeta's title if baseMeta actually belongs to the SAME videoId (never pair new vid with previous video's title!)
		boolean baseMatchesVid = (baseVid != null && baseVid.equals(videoId));
		String safeBaseDisp = (baseMatchesVid && !isPlaceholderUrlTitle(baseDisp) && !"YouTube".equalsIgnoreCase(baseDisp != null ? baseDisp.trim() : "")) ? baseDisp : null;
		String safeBaseTitle = (baseMatchesVid && !isPlaceholderUrlTitle(baseTitle) && !"YouTube".equalsIgnoreCase(baseTitle != null ? baseTitle.trim() : "")) ? baseTitle : null;
		String effectiveTitle = firstNonEmpty(cleanProbedTitle, safeBaseDisp, safeBaseTitle, "");
		if (effectiveTitle.isEmpty()) {
			if (!forceApply) return;
			effectiveTitle = "YouTube";
		}
		String effectiveAuthor = firstNonEmpty(
				probedAuthor,
				baseMeta != null ? baseMeta.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE) : null,
				baseMeta != null ? baseMeta.getString(MediaMetadataCompat.METADATA_KEY_ARTIST) : null,
				"YouTube"
		);
		String appliedKey = videoId + "|" + effectiveTitle;
		if (!forceApply && appliedKey.equals(lastAppliedYoutubeBannerKey)) {
			return;
		}

		MediaMetadataCompat.Builder mb = new MediaMetadataCompat.Builder()
				.putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, "yt:" + videoId)
				.putString(MediaMetadataCompat.METADATA_KEY_MEDIA_URI, "https://m.youtube.com/watch?v=" + videoId)
				.putString(MediaMetadataCompat.METADATA_KEY_TITLE, effectiveTitle)
				.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, effectiveTitle)
				.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, effectiveAuthor)
				.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, effectiveAuthor)
				.putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "YouTube");
		if (probedDurMs > 0L) {
			mb.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, probedDurMs);
		} else if (baseMeta != null && baseMeta.containsKey(MediaMetadataCompat.METADATA_KEY_DURATION)) {
			long baseDur = baseMeta.getLong(MediaMetadataCompat.METADATA_KEY_DURATION);
			if (baseDur > 0L) mb.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, baseDur);
		}
		MediaMetadataCompat syntheticMeta = mb.build();
		String itemKey = "yt|" + videoId;
		lastNativeMediaKey = itemKey;
		lastRawNativeMetadata = syntheticMeta;
		enhanceNativeMetadataAsync(syntheticMeta, itemKey, null, videoId, 0);
	}

	private void handleObservedSessionMetadata(@Nullable MediaMetadataCompat meta) {
		if (meta == null || isSelfMetadataUpdate || isTeardownActive || session == null) return;
		String mediaId = meta.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID);
		if (mediaId != null && mediaId.startsWith(WEB_ANCHOR_MEDIA_ID)) return;
		String title = meta.getString(MediaMetadataCompat.METADATA_KEY_TITLE);
		if (ANCHOR_METADATA_TITLE.equals(title)) return;
		if (startupStandbyCardActive && (callback == null || !callback.isPlaying())) {
			String incomingSig = buildMetadataSignature(meta);
			if (lastPublishedStandbyMeta != null && lastPublishedStandbySig != null
					&& !lastPublishedStandbySig.equals(incomingSig)) {
				publishEnhancedMetadataOnMain(lastPublishedStandbyMeta, lastPublishedStandbySig);
				updatePlaybackStateStandbyPaused();
			}
			return;
		}

		String sig = buildMetadataSignature(meta);
		boolean isYt = isActiveEngineYoutube();
		// Ignore async MediaController echo of our OWN enhanced 440x440 RGB_565 card (prevents infinite loop)
		Bitmap incomingArt = meta.getBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART);
		WeakReference<Bitmap> pubRef = lastPublishedEnhancedArtRef;
		Bitmap lastPubArt = (pubRef != null) ? pubRef.get() : null;
		boolean isOwnEnhancedEcho = (incomingArt != null && !incomingArt.isRecycled())
				&& (incomingArt == lastPubArt
				|| (sig.equals(lastEnhancedMetaSignature)
				&& incomingArt.getWidth() == COOLWALK_CARD_PX
				&& incomingArt.getHeight() == COOLWALK_CARD_PX
				&& incomingArt.getConfig() == Bitmap.Config.RGB_565));
		if (isOwnEnhancedEcho) return;
		if (sig.equals(lastEnhancedMetaSignature) && !isYt) return;

		String itemKey = buildNativeItemKey(meta);
		if (!itemKey.equals(lastNativeMediaKey)) {
			lastNativeMediaKey = itemKey;
			cachedNativeVideoSnap = null;
			cachedNativeVideoSnapKey = null;
		}
		lastRawNativeMetadata = meta;
		enhanceNativeMetadataAsync(meta, itemKey, null, null, 0, true);

		lifecycleHandler.removeCallbacks(nativeVideoSnapshotRunnable);
		if (callback != null && callback.isPlaying()) {
			lifecycleHandler.postDelayed(nativeVideoSnapshotRunnable, isYt ? 2200L : 1600L);
		}
	}

	private void enhanceNativeMetadataAsync(@NonNull MediaMetadataCompat rawMeta,
											@NonNull String itemKey,
											@Nullable Bitmap liveVideoFrame) {
		enhanceNativeMetadataAsync(rawMeta, itemKey, liveVideoFrame, null, 0, false);
	}

	private void enhanceNativeMetadataAsync(@NonNull MediaMetadataCompat rawMeta,
											@NonNull String itemKey,
											@Nullable Bitmap liveVideoFrame,
											@Nullable String explicitYoutubeVid,
											final int ytRecheckAttempt) {
		enhanceNativeMetadataAsync(rawMeta, itemKey, liveVideoFrame, explicitYoutubeVid, ytRecheckAttempt, false);
	}

	private void enhanceNativeMetadataAsync(@NonNull MediaMetadataCompat rawMeta,
											@NonNull String itemKey,
											@Nullable Bitmap liveVideoFrame,
											@Nullable String explicitYoutubeVid,
											final int ytRecheckAttempt,
											final boolean fromExternalOverwrite) {
		ExecutorService exec = coolwalkArtExecutor;
		if (exec == null || exec.isShutdown() || isTeardownActive) return;
		final long seq = coolwalkArtSeq.incrementAndGet();
		final Bitmap cachedSnap = (liveVideoFrame != null)
				? liveVideoFrame
				: (itemKey.equals(cachedNativeVideoSnapKey) ? cachedNativeVideoSnap : null);

		final boolean isYoutubeEngine = isActiveEngineYoutube();
		final String metaTitleForYt = firstNonEmpty(
				rawMeta.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE),
				rawMeta.getString(MediaMetadataCompat.METADATA_KEY_TITLE),
				""
		);
		final String resolvedYtVid = (explicitYoutubeVid != null && !explicitYoutubeVid.isEmpty())
				? explicitYoutubeVid
				: resolveYoutubeVideoIdOnMain(rawMeta, isYoutubeEngine);

		// Ignore temporary MediaSource/blob URL titles ("https://m.youtube.com/<uuid>") and probe real title
		if (isYoutubeEngine && isPlaceholderUrlTitle(metaTitleForYt)) {
			if (ytRecheckAttempt < 4) {
				scheduleYoutubeBannerRecheck(rawMeta, itemKey, resolvedYtVid, ytRecheckAttempt + 1);
			}
			return;
		}

		// Prevent brief stale-title / generic-"YouTube" flash during in-page LOAD_BY_ID history PREV/NEXT:
		// when MediaSessionCallback fires an external setMetadata() right after YoutubeWebView.getUrl()
		// switched to a NEW videoId, its title can still hold the previous video's title (or "YouTube").
		// Defer rendering and let the atomic JS probe publish once the new video's real title arrives.
		if (isYoutubeEngine && fromExternalOverwrite && resolvedYtVid != null
				&& lastYoutubeBannerVid != null && !resolvedYtVid.equals(lastYoutubeBannerVid)
				&& ytRecheckAttempt < 4) {
			boolean stalePrevTitle = (lastYoutubeBannerTitle != null
					&& !lastYoutubeBannerTitle.isEmpty()
					&& lastYoutubeBannerTitle.equals(metaTitleForYt));
			boolean genericTitle = "YouTube".equalsIgnoreCase(metaTitleForYt.trim());
			if (stalePrevTitle || genericTitle) {
				scheduleYoutubeBannerRecheck(rawMeta, itemKey, lastYoutubeBannerVid, ytRecheckAttempt + 1);
				return;
			}
		}

		// Fast-path: if an external MediaSessionCallback.setMetadata() just overwrote the session with
		// generic/default artwork for the SAME YouTube video, re-apply our cached 440x440 HD Coolwalk card
		// immediately on the main thread (<1ms, zero network I/O, zero reversion to generic backdrop!).
		if (isYoutubeEngine && fromExternalOverwrite && resolvedYtVid != null
				&& resolvedYtVid.equals(lastRenderedYoutubeCardVid)) {
			Bitmap cachedCard = lastRenderedYoutubeCard;
			if (cachedCard != null && !cachedCard.isRecycled()) {
				String preserveTitle = (isPlaceholderUrlTitle(metaTitleForYt) || "YouTube".equalsIgnoreCase(metaTitleForYt))
						? lastYoutubeBannerTitle : null;
				MediaMetadataCompat rebuiltFast = rebuildMetadataWithCoolwalkBitmap(
						rawMeta, cachedCard, "yt:" + resolvedYtVid, preserveTitle);
				startupStandbyCardActive = false;
				standbyRestoredSourceType = null;
				lastPublishedStandbyMeta = null;
				lastPublishedStandbySig = null;
				publishEnhancedMetadataOnMain(rebuiltFast, buildMetadataSignature(rebuiltFast));
				String fastTitle = firstNonEmpty(preserveTitle, metaTitleForYt, lastYoutubeBannerTitle, "YouTube");
				String fastSub = firstNonEmpty(
						rawMeta.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE),
						rawMeta.getString(MediaMetadataCompat.METADATA_KEY_ARTIST), "YouTube");
				long fastDur = rawMeta.containsKey(MediaMetadataCompat.METADATA_KEY_DURATION)
						? rawMeta.getLong(MediaMetadataCompat.METADATA_KEY_DURATION) : -1L;
				persistCoolwalkCardAsync("YOUTUBE", fastTitle, fastSub, "YouTube",
						"yt:" + resolvedYtVid, "https://m.youtube.com/watch?v=" + resolvedYtVid,
						fastDur, cachedCard);
				return;
			}
		}

		// Skip redundant internal probe re-renders for the exact same YouTube video_id + title
		// (NEVER skip when fromExternalOverwrite=true, because the external write wiped our HD bitmap!)
		if (isYoutubeEngine && !fromExternalOverwrite && resolvedYtVid != null && !metaTitleForYt.isEmpty()) {
			String curYtKey = resolvedYtVid + "|" + metaTitleForYt;
			if ((curYtKey.equals(lastAppliedYoutubeBannerKey) || curYtKey.equals(lastPendingYoutubeBannerKey))
					&& liveVideoFrame == null) {
				return;
			}
			lastPendingYoutubeBannerKey = curYtKey;
		}

		// If YouTube skipped to a new video in Coolwalk split-screen and YoutubeWebView.getUrl()
		// still reports the previous video ID (or null), schedule progressive SPA re-checks up to 6.8s.
		if (isYoutubeEngine && ytRecheckAttempt < 4) {
			boolean vidMissingOrStale = (resolvedYtVid == null)
					|| (resolvedYtVid.equals(lastYoutubeBannerVid)
					&& lastYoutubeBannerTitle != null
					&& !metaTitleForYt.isEmpty()
					&& !metaTitleForYt.equals(lastYoutubeBannerTitle));
			if (vidMissingOrStale) {
				scheduleYoutubeBannerRecheck(rawMeta, itemKey, resolvedYtVid, ytRecheckAttempt + 1);
			}
		}

		exec.execute(() -> {
			try {
				String title = firstNonEmpty(
						rawMeta.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE),
						rawMeta.getString(MediaMetadataCompat.METADATA_KEY_TITLE),
						"Permata"
				);
				String subtitle = firstNonEmpty(
						rawMeta.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE),
						rawMeta.getString(MediaMetadataCompat.METADATA_KEY_ARTIST),
						rawMeta.getString(MediaMetadataCompat.METADATA_KEY_ALBUM),
						isYoutubeEngine ? "YouTube" : ""
				);

				Bitmap rawArt = rawMeta.getBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART);
				if (rawArt == null) rawArt = rawMeta.getBitmap(MediaMetadataCompat.METADATA_KEY_ART);
				if (rawArt == null) rawArt = rawMeta.getBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON);

				if (rawArt == null) {
					String artUri = firstNonEmpty(
							rawMeta.getString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI),
							rawMeta.getString(MediaMetadataCompat.METADATA_KEY_ART_URI),
							rawMeta.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI),
							""
					);
					if (!artUri.isEmpty()) {
						rawArt = loadBitmapFromUri(artUri);
					}
				}

				boolean isDefaultArt = (rawArt == null) || (callback != null && callback.isDefaultImage(rawArt));
				Bitmap usableOriginal = isDefaultArt ? null : rawArt;
				boolean fetchedYtBanner = false;

				if (seq != coolwalkArtSeq.get() || isTeardownActive) return;

				// Extract & download actual YouTube video HD banner thumbnail when playing YouTube
				if ((isYoutubeEngine || resolvedYtVid != null) && resolvedYtVid != null
						&& (usableOriginal == null || isLikelyLogoBitmap(usableOriginal))) {
					Bitmap ytBanner = fetchYoutubeVideoBanner(resolvedYtVid);
					if (seq != coolwalkArtSeq.get() || isTeardownActive) return;
					if (ytBanner != null && !ytBanner.isRecycled()) {
						usableOriginal = ytBanner;
						fetchedYtBanner = true;
						lastYoutubeBannerVid = resolvedYtVid;
						lastYoutubeBannerTitle = title;
						lastAppliedYoutubeBannerKey = resolvedYtVid + "|" + title;
						Log.i("[" + MODULE_VER + "] Coolwalk YT Banner Applied | vid=" + resolvedYtVid
								+ ", title=" + title + ", sz=" + ytBanner.getWidth() + "x" + ytBanner.getHeight());
					}
				}

				boolean hasLiveFrame = !fetchedYtBanner && (cachedSnap != null && !cachedSnap.isRecycled());
				boolean isLogo = !fetchedYtBanner && !hasLiveFrame && usableOriginal != null && isLikelyLogoBitmap(usableOriginal);
				Bitmap badgeLogo = (hasLiveFrame && usableOriginal != null && isLikelyLogoBitmap(usableOriginal))
						? usableOriginal : null;

				Bitmap vibrantCard = renderCoolwalkCardBitmap(
						hasLiveFrame ? cachedSnap : usableOriginal,
						hasLiveFrame || fetchedYtBanner,
						isLogo,
						badgeLogo,
						title,
						subtitle,
						isYoutubeEngine ? "YouTube" : ""
				);
				if (vibrantCard == null || seq != coolwalkArtSeq.get() || isTeardownActive) return;

				if (fetchedYtBanner && resolvedYtVid != null) {
					lastRenderedYoutubeCard = vibrantCard;
					lastRenderedYoutubeCardVid = resolvedYtVid;
				}
				String overrideMediaId = (isYoutubeEngine && resolvedYtVid != null) ? ("yt:" + resolvedYtVid) : null;
				MediaMetadataCompat rebuilt = rebuildMetadataWithCoolwalkBitmap(rawMeta, vibrantCard, overrideMediaId, null);
				final String sig = buildMetadataSignature(rebuilt);
				lifecycleHandler.post(() -> {
					if (seq != coolwalkArtSeq.get() || session == null || isTeardownActive) return;
					if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB || isWebAnchorMetadataActive()) {
						return;
					}
					startupStandbyCardActive = false;
					standbyRestoredSourceType = null;
					lastPublishedStandbyMeta = null;
					lastPublishedStandbySig = null;
					publishEnhancedMetadataOnMain(rebuilt, sig);
					boolean isVideoItem = (callback != null && callback.getCurrentItem() != null
							&& callback.getCurrentItem().isVideo());
					String srcType = isYoutubeEngine ? "YOUTUBE" : (isVideoItem ? "IPTV" : "AUDIO");
					String targetUrl = (isYoutubeEngine && resolvedYtVid != null)
							? ("https://m.youtube.com/watch?v=" + resolvedYtVid)
							: firstNonEmpty(rawMeta.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_URI), "");
					String mId = firstNonEmpty(overrideMediaId,
							rawMeta.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID), "");
					long dur = rawMeta.containsKey(MediaMetadataCompat.METADATA_KEY_DURATION)
							? rawMeta.getLong(MediaMetadataCompat.METADATA_KEY_DURATION) : -1L;
					persistCoolwalkCardAsync(srcType, title, subtitle,
							isYoutubeEngine ? "YouTube" : (isVideoItem ? "IPTV" : "Permata"),
							mId, targetUrl, dur, vibrantCard);
				});
			} catch (Throwable t) {
				Log.w(t, "[" + MODULE_VER + "] Coolwalk native card render failed");
			}
		});
	}

	private boolean isActiveEngineYoutube() {
		try {
			if (callback == null) return false;
			Object eng = callback.getEngine();
			return eng != null && eng.getClass().getSimpleName().toLowerCase(java.util.Locale.US).contains("youtube");
		} catch (Throwable ignored) {
			return false;
		}
	}

	@Nullable
	private static String extractYoutubeVideoId(@Nullable String text, boolean allowBare11CharId) {
		if (text == null) return null;
		String s = text.trim();
		if (s.isEmpty()) return null;
		Matcher m = YT_VIDEO_ID_PATTERN.matcher(s);
		if (m.find()) return m.group(1);
		if (allowBare11CharId && YT_RAW_ID_PATTERN.matcher(s).matches()) return s;
		return null;
	}

	@Nullable
	private String resolveYoutubeVideoIdOnMain(@NonNull MediaMetadataCompat rawMeta, boolean isYoutubeEngine) {
		// Tier 1: MediaMetadataCompat URI / ID / Art URI keys
		String[] keys = new String[] {
				MediaMetadataCompat.METADATA_KEY_MEDIA_URI,
				MediaMetadataCompat.METADATA_KEY_MEDIA_ID,
				MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI,
				MediaMetadataCompat.METADATA_KEY_ART_URI,
				MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI
		};
		for (String k : keys) {
			String vid = extractYoutubeVideoId(rawMeta.getString(k), isYoutubeEngine);
			if (vid != null) return vid;
		}

		// Tier 2: Active MediaEngine / PlayableItem source
		try {
			if (callback != null) {
				Object eng = callback.getEngine();
				if (eng != null) {
					for (String mName : new String[] { "getUrl", "getVideoId", "getCurrentUrl" }) {
						try {
							Object r = eng.getClass().getMethod(mName).invoke(eng);
							if (r instanceof String s) {
								String vid = extractYoutubeVideoId(s, isYoutubeEngine);
								if (vid != null) return vid;
							}
						} catch (Throwable ignored) {}
					}
					Object src = null;
					try { src = eng.getClass().getMethod("getSource").invoke(eng); } catch (Throwable ignored) {}
					if (src != null) {
						try {
							Object idObj = src.getClass().getMethod("getId").invoke(src);
							if (idObj instanceof String s) {
								String vid = extractYoutubeVideoId(s, isYoutubeEngine);
								if (vid != null) return vid;
							}
						} catch (Throwable ignored) {}
						try {
							Object resObj = src.getClass().getMethod("getResource").invoke(src);
							if (resObj != null) {
								Object rid = resObj.getClass().getMethod("getRid").invoke(resObj);
								if (rid != null) {
									String vid = extractYoutubeVideoId(String.valueOf(rid), isYoutubeEngine);
									if (vid != null) return vid;
								}
							}
						} catch (Throwable ignored) {}
						try {
							Object iconObj = src.getClass().getMethod("getIconUri").invoke(src);
							if (iconObj != null) {
								String vid = extractYoutubeVideoId(String.valueOf(iconObj), isYoutubeEngine);
								if (vid != null) return vid;
							}
						} catch (Throwable ignored) {}
					}
				}
			}
		} catch (Throwable ignored) {}

		if (!isYoutubeEngine) return null;

		// Tier 3: Live YoutubeWebView URL (tracked in WebBrowserFragment + Car/Phone view tree fallback)
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			Object urlObj = cls.getMethod("getActiveYoutubeUrl").invoke(null);
			if (urlObj instanceof String s) {
				String vid = extractYoutubeVideoId(s, false);
				if (vid != null) return vid;
			}
		} catch (Throwable ignored) {}

		WebView ytWv = findActiveYoutubeWebViewOnMain();
		if (ytWv != null) {
			try {
				String vid = extractYoutubeVideoId(ytWv.getUrl(), false);
				if (vid != null) return vid;
			} catch (Throwable ignored) {}
		}
		return null;
	}

	@Nullable
	private WebView findActiveYoutubeWebViewOnMain() {
		// Tier 0: Previously discovered attached YoutubeWebView (survives MainCarActivity.onPause in Coolwalk!)
		WeakReference<WebView> cRef = cachedYoutubeWebViewRef;
		if (cRef != null) {
			WebView cached = cRef.get();
			if (cached != null && cached.isAttachedToWindow()) return cached;
		}
		// Tier 1: WebBrowserFragment static ref
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			Object wvObj = cls.getMethod("getActiveYoutubeWebView").invoke(null);
			if (wvObj instanceof WebView wv && wv.isAttachedToWindow()) {
				cachedYoutubeWebViewRef = new WeakReference<>(wv);
				return wv;
			}
		} catch (Throwable ignored) {}
		// Tier 2: Foreground OR Coolwalk-paused MainCarActivity (liveInstance survives onPause!)
		try {
			MainCarActivity car = (MainCarActivity.activeInstance != null)
					? MainCarActivity.activeInstance : MainCarActivity.liveInstance;
			if (car != null && car.getWindow() != null) {
				WebView found = findYoutubeWebViewInTree(car.getWindow().getDecorView());
				if (found != null) {
					cachedYoutubeWebViewRef = new WeakReference<>(found);
					return found;
				}
			}
		} catch (Throwable ignored) {}
		// Tier 3: MediaSessionCallback assistant delegate window
		try {
			if (callback != null && callback.getAssistant() instanceof MainActivityDelegate d
					&& d.getWindow() != null) {
				WebView found = findYoutubeWebViewInTree(d.getWindow().getDecorView());
				if (found != null) {
					cachedYoutubeWebViewRef = new WeakReference<>(found);
					return found;
				}
			}
		} catch (Throwable ignored) {}
		// Tier 4: Phone MainActivity
		try {
			MainActivity phone = MainActivity.getActiveInstance();
			if (phone != null && phone.getWindow() != null) {
				WebView found = findYoutubeWebViewInTree(phone.getWindow().getDecorView());
				if (found != null) {
					cachedYoutubeWebViewRef = new WeakReference<>(found);
					return found;
				}
			}
		} catch (Throwable ignored) {}
		return null;
	}

	@Nullable
	private static WebView findYoutubeWebViewInTree(@Nullable View root) {
		if (root == null) return null;
		if (root instanceof WebView wv && wv.getClass().getSimpleName().contains("Youtube")) {
			return wv;
		}
		if (root instanceof ViewGroup vg) {
			for (int i = 0; i < vg.getChildCount(); i++) {
				WebView found = findYoutubeWebViewInTree(vg.getChildAt(i));
				if (found != null) return found;
			}
		}
		return null;
	}

	private void scheduleYoutubeBannerRecheck(@NonNull MediaMetadataCompat rawMeta,
											  @NonNull String itemKey,
											  @Nullable String staleVid,
											  final int attempt) {
		if (youtubeBannerRecheckRunnable != null) {
			lifecycleHandler.removeCallbacks(youtubeBannerRecheckRunnable);
			youtubeBannerRecheckRunnable = null;
		}
		final long delayMs = (attempt == 1) ? 900L : ((attempt == 2) ? 1500L : ((attempt == 3) ? 2000L : 2400L));
		Runnable task = () -> {
			youtubeBannerRecheckRunnable = null;
			if (isTeardownActive || session == null) return;
			if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB || isWebAnchorMetadataActive()) return;
			if (!isActiveEngineYoutube()) return;

			probeActiveYoutubeMetadataOnMain(false);
			if (attempt < 4 && (staleVid == null || staleVid.equals(lastYoutubeBannerVid))) {
				scheduleYoutubeBannerRecheck(rawMeta, itemKey, staleVid, attempt + 1);
			}
		};
		youtubeBannerRecheckRunnable = task;
		lifecycleHandler.postDelayed(task, delayMs);
	}

	@Nullable
	private Bitmap fetchYoutubeVideoBanner(@NonNull String videoId) {
		Bitmap cached = youtubeBannerCache.get(videoId);
		if (cached != null && !cached.isRecycled()) return cached;

		String[] urls = new String[] {
				"https://i.ytimg.com/vi/" + videoId + "/maxresdefault.jpg",
				"https://i.ytimg.com/vi/" + videoId + "/sddefault.jpg",
				"https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg"
		};
		for (int i = 0; i < urls.length; i++) {
			Bitmap bmp = loadBitmapFromUri(urls[i]);
			// YouTube returns a 120x90 grey placeholder when maxresdefault/sddefault does not exist
			if (bmp == null || bmp.getWidth() < 300 || bmp.getHeight() < 180) {
				if (bmp != null && !bmp.isRecycled()) bmp.recycle();
				continue;
			}
			// sddefault (640x480) and hqdefault (480x360) include 12.5% black 4:3 letterbox bars top & bottom:
			// trim them into clean 16:9 artwork before feeding into Coolwalk full-bleed renderer.
			Bitmap clean = (i >= 1) ? trimYoutubeLetterboxBars(bmp) : bmp;
			youtubeBannerCache.put(videoId, clean);
			return clean;
		}
		return null;
	}

	@NonNull
	private static Bitmap trimYoutubeLetterboxBars(@NonNull Bitmap src) {
		int w = src.getWidth();
		int h = src.getHeight();
		if (w < 300 || h < 200) return src;
		float ratio = (float) w / (float) h;
		if (ratio > 1.48f) return src; // already 16:9 widescreen
		int trim = h / 8; // 12.5% top and 12.5% bottom -> turns 4:3 into clean 16:9
		int newH = h - trim * 2;
		if (newH < 120) return src;
		// Verify top/bottom strips are actually dark letterbox bars before trimming
		double stripLuma = 0;
		int samples = 0;
		for (int gx = 1; gx <= 4; gx++) {
			int x = (w * gx) / 5;
			int pTop = src.getPixel(x, Math.max(1, trim / 2));
			int pBot = src.getPixel(x, Math.min(h - 2, h - trim / 2));
			stripLuma += (Color.red(pTop) * 0.299 + Color.green(pTop) * 0.587 + Color.blue(pTop) * 0.114);
			stripLuma += (Color.red(pBot) * 0.299 + Color.green(pBot) * 0.587 + Color.blue(pBot) * 0.114);
			samples += 2;
		}
		if (samples == 0 || (stripLuma / samples) > 22.0) return src;
		try {
			return Bitmap.createBitmap(src, 0, trim, w, newH);
		} catch (Throwable ignored) {
			return src;
		}
	}

	private void publishEnhancedMetadataOnMain(@NonNull MediaMetadataCompat enhanced, @NonNull String sig) {
		if (session == null || isTeardownActive) return;
		lastEnhancedMetaSignature = sig;
		Bitmap pubBmp = enhanced.getBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART);
		lastPublishedEnhancedArtRef = (pubBmp != null) ? new WeakReference<>(pubBmp) : null;
		isSelfMetadataUpdate = true;
		try {
			session.setMetadata(enhanced);
		} catch (Throwable t) {
			Log.w(t, "[" + MODULE_VER + "] session.setMetadata(enhanced) failed");
		} finally {
			isSelfMetadataUpdate = false;
		}
	}

	private static String buildMetadataSignature(@NonNull MediaMetadataCompat m) {
		String id = m.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID);
		String t = firstNonEmpty(m.getString(MediaMetadataCompat.METADATA_KEY_TITLE),
				m.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE), "");
		String s = firstNonEmpty(m.getString(MediaMetadataCompat.METADATA_KEY_ARTIST),
				m.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE), "");
		long d = m.getLong(MediaMetadataCompat.METADATA_KEY_DURATION);
		return (id != null ? id : "") + "|" + t + "|" + s + "|" + d;
	}

	private static String buildNativeItemKey(@NonNull MediaMetadataCompat m) {
		String id = m.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID);
		String t = firstNonEmpty(m.getString(MediaMetadataCompat.METADATA_KEY_TITLE),
				m.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE), "");
		return (id != null ? id : "") + "|" + t;
	}

	private static String firstNonEmpty(@Nullable String... vals) {
		if (vals == null) return "";
		for (String v : vals) {
			if (v != null && !v.trim().isEmpty()) return v.trim();
		}
		return "";
	}

	private static MediaMetadataCompat rebuildMetadataWithCoolwalkBitmap(@NonNull MediaMetadataCompat src,
																		 @NonNull Bitmap vibrantBitmap,
																		 @Nullable String overrideMediaId,
																		 @Nullable String overrideTitle) {
		MediaMetadataCompat.Builder b = new MediaMetadataCompat.Builder();
		String[] textKeys = new String[] {
				MediaMetadataCompat.METADATA_KEY_MEDIA_ID,
				MediaMetadataCompat.METADATA_KEY_TITLE,
				MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE,
				MediaMetadataCompat.METADATA_KEY_ARTIST,
				MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE,
				MediaMetadataCompat.METADATA_KEY_ALBUM,
				MediaMetadataCompat.METADATA_KEY_DISPLAY_DESCRIPTION,
				MediaMetadataCompat.METADATA_KEY_GENRE,
				MediaMetadataCompat.METADATA_KEY_AUTHOR,
				MediaMetadataCompat.METADATA_KEY_WRITER,
				MediaMetadataCompat.METADATA_KEY_COMPOSER,
				MediaMetadataCompat.METADATA_KEY_ALBUM_ARTIST,
				MediaMetadataCompat.METADATA_KEY_DATE,
				MediaMetadataCompat.METADATA_KEY_MEDIA_URI
		};
		for (String k : textKeys) {
			if (src.containsKey(k)) {
				CharSequence cs = src.getText(k);
				if (cs != null) b.putText(k, cs);
			}
		}
		if (overrideMediaId != null && !overrideMediaId.isEmpty()) {
			b.putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, overrideMediaId);
		}
		if (overrideTitle != null && !overrideTitle.isEmpty()) {
			b.putString(MediaMetadataCompat.METADATA_KEY_TITLE, overrideTitle);
			b.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, overrideTitle);
		}
		String[] longKeys = new String[] {
				MediaMetadataCompat.METADATA_KEY_DURATION,
				MediaMetadataCompat.METADATA_KEY_TRACK_NUMBER,
				MediaMetadataCompat.METADATA_KEY_NUM_TRACKS,
				MediaMetadataCompat.METADATA_KEY_DISC_NUMBER,
				MediaMetadataCompat.METADATA_KEY_YEAR
		};
		for (String k : longKeys) {
			if (src.containsKey(k)) {
				b.putLong(k, src.getLong(k));
			}
		}
		b.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, vibrantBitmap);
		b.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, vibrantBitmap);
		return b.build();
	}

	@Nullable
	private Bitmap loadBitmapFromUri(@NonNull String uriStr) {
		try {
			if (uriStr.startsWith("content://") || uriStr.startsWith("file://")) {
				try (InputStream in = getContentResolver().openInputStream(Uri.parse(uriStr))) {
					if (in == null) return null;
					BitmapFactory.Options opts = new BitmapFactory.Options();
					opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
					return BitmapFactory.decodeStream(in, null, opts);
				}
			}
			if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
				HttpURLConnection conn = null;
				try {
					conn = (HttpURLConnection) new URL(uriStr).openConnection();
					conn.setConnectTimeout(3000);
					conn.setReadTimeout(4000);
					if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
					try (InputStream in = conn.getInputStream()) {
						ByteArrayOutputStream bos = new ByteArrayOutputStream();
						byte[] buf = new byte[8192];
						int n;
						int total = 0;
						while ((n = in.read(buf)) > 0) {
							total += n;
							if (total > 2_000_000) return null;
							bos.write(buf, 0, n);
						}
						byte[] data = bos.toByteArray();
						BitmapFactory.Options opts = new BitmapFactory.Options();
						opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
						return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
					}
				} finally {
					if (conn != null) conn.disconnect();
				}
			}
		} catch (Throwable ignored) {}
		return null;
	}

	/**
	 * Captures a real live frame from Permata's native VideoView (IPTV / Local Video)
	 * via PixelCopy (API 24+ SurfaceView) or TextureView.getBitmap() while visible.
	 */
	private void captureNativeVideoSnapshotIfVisible() {
		if (callback == null || !callback.isPlaying() || isTeardownActive) return;
		final MediaMetadataCompat rawMeta = lastRawNativeMetadata;
		final String itemKey = lastNativeMediaKey;
		if (rawMeta == null || itemKey == null) return;

		View vv = null;
		try {
			vv = callback.getVideoView();
		} catch (Throwable ignored) {}
		if (vv == null || !vv.isAttachedToWindow() || !vv.isShown() || vv.getWidth() < 64 || vv.getHeight() < 64) {
			return;
		}

		TextureView tv = findFirstTextureView(vv);
		if (tv != null && tv.isAvailable() && tv.isShown() && tv.getWidth() > 0 && tv.getHeight() > 0) {
			try {
				Bitmap snap = tv.getBitmap(COOLWALK_CARD_PX, COOLWALK_CARD_PX);
				if (snap != null && !isDarkBlankBitmap(snap)) {
					cachedNativeVideoSnap = snap;
					cachedNativeVideoSnapKey = itemKey;
					enhanceNativeMetadataAsync(rawMeta, itemKey, snap);
				} else if (snap != null) {
					snap.recycle();
				}
			} catch (Throwable ignored) {}
			return;
		}

		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
			SurfaceView sv = findFirstSurfaceView(vv);
			if (sv == null || !sv.isAttachedToWindow() || !sv.isShown()
					|| sv.getWidth() < 64 || sv.getHeight() < 64
					|| sv.getHolder() == null || sv.getHolder().getSurface() == null
					|| !sv.getHolder().getSurface().isValid()) {
				return;
			}
			try {
				if (pixelCopyThread == null) {
					pixelCopyThread = new HandlerThread("PermataPixelCopy");
					pixelCopyThread.start();
					pixelCopyHandler = new Handler(pixelCopyThread.getLooper());
				}
				int sw = sv.getWidth();
				int sh = sv.getHeight();
				int targetW = COOLWALK_CARD_PX;
				int targetH = Math.max(200, Math.min(COOLWALK_CARD_PX, (int) ((long) targetW * sh / Math.max(1, sw))));
				final Bitmap copyBmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
				PixelCopy.request(sv, copyBmp, copyResult -> {
					if (copyResult == PixelCopy.SUCCESS && !isTeardownActive && !isDarkBlankBitmap(copyBmp)) {
						lifecycleHandler.post(() -> {
							if (isTeardownActive || !itemKey.equals(lastNativeMediaKey)) {
								copyBmp.recycle();
								return;
							}
							cachedNativeVideoSnap = copyBmp;
							cachedNativeVideoSnapKey = itemKey;
							MediaMetadataCompat curRaw = lastRawNativeMetadata;
							if (curRaw != null) {
								enhanceNativeMetadataAsync(curRaw, itemKey, copyBmp);
							}
						});
					} else {
						copyBmp.recycle();
					}
				}, pixelCopyHandler);
			} catch (Throwable ignored) {}
		}
	}

	@Nullable
	private static SurfaceView findFirstSurfaceView(@Nullable View root) {
		if (root == null) return null;
		if (root instanceof SurfaceView sv) return sv;
		if (root instanceof ViewGroup vg) {
			for (int i = 0; i < vg.getChildCount(); i++) {
				SurfaceView found = findFirstSurfaceView(vg.getChildAt(i));
				if (found != null) return found;
			}
		}
		return null;
	}

	@Nullable
	private static TextureView findFirstTextureView(@Nullable View root) {
		if (root == null) return null;
		if (root instanceof TextureView tv) return tv;
		if (root instanceof ViewGroup vg) {
			for (int i = 0; i < vg.getChildCount(); i++) {
				TextureView found = findFirstTextureView(vg.getChildAt(i));
				if (found != null) return found;
			}
		}
		return null;
	}

	private static boolean isDarkBlankBitmap(@NonNull Bitmap bmp) {
		int w = bmp.getWidth();
		int h = bmp.getHeight();
		if (w < 8 || h < 8) return true;
		double lumaSum = 0;
		int samples = 0;
		for (int gx = 1; gx <= 4; gx++) {
			for (int gy = 1; gy <= 4; gy++) {
				int px = bmp.getPixel((w * gx) / 5, (h * gy) / 5);
				lumaSum += (Color.red(px) * 0.299 + Color.green(px) * 0.587 + Color.blue(px) * 0.114);
				samples++;
			}
		}
		return (samples == 0) || ((lumaSum / samples) < 10.0);
	}

	private static boolean isLikelyLogoBitmap(@NonNull Bitmap bmp) {
		int w = bmp.getWidth();
		int h = bmp.getHeight();
		if (w <= 0 || h <= 0) return false;
		if (bmp.hasAlpha()) {
			int transparentCorners = 0;
			int[] pts = new int[] {
					bmp.getPixel(0, 0),
					bmp.getPixel(w - 1, 0),
					bmp.getPixel(0, h - 1),
					bmp.getPixel(w - 1, h - 1),
					bmp.getPixel(w / 2, 0),
					bmp.getPixel(0, h / 2)
			};
			for (int p : pts) {
				if (Color.alpha(p) < 220) transparentCorners++;
			}
			if (transparentCorners >= 2) return true;
		}
		int c0 = bmp.getPixel(2, 2);
		int c1 = bmp.getPixel(Math.max(0, w - 3), 2);
		int c2 = bmp.getPixel(2, Math.max(0, h - 3));
		int c3 = bmp.getPixel(Math.max(0, w - 3), Math.max(0, h - 3));
		if (colorClose(c0, c1, 14) && colorClose(c0, c2, 14) && colorClose(c0, c3, 14)) {
			float[] hsv = new float[3];
			Color.colorToHSV(c0, hsv);
			if (hsv[1] < 0.12f || hsv[2] > 0.92f || hsv[2] < 0.10f) {
				return true;
			}
		}
		return Math.max(w, h) <= 220;
	}

	private static boolean colorClose(int a, int b, int tol) {
		return Math.abs(Color.red(a) - Color.red(b)) <= tol
				&& Math.abs(Color.green(a) - Color.green(b)) <= tol
				&& Math.abs(Color.blue(a) - Color.blue(b)) <= tol;
	}

	private static int extractDominantVibrantColor(@Nullable Bitmap bmp, @NonNull String seedKey, @Nullable String platform) {
		if (bmp != null && !bmp.isRecycled() && bmp.getWidth() >= 8 && bmp.getHeight() >= 8) {
			int w = bmp.getWidth();
			int h = bmp.getHeight();
			int bestColor = 0;
			float bestScore = -1f;
			float[] hsv = new float[3];
			int stepX = Math.max(1, w / 16);
			int stepY = Math.max(1, h / 16);
			for (int y = stepY / 2; y < h; y += stepY) {
				for (int x = stepX / 2; x < w; x += stepX) {
					int p = bmp.getPixel(x, y);
					if (Color.alpha(p) < 180) continue;
					Color.colorToHSV(p, hsv);
					if (hsv[1] < 0.22f || hsv[2] < 0.18f) continue;
					float score = hsv[1] * 1.35f + hsv[2] * 0.65f;
					if (score > bestScore) {
						bestScore = score;
						bestColor = p;
					}
				}
			}
			if (bestScore > 0.55f) {
				Color.colorToHSV(bestColor, hsv);
				hsv[1] = Math.max(0.76f, Math.min(0.96f, hsv[1] * 1.18f));
				hsv[2] = Math.max(0.82f, Math.min(0.98f, hsv[2] * 1.10f));
				return Color.HSVToColor(hsv);
			}
		}
		return resolveVibrantPalettePrimary(seedKey, platform);
	}

	private static int resolveVibrantPalettePrimary(@NonNull String seedKey, @Nullable String platform) {
		String p = (platform != null) ? platform.toLowerCase(java.util.Locale.US) : "";
		if (p.contains("douyin")) return 0xFFFF2C6D;
		if (p.contains("tiktok")) return 0xFFFE2C55;
		if (p.contains("instagram")) return 0xFFE1306C;
		if (p.contains("facebook")) return 0xFF1890FF;
		if (p.contains("bilibili")) return 0xFFFB7299;
		if (p.contains("youtube")) return 0xFFFF2442;

		int[] jewelPalette = new int[] {
				0xFFE91E8C,
				0xFF00C2FF,
				0xFFFF5E3A,
				0xFF8B5CF6,
				0xFF10B981,
				0xFFF59E0B,
				0xFF3B82F6,
				0xFFEC4899,
				0xFF14B8A6,
				0xFFFF3D71
		};
		int idx = Math.abs(seedKey.hashCode()) % jewelPalette.length;
		return jewelPalette[idx];
	}

	private static int deriveSecondaryVibrantColor(int primary, @Nullable String platform) {
		String p = (platform != null) ? platform.toLowerCase(java.util.Locale.US) : "";
		if (p.contains("douyin") || p.contains("tiktok")) return 0xFF00F2EA;
		if (p.contains("instagram")) return 0xFFFF9800;
		if (p.contains("facebook")) return 0xFF00E5FF;
		if (p.contains("bilibili")) return 0xFF23ADE5;
		if (p.contains("youtube")) return 0xFFFF7A00;

		float[] hsv = new float[3];
		Color.colorToHSV(primary, hsv);
		hsv[0] = (hsv[0] + 46f) % 360f;
		hsv[1] = Math.max(0.78f, hsv[1]);
		hsv[2] = Math.max(0.88f, hsv[2]);
		return Color.HSVToColor(hsv);
	}

	private static int darkenColor(int color, float valueFactor) {
		float[] hsv = new float[3];
		Color.colorToHSV(color, hsv);
		hsv[1] = Math.min(1.0f, hsv[1] * 1.10f);
		hsv[2] = Math.max(0.10f, Math.min(1.0f, hsv[2] * valueFactor));
		return Color.HSVToColor(hsv);
	}

	private static int withAlpha(int color, int alpha) {
		return Color.argb(Math.max(0, Math.min(255, alpha)), Color.red(color), Color.green(color), Color.blue(color));
	}

	@Nullable
	private static Bitmap renderCoolwalkCardBitmap(@Nullable Bitmap sourceArt,
												   boolean isLiveVideoFrame,
												   boolean isLogoSource,
												   @Nullable Bitmap cornerLogoBadge,
												   @NonNull String title,
												   @NonNull String subtitle,
												   @Nullable String platform) {
		final int S = COOLWALK_CARD_PX;
		Bitmap out = Bitmap.createBitmap(S, S, Bitmap.Config.RGB_565);
		Canvas canvas = new Canvas(out);
		String seed = title + "|" + subtitle;
		int primary = extractDominantVibrantColor(
				(cornerLogoBadge != null) ? cornerLogoBadge : sourceArt, seed, platform);
		int secondary = deriveSecondaryVibrantColor(primary, platform);
		int deepBase = darkenColor(primary, 0.22f);

		if (sourceArt != null && !sourceArt.isRecycled() && !isLogoSource) {
			int sw = sourceArt.getWidth();
			int sh = sourceArt.getHeight();
			int crop = Math.min(sw, sh);
			int left = (sw - crop) / 2;
			int top = Math.max(0, (int) ((sh - crop) * 0.42f));
			if (top + crop > sh) top = sh - crop;
			Rect srcRect = new Rect(left, top, left + crop, top + crop);
			RectF dstRect = new RectF(0, 0, S, S);

			Paint imgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
			ColorMatrix cm = new ColorMatrix();
			cm.setSaturation(isLiveVideoFrame ? 1.32f : 1.26f);
			float contrast = isLiveVideoFrame ? 1.08f : 1.05f;
			float shift = (-0.5f * contrast + 0.5f) * 255f;
			ColorMatrix contrastM = new ColorMatrix(new float[] {
					contrast, 0, 0, 0, shift,
					0, contrast, 0, 0, shift,
					0, 0, contrast, 0, shift,
					0, 0, 0, 1, 0
			});
			cm.postConcat(contrastM);
			imgPaint.setColorFilter(new ColorMatrixColorFilter(cm));
			canvas.drawBitmap(sourceArt, srcRect, dstRect, imgPaint);

			// [PMS-v6.21] Material 3 Expressive AA Beta renders artwork inside a dedicated square thumbnail
			// while generating its own blurred host backdrop. Keep the thumbnail bright and unobstructed
			// in both Light & Dark Mode with only a subtle bottom-edge vignette.
			Paint topAura = new Paint(Paint.ANTI_ALIAS_FLAG);
			topAura.setShader(new LinearGradient(0, 0, S, S * 0.22f,
					withAlpha(primary, 36), withAlpha(secondary, 0), Shader.TileMode.CLAMP));
			canvas.drawRect(0, 0, S, S * 0.24f, topAura);

			Paint bottomScrim = new Paint(Paint.ANTI_ALIAS_FLAG);
			bottomScrim.setShader(new LinearGradient(0, S * 0.72f, 0, S,
					new int[] { 0x00000000, withAlpha(deepBase, 42), withAlpha(darkenColor(primary, 0.18f), 92) },
					new float[] { 0.0f, 0.55f, 1.0f },
					Shader.TileMode.CLAMP));
			canvas.drawRect(0, S * 0.72f, S, S, bottomScrim);

			if (cornerLogoBadge != null && !cornerLogoBadge.isRecycled()) {
				drawTopRightLogoBadge(canvas, cornerLogoBadge, S, primary);
			}
		} else {
			Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
			bgPaint.setShader(new LinearGradient(0, 0, S, S,
					new int[] { darkenColor(primary, 0.42f), deepBase, darkenColor(secondary, 0.34f) },
					new float[] { 0.0f, 0.52f, 1.0f },
					Shader.TileMode.CLAMP));
			canvas.drawRect(0, 0, S, S, bgPaint);

			Paint orb1 = new Paint(Paint.ANTI_ALIAS_FLAG);
			orb1.setShader(new RadialGradient(S * 0.22f, S * 0.24f, S * 0.64f,
					new int[] { withAlpha(primary, 225), withAlpha(primary, 95), 0x00000000 },
					new float[] { 0.0f, 0.48f, 1.0f },
					Shader.TileMode.CLAMP));
			canvas.drawRect(0, 0, S, S, orb1);

			Paint orb2 = new Paint(Paint.ANTI_ALIAS_FLAG);
			orb2.setShader(new RadialGradient(S * 0.84f, S * 0.54f, S * 0.58f,
					new int[] { withAlpha(secondary, 215), withAlpha(secondary, 75), 0x00000000 },
					new float[] { 0.0f, 0.50f, 1.0f },
					Shader.TileMode.CLAMP));
			canvas.drawRect(0, 0, S, S, orb2);

			drawLuminousSoundWaves(canvas, S, primary, secondary);

			if (sourceArt != null && !sourceArt.isRecycled()) {
				float cardSize = S * 0.46f;
				float cx = S * 0.50f;
				float cy = S * 0.40f;
				RectF badgeRect = new RectF(cx - cardSize / 2f, cy - cardSize / 2f,
						cx + cardSize / 2f, cy + cardSize / 2f);

				Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
				halo.setShader(new RadialGradient(cx, cy, cardSize * 0.85f,
						withAlpha(primary, 130), 0x00000000, Shader.TileMode.CLAMP));
				canvas.drawCircle(cx, cy, cardSize * 0.85f, halo);

				Paint glassBg = new Paint(Paint.ANTI_ALIAS_FLAG);
				glassBg.setColor(0xD8FFFFFF);
				canvas.drawRoundRect(badgeRect, 34f, 34f, glassBg);

				Paint glassBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
				glassBorder.setStyle(Paint.Style.STROKE);
				glassBorder.setStrokeWidth(3f);
				glassBorder.setColor(withAlpha(Color.WHITE, 190));
				canvas.drawRoundRect(badgeRect, 34f, 34f, glassBorder);

				float pad = cardSize * 0.12f;
				float innerMax = cardSize - pad * 2f;
				float scale = Math.min(innerMax / Math.max(1, sourceArt.getWidth()),
						innerMax / Math.max(1, sourceArt.getHeight()));
				float dw = sourceArt.getWidth() * scale;
				float dh = sourceArt.getHeight() * scale;
				RectF logoDst = new RectF(cx - dw / 2f, cy - dh / 2f, cx + dw / 2f, cy + dh / 2f);
				Paint lp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
				canvas.drawBitmap(sourceArt, null, logoDst, lp);
			} else {
				drawVibrantMusicEmblem(canvas, S, primary, secondary);
			}

			Paint bottomScrim = new Paint(Paint.ANTI_ALIAS_FLAG);
			bottomScrim.setShader(new LinearGradient(0, S * 0.56f, 0, S,
					new int[] { 0x00000000, withAlpha(darkenColor(primary, 0.14f), 215) },
					new float[] { 0.0f, 1.0f },
					Shader.TileMode.CLAMP));
			canvas.drawRect(0, S * 0.56f, S, S, bottomScrim);
		}
		return out;
	}

	private static void drawTopRightLogoBadge(@NonNull Canvas canvas, @NonNull Bitmap logo, int S, int accent) {
		float box = S * 0.21f;
		float margin = S * 0.045f;
		RectF pill = new RectF(S - margin - box, margin, S - margin, margin + box);
		Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
		bg.setColor(0xCC121622);
		canvas.drawRoundRect(pill, 22f, 22f, bg);
		Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
		border.setStyle(Paint.Style.STROKE);
		border.setStrokeWidth(2.5f);
		border.setColor(withAlpha(accent, 210));
		canvas.drawRoundRect(pill, 22f, 22f, border);

		float pad = box * 0.15f;
		float inner = box - pad * 2f;
		float scale = Math.min(inner / Math.max(1, logo.getWidth()), inner / Math.max(1, logo.getHeight()));
		float dw = logo.getWidth() * scale;
		float dh = logo.getHeight() * scale;
		float cx = pill.centerX();
		float cy = pill.centerY();
		Paint lp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
		canvas.drawBitmap(logo, null, new RectF(cx - dw / 2f, cy - dh / 2f, cx + dw / 2f, cy + dh / 2f), lp);
	}

	private static void drawTopLeftAccentPill(@NonNull Canvas canvas, int S, int primary, int secondary) {
		float r = S * 0.018f;
		float cx = S * 0.07f;
		float cy = S * 0.07f;
		Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
		glow.setShader(new RadialGradient(cx, cy, r * 3.4f,
				withAlpha(primary, 190), 0x00000000, Shader.TileMode.CLAMP));
		canvas.drawCircle(cx, cy, r * 3.4f, glow);
		Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
		dot.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r, primary, secondary, Shader.TileMode.CLAMP));
		canvas.drawCircle(cx, cy, r, dot);
	}

	private static void drawLuminousSoundWaves(@NonNull Canvas canvas, int S, int primary, int secondary) {
		Paint waveGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
		waveGlow.setStyle(Paint.Style.STROKE);
		waveGlow.setStrokeCap(Paint.Cap.ROUND);

		float baseY = S * 0.67f;
		int[] widths = new int[] { 10, 4 };
		int[] alphas = new int[] { 70, 210 };
		for (int pass = 0; pass < 2; pass++) {
			waveGlow.setStrokeWidth(widths[pass]);
			waveGlow.setShader(new LinearGradient(0, baseY, S, baseY,
					withAlpha(primary, alphas[pass]), withAlpha(secondary, alphas[pass]), Shader.TileMode.CLAMP));
			Path p1 = new Path();
			Path p2 = new Path();
			for (int x = 0; x <= S; x += 8) {
				float nx = (float) x / S;
				float env = (float) Math.sin(nx * Math.PI);
				float y1 = baseY + (float) Math.sin(nx * Math.PI * 4.0) * (S * 0.055f) * env;
				float y2 = baseY + (float) Math.cos(nx * Math.PI * 3.2 + 0.8) * (S * 0.038f) * env;
				if (x == 0) {
					p1.moveTo(x, y1);
					p2.moveTo(x, y2);
				} else {
					p1.lineTo(x, y1);
					p2.lineTo(x, y2);
				}
			}
			canvas.drawPath(p1, waveGlow);
			waveGlow.setShader(new LinearGradient(0, baseY, S, baseY,
					withAlpha(secondary, alphas[pass]), withAlpha(primary, alphas[pass]), Shader.TileMode.CLAMP));
			canvas.drawPath(p2, waveGlow);
		}
	}

	private static void drawVibrantMusicEmblem(@NonNull Canvas canvas, int S, int primary, int secondary) {
		float cx = S * 0.50f;
		float cy = S * 0.37f;
		float outerR = S * 0.21f;

		Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
		ring.setStyle(Paint.Style.STROKE);
		ring.setStrokeWidth(2.5f);
		ring.setColor(withAlpha(Color.WHITE, 48));
		canvas.drawCircle(cx, cy, outerR * 1.48f, ring);
		ring.setColor(withAlpha(Color.WHITE, 82));
		canvas.drawCircle(cx, cy, outerR * 1.22f, ring);

		Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
		disc.setShader(new LinearGradient(cx - outerR, cy - outerR, cx + outerR, cy + outerR,
				withAlpha(primary, 215), withAlpha(secondary, 225), Shader.TileMode.CLAMP));
		canvas.drawCircle(cx, cy, outerR, disc);

		Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
		rim.setStyle(Paint.Style.STROKE);
		rim.setStrokeWidth(3f);
		rim.setColor(withAlpha(Color.WHITE, 190));
		canvas.drawCircle(cx, cy, outerR, rim);

		Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
		bar.setColor(0xF5FFFFFF);
		float[] heights = new float[] { 0.34f, 0.64f, 0.86f, 0.56f, 0.38f };
		float barW = outerR * 0.14f;
		float gap = outerR * 0.11f;
		float totalW = heights.length * barW + (heights.length - 1) * gap;
		float startX = cx - totalW / 2f;
		for (int i = 0; i < heights.length; i++) {
			float bh = outerR * heights[i];
			float bx = startX + i * (barW + gap);
			RectF br = new RectF(bx, cy - bh / 2f, bx + barW, cy + bh / 2f);
			canvas.drawRoundRect(br, barW / 2f, barW / 2f, bar);
		}
	}

	@Override
	public IBinder onBind(Intent intent) {
		String action = intent != null ? intent.getAction() : null;
		if (SERVICE_INTERFACE.equals(action)) {
			isForYouBrowseSession = true;
			Log.i("[FOR_YOU][LIFECYCLE] PermataMediaService.onBind | action=" + action);
		} else if (ACTION_MEDIA_SERVICE.equals(action)) {
			hasActiveRuntimeWork = true;
			isForYouBrowseSession = false;
			isTeardownActive = false;
			clearTeardownTimers();
			Log.i(sessionTag() + "[LIFECYCLE] PermataMediaService.onBind | action=" + action + ", teardownTimersCleared=true");
		} else {
			Log.i(sessionTag() + "[LIFECYCLE] PermataMediaService.onBind | action=" + action);
		}
		if (BuildConfig.D || (intent != null && !intent.hasExtra(INTENT_ATTR_NOTIF_COLOR))) {
			var poi = PermataApplication.get().getAddonManager().getAddon("poi");
			if (poi != null) poi.start();
		}
		if (ACTION_MEDIA_SERVICE.equals(action)) {
			notifColor = intent.getIntExtra(INTENT_ATTR_NOTIF_COLOR, notifColor);
			return new ServiceBinder();
		}
		return super.onBind(intent);
	}

	@Override
	public void onRebind(Intent intent) {
		super.onRebind(intent);
		String action = intent != null ? intent.getAction() : null;
		if (ACTION_MEDIA_SERVICE.equals(action)) {
			hasActiveRuntimeWork = true;
			isForYouBrowseSession = false;
			isTeardownActive = false;
			clearTeardownTimers();
			Log.i(sessionTag() + "[LIFECYCLE] PermataMediaService.onRebind | action=" + action + ", teardownTimersCleared=true");
		}
	}

	@Override
	public boolean onUnbind(Intent intent) {
		String action = intent != null ? intent.getAction() : null;
		String tag = SERVICE_INTERFACE.equals(action) ? "[FOR_YOU]" : sessionTag();
		Log.i(tag + "[LIFECYCLE] PermataMediaService.onUnbind | action=" + action);
		if (SERVICE_INTERFACE.equals(action)) {
			isForYouBrowseSession = false;
		}
		if (BuildConfig.D || (intent != null && !intent.hasExtra(INTENT_ATTR_NOTIF_COLOR))) {
			var poi = PermataApplication.get().getAddonManager().getAddon("poi");
			if (poi != null) poi.stop();
		}
		if (ACTION_MEDIA_SERVICE.equals(action) && hasEstablishedSession && !isTeardownActive) {
			lifecycleHandler.removeCallbacks(unbindRecheckRunnable);
			lifecycleHandler.postDelayed(unbindRecheckRunnable, 500L);
		}
		return ACTION_MEDIA_SERVICE.equals(action) || SERVICE_INTERFACE.equals(action) || super.onUnbind(intent);
	}

	@Override
	public BrowserRoot onGetRoot(@NonNull String clientPackageName, int clientUid, Bundle rootHints) {
		isForYouBrowseSession = true;
		Log.i("[FOR_YOU][BROWSE] onGetRoot | client=" + clientPackageName);
		String lowerClient = clientPackageName.toLowerCase(java.util.Locale.US);
		if (lowerClient.contains("gearhead") || lowerClient.contains("projection")) {
			if (isTeardownActive && session != null && !sessionReleased) {
				isTeardownActive = false;
				clearTeardownTimers();
			}
			restoreStartupStandbyCardIfIdle("onGetRoot:" + clientPackageName);
		}
		Bundle extras = new Bundle();
		extras.putBoolean(EXTRA_MEDIA_SEARCH_SUPPORTED, true);
		extras.putBoolean(CONTENT_STYLE_SUPPORTED, true);
		extras.putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE);
		extras.putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE);
		return new BrowserRoot(getLib().getRootId(), extras);
	}

	@Override
	public void onConfigurationChanged(Configuration newConfig) {
		super.onConfigurationChanged(newConfig);
	}

	@Override
	public void onLoadChildren(@NonNull String parentMediaId, @NonNull Result<List<MediaItem>> result) {
		getLib().getChildren(parentMediaId, result);
	}

	@Override
	public void onLoadItem(String itemId, @NonNull Result<MediaItem> result) {
		getLib().getItem(itemId, result);
	}

	@Override
	public void onSearch(@NonNull String query, Bundle extras, @NonNull Result<List<MediaItem>> result) {
		getLib().search(query, result);
	}

	@Override
	public void onLowMemory() {
		Log.w(sessionTag() + "[LIFECYCLE] onLowMemory | action=CLEAR_CACHE");
		if (lib != null) lib.clearCache();
	}

	@SuppressLint("SwitchIntDef")
	void updateNotification(int st, PlayableItem currentItem) {
		switch (st) {
			case STATE_NONE, STATE_STOPPED, STATE_ERROR -> {
				if (isForYouBrowseSession) {
					Log.i("[FOR_YOU][PLAYBACK] State Changed | state=" + st + ", action=STOP_FOREGROUND");
				}
				try {
					stopForeground(true);
				} catch (Exception ignored) {}
				try {
					NotificationManagerCompat.from(this).cancel(NOTIF_ID);
				} catch (Exception ignored) {}
			}
			case STATE_PAUSED -> {
				if (isForYouBrowseSession) {
					Log.i("[FOR_YOU][PLAYBACK] State Changed | state=PAUSED, title="
							+ (currentItem != null ? currentItem.getName() : "unknown"));
				}
				if (ActivityCompat.checkSelfPermission(this, POST_NOTIFICATIONS) != PERMISSION_GRANTED) {
					return;
				}
				NotificationManagerCompat.from(this).notify(NOTIF_ID, createNotification(st, currentItem));
				stopForeground(false);
			}
			case STATE_PLAYING -> {
				boolean promoted = false;
				try {
					ContextCompat.startForegroundService(this, new Intent(this, PermataMediaService.class));
					promoted = true;
				} catch (Exception e) {
					Log.e(e, "[FOR_YOU][PLAYBACK] Failed to promote service via startForegroundService");
				}
				startForeground(NOTIF_ID, createNotification(st, currentItem));
				if (isForYouBrowseSession) {
					Log.i("[FOR_YOU][PLAYBACK] Item Playing | title="
							+ (currentItem != null ? currentItem.getName() : "unknown")
							+ ", servicePromoted=" + promoted + ", " + connectionSnapshot());
				}
			}
			default -> {
			}
		}
	}

	private Notification createNotification(int st, PlayableItem i) {
		notificationInit();
		Context ctx = this;

		if (session == null) {
			return new NotificationCompat.Builder(ctx, NOTIF_CHANNEL_ID)
					.setSmallIcon(R.drawable.notification)
					.build();
		}

		MediaControllerCompat controller = session.getController();
		MediaMetadataCompat mediaMetadata = controller.getMetadata();
		NotificationCompat.Builder builder =
				new NotificationCompat.Builder(ctx, NOTIF_CHANNEL_ID).setContentIntent(notifContentIntent)
						.setDeleteIntent(pi(INTENT_STOP)).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
						.setStyle(notifStyle).setSmallIcon(R.drawable.notification).setColor(notifColor)
						.setPriority(NotificationCompat.PRIORITY_HIGH).setShowWhen(false)
						.setOnlyAlertOnce(true);

		if (mediaMetadata != null) {
			MediaDescriptionCompat description = mediaMetadata.getDescription();
			Bitmap largeIcon = description.getIconBitmap();
			builder.setContentTitle(description.getTitle()).setContentText(description.getSubtitle())
					.setSubText(description.getDescription());

			if (callback != null && callback.isDefaultImage(largeIcon)) {
				if (i != null && i.isVideo()) {
					if (defaultVideoIcon == null) defaultVideoIcon = createLargeIcon(R.drawable.video);
					largeIcon = defaultVideoIcon;
				} else {
					if (defaultAudioIcon == null) defaultAudioIcon = createLargeIcon(R.drawable.audiotrack);
					largeIcon = defaultAudioIcon;
				}
			}
			builder.setLargeIcon(largeIcon);
		}

		builder.addAction(actionPrev).addAction(actionRw)
				.addAction((st == STATE_PLAYING) ? actionPause : actionPlay).addAction(actionFf)
				.addAction(actionNext)
				.addAction(((i != null) && i.isFavoriteItem()) ? actionFavRm : actionFavAdd);

		return builder.build();
	}

	private Bitmap createLargeIcon(@DrawableRes int icon) {
		Resources res = getResources();
		int w = res.getDimensionPixelSize(android.R.dimen.notification_large_icon_width);
		int h = res.getDimensionPixelSize(android.R.dimen.notification_large_icon_height);
		int s = Math.max(w, h);
		int min = UiUtils.toIntPx(this, 16);
		int max = UiUtils.toIntPx(this, 128);
		if (s < min) s = min;
		else if (s > max) s = max;
		return UiUtils.drawBitmap(requireNonNull(AppCompatResources.getDrawable(this, icon)),
				notifColor, Utils.getLauncherColor(), s, s);
	}

	@SuppressLint("UnspecifiedRegisterReceiverFlag")
	public void notificationInit() {
		if (notifContentIntent != null) return;
		try {
			Intent i = new Intent(this, Class.forName("my.app.permata.ui.activity.MainActivity"));
			notifContentIntent =
					PendingIntent.getActivity(this, 0, i, FLAG_IMMUTABLE | FLAG_UPDATE_CURRENT);
		} catch (ClassNotFoundException ex) {
			if (session != null) {
				notifContentIntent = session.getController().getSessionActivity();
			}
		}

		actionPrev = new Action(R.drawable.prev, getString(R.string.prev), pi(INTENT_PREV));
		actionRw = new Action(R.drawable.rw, getString(R.string.rewind), pi(INTENT_RW));
		actionPause = new Action(R.drawable.pause, getString(R.string.pause), pi(INTENT_PAUSE));
		actionPlay = new Action(R.drawable.play, getString(R.string.play), pi(INTENT_PLAY));
		actionFf = new Action(R.drawable.ff, getString(R.string.fast_forward), pi(INTENT_FF));
		actionNext = new Action(R.drawable.next, getString(R.string.next), pi(INTENT_NEXT));
		actionFavAdd =
				new Action(R.drawable.favorite, getString(R.string.favorites_add), pi(INTENT_FAVORITE_ADD));
		actionFavRm =
				new Action(R.drawable.favorite, getString(R.string.favorites_remove), pi(INTENT_FAVORITE_REMOVE));
		if (session != null) {
			notifStyle = new MediaStyle()
					.setMediaSession(session.getSessionToken())
					.setShowActionsInCompactView(0, 2, 4);
		}

		if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
			NotificationChannel channel = new NotificationChannel(
					NOTIF_CHANNEL_ID,
					"Permata Media",
					NotificationManager.IMPORTANCE_LOW
			);
			channel.setDescription("Media Playback Controls");
			channel.setShowBadge(false);
			NotificationManager notificationManager = getSystemService(NotificationManager.class);
			if (notificationManager != null) {
				notificationManager.createNotificationChannel(channel);
			}
		}

		intentReceiver = new BroadcastReceiver() {
			@Override
			public void onReceive(Context context, Intent intent) {
				if (intent == null || intent.getAction() == null || callback == null || isTeardownActive) {
					return;
				}
				String action = intent.getAction();
				switch (action) {
					case INTENT_PLAY -> callback.onPlay();
					case INTENT_PAUSE -> callback.onPause();
					case INTENT_STOP -> callback.onStop();
					case INTENT_PREV -> callback.onSkipToPrevious();
					case INTENT_NEXT -> callback.onSkipToNext();
					case INTENT_RW -> callback.onRewind();
					case INTENT_FF -> callback.onFastForward();
					case INTENT_FAVORITE_ADD -> callback.favoriteAddRemove(true);
					case INTENT_FAVORITE_REMOVE -> callback.favoriteAddRemove(false);
					case ACTION_AA_AUDIO_FLUSH, ACTION_AA_CINEMA_TOGGLE -> handleAaBetaCustomAction(action);
					default -> callback.onCustomAction(action, intent.getExtras());
				}
			}
		};

		IntentFilter filter = new IntentFilter();
		filter.addAction(INTENT_PREV);
		filter.addAction(INTENT_RW);
		filter.addAction(INTENT_STOP);
		filter.addAction(INTENT_PLAY);
		filter.addAction(INTENT_PAUSE);
		filter.addAction(INTENT_FF);
		filter.addAction(INTENT_NEXT);
		filter.addAction(INTENT_FAVORITE_ADD);
		filter.addAction(INTENT_FAVORITE_REMOVE);

		ContextCompat.registerReceiver(this, intentReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
	}

	private PendingIntent pi(String action) {
		Intent intent = new Intent(action).setPackage(getPackageName());
		return PendingIntent.getBroadcast(this, 0, intent, FLAG_IMMUTABLE | FLAG_UPDATE_CURRENT);
	}


	// =========================================================================
	// === [COOLWALK STARTUP STANDBY CARD PERSISTENCE & RESTORE (PMS-v6.24)] ===
	// =========================================================================

	@Nullable
	public static LastPlayedCardInfo getLastPlayedCardInfo(@Nullable Context context) {
		if (context == null) return null;
		try {
			SharedPreferences sp = context.getApplicationContext()
					.getSharedPreferences(PREF_LAST_CARD, Context.MODE_PRIVATE);
			String type = sp.getString(KEY_CARD_TYPE, "");
			if (type == null || type.isEmpty()) return null;
			return new LastPlayedCardInfo(
					type,
					sp.getString(KEY_CARD_TITLE, "Permata Auto"),
					sp.getString(KEY_CARD_SUBTITLE, ""),
					sp.getString(KEY_CARD_PLATFORM, ""),
					sp.getString(KEY_CARD_MEDIA_ID, ""),
					sp.getString(KEY_CARD_TARGET_URL, ""),
					sp.getString(KEY_CARD_EXACT_URL, ""),
					sp.getString(KEY_CARD_FEED_URL, ""),
					sp.getLong(KEY_CARD_POSITION, 0L),
					sp.getLong(KEY_CARD_DURATION, -1L)
			);
		} catch (Throwable ignored) {
			return null;
		}
	}

	@NonNull
	private static String extractHostFamilySimple(@Nullable String urlOrHost) {
		if (urlOrHost == null || urlOrHost.trim().isEmpty()) return "";
		try {
			String h = urlOrHost.contains("://") ? Uri.parse(urlOrHost).getHost() : urlOrHost;
			if (h == null) return "";
			h = h.toLowerCase(java.util.Locale.US);
			if (h.startsWith("www.")) h = h.substring(4);
			if (h.contains("tiktok")) return "tiktok";
			if (h.contains("douyin") || h.contains("iesdouyin")) return "douyin";
			if (h.contains("instagram")) return "instagram";
			if (h.contains("facebook") || h.contains("fb.watch") || h.contains("fb.com")) return "facebook";
			if (h.contains("bilibili")) return "bilibili";
			return h;
		} catch (Throwable ignored) {
			return "";
		}
	}

	public static void updateWebExactResumeState(@Nullable Context context,
												 @Nullable String canonicalUrl,
												 @Nullable String feedUrl,
												 @Nullable String platform,
												 long positionMs,
												 long durationMs,
												 boolean flushNow) {
		if (canonicalUrl == null || !canonicalUrl.startsWith("http")) return;
		String cleanExact = canonicalUrl.trim();
		String cleanFeed = (feedUrl != null && feedUrl.startsWith("http")) ? feedUrl.trim() : cleanExact;
		String cleanPlat = (platform != null) ? platform.trim() : "";
		long cleanPos = Math.max(0L, positionMs);
		long cleanDur = (durationMs > 0L) ? durationMs : -1L;

		boolean urlChanged = !cleanExact.equals(lastWebExactUrl);
		lastWebExactUrl = cleanExact;
		lastWebFeedUrl = cleanFeed;
		lastWebExactPlatform = cleanPlat;
		lastWebPositionMs = cleanPos;
		lastWebExactDurationMs = cleanDur;

		if (context == null) return;
		long now = SystemClock.uptimeMillis();
		if (!flushNow && !urlChanged && (now - lastWebExactPersistUptimeMs) < 3500L) {
			return;
		}
		lastWebExactPersistUptimeMs = now;
		try {
			SharedPreferences sp = context.getApplicationContext()
					.getSharedPreferences(PREF_LAST_CARD, Context.MODE_PRIVATE);
			if (!"WEB".equals(sp.getString(KEY_CARD_TYPE, ""))) {
				return;
			}
			SharedPreferences.Editor ed = sp.edit()
					.putString(KEY_CARD_EXACT_URL, cleanExact)
					.putString(KEY_CARD_FEED_URL, cleanFeed)
					.putLong(KEY_CARD_POSITION, cleanPos);
			if (cleanDur > 0L) {
				ed.putLong(KEY_CARD_DURATION, cleanDur);
			}
			ed.apply();
			if (urlChanged) {
				Log.i("[CAR][COOLWALK][" + MODULE_VER + "] Saved exact web resume | platform=" + cleanPlat
						+ ", exact=" + cleanExact + ", feed=" + cleanFeed + ", posMs=" + cleanPos);
			}
		} catch (Throwable ignored) {}
	}

	public static void resetWebExactResumeToFeed(@Nullable Context context, @Nullable String feedUrl) {
		if (feedUrl == null || !feedUrl.startsWith("http")) return;
		String cleanFeed = feedUrl.trim();
		lastWebExactUrl = cleanFeed;
		lastWebFeedUrl = cleanFeed;
		lastWebPositionMs = 0L;
		lastWebExactDurationMs = -1L;
		lastWebExactPersistUptimeMs = SystemClock.uptimeMillis();
		if (context == null) return;
		try {
			SharedPreferences sp = context.getApplicationContext()
					.getSharedPreferences(PREF_LAST_CARD, Context.MODE_PRIVATE);
			if ("WEB".equals(sp.getString(KEY_CARD_TYPE, ""))) {
				sp.edit()
						.putString(KEY_CARD_EXACT_URL, cleanFeed)
						.putString(KEY_CARD_FEED_URL, cleanFeed)
						.putLong(KEY_CARD_POSITION, 0L)
						.apply();
			}
		} catch (Throwable ignored) {}
	}

	public static void flushWebExactResumePosition(@Nullable Context context) {
		if (context == null) return;
		String exact = lastWebExactUrl;
		if (exact == null || !exact.startsWith("http")) return;
		updateWebExactResumeState(context, exact, lastWebFeedUrl, lastWebExactPlatform,
				lastWebPositionMs, lastWebExactDurationMs, true);
	}

	public static void clearStartupStandbyFlag() {
		WeakReference<PermataMediaService> ref = activeServiceRef;
		PermataMediaService svc = (ref != null) ? ref.get() : null;
		if (svc != null) {
			svc.startupStandbyCardActive = false;
			svc.standbyRestoredSourceType = null;
			svc.lastPublishedStandbyMeta = null;
			svc.lastPublishedStandbySig = null;
		}
	}

	public static void prepareStandbyRouteForNonNative(@Nullable Context context, @NonNull String sourceType) {
		if (context == null) return;
		WeakReference<PermataMediaService> ref = activeServiceRef;
		PermataMediaService svc = (ref != null) ? ref.get() : null;
		if ("WEB".equals(sourceType)) {
			PermataApplication.setMediaCrown(PermataApplication.CROWN_WEB);
		} else {
			PermataApplication.setMediaCrown(PermataApplication.CROWN_IPTV);
		}
		if (svc != null) {
			svc.isTeardownActive = false;
			svc.clearTeardownTimers();
			svc.resumeAnchorOnFocusGain = false;
			if (svc.callback != null) {
				if (svc.callback.getEngine() != null) {
					try { svc.callback.stopEngineForAnchorTransfer(); } catch (Throwable ignored) {}
				} else {
					try { svc.callback.cancelPendingPrepare(); } catch (Throwable ignored) {}
				}
			}
			if (svc.silentAudioTrackRef.get() != null) svc.stopSilentAudioAnchorAsync();
			if (svc.serviceHoldsAudioFocus) svc.releaseAudioFocus();
			if ("WEB".equals(sourceType)) {
				prepareWebMediaAudio(context);
			}
		}
	}

	private void persistCoolwalkCardAsync(@NonNull String sourceType,
										  @NonNull String title,
										  @NonNull String subtitle,
										  @NonNull String platform,
										  @NonNull String mediaId,
										  @NonNull String targetUrl,
										  long durationMs,
										  @Nullable Bitmap renderedCard) {
		if (isTeardownActive || title.trim().isEmpty()) return;
		if (ANCHOR_METADATA_TITLE.equals(title) || "Permata Web Media".equals(title)) return;
		ExecutorService exec = coolwalkArtExecutor;
		if (exec == null || exec.isShutdown()) return;
		final Bitmap cardCopy = (renderedCard != null && !renderedCard.isRecycled())
				? renderedCard.copy(
						renderedCard.getConfig() != null ? renderedCard.getConfig() : Bitmap.Config.RGB_565,
						false)
				: null;
		exec.execute(() -> {
			try {
				Context appCtx = getApplicationContext();
				if (cardCopy != null && !cardCopy.isRecycled()) {
					File dst = new File(appCtx.getCacheDir(), LAST_CARD_FILENAME);
					File tmp = new File(appCtx.getCacheDir(), LAST_CARD_FILENAME + ".tmp");
					try (FileOutputStream fos = new FileOutputStream(tmp)) {
						cardCopy.compress(Bitmap.CompressFormat.JPEG, 90, fos);
						fos.flush();
					}
					if (tmp.exists() && tmp.length() > 0L) {
						//noinspection ResultOfMethodCallIgnored
						dst.delete();
						//noinspection ResultOfMethodCallIgnored
						tmp.renameTo(dst);
					}
				}
				SharedPreferences.Editor ed = appCtx.getSharedPreferences(PREF_LAST_CARD, Context.MODE_PRIVATE)
						.edit()
						.putString(KEY_CARD_TYPE, sourceType)
						.putString(KEY_CARD_TITLE, title)
						.putString(KEY_CARD_SUBTITLE, subtitle)
						.putString(KEY_CARD_PLATFORM, platform)
						.putString(KEY_CARD_MEDIA_ID, mediaId)
						.putString(KEY_CARD_TARGET_URL, targetUrl)
						.putLong(KEY_CARD_DURATION, durationMs);
				if ("WEB".equals(sourceType)) {
					String targetFam = extractHostFamilySimple(targetUrl);
					String exactFam = extractHostFamilySimple(lastWebExactUrl);
					boolean sameFam = !exactFam.isEmpty() && (targetFam.isEmpty() || exactFam.equals(targetFam));
					String exactToSave = (sameFam && lastWebExactUrl.startsWith("http")) ? lastWebExactUrl : targetUrl;
					String feedToSave = (sameFam && lastWebFeedUrl.startsWith("http")) ? lastWebFeedUrl : targetUrl;
					long posToSave = sameFam ? Math.max(0L, lastWebPositionMs) : 0L;
					ed.putString(KEY_CARD_EXACT_URL, exactToSave)
							.putString(KEY_CARD_FEED_URL, feedToSave)
							.putLong(KEY_CARD_POSITION, posToSave);
				} else {
					ed.putString(KEY_CARD_EXACT_URL, "")
							.putString(KEY_CARD_FEED_URL, "")
							.putLong(KEY_CARD_POSITION, 0L);
				}
				ed.apply();
			} catch (Throwable t) {
				Log.w(t, "[" + MODULE_VER + "] Failed persisting Coolwalk last-played card");
			} finally {
				if (cardCopy != null && !cardCopy.isRecycled()) {
					cardCopy.recycle();
				}
			}
		});
	}

	@NonNull
	private static String getActiveBrowserUrlReflective() {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			Object res = cls.getMethod("getActiveBrowserUrl").invoke(null);
			return (res instanceof String s && s.startsWith("http")) ? s : "";
		} catch (Throwable ignored) {
			return "";
		}
	}

	private static Bitmap renderPermataBrandStandbyCard() {
		final int S = COOLWALK_CARD_PX;
		Bitmap out = Bitmap.createBitmap(S, S, Bitmap.Config.RGB_565);
		Canvas canvas = new Canvas(out);
		Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
		bg.setShader(new LinearGradient(0, 0, S, S,
				new int[] { 0xFF1E3A9A, 0xFF1365D6, 0xFF00A6F4 },
				new float[] { 0.0f, 0.52f, 1.0f },
				Shader.TileMode.CLAMP));
		canvas.drawRect(0, 0, S, S, bg);
		drawLuminousSoundWaves(canvas, S, 0xFF3B82F6, 0xFF00E5FF);
		drawVibrantMusicEmblem(canvas, S, 0xFFFFFFFF, 0xFF7DD3FC);
		return out;
	}

	public void restoreStartupStandbyCardIfIdle(@NonNull String trigger) {
		if (session == null || sessionReleased) return;
		if (isTeardownActive) {
			isTeardownActive = false;
			clearTeardownTimers();
		}
		if (isActiveEnginePlayingForCar() || (callback != null && callback.isPlaying()) || isWebAnchorSessionPlaying()) {
			return;
		}
		if (startupStandbyCardApplied && startupStandbyCardActive && lastPublishedStandbyMeta != null
				&& lastPublishedStandbySig != null) {
			publishEnhancedMetadataOnMain(lastPublishedStandbyMeta, lastPublishedStandbySig);
			session.setActive(true);
			updatePlaybackStateStandbyPaused();
			return;
		}
		WeakReference<Bitmap> pubRef = lastPublishedEnhancedArtRef;
		if (pubRef != null && pubRef.get() != null && session.isActive()
				&& !startupStandbyCardActive && lastEnhancedMetaSignature != null) {
			return;
		}
		if (restoringStandbyCard) return;
		ExecutorService exec = coolwalkArtExecutor;
		if (exec == null || exec.isShutdown()) return;
		restoringStandbyCard = true;
		if (startupStandbyArmedUptimeMs == 0L) {
			startupStandbyArmedUptimeMs = SystemClock.uptimeMillis();
		}

		exec.execute(() -> {
			try {
				Context appCtx = getApplicationContext();
				LastPlayedCardInfo info = getLastPlayedCardInfo(appCtx);
				Bitmap art = null;
				File cardFile = new File(appCtx.getCacheDir(), LAST_CARD_FILENAME);
				if (cardFile.exists() && cardFile.length() > 0L) {
					BitmapFactory.Options opts = new BitmapFactory.Options();
					opts.inPreferredConfig = Bitmap.Config.RGB_565;
					art = BitmapFactory.decodeFile(cardFile.getAbsolutePath(), opts);
				}
				final String srcType = (info != null) ? info.sourceType : "BRAND";
				final String title = (info != null && !info.title.isEmpty()) ? info.title : "Permata Auto";
				final String sub = (info != null && !info.subtitle.isEmpty()) ? info.subtitle : "Ready to play";
				final String plat = (info != null && !info.platform.isEmpty()) ? info.platform : "Permata";
				final String mediaId = (info != null && !info.mediaId.isEmpty()) ? info.mediaId : "permata_standby_card";
				final long dur = (info != null) ? info.durationMs : -1L;

				if (art == null || art.isRecycled()) {
					art = (info != null)
							? renderCoolwalkCardBitmap(null, false, false, null, title, sub, plat)
							: renderPermataBrandStandbyCard();
				}

				MediaMetadataCompat.Builder mb = new MediaMetadataCompat.Builder()
						.putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, mediaId)
						.putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
						.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
						.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, sub)
						.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, sub)
						.putString(MediaMetadataCompat.METADATA_KEY_ALBUM, plat);
				if (dur > 0L) {
					mb.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, dur);
				}
				if (art != null) {
					mb.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art);
					mb.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, art);
				}
				final MediaMetadataCompat built = mb.build();
				final String sig = buildMetadataSignature(built);

				lifecycleHandler.post(() -> {
					restoringStandbyCard = false;
					if (session == null || sessionReleased || isTeardownActive) return;
					if (isActiveEnginePlayingForCar() || (callback != null && callback.isPlaying()) || isWebAnchorSessionPlaying()) {
						return;
					}
					startupStandbyCardActive = true;
					startupStandbyCardApplied = true;
					if (startupStandbyArmedUptimeMs == 0L) {
						startupStandbyArmedUptimeMs = SystemClock.uptimeMillis();
					}
					standbyRestoredSourceType = srcType;
					lastPublishedStandbyMeta = built;
					lastPublishedStandbySig = sig;
					publishEnhancedMetadataOnMain(built, sig);
					session.setActive(true);
					updatePlaybackStateStandbyPaused();
					Log.i("[CAR][COOLWALK][" + MODULE_VER + "] Restored standby startup card | trigger=" + trigger
							+ ", type=" + srcType + ", title=" + title);
				});
			} catch (Throwable t) {
				restoringStandbyCard = false;
				Log.w(t, "[" + MODULE_VER + "] Failed restoring Coolwalk startup standby card");
			}
		});
	}

	private boolean shouldIgnoreStandbyAutoPlay(@NonNull String actionName) {
		if ((!startupStandbyCardActive && !restoringStandbyCard) || isActiveEnginePlayingForCar()) {
			return false;
		}
		if (restoringStandbyCard && !startupStandbyCardActive) {
			Log.i("[CAR][DECISION][" + MODULE_VER + "] AA Startup Auto-Resume " + actionName
					+ " blocked (standby card restoring) -> staying in quiet standby");
			return true;
		}
		if ("WEB".equals(standbyRestoredSourceType)
				|| "YOUTUBE".equals(standbyRestoredSourceType)
				|| "BRAND".equals(standbyRestoredSourceType)) {
			Log.i("[CAR][DECISION][" + MODULE_VER + "] Standby " + actionName
					+ " ignored on non-native card (tap card to open " + standbyRestoredSourceType + ")");
			return true;
		}
		long armedAt = startupStandbyArmedUptimeMs;
		long elapsed = (armedAt > 0L) ? (SystemClock.uptimeMillis() - armedAt) : Long.MAX_VALUE;
		if (MainCarActivity.liveInstance == null && elapsed >= 0L && elapsed < AA_STARTUP_AUTOPLAY_SHIELD_MS) {
			Log.i("[CAR][DECISION][" + MODULE_VER + "] AA Startup Auto-Resume " + actionName
					+ " blocked (" + elapsed + "ms < " + AA_STARTUP_AUTOPLAY_SHIELD_MS
					+ "ms, type=" + standbyRestoredSourceType + ") -> staying in quiet standby");
			return true;
		}
		return false;
	}

	private void updatePlaybackStateStandbyPaused() {
		if (session == null || sessionReleased) return;
		PlaybackStateCompat.Builder sb = new PlaybackStateCompat.Builder()
				.setActions(PlaybackStateCompat.ACTION_PLAY |
						PlaybackStateCompat.ACTION_PLAY_PAUSE |
						PlaybackStateCompat.ACTION_SKIP_TO_NEXT |
						PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS |
						PlaybackStateCompat.ACTION_STOP)
				.setState(STATE_PAUSED, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 0.0f);
		session.setPlaybackState(sb.build());
	}

	public class ServiceBinder extends Binder {
		public PermataMediaService getService() {
			return PermataMediaService.this;
		}

		public MediaSessionCallback getMediaSessionCallback() {
			return callback;
		}
	}
}