package my.app.permata.media.service;
// [PERMATA_VER] MSC-v4.2 | 2026-12-13 | Clean single-producer handoff pausing background WebBrowser media whenever ExoPlayer/VLC/YouTube starts

import static android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY;
import static android.media.AudioManager.AUDIOFOCUS_GAIN;
import static android.media.AudioManager.AUDIOFOCUS_LOSS;
import static android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT;
import static android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK;
import static android.support.v4.media.MediaMetadataCompat.METADATA_KEY_ALBUM_ART;
import static android.support.v4.media.MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI;
import static android.support.v4.media.MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE;
import static android.support.v4.media.MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_FAST_FORWARD;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_PAUSE;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY_FROM_URI;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY_PAUSE;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_REWIND;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_SEEK_TO;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_SET_REPEAT_MODE;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_SET_SHUFFLE_MODE;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_NEXT;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_QUEUE_ITEM;
import static android.support.v4.media.session.PlaybackStateCompat.ACTION_STOP;
import static android.support.v4.media.session.PlaybackStateCompat.REPEAT_MODE_ALL;
import static android.support.v4.media.session.PlaybackStateCompat.REPEAT_MODE_GROUP;
import static android.support.v4.media.session.PlaybackStateCompat.REPEAT_MODE_NONE;
import static android.support.v4.media.session.PlaybackStateCompat.REPEAT_MODE_ONE;
import static android.support.v4.media.session.PlaybackStateCompat.SHUFFLE_MODE_ALL;
import static android.support.v4.media.session.PlaybackStateCompat.SHUFFLE_MODE_NONE;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_BUFFERING;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_CONNECTING;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_ERROR;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_FAST_FORWARDING;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_NONE;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_PAUSED;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_PLAYING;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_REWINDING;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_SKIPPING_TO_NEXT;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_SKIPPING_TO_PREVIOUS;
import static android.support.v4.media.session.PlaybackStateCompat.STATE_STOPPED;
import static my.app.permata.action.KeyEventHandler.handleKeyEvent;
import static my.app.permata.media.engine.MediaEngine.NO_SUBTITLES;
import static my.app.permata.media.pref.MediaPrefs.AE_ENABLED;
import static my.app.permata.media.pref.MediaPrefs.BASS_ENABLED;
import static my.app.permata.media.pref.MediaPrefs.BASS_STRENGTH;
import static my.app.permata.media.pref.MediaPrefs.EQ_BANDS;
import static my.app.permata.media.pref.MediaPrefs.EQ_ENABLED;
import static my.app.permata.media.pref.MediaPrefs.EQ_PRESET;
import static my.app.permata.media.pref.MediaPrefs.EQ_USER_PRESETS;
import static my.app.permata.media.pref.MediaPrefs.MEDIA_ENG_YT;
import static my.app.permata.media.pref.MediaPrefs.VIRT_ENABLED;
import static my.app.permata.media.pref.MediaPrefs.VIRT_MODE;
import static my.app.permata.media.pref.MediaPrefs.VIRT_STRENGTH;
import static my.app.permata.media.pref.MediaPrefs.VOL_BOOST_ENABLED;
import static my.app.permata.media.pref.MediaPrefs.VOL_BOOST_STRENGTH;
import static my.app.permata.media.pref.MediaPrefs.getUserPresetBands;
import static my.app.permata.media.pref.PlaybackControlPrefs.getTimeMillis;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedNull;
import static my.app.utils.async.Completed.completedVoid;
import static my.app.utils.function.CheckedRunnable.runWithRetry;
import static my.app.utils.misc.Assert.assertNotNull;
import static my.app.utils.misc.MiscUtils.ifNotNull;

import android.annotation.SuppressLint;
import android.content.AsyncQueryHandler;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.audiofx.Virtualizer;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.support.v4.media.MediaDescriptionCompat;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.MediaSessionCompat.QueueItem;
import android.support.v4.media.session.PlaybackStateCompat;
import android.text.TextUtils;
import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.media.AudioAttributesCompat;
import androidx.media.AudioFocusRequestCompat;
import androidx.media.AudioManagerCompat;

import java.io.Closeable;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Queue;

import my.app.permata.BuildConfig;
import my.app.permata.PermataApplication;
import my.app.permata.R;
import my.app.permata.media.engine.AudioEffects;
import my.app.permata.media.engine.IptvStreamProfile;
import my.app.permata.media.engine.LocalStreamHealerProxy;
import my.app.permata.media.engine.MediaEngine;
import my.app.permata.media.engine.MediaEngineManager;
import my.app.permata.media.engine.MediaEngineProvider;
import my.app.permata.media.engine.SubtitleStreamInfo;
import my.app.permata.media.lib.MediaLib;
import my.app.permata.media.lib.MediaLib.BrowsableItem;
import my.app.permata.media.lib.MediaLib.Favorites;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.lib.MediaLib.StreamItem;
import my.app.permata.media.pref.BrowsableItemPrefs;
import my.app.permata.media.pref.MediaLibPrefs;
import my.app.permata.media.pref.MediaPrefs;
import my.app.permata.media.pref.PlayableItemPrefs;
import my.app.permata.media.pref.PlaybackControlPrefs;
import my.app.permata.media.sub.SubGrid;
import my.app.permata.media.sub.Subtitles;
import my.app.permata.ui.activity.MainActivity;
import my.app.permata.ui.view.VideoView;
import my.app.utils.async.FutureSupplier;
import my.app.utils.collection.CollectionUtils;
import my.app.utils.event.EventBroadcaster;
import my.app.utils.function.BiConsumer;
import my.app.utils.function.Consumer;
import my.app.utils.holder.Holder;
import my.app.utils.log.Log;
import my.app.utils.net.NetServer;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.ui.UiUtils;
import my.app.utils.ui.activity.ActivityDelegate;

/**
 * @author sklchan77
 */
public class MediaSessionCallback extends MediaSessionCompat.Callback
		implements MediaSessionCallbackAssistant, MediaEngine.Listener,
		AudioManager.OnAudioFocusChangeListener, EventBroadcaster<MediaSessionCallback.Listener>,
		BiConsumer<SubGrid.Position, Subtitles.Text>, Closeable {
    public static final String MODULE_VER = "MSC-v4.2";
	public static final String EXTRA_POS = "my.app.permata.extra.pos";
	private static final String CUSTOM_ACTION_RW = "my.app.permata.action.rewind";
	private static final String CUSTOM_ACTION_FF = "my.app.permata.action.fastForward";
	private static final String CUSTOM_ACTION_REPEAT_ENABLE = "my.app.permata.action.repeat.enable";
	private static final String CUSTOM_ACTION_REPEAT_DISABLE =
			"my.app.permata.action.repeat" + ".disable";
	private static final String CUSTOM_ACTION_SHUFFLE_ENABLE =
			"my.app.permata.action.shuffle" + ".enable";
	private static final String CUSTOM_ACTION_SHUFFLE_DISABLE =
			"my.app.permata.action.shuffle.disable";
	private static final String CUSTOM_ACTION_FAVORITES_ADD = "my.app.permata.action.favorites.add";
	private static final String CUSTOM_ACTION_FAVORITES_REMOVE =
			"my.app.permata.action.favorites.remove";
	private static final long SUPPORTED_ACTIONS =
			ACTION_PLAY | ACTION_STOP | ACTION_PAUSE | ACTION_PLAY_PAUSE | ACTION_PLAY_FROM_MEDIA_ID |
					ACTION_PLAY_FROM_SEARCH | ACTION_PLAY_FROM_URI | ACTION_SKIP_TO_PREVIOUS |
					ACTION_SKIP_TO_NEXT | ACTION_SKIP_TO_QUEUE_ITEM | ACTION_REWIND | ACTION_FAST_FORWARD |
					ACTION_SEEK_TO | ACTION_SET_REPEAT_MODE | ACTION_SET_SHUFFLE_MODE;
	private final Collection<ListenerRef<MediaSessionCallback.Listener>> listeners =
			new LinkedList<>();
	private final MediaLib lib;
	private final PermataMediaService service;
	private final MediaSessionCompat session;
	private final PlaybackControlPrefs playbackControlPrefs;
	private final Handler handler;
	private final AudioManager audioManager;
	private final AudioFocusRequestCompat audioFocusReq;
	private final PlaybackStateCompat.CustomAction customRewind;
	private final PlaybackStateCompat.CustomAction customFastForward;
	private final PlaybackStateCompat.CustomAction customRepeatEnable;
	private final PlaybackStateCompat.CustomAction customRepeatDisable;
	private final PlaybackStateCompat.CustomAction customShuffleEnable;
	private final PlaybackStateCompat.CustomAction customShuffleDisable;
	private final PlaybackStateCompat.CustomAction customFavoritesAdd;
	private final PlaybackStateCompat.CustomAction customFavoritesRemove;
	private final BroadcastReceiver onNoisy;
	@Nullable
	private final BroadcastReceiver onCarConnection;
	@Nullable
	private final AsyncQueryHandler carConnectionQuery;
	private volatile boolean carConnected;
	private MediaEngine engine;
	private boolean playOnPrepared;
	private boolean playOnAudioFocus;
	private boolean isMuted;
	private boolean tryAnotherEngine;
	@NonNull
	private PlaybackStateCompat currentState;
	private Queue<Prioritized<VideoView>> videoView;
	private Queue<Prioritized<MediaSessionCallbackAssistant>> assistants;
	private FutureSupplier<?> playerTask = completedVoid();
	private FutureSupplier<?> startupPrepareTask = completedVoid();
	private MediaEngine startupPrepareEngine;
	private boolean startupPrepareAborted = false;
	private MediaMetadataCompat metadata;
	private static final int MAX_STREAM_RETRIES = 3;
	private static final long STREAM_RETRY_DELAY_MS = 1200L;
	private static final long STREAM_STABLE_RESET_MS = 15_000L;
	@Nullable
	private String lastRetriedStreamId;
	private int streamRetryCount;
	private long streamPlayStartMs;
	private static final long NEXT_CHANNEL_PREWARM_DELAY_MS = 8_000L;
	@Nullable
	private Runnable pendingStreamRetry;
	@Nullable
	private Runnable pendingNextChannelPrewarm;

	public MediaSessionCallback(PermataMediaService service, MediaSessionCompat session,
															MediaLib lib,
															PlaybackControlPrefs playbackControlPrefs, Handler handler) {
		this.lib = lib;
		this.service = service;
		this.session = session;
		this.playbackControlPrefs = playbackControlPrefs;
		this.handler = handler;
		Context ctx = lib.getContext();

		customRewind = new PlaybackStateCompat.CustomAction.Builder(CUSTOM_ACTION_RW,
				ctx.getString(R.string.rewind), R.drawable.rw).build();
		customFastForward = new PlaybackStateCompat.CustomAction.Builder(CUSTOM_ACTION_FF,
				ctx.getString(R.string.fast_forward), R.drawable.ff).build();
		customRepeatEnable = new PlaybackStateCompat.CustomAction.Builder(CUSTOM_ACTION_REPEAT_ENABLE,
				ctx.getString(R.string.repeat), R.drawable.repeat).build();
		customRepeatDisable =
				new PlaybackStateCompat.CustomAction.Builder(CUSTOM_ACTION_REPEAT_DISABLE,
						ctx.getString(R.string.repeat_disable), R.drawable.repeat_filled).build();
		customShuffleEnable =
				new PlaybackStateCompat.CustomAction.Builder(CUSTOM_ACTION_SHUFFLE_ENABLE,
						ctx.getString(R.string.shuffle), R.drawable.shuffle).build();
		customShuffleDisable =
				new PlaybackStateCompat.CustomAction.Builder(CUSTOM_ACTION_SHUFFLE_DISABLE,
						ctx.getString(R.string.shuffle_disable), R.drawable.shuffle_filled).build();
		customFavoritesAdd = new PlaybackStateCompat.CustomAction.Builder(CUSTOM_ACTION_FAVORITES_ADD,
				ctx.getString(R.string.favorites_add), R.drawable.favorite).build();
		customFavoritesRemove =
				new PlaybackStateCompat.CustomAction.Builder(CUSTOM_ACTION_FAVORITES_REMOVE,
						ctx.getString(R.string.favorites_remove), R.drawable.favorite_filled).build();

		currentState = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS).build();
		setPlaybackState(currentState);

		session.setActive(false);

		audioManager = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);

		if (audioManager != null) {
			AudioAttributesCompat focusAttrs =
					new AudioAttributesCompat.Builder().setUsage(AudioAttributesCompat.USAGE_MEDIA)
							.setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC).build();
			audioFocusReq = new AudioFocusRequestCompat.Builder(
					AudioManagerCompat.AUDIOFOCUS_GAIN).setAudioAttributes(focusAttrs)
					.setWillPauseWhenDucked(false).setOnAudioFocusChangeListener(this).build();
		} else {
			audioFocusReq = null;
		}

		onNoisy = new BroadcastReceiver() {
			@Override
			public void onReceive(Context context, Intent intent) {
				if (ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
					Log.i("[" + MODULE_VER + "] Received ACTION_AUDIO_BECOMING_NOISY event");
					playOnAudioFocus = false;
					onPause();
				}
			}
		};
		ctx.registerReceiver(onNoisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));

		if (BuildConfig.AUTO) {
			// Switching the car off doesn't always end the car screen or send a pause, and the playback
			// would carry on from the phone. Android Auto broadcasts the connection changes to car apps.
			// Like the Car App Library's CarConnection, query the state off the main thread on each one.
			carConnectionQuery = new AsyncQueryHandler(ctx.getContentResolver()) {
				@Override
				protected void onQueryComplete(int token, Object cookie, Cursor c) {
					boolean connected = isCarConnected(c);
					boolean wasConnected = carConnected;
					carConnected = connected;
					if (wasConnected != connected) {
						Log.i("[CAR][LIFECYCLE][" + MODULE_VER + "] CarConnectionState Changed | connected=" + connected);
					}
					if (wasConnected && !connected) {
						boolean phoneUiActive = MainActivity.getActiveInstance() != null;
						if (phoneUiActive) {
							playOnAudioFocus = false;
							onPause();
						} else {
							Log.i("[CAR][DECISION] Car Disconnected (Phone UI Closed) | action=STOP_PLAYBACK");
							playerTask.cancel();
							onStop();
						}
					}
					service.onCarConnectionChanged(connected);
				}
			};
			onCarConnection = new BroadcastReceiver() {
				@Override
				public void onReceive(Context context, Intent intent) {
					queryCarConnection();
				}
			};
			ContextCompat.registerReceiver(ctx, onCarConnection,
					new IntentFilter("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"),
					ContextCompat.RECEIVER_EXPORTED);
			queryCarConnection();
		} else {
			carConnectionQuery = null;
			onCarConnection = null;
		}
	}

	public boolean isCarConnected() {
		return carConnected;
	}

	void refreshCarConnection() {
		queryCarConnection();
	}

	void onUiClientAttached() {
		service.onUiClientAttached();
	}

	void cancelPendingPrepare() {
		startupPrepareAborted = true;
		startupPrepareTask.cancel();
	}

	private void cancelPendingStreamRetry() {
		if (pendingStreamRetry != null) {
			handler.removeCallbacks(pendingStreamRetry);
			pendingStreamRetry = null;
		}
	}

	private void cancelPendingNextChannelPrewarm() {
		if (pendingNextChannelPrewarm != null) {
			handler.removeCallbacks(pendingNextChannelPrewarm);
			pendingNextChannelPrewarm = null;
		}
	}

	private void scheduleNextChannelPrewarm(@NonNull MediaEngine activeEng) {
		cancelPendingNextChannelPrewarm();
		PlayableItem cur = activeEng.getSource();
		if (cur == null || !cur.isStream()) return;
		Runnable task = new Runnable() {
			@Override
			public void run() {
				if (pendingNextChannelPrewarm != this || engine != activeEng || !isPlaying()) return;
				pendingNextChannelPrewarm = null;
				PlayableItem currentNow = activeEng.getSource();
				if (currentNow == null || !currentNow.isStream()) return;
				getNextPlayable(currentNow).main().onSuccess(next -> {
					if (engine != activeEng || !isPlaying() || next == null || next.equals(currentNow)) return;
					if (!next.isStream() || next.getLocation() == null) return;
					Uri nextUri = IptvStreamProfile.parse(next.getLocation()).cleanUri;
					if (!IptvStreamProfile.isHttpScheme(nextUri)) return;
					List<String> nextSibs = IptvStreamProfile.collectSiblingMirrors(next);
					LocalStreamHealerProxy.getInstance().preWarmChannel(
							next.getLocation().toString(), next.getName(), next.getUserAgent(), nextSibs);
				});
			}
		};
		pendingNextChannelPrewarm = task;
		handler.postDelayed(task, NEXT_CHANNEL_PREWARM_DELAY_MS);
	}

	private void resetStreamRetryState() {
		cancelPendingStreamRetry();
		cancelPendingNextChannelPrewarm();
		lastRetriedStreamId = null;
		streamRetryCount = 0;
		streamPlayStartMs = 0L;
	}

	private void scheduleStreamRetry(@NonNull PlayableItem item) {
		cancelPendingStreamRetry();
		Runnable task = new Runnable() {
			@Override
			public void run() {
				if (pendingStreamRetry != this) return;
				pendingStreamRetry = null;
				playItemInternal(item, 0, true);
			}
		};
		pendingStreamRetry = task;
		handler.postDelayed(task, STREAM_RETRY_DELAY_MS);
	}

	void stopImmediate() {
		resetStreamRetryState();
		cancelPendingPrepare();
		playerTask.cancel();
		playOnAudioFocus = false;
		isMuted = false;
		stopTimer();
		onStop(false);
	}

	/**
	 * Stops and closes any active engine cleanly before WebBrowser or Mirroring takes over the
	 * MediaSession anchor, without deactivating MediaSessionCompat or broadcasting an intermediate
	 * STATE_STOPPED flap to Android Auto / BT AVRCP.
	 */
	void stopEngineForAnchorTransfer() {
		resetStreamRetryState();
		cancelPendingPrepare();
		playerTask.cancel();
		playOnAudioFocus = false;
		isMuted = false;
		stopTimer();
		MediaEngine prev = this.engine;
		this.engine = null;
		startupPrepareEngine = null;

		boolean hadEngine = (prev != null);
		if (prev != null) {
			savePositionSnapshotIfReady(prev);
			try { prev.stop(); } catch (Exception ignored) {}
			try { prev.releaseAudioFocus(audioManager, audioFocusReq); } catch (Exception ignored) {}
			try { prev.close(); } catch (Exception ignored) {}
		}

		currentState = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
				.setState(STATE_STOPPED, 0, 1.0f).build();
		if (hadEngine) {
			service.updateNotification(STATE_STOPPED, null);
			fireBroadcastEvent(l -> l.onPlaybackStateChanged(this, currentState));
		}
	}

	public void restorePlayingStateIfSkipping(@NonNull MediaEngine expectedEngine) {
		if (this.engine != expectedEngine) return;
		int st = currentState.getState();
		if ((st == STATE_SKIPPING_TO_NEXT) || (st == STATE_SKIPPING_TO_PREVIOUS)) {
			float speed = currentState.getPlaybackSpeed() > 0f ? currentState.getPlaybackSpeed() : 1.0f;
			PlaybackStateCompat restored = new PlaybackStateCompat.Builder(currentState)
					.setState(STATE_PLAYING, currentState.getPosition(), speed)
					.build();
			setPlaybackState(restored);
		}
	}

	private void savePositionSnapshotIfReady(@NonNull MediaEngine eng) {
		PlayableItem item = eng.getSource();
		if ((item == null) || item.isExternal()) return;
		if (item.isStream() || !item.isSeekable()) {
			setLastPlayed(item, 0);
		} else {
			FutureSupplier<Long> posFuture = eng.getPosition();
			if (posFuture.isDone() && !posFuture.isFailed()) {
				Long pos = posFuture.peek();
				if (pos != null) setLastPlayed(item, pos);
			}
		}
	}

	private void queryCarConnection() {
		if (carConnectionQuery == null) return;
		carConnectionQuery.startQuery(0, null, Uri.parse("content://androidx.car.app.connection"),
				new String[]{"CarConnectionState"}, null, null, null);
	}

	private static boolean isCarConnected(@Nullable Cursor c) {
		if (c == null) return false;
		try (c) {
			return c.moveToNext() && (c.getInt(0) != 0); // 0: CONNECTION_TYPE_NOT_CONNECTED
		} catch (Exception ex) {
			Log.d(ex, "Failed to read the car connection");
			return false;
		}
	}

	public Context getContext() {
		var ctx = getMediaLib().getContext();
		if (BuildConfig.AUTO) {
			var f = ActivityDelegate.getContextToDelegate();
			if (f != null) {
				var d = f.apply(ctx);
				if (d != null) ctx = d.getContext();
			}
		}
		return ctx;
	}

	public MediaLib getMediaLib() {
		return lib;
	}

	public MediaEngineManager getEngineManager() {
		return lib.getMediaEngineManager();
	}

	@Nullable
	public MediaEngine getEngine() {
		return engine;
	}

	public void setEngine(MediaEngine engine) {
		if (this.startupPrepareEngine == engine) this.startupPrepareEngine = null;
		if (this.engine == engine) return;

		MediaEngine prev = this.engine;
		resetStreamRetryState();
		cancelPendingPrepare();
		playerTask.cancel();
		playOnAudioFocus = false;
		isMuted = false;
		stopTimer();
		this.engine = engine;

		if (prev != null) {
			if (prev == startupPrepareEngine) startupPrepareEngine = null;
			savePositionSnapshotIfReady(prev);
			try { prev.stop(); } catch (Exception ignored) {}
			try { prev.releaseAudioFocus(audioManager, audioFocusReq); } catch (Exception ignored) {}
			try { prev.close(); } catch (Exception ignored) {}
		}

		if (engine == null) {
			stopped();
		}
	}

	@Nullable
	public PlayableItem getCurrentItem() {
		MediaEngine eng = getEngine();
		return (eng == null) ? null : eng.getSource();
	}

	public MediaSessionCompat getSession() {
		return session;
	}

	@NonNull
	public PlaybackControlPrefs getPlaybackControlPrefs() {
		return playbackControlPrefs;
	}

	@Override
	public Collection<ListenerRef<Listener>> getBroadcastEventListeners() {
		return listeners;
	}

	public void addVideoView(VideoView view, int priority) {
		if (this.videoView == null) {
			videoView = new PriorityQueue<>(2);
		} else {
			for (Prioritized<VideoView> s : videoView) {
				if (s.obj == view) return;
			}
		}

		videoView.add(new Prioritized<>(view, priority));
		MediaEngine eng = getEngine();

		if (eng != null) {
			PlayableItem i = eng.getSource();
			if (i != null && i.isVideo()) eng.setVideoView(getVideoView());
		}
	}

	public void removeVideoView(VideoView view) {
		MediaEngine eng = getEngine();

		if (removeFromQueue(videoView, view)) {
			if (videoView.isEmpty()) {
				videoView = null;
				if (eng != null) eng.setVideoView(null);
			} else if (eng != null) {
				eng.setVideoView(getVideoView());
			}
		}
	}

	@Nullable
	public VideoView getVideoView() {
		if (videoView == null) return null;
		Prioritized<VideoView> w = videoView.peek();
		return (w == null) ? null : w.obj;
	}

	public void addAssistant(MediaSessionCallbackAssistant a, int priority) {
		if (assistants == null) assistants = new PriorityQueue<>(2);
		assistants.add(new Prioritized<>(a, priority));
	}

	public void removeAssistant(MediaSessionCallbackAssistant a) {
		removeFromQueue(assistants, a);
	}

	@NonNull
	public Handler getHandler() {
		return handler;
	}

	@NonNull
	public MediaSessionCallbackAssistant getAssistant() {
		if (assistants == null) return this;
		Prioritized<MediaSessionCallbackAssistant> w = assistants.peek();
		return (w == null) ? this : w.obj;
	}

	public boolean hasCustomEngineProvider() {
		return getEngineManager().hasCustomEngineProvider();
	}

	public void setCustomEngineProvider(@NonNull MediaEngineProvider engineProvider) {
		getEngineManager().setCustomEngineProvider(engineProvider);
		if (getEngine() != null) {
			if (isPlaying()) onStop(true).onSuccess(v -> handler.post(this::play));
			else onStop();
		}
	}

	public void removeCustomEngineProvider(MediaEngineProvider engineProvider) {
		if (getEngineManager().removeCustomEngineProvider(engineProvider)) {
			if (isPlaying()) onStop(true).onSuccess(v -> handler.post(this::play));
			else onStop();
		}
	}

	@NonNull
	@Override
	public FutureSupplier<PlayableItem> getPrevPlayable(Item i) {
		MediaSessionCallbackAssistant a = getAssistant();
		return (a == this) ? MediaSessionCallbackAssistant.super.getPrevPlayable(i) :
				a.getPrevPlayable(i);
	}

	@NonNull
	@Override
	public FutureSupplier<PlayableItem> getNextPlayable(Item i) {
		MediaSessionCallbackAssistant a = getAssistant();
		return (a == this) ? MediaSessionCallbackAssistant.super.getNextPlayable(i) :
				a.getNextPlayable(i);
	}

	private static <T> boolean removeFromQueue(Queue<Prioritized<T>> q, T t) {
		if (q == null) return false;
		for (Iterator<Prioritized<T>> it = q.iterator(); it.hasNext(); ) {
			if (it.next().obj == t) {
				it.remove();
				return true;
			}
		}
		return false;
	}

	@Override
	public boolean onMediaButtonEvent(Intent mediaButtonEvent) {
		KeyEvent e = mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
		if (e == null) return super.onMediaButtonEvent(mediaButtonEvent);
		return handleKeyEvent(this, e, (i, ke) -> super.onMediaButtonEvent(mediaButtonEvent));
	}

	@Override
	public void close() {
		resetStreamRetryState();
		cancelPendingPrepare();
		playerTask.cancel();
		playOnAudioFocus = false;
		isMuted = false;
		stopTimer();
		onStop(false);
		startupPrepareEngine = null;
		try {
			session.setActive(false);
		} catch (Exception ignored) {}
		try {
			lib.getContext().unregisterReceiver(onNoisy);
		} catch (Exception ignored) {}
		if (onCarConnection != null) {
			try {
				lib.getContext().unregisterReceiver(onCarConnection);
			} catch (Exception ignored) {}
		}
		if (carConnectionQuery != null) carConnectionQuery.cancelOperation(0);
		removeBroadcastListeners();
		metadata = null;
	}

	private boolean isSessionActiveSafe() {
		try {
			return session.isActive();
		} catch (Exception ignored) {
			return false;
		}
	}

	private boolean isIdleForStartupPrepare() {
		if (isSessionActiveSafe() || (getEngine() != null)) {
			return false;
		}
		int st = getPlaybackState().getState();
		return (st == PlaybackState.STATE_NONE) || (st == PlaybackState.STATE_ERROR);
	}

	private boolean shouldAbortStartupPrepare() {
		return startupPrepareAborted || !isIdleForStartupPrepare();
	}

	@Override
	public void onPrepare() {
		if (!isIdleForStartupPrepare()) return;
		playerTask.cancel();
		startupPrepareAborted = false;
		startupPrepareEngine = null;
		startupPrepareTask = playerTask = prepare();
	}

	private FutureSupplier<Void> prepare() {
		if (shouldAbortStartupPrepare()) {
			return completedVoid();
		}

		return lib.getLastPlayedItem().then(this::prepareItem).then(i -> {
			if (i == null || shouldAbortStartupPrepare()) return completedVoid();
			if (i.isVideo() || !i.isSeekable()) {
				setPlaybackState(createPlayingState(i, STATE_STOPPED, 0, 0, 1f));
				return i.getMediaData().main().onSuccess(md -> {
					if (!startupPrepareAborted && !isSessionActiveSafe() && getEngine() == null) {
						setMetadata(md);
					}
				}).cast();
			}

			engine = getEngineManager().createEngine(engine, i, this);
			Log.d("MediaEngine ", engine + " created for ", i);
			if (engine == null) return completedVoid();

			startupPrepareEngine = engine;
			playOnPrepared = false;
			if (i.isVideo() && (videoView != null)) engine.setVideoView(getVideoView());
			tryAnotherEngine = true;
			engine.prepare(i);
			return completedVoid();
		});
	}

	@Override
	public void onPlay() {
		service.onUiClientAttached();
		resetStreamRetryState();
		cancelPendingPrepare();
		playOnAudioFocus = false;
		playerTask.cancel();
		playerTask = play();
	}

	@SuppressLint("SwitchIntDef")
	public FutureSupplier<Void> play() {
		PlaybackStateCompat state = getPlaybackState();

		switch (state.getState()) {
			case STATE_NONE, STATE_STOPPED, STATE_ERROR -> {
				// SURGICAL FIX: Android Auto 8-Second Watchdog Bypass
				session.setActive(true);
				PlaybackStateCompat connectingState = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
						.setState(STATE_PLAYING, 0, 1.0f).build();
				setPlaybackState(connectingState);

				my.app.utils.async.Promise<Void> p = new my.app.utils.async.Promise<>();
				wakeCarUiAndRun(() -> {
					lib.getLastPlayedItem().then(this::prepareItem).then(i -> {
						if (i != null) {
							playPreparedItem(i, lib.getLastPlayedPosition(i));
						} else {
							// Report it right away, rather than leaving the caller (e.g. Android Auto's autoplay) waiting
							setMetadata(null);
							setPlaybackState(new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
									.setState(STATE_ERROR, 0, 1.0f)
									.setErrorMessage(PlaybackStateCompat.ERROR_CODE_NOT_SUPPORTED,
											lib.getContext().getString(R.string.nothing_to_resume)).build());
						}
						p.complete(null);
						return completedVoid();
					});
				});
				return p;
			}
			case STATE_PAUSED -> {
				PlaybackStateCompat connectingState = new PlaybackStateCompat.Builder(state)
						.setState(STATE_CONNECTING, state.getPosition(), state.getPlaybackSpeed()).build();
				setPlaybackState(connectingState);

				my.app.utils.async.Promise<Void> p = new my.app.utils.async.Promise<>();
				wakeCarUiAndRun(() -> {
					MediaEngine eng = getEngine();
					if (eng == null || eng.getSource() == null) {
						p.complete(null);
						return;
					}
					if (!eng.requestAudioFocus(audioManager, audioFocusReq)) {
						Log.i("Audio focus request failed");
						p.complete(null);
						return;
					}
					long pos = getPlaybackState().getPosition();
					float speed = getSpeed(eng.getSource());
					PlaybackStateCompat newState =
							new PlaybackStateCompat.Builder(getPlaybackState()).setState(PlaybackStateCompat.STATE_PLAYING, pos,
									speed).build();
					setPlaybackState(newState);

					session.setActive(true);

					eng.setPosition(pos);
					start(eng, speed);
					p.complete(null);
				});
				return p;
			}
			default -> {
			}
		}

		return completedVoid();
	}

	@Override
	public void onPlayFromMediaId(String mediaId, Bundle extras) {
		service.onUiClientAttached();
		resetStreamRetryState();
		cancelPendingPrepare();
		playOnAudioFocus = false;
		playerTask.cancel();
		playerTask = playFromMediaId(mediaId, extras);
	}

	private FutureSupplier<Void> playFromMediaId(String mediaId, Bundle extras) {
		// SURGICAL FIX: Android Auto 8-Second Watchdog Bypass
		// Android Auto expects an immediate STATE_PLAYING (at 1.0f speed) when a media tile is tapped,
		// or it violently revokes audio focus. We fake the playing state instantly to buy unlimited buffering time.
		session.setActive(true);
		PlaybackStateCompat state = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
				.setState(STATE_PLAYING, 0, 1.0f).build();
		setPlaybackState(state);

		my.app.utils.async.Promise<Void> delayedPromise = new my.app.utils.async.Promise<>();

		wakeCarUiAndRun(() -> {
			lib.getItem(mediaId).then(i -> {
				if (i instanceof PlayableItem) {
					return completed((PlayableItem) i);
				} else if (i instanceof BrowsableItem) {
					return ((BrowsableItem) i).getFirstPlayable();
				} else {
					return completedNull();
				}
			}).then(this::prepareItem).then(pi -> {
				if (pi != null) {
					long pos = (extras == null) ? 0 : extras.getLong(EXTRA_POS, 0);
					playPreparedItem(pi, pos);
				} else {
					String msg = lib.getContext().getResources().getString(R.string.err_failed_to_play, mediaId);
					Log.w(msg);
					PlaybackStateCompat errState = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
							.setState(STATE_ERROR, 0, 1.0f)
							.setErrorMessage(PlaybackStateCompat.ERROR_CODE_UNKNOWN_ERROR, msg).build();
					setPlaybackState(errState);
				}
				delayedPromise.complete(null);
				return completedVoid();
			});
		});

		return delayedPromise;
	}

	@Override
	public void onPlayFromSearch(String query, Bundle extras) {
		Log.i("Search query received: " + query);
		getMediaLib().getMetadataRetriever().queryId(query).onSuccess(id -> {
			if (id != null) {
				Log.i("Playing media from search: " + id);
				onPlayFromMediaId(id, null);
			} else {
				Log.i("No media found for query: " + query + ". Playing last item");
			}
		});
	}

	@Override
	public void onPause() {
		cancelPendingNextChannelPrewarm();
		PlayableItem i;
		MediaEngine eng = getEngine();
		if ((eng == null) || ((i = eng.getSource()) == null)) return;

		if (!eng.canPause()) {
			onStop();
			return;
		}

		eng.pause();
		eng.getPosition().and(eng.getSpeed()).main().onSuccess(h -> {
			if (eng != getEngine()) return;
			long qid = currentState.getActiveQueueItemId();
			setLastPlayed(i, h.value1);
			PlaybackStateCompat state = createPlayingState(i, true, qid, h.value1, h.value2);
			setPlaybackState(state);
		});
	}

	@Override
	public void onStop() {
		resetStreamRetryState();
		playOnAudioFocus = false;
		isMuted = false;
		onStop(true);
	}

	private FutureSupplier<?> onStop(boolean setPosition) {
		MediaEngine eng = getEngine();

		if (setPosition && (eng != null)) {
			PlayableItem i = eng.getSource();
			// Without a source there is no position to save, and an engine whose page is gone may
			// never answer. Non-seekable live streams always resume from 0, so stop synchronously.
			if ((i == null) || i.isExternal()) return onStop(eng, -1);
			if (i.isStream() || !i.isSeekable()) return onStop(eng, 0);
			return eng.getPosition().main().then(pos -> onStop(eng, pos));
		} else {
			return onStop(eng, -1);
		}
	}

	private FutureSupplier<?> onStop(MediaEngine eng, long pos) {
		boolean external = false;
		boolean replaced = (eng != null) && (this.engine != null) && (this.engine != eng);

		if (eng != null) {
			if (eng == startupPrepareEngine) startupPrepareEngine = null;
			PlayableItem i = eng.getSource();
			external = (i != null) && i.isExternal();
			if ((pos != -1) && (i != null)) setLastPlayed(i, pos);

			eng.stop();
			eng.releaseAudioFocus(audioManager, audioFocusReq);
			eng.close();
			if (eng == engine) engine = null;
		}

		if (replaced) {
			return completedVoid();
		}

		cancelPendingNextChannelPrewarm();
		LocalStreamHealerProxy.getInstance().clearPrewarmStandby();
		playOnAudioFocus = false;
		isMuted = false;
		stopTimer();
		stopped();
		// An external item (e.g. a web video) can't be resumed from here, don't keep showing it
		if (external) setMetadata(null);
		return completedVoid();
	}

	private void stopped() {
		if (getPlaybackState().getState() != STATE_STOPPED) {
			PlaybackStateCompat state = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
					.setState(STATE_STOPPED, 0, 1.0f).build();
			setPlaybackState(state);
		}

		try {
			session.setQueue(null);
			session.setActive(false);
		} catch (Exception ignored) {}
	}

	@Override
	public void onSeekTo(long position) {
		MediaEngine eng = getEngine();
		if ((eng == null) || (eng.getSource() == null)) return;

		eng.getSpeed().onSuccess(speed -> {
			PlaybackStateCompat state = getPlaybackState();
			eng.setPosition(position);
			PlaybackStateCompat.Builder b = new PlaybackStateCompat.Builder(state);
			b.setState(state.getState(), position, speed);
			setPlaybackState(b.build());
		});
	}

	@Override
	public void onSkipToPrevious() {
		resetStreamRetryState();
		playOnAudioFocus = false;
		playerTask.cancel();
		playerTask = skipTo(false, false);
	}

	public void onSkipToPreviousFolder() {
		resetStreamRetryState();
		playOnAudioFocus = false;
		playerTask.cancel();
		playerTask = skipTo(false, true);
	}

	@Override
	public void onSkipToNext() {
		resetStreamRetryState();
		playOnAudioFocus = false;
		playerTask.cancel();
		playerTask = skipTo(true, false);
	}

	public void onSkipToNextFolder() {
		resetStreamRetryState();
		playOnAudioFocus = false;
		playerTask.cancel();
		playerTask = skipTo(true, true);
	}

	private FutureSupplier<Void> skipTo(boolean next, boolean folder) {
		PlayableItem i;
		MediaEngine eng = getEngine();
		if ((eng == null) || ((i = eng.getSource()) == null)) return completedVoid();

		FutureSupplier<PlayableItem> getItem;
		if (folder) {
			var parent = i.getParent();
			getItem = parent.getPlayableChildren(false, true).main().map(children -> {
				if (children == null || children.isEmpty()) return i;
				return next ? children.get(children.size() - 1) : children.get(0);
			});
		} else {
			getItem = completed(i);
		}

		return getItem.then(
				item -> (next ? getNextPlayable(item) : getPrevPlayable(item)).then(this::prepareItem)
						.then(pi -> {
							if (pi != null) skipTo(next, pi);
							return completedVoid();
						}));
	}

	private void skipTo(boolean next, PlayableItem i) {
		PlaybackStateCompat state = getPlaybackState();
		long pos = i.getPrefs().getPositionPref();
		PlaybackStateCompat.Builder b = new PlaybackStateCompat.Builder(state);
		b.setState(next ? STATE_SKIPPING_TO_NEXT : STATE_SKIPPING_TO_PREVIOUS, pos,
				state.getPlaybackSpeed());
		setPlaybackState(b.build());

		wakeCarUiAndRun(() -> playPreparedItem(i, pos));
	}

	@Override
	public void onRewind() {
		rewindFastForward(false, 1);
	}

	@Override
	public void onFastForward() {
		rewindFastForward(true, 1);
	}

	public void rewindFastForward(boolean ff, int multiply) {
		PlaybackControlPrefs pp = getPlaybackControlPrefs();
		rewindFastForward(ff, pp.getRwFfTimePref(), pp.getRwFfTimeUnitPref(), multiply);
	}

	public boolean rewindFastForward(boolean ff, int time, int timeUnit, int multiply) {
		playerTask.cancel();
		PlayableItem i;
		MediaEngine eng = getEngine();
		if ((eng == null) || ((i = eng.getSource()) == null)) return false;

		playerTask = eng.getDuration().and(eng.getPosition()).main().onSuccess(
				h -> rewindFastForward(eng, i, h.value2, h.value1, ff, time, timeUnit, multiply));
		return true;
	}

	private void rewindFastForward(MediaEngine eng, PlayableItem i, long pos, long dur, boolean ff,
																 int time, int timeUnit, int multiply) {
		if (getCurrentItem() != i) return;

		PlaybackStateCompat state = getPlaybackState();
		PlaybackStateCompat.Builder b = new PlaybackStateCompat.Builder(state);
		b.setState(ff ? STATE_FAST_FORWARDING : STATE_REWINDING, state.getPosition(),
				state.getPlaybackSpeed());
		setPlaybackState(b.build());
		long timeShift = getTimeMillis(dur, time, timeUnit) * Math.max(1, multiply);

		if (ff) {
			dur -= 1000;
			if (dur <= 0) return;
			pos = Math.min(pos + timeShift, dur);
		} else {
			pos -= timeShift;
			if (pos < 0) pos = 0;
		}

		eng.setPosition(pos);
		setPlaybackState(b.setState(state.getState(), pos, state.getPlaybackSpeed()).build());
	}

	@Override
	public void onCustomAction(String action, Bundle extras) {
		switch (action) {
			case CUSTOM_ACTION_RW -> onRewind();
			case CUSTOM_ACTION_FF -> onFastForward();
			case CUSTOM_ACTION_REPEAT_ENABLE -> repeatEnableDisable(true);
			case CUSTOM_ACTION_REPEAT_DISABLE -> repeatEnableDisable(false);
			case CUSTOM_ACTION_SHUFFLE_ENABLE -> shuffleEnableDisable(true);
			case CUSTOM_ACTION_SHUFFLE_DISABLE -> shuffleEnableDisable(false);
			case CUSTOM_ACTION_FAVORITES_ADD -> favoriteAddRemove(true);
			case CUSTOM_ACTION_FAVORITES_REMOVE -> favoriteAddRemove(false);
		}
	}

	private void repeatEnableDisable(boolean enable) {
		PlayableItem i = getCurrentItem();
		if (i == null) return;

		PlaybackStateCompat state = getPlaybackState();
		List<PlaybackStateCompat.CustomAction> actions = state.getCustomActions();
		i.getParent().getPrefs().setRepeatPref(enable);

		if (enable) {
			CollectionUtils.replace(actions, customRepeatEnable, customRepeatDisable);
		} else {
			CollectionUtils.replace(actions, customRepeatDisable, customRepeatEnable);
		}

		setPlaybackState(new PlaybackStateCompat.Builder(state).build());
	}

	private void shuffleEnableDisable(boolean enable) {
		PlayableItem i = getCurrentItem();
		if (i == null) return;

		PlaybackStateCompat state = getPlaybackState();
		List<PlaybackStateCompat.CustomAction> actions = state.getCustomActions();
		i.getParent().getPrefs().setShufflePref(enable);

		if (enable) {
			CollectionUtils.replace(actions, customShuffleEnable, customShuffleDisable);
		} else {
			CollectionUtils.replace(actions, customShuffleDisable, customShuffleEnable);
		}

		setPlaybackState(new PlaybackStateCompat.Builder(state).build());
	}

	void favoriteAddRemove(boolean add) {
		PlayableItem i = getCurrentItem();
		if (i == null) return;

		Favorites favorites = lib.getFavorites();
		PlaybackStateCompat state = getPlaybackState();
		List<PlaybackStateCompat.CustomAction> actions = state.getCustomActions();

		if (add) CollectionUtils.replace(actions, customFavoritesAdd, customFavoritesRemove);
		else CollectionUtils.replace(actions, customFavoritesRemove, customFavoritesAdd);

		if (add) favorites.addItem(i);
		else favorites.removeItem(i);

		if (i.getParent() == favorites) {
			favorites.getQueue().main().onSuccess(q -> {
				if (i != getCurrentItem()) return;
				session.setQueue(q);
				String id = i.getId();

				for (QueueItem qi : q) {
					if (id.equals(qi.getDescription().getMediaId())) {
						PlaybackStateCompat.Builder b = new PlaybackStateCompat.Builder(state);
						b.setActiveQueueItemId(qi.getQueueId()).build();
						setPlaybackState(b.build());
					}
				}
			});
		} else {
			setPlaybackState(new PlaybackStateCompat.Builder(state).build());
		}
	}

	@Override
	public void onSkipToQueueItem(long queueId) {
		PlayableItem pi = getCurrentItem();
		if (pi == null) return;

		resetStreamRetryState();
		playOnAudioFocus = false;
		playerTask.cancel();
		playerTask = skipToQueueItem(pi, queueId);
	}

	private FutureSupplier<Void> skipToQueueItem(PlayableItem pi, long queueId) {
		return pi.getParent().getChildren().then(children -> {
			if ((queueId < 0) || (queueId >= children.size())) return completedNull();

			Item i = children.get((int) queueId);
			if (i instanceof PlayableItem) return completed((PlayableItem) i);
			else if (i instanceof BrowsableItem) return ((BrowsableItem) i).getFirstPlayable();
			else return completedNull();
		}).then(this::prepareItem).then(i -> {
			if (i == null) return completedVoid();

			PlaybackStateCompat state = getPlaybackState();
			PlaybackStateCompat.Builder b = new PlaybackStateCompat.Builder(state);
			b.setState(PlaybackStateCompat.STATE_SKIPPING_TO_QUEUE_ITEM, state.getPosition(),
					state.getPlaybackSpeed());
			setPlaybackState(b.build());
			playPreparedItem(i, 0);
			return completedVoid();
		});
	}

	@Override
	public void onSetShuffleMode(int shuffleMode) {
		shuffleEnableDisable(shuffleMode != SHUFFLE_MODE_NONE);
	}

	@Override
	public void onSetRepeatMode(int repeatMode) {
		PlayableItem i = getCurrentItem();
		if (i == null) return;

		BrowsableItemPrefs p = i.getParent().getPrefs();

		switch (repeatMode) {
			case PlaybackStateCompat.REPEAT_MODE_INVALID, REPEAT_MODE_NONE -> {
				p.setRepeatItemPref(null);
				p.setRepeatPref(false);
			}
			case REPEAT_MODE_ONE -> {
				p.setRepeatItemPref(i.getId());
				p.setRepeatPref(false);
			}
			case REPEAT_MODE_ALL, REPEAT_MODE_GROUP -> {
				p.setRepeatItemPref(null);
				p.setRepeatPref(true);
			}
		}
	}

	@Override
	public void onSetPlaybackSpeed(float speed) {
		MediaEngine eng = getEngine();
		if (eng != null) eng.setSpeed(speed);
	}

	@Override
	public void onEngineBuffering(MediaEngine engine, int percent) {
		if (this.engine != engine) return;
		if (isPlaying()) return;
		if ((engine == startupPrepareEngine) && !playOnPrepared &&
				(startupPrepareAborted || isSessionActiveSafe())) {
			return;
		}
		PlaybackStateCompat state = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
				.setState(STATE_BUFFERING, 0, 1.0f).build();
		setPlaybackState(state);
	}

	@Override
	public void onEngineBufferingCompleted(MediaEngine engine) {
		if (this.engine != engine) return;
		int st = currentState.getState();
		if ((st == STATE_BUFFERING) || (st == STATE_CONNECTING)) {
			engine.getPosition().and(engine.getSpeed()).main()
					.onSuccess(h -> setPlayingState(engine, true, h.value1, h.value2));
		}
	}

	@Override
	public void onEnginePrepared(MediaEngine engine) {
		if (engine == startupPrepareEngine) {
			startupPrepareEngine = null;
			if (!playOnPrepared && (startupPrepareAborted || isSessionActiveSafe() || (this.engine != engine))) {
				engine.close();
				if (this.engine == engine) this.engine = null;
				return;
			}
		}
		if (this.engine != engine) return;

		playerTask.cancel();
		PlayableItem i = engine.getSource();
		if (i != null) onEnginePrepared(engine, i);
	}

	private void onEnginePrepared(MediaEngine engine, PlayableItem i) {
		long pos = lib.getLastPlayedPosition(i);

		if (pos > 0) {
			FutureSupplier<Long> dur = i.getDuration();

			if (dur.isDone()) {
				if (pos <= dur.get(() -> 0L)) engine.setPosition(pos);
			} else {
				dur.main().onSuccess(d -> {
					if ((this.engine != engine) || (engine.getSource() != i)) return;
					engine.setPosition((pos > d) ? 0 : pos);
				});
			}
		}

		float speed = getSpeed(i);
		PlayableItemPrefs prefs = i.getPrefs();
		BrowsableItemPrefs parentPrefs = i.getParent().getPrefs();
		PlaybackControlPrefs playbackPrefs = getPlaybackControlPrefs();
		runWithRetry(() -> setAudiEffects(engine, prefs, parentPrefs, playbackPrefs));

		if (playOnPrepared) {
			setLastPlayed(i, pos);
			start(engine, speed);
		} else {
			setPlayingState(engine, false, pos, speed);
		}
	}

	@Override
	public void onEngineStarted(MediaEngine engine) {
		if (this.engine != engine) return;
		streamPlayStartMs = SystemClock.elapsedRealtime();
		scheduleNextChannelPrewarm(engine);
		engine.getPosition().and(engine.getSpeed()).main()
				.onSuccess(h -> setPlayingState(engine, true, h.value1, h.value2));
	}

	private void setPlayingState(MediaEngine engine, boolean playing, long pos, float speed) {
		if (this.engine != engine) return;
		PlayableItem i = engine.getSource();
		if (i == null) return;
		BrowsableItemPrefs prefs = i.getParent().getPrefs();
		int shuffle = prefs.getShufflePref() ? SHUFFLE_MODE_ALL : SHUFFLE_MODE_NONE;
		int repeat;

		if (prefs.getRepeatPref()) {
			repeat = REPEAT_MODE_ALL;
		} else if (i.getId().equals(prefs.getRepeatItemPref())) {
			repeat = REPEAT_MODE_ONE;
		} else {
			repeat = REPEAT_MODE_NONE;
		}

		session.setRepeatMode(repeat);
		session.setShuffleMode(shuffle);

		FutureSupplier<Long> getQid = i.getQueueId();
		Holder<MediaMetadataCompat> mdHolder = new Holder<>();
		Holder<Consumer<MediaMetadataCompat>> update = new Holder<>(mdHolder::set);

		FutureSupplier<Void> load = i.getMediaData().main().then(md1 -> {
			update.get().accept(md1);

			return getQid.then(qid -> i.getMediaDescription().main().then(dsc -> {
				if (getCurrentItem() != i) return completedVoid();
				MediaMetadataCompat.Builder b = new MediaMetadataCompat.Builder(md1);
				FutureSupplier<MediaMetadataCompat> md2 = buildMetadata(b, md1, dsc);

				if (md2.isDone()) {
					update.get().accept(md2.get(b::build));
					return completedVoid();
				} else {
					update.get().accept(b.build());
					return md2.main().then(md3 -> {
						update.get().accept(md3);
						return completedVoid();
					});
				}
			}));
		});

		MediaMetadataCompat md;

		if (load.isDone() && !load.isFailed()) {
			md = mdHolder.get();
			assertNotNull(md);
		} else {
			MediaMetadataCompat.Builder b = new MediaMetadataCompat.Builder();
			b.putString(METADATA_KEY_DISPLAY_TITLE, i.getResource().getName());
			md = b.build();
			update.set(m -> engine.getPosition().main().onSuccess(position -> {
				if (getCurrentItem() != i) return;
				PlaybackStateCompat s =
						createPlayingState(i, !isPlaying(), getQid.peek(0L), position, speed);
				session.setMetadata(m);
				setPlaybackState(s);
			}));
		}

		PlaybackStateCompat s = createPlayingState(i, !playing, getQid.peek(0L), pos, speed);
		session.setMetadata(md);
		setPlaybackState(s);
	}

	private FutureSupplier<MediaMetadataCompat> buildMetadata(MediaMetadataCompat.Builder b,
																														MediaMetadataCompat meta,
																														MediaDescriptionCompat dsc) {
		ifNotNull(dsc.getTitle(), t -> b.putString(METADATA_KEY_DISPLAY_TITLE, t.toString()));
		ifNotNull(dsc.getSubtitle(), t -> b.putString(METADATA_KEY_DISPLAY_SUBTITLE, t.toString()));
		if (meta.getBitmap(METADATA_KEY_ALBUM_ART) != null) return completed(b.build());

		String art = meta.getString(METADATA_KEY_ALBUM_ART_URI);

		if (art != null) {
			b.putString(METADATA_KEY_ALBUM_ART_URI, null);
			return lib.getBitmap(art).then(bm -> {
				b.putBitmap(METADATA_KEY_ALBUM_ART, (bm != null) ? bm : getDefaultImage());
				return completed(b.build());
			});
		}

		Uri uri = dsc.getIconUri();

		if (uri != null) {
			return lib.getBitmap(uri.toString()).then(bm -> {
				b.putBitmap(METADATA_KEY_ALBUM_ART, (bm != null) ? bm : getDefaultImage());
				return completed(b.build());
			});
		}

		b.putBitmap(METADATA_KEY_ALBUM_ART, getDefaultImage());
		return completed(b.build());
	}

	@Override
	public void onEngineEnded(MediaEngine engine) {
		if (this.engine != engine) return;
		playerTask.cancel();
		playerTask = engineEnded(engine);
	}

	private FutureSupplier<?> engineEnded(MediaEngine engine) {
		PlayableItem i = engine.getSource();

		if (i != null) {
			// Match ALL live streams (Radio StreamItem + Favorite IPTV + TV M3U), never skip to next channel!
			if (i.isStream() || (i instanceof StreamItem)) {
				String sid = i.getId();
				long uptimeMs = (streamPlayStartMs > 0L)
						? (SystemClock.elapsedRealtime() - streamPlayStartMs) : 0L;
				if (sid.equals(lastRetriedStreamId) && (uptimeMs < STREAM_STABLE_RESET_MS)) {
					streamRetryCount++;
				} else {
					lastRetriedStreamId = sid;
					streamRetryCount = 1;
				}
				if (streamRetryCount <= MAX_STREAM_RETRIES) {
					Log.w("Stream ended unexpectedly (attempt ", streamRetryCount, "/", MAX_STREAM_RETRIES,
							"). Retrying in ", STREAM_RETRY_DELAY_MS, "ms: ", i);
					scheduleStreamRetry(i);
					return completedVoid();
				}
				Log.w("Stream failed after ", MAX_STREAM_RETRIES, " retries; stopping: ", i);
				resetStreamRetryState();
				String msg = lib.getContext().getResources().getString(R.string.err_failed_to_play, i);
				PlaybackStateCompat errState = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
						.setState(STATE_ERROR, 0, 1.0f)
						.setErrorMessage(PlaybackStateCompat.ERROR_CODE_UNKNOWN_ERROR, msg).build();
				setPlaybackState(errState);
				onStop(false);
				return completedVoid();
			}

			if (i.isVideo()) i.getPrefs().setWatchedPref(true);

			if (!i.getParent().getPrefs().getPlayNextPref()) {
				onStop(true);
				return completedVoid();
			}

			return getNextPlayable(i).then(this::prepareItem).then(next -> {
				if (next != null) {
					skipTo(true, next);
				} else {
					onStop(false);
					setLastPlayed(i, 0);
				}

				return completedVoid();
			});
		} else {
			onStop(false);
			return completedVoid();
		}
	}

	@Override
	public void onVideoSizeChanged(MediaEngine engine, int width, int height) {
		if (this.engine != engine) return;
		VideoView v = getVideoView();
		if (v != null) v.setSurfaceSize(engine);
	}

	@Override
	public void onSubtitleStreamChanged(MediaEngine engine, @Nullable SubtitleStreamInfo info) {
		if (this.engine != engine) return;
		fireBroadcastEvent(l -> l.onSubtitleStreamChanged(this, info));
	}

	@Override
	public void onEngineError(MediaEngine engine, Throwable ex) {
		boolean wasStartupEngine = (engine == startupPrepareEngine);
		if (wasStartupEngine) {
			startupPrepareEngine = null;
			if (!playOnPrepared && (startupPrepareAborted || isSessionActiveSafe() || (this.engine != engine))) {
				engine.close();
				if (this.engine == engine) this.engine = null;
				return;
			}
		}
		if (this.engine != engine) return;

		String msg;
		PlayableItem i = engine.getSource();

		if (TextUtils.isEmpty(ex.getLocalizedMessage())) {
			msg = lib.getContext().getResources().getString(R.string.err_failed_to_play, i);
		} else {
			msg = lib.getContext().getResources()
					.getString(R.string.err_failed_to_play_cause, i, ex.getLocalizedMessage());
		}

		Log.w(ex, msg);

		if (tryAnotherEngine && (i != null)) {
			this.engine = getEngineManager().createAnotherEngine(engine, this);

			if (this.engine != null) {
				if (wasStartupEngine) startupPrepareEngine = this.engine;
				Log.i("Trying another engine: ", this.engine);
				tryAnotherEngine = false;
				if (i.isVideo() && (videoView != null)) this.engine.setVideoView(getVideoView());
				this.engine.prepare(i);
				return;
			}
		}

		PlaybackStateCompat state = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
				.setState(STATE_ERROR, 0, 1.0f)
				.setErrorMessage(PlaybackStateCompat.ERROR_CODE_UNKNOWN_ERROR, msg).build();
		setPlaybackState(state);
		onStop();
	}

	@Override
	public void accept(SubGrid.Position position, Subtitles.Text text) {
		if (metadata == null ||
				(position != SubGrid.Position.BOTTOM_CENTER && position != SubGrid.Position.BOTTOM_LEFT))
			return;

		if (text == null) {
			session.setMetadata(metadata);
			return;
		}

		String t1;
		String t2;
		if (text.getTranslation() != null) {
			t1 = text.getText();
			t2 = text.getTranslation();
		} else {
			var txt = text.getText().trim();
			int idx = txt.lastIndexOf(' ', txt.length() / 2);
			if (idx == -1) {
				t1 = txt;
				t2 = "";
			} else {
				t1 = txt.substring(0, idx);
				t2 = txt.substring(idx + 1);
			}
		}

		var t = metadata.getText(METADATA_KEY_DISPLAY_TITLE);
		var s = metadata.getText(METADATA_KEY_DISPLAY_SUBTITLE);
		if (t1.equals(t == null ? "" : t.toString()) && t2.equals(s == null ? "" : s.toString()))
			return;
		var b = new MediaMetadataCompat.Builder(metadata);
		b.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, t1);
		b.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, t2);
		setMetadata(b.build());
	}

	private void setMetadata(MediaMetadataCompat metadata) {
		this.metadata = metadata;
		try {
			session.setMetadata(metadata);
		} catch (Exception ignored) {}
	}

	@Override
	public void onAudioFocusChange(int focusChange) {
		Log.i("Audio focus event received: ", focusChange);

		switch (focusChange) {
			case AUDIOFOCUS_GAIN:
				if (playOnAudioFocus) {
					playOnAudioFocus = false;
					onPlay();
				} else if (isMuted) {
					isMuted = false;
					var eng = getEngine();
					if (eng != null) eng.unmute(getContext());
				}
				break;
			case AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
				break;
			case AUDIOFOCUS_LOSS_TRANSIENT:
				if (!isPlaying()) return;
				var eng = getEngine();
				if ((eng != null) && eng.muteOnTransientFocusLoss()) {
					isMuted = true;
					eng.mute(getContext());
					return;
				}
				playOnAudioFocus = true;
				onPause();
				break;
			case AUDIOFOCUS_LOSS:
			default:
				// Permanent loss (Spotify, TikTok, WebBrowser, another media player):
				// pause cleanly and do NOT arm auto-resume on future focus gains.
				playOnAudioFocus = false;
				isMuted = false;
				if (isPlaying()) {
					onPause();
				}
				break;
		}
	}

	public void playItem(PlayableItem i, long pos) {
		playItemInternal(i, pos, false);
	}

	private void playItemInternal(PlayableItem i, long pos, boolean isAutoRetry) {
		service.onUiClientAttached();
		if (!isAutoRetry) resetStreamRetryState();
		else cancelPendingStreamRetry();
		cancelPendingPrepare();
		playOnAudioFocus = false;
		playerTask.cancel();
		setLastPlayed(i, pos);

		// SURGICAL FIX: Android Auto 8-Second Watchdog Bypass
		session.setActive(true);
		PlaybackStateCompat state = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
				.setState(STATE_PLAYING, 0, 1.0f).build();
		setPlaybackState(state);

		wakeCarUiAndRun(() -> {
			playerTask = prepareItem(i).onSuccess(pi -> playPreparedItem(i, pos));
		});
	}

	private void playPreparedItem(PlayableItem i, long pos) {
		MediaEngine eng = getEngine();

		if (eng != null) {
			PlayableItem current = eng.getSource();

			if ((current != null) && !current.isExternal()) {
				if (current.isStream() || (current instanceof StreamItem)) {
					playPreparedItem(eng, i, pos, current, 0);
				} else {
					eng.getPosition().main()
							.onSuccess(currentPos -> playPreparedItem(eng, i, pos, current, currentPos));
				}
				return;
			}
		}

		playPreparedItem(eng, i, pos, null, -1);
	}

	private void pauseBackgroundWebBrowserMedia(@NonNull String reason) {
		service.clearWebAudioPipelinePrimedForNativePlayback();
		if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB) {
			PermataApplication.setMediaCrown(PermataApplication.CROWN_IPTV);
		}
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			cls.getMethod("pauseActiveBrowserWebMedia", String.class).invoke(null, reason);
		} catch (Throwable ignored) {}
	}

	private void playPreparedItem(MediaEngine eng, PlayableItem i, long pos, PlayableItem current,
																long currentPos) {
		startupPrepareEngine = null;
		pauseBackgroundWebBrowserMedia("play_prepared_item");
		engine = eng = getEngineManager().createEngine(eng, i, this);

		if (eng == null) {
			if (current != null) setLastPlayed(current, currentPos);
			String msg =
					lib.getContext().getResources().getString(R.string.err_unsupported_source_type, i);
			PlaybackStateCompat state = new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
					.setState(STATE_ERROR, 0, 1.0f)
					.setErrorMessage(PlaybackStateCompat.ERROR_CODE_UNKNOWN_ERROR, msg).build();
			setPlaybackState(state);
			return;
		}

		BrowsableItem p = i.getParent();
		boolean updateQueue = false;

		if (current != null) {
			setLastPlayed(current, currentPos);
			if (current.equals(i)) {
				if (pos != -1) eng.setPosition(pos);
			} else {
				setLastPlayed(i, pos);
				if (!p.equals(current.getParent())) updateQueue = true;
			}
		} else {
			updateQueue = true;
			setLastPlayed(i, pos);
		}

		if (i.isVideo() && (videoView != null)) engine.setVideoView(getVideoView());

		playOnPrepared = true;
		tryAnotherEngine = true;

		if (!eng.requestAudioFocus(audioManager, audioFocusReq)) {
			Log.i("Audio focus request failed");
			return;
		}

		eng.prepare(i);

		if (updateQueue) {
			p.getQueue().main().onSuccess(q -> {
				if ((engine != null) && (engine.getSource() == i)) session.setQueue(q);
			});
		}
	}

	private PlaybackStateCompat createPlayingState(PlayableItem i, boolean pause, long qid,
																								 long position, float speed) {
		return createPlayingState(i, pause ? STATE_PAUSED : PlaybackStateCompat.STATE_PLAYING, qid,
				position, speed);
	}

	private PlaybackStateCompat createPlayingState(PlayableItem i, int state, long qid,
																								 long position, float speed) {
		BrowsableItemPrefs p = i.getParent().getPrefs();
		boolean repeat = p.getRepeatPref();
		boolean shuffle = p.getShufflePref();
		return new PlaybackStateCompat.Builder().setActions(SUPPORTED_ACTIONS)
				.setState(state, position, speed).setActiveQueueItemId(qid).addCustomAction(customRewind)
				.addCustomAction(customFastForward)
				.addCustomAction(repeat ? customRepeatDisable : customRepeatEnable)
				.addCustomAction(shuffle ? customShuffleDisable : customShuffleEnable)
				.addCustomAction(i.isFavoriteItem() ? customFavoritesRemove : customFavoritesAdd).build();
	}

	private void setPlaybackState(PlaybackStateCompat state) {
		currentState = state;
		try {
			if ((state.getState() == STATE_PLAYING) && !session.isActive()) {
				session.setActive(true);
			}
			session.setPlaybackState(state);
		} catch (Exception ignored) {}
		service.updateNotification(state.getState(), getCurrentItem());
		fireBroadcastEvent(l -> l.onPlaybackStateChanged(this, state));

		if (state.getState() == STATE_PLAYING) {
			MediaEngine engine = getEngine();
			if (engine == null) {
				stopTimer();
				return;
			}
			PlayableItem i = engine.getSource();
			if (i != null && i.isTimerRequired()) startTimer(i, state.getPosition(), state.getPlaybackSpeed());
		} else {
			stopTimer();
		}
	}

	@NonNull
	public PlaybackStateCompat getPlaybackState() {
		return currentState;
	}

	public boolean isPlaying() {
		return currentState.getState() == PlaybackStateCompat.STATE_PLAYING;
	}

	private float getSpeed(PlayableItem i) {
		PreferenceStore prefs = i.getPrefs();

		if (prefs.hasPref(MediaPrefs.SPEED)) {
			return prefs.getFloatPref(MediaPrefs.SPEED);
		} else {
			prefs = i.getParent().getPrefs();
			return prefs.hasPref(MediaPrefs.SPEED) ? prefs.getFloatPref(MediaPrefs.SPEED) :
					getPlaybackControlPrefs().getFloatPref(MediaPrefs.SPEED);
		}
	}

	private void start(MediaEngine engine, float speed) {
		Log.i("Start playing ", engine.getSource().getLocation(), " with ",
				engine.getClass().getSimpleName());
		pauseBackgroundWebBrowserMedia("engine_start_" + engine.getClass().getSimpleName());
		if (BuildConfig.AUTO && PermataApplication.get().isMirroringMode() && PermataApplication.get().isConnectedToAuto()) {
			my.app.permata.auto.MirrorDisplay.shutdownForCarMedia();
		}
		if (engine.getId() != MEDIA_ENG_YT) {
			// Native engine streams real PCM on STREAM_MUSIC & owns MediaSessionCompat directly;
			// yield the 16kHz silent anchor off the main thread to avoid dual-rate AA audio backlog.
			service.pauseSilentAudioAnchorForNativePlayback();
		}
		engine.setSpeed(speed);
		engine.start();
	}

	private void setAudiEffects(MediaEngine engine, PreferenceStore... stores) {
		AudioEffects ae = engine.getAudioEffects();
		if (ae == null) return;

		Equalizer eq = ae.getEqualizer();
		Virtualizer virt = ae.getVirtualizer();
		BassBoost bass = ae.getBassBoost();
		LoudnessEnhancer le = ae.getLoudnessEnhancer();

		for (PreferenceStore s : stores) {
			if (!s.getBooleanPref(AE_ENABLED)) continue;

			if (eq != null) {
				if (s.getBooleanPref(EQ_ENABLED)) {
					try {
						short num = eq.getNumberOfPresets();
						int p = s.getIntPref(EQ_PRESET);

						if ((p > 0) && (p <= num)) {
							eq.setEnabled(true);
							eq.usePreset((short) (p - 1));
						} else {
							int[] bands = null;

							if (p < 0) {
								String[] u = getPlaybackControlPrefs().getStringArrayPref(EQ_USER_PRESETS);
								if ((u.length > 0) && ((p = -p - 1) < u.length)) bands = getUserPresetBands(u[p]);
							} else {
								bands = s.getIntArrayPref(EQ_BANDS);
							}

							if (bands != null) {
								eq.setEnabled(true);

								for (short i = 0; (i < bands.length) && (i < num); i++) {
									eq.setBandLevel(i, (short) bands[i]);
								}
							} else {
								eq.setEnabled(false);
							}
						}
					} catch (Exception ex) {
						Log.e(ex, "Failed to configure Equalizer");
					}
				} else {
					eq.setEnabled(false);
				}
			}

			if (virt != null) {
				if (s.getBooleanPref(VIRT_ENABLED)) {
					try {
						virt.setEnabled(true);
						virt.setStrength((short) s.getIntPref(VIRT_STRENGTH));
						virt.forceVirtualizationMode(s.getIntPref(VIRT_MODE));
					} catch (Exception ex) {
						Log.e(ex, "Failed to configure Virtualizer");
					}
				} else {
					virt.setEnabled(false);
				}
			}

			if (bass != null) {
				if (bass.getStrengthSupported() && s.getBooleanPref(BASS_ENABLED)) {
					try {
						bass.setEnabled(true);
						bass.setStrength((short) s.getIntPref(BASS_STRENGTH));
					} catch (Exception ex) {
						Log.e(ex, "Failed to configure BassBoost");
					}
				} else {
					bass.setEnabled(false);
				}
			}

			if (le != null) {
				if (s.getBooleanPref(VOL_BOOST_ENABLED)) {
					try {
						le.setEnabled(true);
						le.setTargetGain(s.getIntPref(VOL_BOOST_STRENGTH) * 10);
					} catch (Exception ex) {
						Log.e(ex, "Failed to configure LoudnessEnhancer");
					}
				} else {
					le.setEnabled(false);
				}
			}

			return;
		}

		if (eq != null) eq.setEnabled(false);
		if (virt != null) virt.setEnabled(false);
		if (bass != null) bass.setEnabled(false);
		if (le != null) le.setEnabled(false);
	}

	private FutureSupplier<PlayableItem> prepareItem(PlayableItem i) {
		if (i == null) return completedNull();

		FutureSupplier<Long> getDur = i.getDuration();

		if (i.isNetResource()) {
			FutureSupplier<NetServer> start = lib.getVfsManager().getNetServer();
			if (!start.isDone()) return start.and(getDur, (s, d) -> {
			}).map(v -> i).main();
		}

		if (!getDur.isDone()) return getDur.map(d -> i).timeout(5000, () -> i).main();
		return completed(i).main();
	}

	private void setLastPlayed(PlayableItem i, long position) {
		if (i.isExternal()) return;

		if (position < 0) {
			var id = i.getId();
			lib.getPrefs().setLastPlayedPosPref(0);
			lib.getPrefs().setLastPlayedItemPref(id);
			i.getParent().getPrefs().setLastPlayedPosPref(0);
			i.getParent().getPrefs().setLastPlayedItemPref(id);
			return;
		}

		i.getDuration().main().onSuccess(dur -> {
			String id;
			MediaLibPrefs libPrefs = lib.getPrefs();
			BrowsableItemPrefs p;

			if (i.isStream() || (dur <= 0)) {
				id = i.getId();
				p = i.getParent().getPrefs();
				libPrefs.setLastPlayedItemPref(id);
				libPrefs.setLastPlayedPosPref(0);
				p.setLastPlayedItemPref(id);
				p.setLastPlayedPosPref(0);
				return;
			}

			if ((dur - position) <= 1000) {
				i.getNextPlayable().onCompletion((next, fail) -> {
					if (next == null) next = i;

					String nextId = next.getId();
					BrowsableItemPrefs nextPrefs = next.getParent().getPrefs();
					libPrefs.setLastPlayedItemPref(nextId);
					libPrefs.setLastPlayedPosPref(0);
					nextPrefs.setLastPlayedItemPref(nextId);
					nextPrefs.setLastPlayedPosPref(0);
					i.getPrefs().setPositionPref(0);
				});

				return;
			} else {
				id = i.getId();
				p = i.getParent().getPrefs();
			}

			if (i.isVideo()) {
				PlayableItemPrefs prefs = i.getPrefs();
				float th = prefs.getWatchedThresholdPref() / 100F;
				if (th > 0) {
					if (position > (dur * th)) prefs.setWatchedPref(true);
					else prefs.setPositionPref(position);
				}
			} else if (position == 0) {
				i.getPrefs().setPositionPref(0);
			} else {
				MediaEngine eng = getEngine();

				if ((eng != null) && (eng.getSource() == i) &&
						(eng.getCurrentSubtitles() != NO_SUBTITLES)) {
					i.getPrefs().setPositionPref(position);
				}
			}

			libPrefs.setLastPlayedItemPref(id);
			libPrefs.setLastPlayedPosPref(position);
			p.setLastPlayedItemPref(id);
			p.setLastPlayedPosPref(position);
		});
	}

	private Runnable timer;
	private long timerGeneration;

	private void startTimer(PlayableItem i, long pos, float speed) {
		stopTimer();
		final long gen = timerGeneration;
		i.getDuration().main().onSuccess(dur -> {
			if ((gen != timerGeneration) || !isPlaying() || (getCurrentItem() != i)) return;
			if ((dur == null) || (dur <= 0) || (speed <= 0f)) return;
			Runnable t = new Runnable() {
				@Override
				public void run() {
					if (timer == this) {
						timer = null;
						onSkipToNext();
					}
				}
			};
			timer = t;
			long delay = Math.max(0L, (long) ((dur - pos) / speed));
			handler.postDelayed(t, delay);
		});
	}

	private void stopTimer() {
		timerGeneration++;
		if (timer != null) {
			handler.removeCallbacks(timer);
			timer = null;
		}
	}

	private Bitmap defaultImage;

	private Bitmap getDefaultImage() {
		if (defaultImage == null) {
			try {
				var app = PermataApplication.get();
				var d = app.getPackageManager().getApplicationIcon(app.getPackageName());
				var res = app.getResources();
				int nw = res.getDimensionPixelSize(android.R.dimen.notification_large_icon_width);
				int nh = res.getDimensionPixelSize(android.R.dimen.notification_large_icon_height);
				int iw = d.getIntrinsicWidth();
				int ih = d.getIntrinsicHeight();
				float squeeze = Math.min(nw / Math.max(1f, iw), nh / Math.max(1f, ih)) * 0.8f;
				defaultImage = UiUtils.drawBitmap(d, Color.TRANSPARENT, Color.TRANSPARENT,
						0, 0, squeeze);
			} catch (Exception ex) {
				Log.e(ex, "Failed to get application icon");
			}
		}
		return defaultImage;
	}

	boolean isDefaultImage(Bitmap icon) {
		return (icon != null) && (defaultImage != null) && (icon.sameAs(defaultImage));
	}

	public interface Listener {
		default void onPlaybackStateChanged(MediaSessionCallback cb, PlaybackStateCompat state) {}

		default void onSubtitleStreamChanged(MediaSessionCallback cb,
																				 @Nullable SubtitleStreamInfo info) {}
	}

	private static final class Prioritized<T> implements Comparable<Prioritized<T>> {
		final T obj;
		final int priority;

		Prioritized(T obj, int priority) {
			this.obj = obj;
			this.priority = priority;
		}

		@Override
		public int compareTo(Prioritized<T> o) {
			return Integer.compare(priority, o.priority);
		}

		@SuppressWarnings("EqualsWhichDoesntCheckParameterClass")
		@Override
		public boolean equals(Object obj) {
			return this.obj == ((Prioritized<?>) obj).obj;
		}

		@Override
		public int hashCode() {
			return obj.hashCode();
		}
	}

	private PlaybackTimer playbackTimer;

	public int getPlaybackTimer() {
		return (playbackTimer == null) ? 0 :
				Math.max((int) (playbackTimer.time - System.currentTimeMillis()) / 1000, 0);
	}

	public void setPlaybackTimer(int time) {
		if (playbackTimer != null) {
			handler.removeCallbacks(playbackTimer);
			playbackTimer = null;
		}
		if (time > 0) {
			long delay = time * 1000L;
			PlaybackTimer timer =
					this.playbackTimer = new PlaybackTimer(delay + System.currentTimeMillis());
			handler.postDelayed(timer, delay);
		}
	}

	private final class PlaybackTimer implements Runnable {
		final long time;

		public PlaybackTimer(long time) {
			this.time = time;
		}

		@Override
		public void run() {
			if (playbackTimer == this) onStop();
		}
	}

	private void wakeCarUiAndRun(Runnable action) {
		action.run();
	}
}