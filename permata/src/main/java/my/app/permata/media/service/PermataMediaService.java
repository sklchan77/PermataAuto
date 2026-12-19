package my.app.permata.media.service;
// [PERMATA_VER] PMS-v6.10 | 2026-12-19 | Fix AA 1Hz KEYCODE_MEDIA_PAUSE storm (genuine STATE_PAUSED + 0.0f speed on web pause & LOSS_TRANSIENT), eliminate Silent AudioTrack Focus LOSS overlap on Car web pause/resume (keep MediaSession active in STATE_PAUSED without Silent Anchor on AA pause), and replace Nuclear Teardown IPC churn with lightweight cleanup on idle phone MediaBrowserService probes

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
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Color;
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
import android.os.SystemClock;
import android.support.v4.media.MediaBrowserCompat.MediaItem;
import android.support.v4.media.MediaDescriptionCompat;
import android.support.v4.media.MediaMetadataCompat;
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

import java.lang.ref.WeakReference;
import java.util.List;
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
    public static final String MODULE_VER = "PMS-v6.10";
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
	private final AtomicReference<AudioTrack> silentAudioTrackRef = new AtomicReference<>(null);
	private final AtomicLong anchorGeneration = new AtomicLong(0L);
	private final AtomicLong lastAggressiveReclaimTime = new AtomicLong(0L);

	private final Object audioLock = new Object();
	private volatile boolean anchorDesired = false;
	private volatile boolean resumeAnchorOnFocusGain = false;
	private volatile boolean audioFocusHeldByMirroredApp = false;
	private volatile boolean serviceHoldsAudioFocus = false;
	private static volatile WeakReference<PermataMediaService> activeServiceRef;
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
			String title = meta.getString(MediaMetadataCompat.METADATA_KEY_TITLE);
			return ANCHOR_METADATA_TITLE.equals(title);
		} catch (Exception ignored) {
			return false;
		}
	}

	private void applyAnchorMetadataIfNeeded() {
		if (session == null || isWebAnchorMetadataActive()) return;
		try {
			session.setMetadata(new MediaMetadataCompat.Builder()
					.putString(MediaMetadataCompat.METADATA_KEY_TITLE, ANCHOR_METADATA_TITLE)
					.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Permata")
					.build());
		} catch (Exception ignored) {}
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
		session.setCallback(callback);
		session.setActive(false);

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
		if (isTeardownActive) return;
		if (connected) {
			wasCarConnected = true;
			hasEstablishedSession = true;
			if (isHardwareDropCountdownActive) {
				Log.i("[CAR][DECISION] Car Connection Active | " + connectionSnapshot()
						+ " -> action=CANCEL_TEARDOWN_TIMERS");
			}
			clearTeardownTimers();
		} else {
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
			anchorGeneration.incrementAndGet();
			lifecycleHandler.removeCallbacksAndMessages(null);
			isHardwareDropCountdownActive = false;
			Log.w(sessionTag() + "[LIFECYCLE] Nuclear Teardown Executing | " + connectionSnapshot());

			// 1. Force restore physical phone attributes (Brightness, Orientation, Overlays)
			try {
				MirrorDisplay.close();
			} catch (Exception ignored) {}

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
		if (!hasActiveRuntimeWork && !hasEstablishedSession && !hasEngineOrAudio && !isCarOrBluetoothActive()) {
			// Lightweight cleanup for passive phone-only MediaBrowserService probes (zero Nuclear Teardown IPC churn)
			isTeardownActive = true;
			if (session != null && !sessionReleased) {
				try {
					session.setActive(false);
					session.release();
					sessionReleased = true;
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
				isCarOrBluetoothActive();
				if (callback != null) {
					callback.cancelPendingPrepare();
				}
				Log.i(sessionTag() + "[LIFECYCLE] onStartCommand | action=HIJACK_FOCUS, " + connectionSnapshot());
				// Cancel Absolute Zero shutdown and revive session if focus is requested again
				isTeardownActive = false;
				clearTeardownTimers();
				hijackCarAudioAndSteering();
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
	}

	/**
	 * Called by WebBrowserFragment.onDestroyView() when the active browserWebView is torn down
	 * (e.g., Android Auto disconnect), preventing stale WEB_PLAYBACK_ACTIVE from blocking the
	 * Silent Anchor on the next cold Car reconnect.
	 */
	public static void clearWebMediaStateOnDestroy() {
		WeakReference<PermataMediaService> ref = activeServiceRef;
		PermataMediaService svc = (ref != null) ? ref.get() : null;
		if (svc != null) {
			svc.lifecycleHandler.removeCallbacks(svc.delayedWebAnchorRunnable);
			svc.lifecycleHandler.removeCallbacks(svc.delayedPausedAnchorRunnable);
			svc.webAudioPipelinePrimed = false;
			svc.webMediaPaused = false;
		}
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
		webMediaPaused = false;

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

		ensureWebAnchorSessionPlaying();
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
		webAudioPipelinePrimed = false;
		webMediaPaused = true;
		if (!isCarOrBluetoothActive() || isActiveEnginePlayingForCar()
				|| PermataApplication.getMediaCrown() != PermataApplication.CROWN_WEB) {
			return;
		}

		// Immediately report genuine STATE_PAUSED (0.0f speed) on the active MediaSessionCompat
		// so Android Auto stops retrying KEYCODE_MEDIA_PAUSE every 1s during pause / Google Maps prompts.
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
		// even when user navigated to Cockpit/YouTube/IPTV or switched Coolwalk layout ��� ONLY while web audio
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
		if (session == null) return;
		PlaybackStateCompat.Builder stateBuilder = new PlaybackStateCompat.Builder()
				.setActions(PlaybackStateCompat.ACTION_PLAY |
						PlaybackStateCompat.ACTION_PAUSE |
						PlaybackStateCompat.ACTION_SKIP_TO_NEXT |
						PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS |
						PlaybackStateCompat.ACTION_STOP)
				.setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, (state == STATE_PLAYING) ? 1.0f : 0.0f);
		session.setPlaybackState(stateBuilder.build());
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

	public class ServiceBinder extends Binder {
		public PermataMediaService getService() {
			return PermataMediaService.this;
		}

		public MediaSessionCallback getMediaSessionCallback() {
			return callback;
		}
	}
}