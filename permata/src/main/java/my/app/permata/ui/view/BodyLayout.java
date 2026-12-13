package my.app.permata.ui.view;
// [PERMATA_VER] BL-v2.1 | 2026-12-13 | Split/Video/Menu layout mode coordinator

import static my.app.permata.R.id.subtitles_fragment;
import static my.app.permata.ui.activity.MainActivityPrefs.L_SPLIT_PERCENT;
import static my.app.permata.ui.activity.MainActivityPrefs.P_SPLIT_PERCENT;
import static my.app.utils.async.Completed.completedVoid;

import android.content.Context;
import android.content.res.Configuration;
import android.support.v4.media.session.PlaybackStateCompat;
import android.util.AttributeSet;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.constraintlayout.widget.Guideline;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import java.util.Objects;

import my.app.permata.R;
import my.app.permata.media.engine.MediaEngine;
import my.app.permata.media.engine.SubtitleStreamInfo;
import my.app.permata.media.lib.MediaLib;
import my.app.permata.media.service.MediaSessionCallback;
import my.app.permata.media.service.PermataServiceUiBinder;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.activity.MainActivityListener;
import my.app.permata.ui.fragment.MainActivityFragment;
import my.app.permata.ui.fragment.SubtitlesFragment;
import my.app.utils.app.App;
import my.app.utils.async.FutureSupplier;
import my.app.utils.async.Promise;
import my.app.utils.function.DoubleSupplier;
import my.app.utils.log.Log;
import my.app.utils.pref.PreferenceStore.Pref;
import my.app.utils.ui.fragment.ActivityFragment;

/**
 * @author sklchan77
 */
public class BodyLayout extends SplitLayout
		implements SwipeRefreshLayout.OnRefreshListener, SwipeRefreshLayout.OnChildScrollUpCallback,
		MainActivityListener, PermataServiceUiBinder.Listener, MediaSessionCallback.Listener {
	public static final String MODULE_VER = "BL-v2.1";
	private static final long STARTING_PLAYBACK_TIMEOUT_MS = 12_000L;
	private Mode mode;
	private FutureSupplier<?> startingPlayback = completedVoid();
	@Nullable private Runnable startingPlaybackTimeout;
	private boolean inPlayItemDispatch;
	private long pendingPlaySeq;

	@Nullable private Mode pendingAudioEffectsRestoreMode;
	@Nullable private MediaLib.PlayableItem pendingAudioEffectsRestoreItem;
	private boolean audioEffectsReturnArmed;

	public BodyLayout(@NonNull Context ctx, @Nullable AttributeSet attrs) {
		super(ctx, attrs);

		SwipeRefreshLayout srl = getSwipeRefresh();
		srl.setId(R.id.swiperefresh);
		srl.setOnRefreshListener(this);
		srl.setOnChildScrollUpCallback(this);
		setMode(Mode.FRAME, true);

		MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> {
			PermataServiceUiBinder b = a.getMediaServiceBinder();
			b.addBroadcastListener(this);
			a.addBroadcastListener(this, FRAGMENT_CHANGED | ACTIVITY_DESTROY);
			b.getMediaSessionCallback().addBroadcastListener(this);
			onPlayableChanged(null, b.getCurrentItem());
		});
	}

	private String sessionTag(@Nullable MainActivityDelegate a) {
		return (a != null && a.isCarActivity()) ? "[CAR]" : "[PHONE]";
	}

	private void clearAudioEffectsRestoreState() {
		pendingAudioEffectsRestoreMode = null;
		pendingAudioEffectsRestoreItem = null;
		audioEffectsReturnArmed = false;
	}

	private void clearStartingPlayback() {
		if (startingPlaybackTimeout != null) {
			App.get().getHandler().removeCallbacks(startingPlaybackTimeout);
			startingPlaybackTimeout = null;
		}
		FutureSupplier<?> sp = startingPlayback;
		startingPlayback = completedVoid();
		if (sp != null && !sp.isDone()) {
			sp.cancel();
		}
	}

	private void armStartingPlaybackTimeout(@NonNull FutureSupplier<?> token) {
		if (startingPlaybackTimeout != null) {
			App.get().getHandler().removeCallbacks(startingPlaybackTimeout);
		}
		Runnable r = () -> {
			startingPlaybackTimeout = null;
			if (startingPlayback == token) {
				clearStartingPlayback();
			}
		};
		startingPlaybackTimeout = r;
		App.get().getHandler().postDelayed(r, STARTING_PLAYBACK_TIMEOUT_MS);
	}

	private static boolean isPlaybackActive(@Nullable MediaSessionCallback cb) {
		if (cb == null) return false;
		if (cb.isPlaying()) return true;
		PlaybackStateCompat state = cb.getPlaybackState();
		if (state == null) return false;
		int s = state.getState();
		return s == PlaybackStateCompat.STATE_PLAYING
				|| s == PlaybackStateCompat.STATE_BUFFERING
				|| s == PlaybackStateCompat.STATE_CONNECTING;
	}

	@Override
	protected int getLayout(boolean portrait) {
		return portrait ? R.layout.body_layout : R.layout.body_layout_land;
	}

	@Override
	protected Pref<DoubleSupplier> getSplitPercentPref(boolean portrait) {
		return portrait ? P_SPLIT_PERCENT : L_SPLIT_PERCENT;
	}

	public Mode getMode() {
		return mode;
	}

	public boolean isFrameMode() {
		return getMode() == Mode.FRAME;
	}

	public boolean isVideoMode() {
		return getMode() == Mode.VIDEO;
	}

	public boolean isBothMode() {
		return getMode() == Mode.BOTH;
	}

	public void setMode(Mode mode) {
		setMode(mode, false);
	}

	public void setMode(Mode mode, boolean force) {
		if (mode == null) return;
		Mode oldMode = this.mode;
		if (!force && (oldMode == mode)) return;

		MainActivityDelegate a = getActivity();
		if (mode == Mode.FRAME && (oldMode == Mode.VIDEO || oldMode == Mode.BOTH)) {
			MediaSessionCallback cb = a.getMediaSessionCallback();
			MediaEngine eng = (cb != null) ? cb.getEngine() : null;
			MediaLib.PlayableItem src = (eng != null) ? eng.getSource() : null;
			if (src != null && src.isVideo() && eng.isSplitModeSupported()) {
				pendingAudioEffectsRestoreMode = oldMode;
				pendingAudioEffectsRestoreItem = src;
				audioEffectsReturnArmed = false;
			} else {
				clearAudioEffectsRestoreState();
			}
		} else if (mode == Mode.VIDEO || mode == Mode.BOTH) {
			clearAudioEffectsRestoreState();
		}

		this.mode = mode;
		if (mode == Mode.FRAME) {
			pendingPlaySeq++;
			clearStartingPlayback();
		}
		Guideline gl = getGuideline();
		ConstraintLayout.LayoutParams lp = (ConstraintLayout.LayoutParams) gl.getLayoutParams();
		VideoView vv = getVideoView();

		if (oldMode != mode) {
			Log.i(sessionTag(a) + "[DECISION][" + MODULE_VER + "] BodyLayout.setMode | from=" + oldMode + " -> to=" + mode);
		}

		switch (mode) {
			case FRAME -> {
				vv.setVisibility(GONE);
				getSplitLine().setVisibility(GONE);
				getSplitHandle().setVisibility(GONE);
				getSwipeRefresh().setVisibility(VISIBLE);
				lp.guidePercent = isPortrait() ? 0f : 1f;
				a.setVideoMode(false, vv);
			}
			case VIDEO -> {
				SwipeRefreshLayout srl = getSwipeRefresh();
				if (srl.isRefreshing()) srl.setRefreshing(false);
				vv.setVisibility(VISIBLE);
				getSplitLine().setVisibility(GONE);
				getSplitHandle().setVisibility(GONE);
				srl.setVisibility(GONE);
				lp.guidePercent = isPortrait() ? 1f : 0f;
				vv.showVideo(true);
				a.setVideoMode(true, vv);
				App.get().getHandler().post(vv::requestFocus);
			}
			case BOTH -> {
				vv.setVisibility(VISIBLE);
				getSplitLine().setVisibility(VISIBLE);
				getSplitHandle().setVisibility(VISIBLE);
				getSwipeRefresh().setVisibility(VISIBLE);
				float split = a.getPrefs().getFloatPref(getSplitPercentPref(isPortrait()));
				lp.guidePercent = Math.max(0.1f, Math.min(0.9f, split));
				vv.showVideo(true);
				a.setVideoMode(true, vv);
				a.setBarsHidden(false);
				MediaItemListView.focusActive(getContext(), vv);
			}
		}

		gl.setLayoutParams(lp);
		a.fireBroadcastEvent(MODE_CHANGED);
	}

	public VideoView getVideoView() {
		return findViewById(R.id.video_view);
	}

	private SwipeRefreshLayout getSwipeRefresh() {
		return findViewById(R.id.swiperefresh);
	}

	@Override
	protected void onConfigurationChanged(Configuration newConfig) {
		super.onConfigurationChanged(newConfig);
		setMode(getMode(), true);
	}

	@Override
	public void onActivityEvent(MainActivityDelegate a, long e) {
		if (handleActivityDestroyEvent(a, e)) {
			clearAudioEffectsRestoreState();
			pendingPlaySeq++;
			clearStartingPlayback();
			PermataServiceUiBinder b = a.getMediaServiceBinder();
			b.removeBroadcastListener(this);
			b.getMediaSessionCallback().removeBroadcastListener(this);
		} else if (e == FRAGMENT_CHANGED) {
			if (a.getActiveMediaLibFragment() == null) {
				if (a.getActiveFragmentId() == R.id.audio_effects_fragment) {
					if (pendingAudioEffectsRestoreMode != null && pendingAudioEffectsRestoreItem != null) {
						audioEffectsReturnArmed = true;
					}
				} else {
					clearAudioEffectsRestoreState();
				}
				setMode(Mode.FRAME);
			} else {
				MediaSessionCallback cb = a.getMediaSessionCallback();
				MediaEngine eng = cb.getEngine();

				if (eng == null) {
					clearAudioEffectsRestoreState();
					setMode(Mode.FRAME);
					return;
				}

				MediaLib.PlayableItem i = eng.getSource();
				boolean isVideo = (i != null) && i.isVideo();
				boolean splitSupported = eng.isSplitModeSupported();

				if (audioEffectsReturnArmed && pendingAudioEffectsRestoreMode != null
						&& isVideo && splitSupported && Objects.equals(i, pendingAudioEffectsRestoreItem)) {
					Mode restoreTarget = pendingAudioEffectsRestoreMode;
					clearAudioEffectsRestoreState();
					Log.i(sessionTag(a) + "[DECISION] BodyLayout.onFragmentChanged | source=AUDIO_EFFECTS_RETURN -> mode=" + restoreTarget);
					setMode(restoreTarget);
					return;
				}
				clearAudioEffectsRestoreState();

				boolean ownsSurface = (cb.getVideoView() == getVideoView());
				boolean surfaceFreeAndPlaying = (cb.getVideoView() == null) && isPlaybackActive(cb);
				boolean canShowVideo = isVideo && splitSupported && (ownsSurface || surfaceFreeAndPlaying);
				Mode target = canShowVideo ? Mode.BOTH : Mode.FRAME;

				Log.i(sessionTag(a) + "[DECISION] BodyLayout.onFragmentChanged | isVideo=" + isVideo
						+ ", splitSupported=" + splitSupported
						+ ", ownsSurface=" + ownsSurface
						+ ", surfaceFreeAndPlaying=" + surfaceFreeAndPlaying
						+ " -> mode=" + target);
				setMode(target);
			}
		}
	}

	public void playItem(MediaLib.PlayableItem i) {
		clearAudioEffectsRestoreState();
		final long seq = ++pendingPlaySeq;
		clearStartingPlayback();
		MainActivityDelegate a = getActivity();

		if (i.isVideo() && !getVideoView().isSurfaceCreated() &&
				!a.getMediaSessionCallback().hasCustomEngineProvider()) {
			Log.i(sessionTag(a) + "[SURFACE] BodyLayout.playItem | surfaceCreated=false -> waiting in Mode.VIDEO");
			setMode(BodyLayout.Mode.VIDEO);
			getVideoView().onSurfaceCreated(() -> {
				if (seq == pendingPlaySeq) playItem(i);
			});
			return;
		}

		PermataServiceUiBinder b = a.getMediaServiceBinder();
		MediaLib.PlayableItem cur = b.getCurrentItem();
		Promise<Void> p = new Promise<>();
		startingPlayback = p;
		armStartingPlaybackTimeout(p);
		a.setContentLoading(p);
		inPlayItemDispatch = true;
		try {
			b.playItem(i);
		} finally {
			inPlayItemDispatch = false;
		}
		MediaEngine eng = b.getCurrentEngine();
		if (i.equals(cur) && (eng != null) && eng.isVideoModeRequired())
			setMode(BodyLayout.Mode.VIDEO);
	}

	@Override
	public void onPlaybackStateChanged(MediaSessionCallback cb, PlaybackStateCompat state) {
		if (state == null || startingPlayback.isDone()) return;
		int st = state.getState();
		boolean hasRealActions = state.getCustomActions() != null && !state.getCustomActions().isEmpty();
		boolean realPlaying = (st == PlaybackStateCompat.STATE_PLAYING) && (!inPlayItemDispatch || hasRealActions);
		if (realPlaying
				|| st == PlaybackStateCompat.STATE_PAUSED
				|| st == PlaybackStateCompat.STATE_STOPPED
				|| st == PlaybackStateCompat.STATE_ERROR
				|| st == PlaybackStateCompat.STATE_NONE) {
			clearStartingPlayback();
		}
	}

	@Override
	public void onPlayableChanged(MediaLib.PlayableItem oldItem, MediaLib.PlayableItem newItem) {
		pendingPlaySeq++;
		clearStartingPlayback();
		MainActivityDelegate a = getActivity();
		if (!(a.getActiveFragment() instanceof MainActivityFragment f)) return;

		if (audioEffectsReturnArmed && a.getActiveFragmentId() == R.id.audio_effects_fragment) {
			MediaEngine activeEng = a.getMediaServiceBinder().getCurrentEngine();
			if (newItem != null && newItem.isVideo() && activeEng != null && activeEng.isSplitModeSupported()) {
				pendingAudioEffectsRestoreItem = newItem;
			} else {
				clearAudioEffectsRestoreState();
			}
			return;
		}

		if (f instanceof SubtitlesFragment) a.goToCurrent();
		else if (!f.isVideoModeSupported()) return;
		MediaEngine eng = a.getMediaServiceBinder().getCurrentEngine();

		MediaSessionCallback cb = a.getMediaSessionCallback();
		boolean isVideo = (newItem != null) && newItem.isVideo();
		boolean splitSupported = (eng != null) && eng.isSplitModeSupported();
		boolean ownsSurface = (cb.getVideoView() == getVideoView());
		boolean canClaimFreeSurface = (cb.getVideoView() == null) && isPlaybackActive(cb);
		boolean videoModeRequired = (eng != null) && eng.isVideoModeRequired();

		Mode target;
		if (!isVideo || !splitSupported || (!ownsSurface && !canClaimFreeSurface)) {
			target = Mode.FRAME;
		} else {
			target = videoModeRequired ? Mode.VIDEO : Mode.FRAME;
		}

		Log.i(sessionTag(a) + "[DECISION][" + MODULE_VER + "] BodyLayout.onPlayableChanged | isVideo=" + isVideo
				+ ", splitSupported=" + splitSupported
				+ ", ownsSurface=" + ownsSurface
				+ ", videoModeRequired=" + videoModeRequired
				+ " -> mode=" + target);
		setMode(target);

		if ((eng != null) && (newItem != null) && !newItem.isVideo() && (getMode() == Mode.FRAME)) {
			eng.selectSubtitleStream();
		}
	}

	@Override
	public void onSubtitleStreamChanged(MediaSessionCallback cb, @Nullable SubtitleStreamInfo info) {
		if (getMode() != Mode.FRAME) return;
		var i = cb.getCurrentItem();
		if ((i == null) || i.isVideo()) return;
		var a = getActivity();
		var f = a.getActiveFragment();
		if (info == null) {
			if (f instanceof SubtitlesFragment) a.goToCurrent();
		} else if (f instanceof SubtitlesFragment) {
			((SubtitlesFragment) f).restart();
		} else {
			a.showFragment(subtitles_fragment);
		}
	}

	@Override
	public void onPlaybackError(String message) {
		onPlaybackStopped();
		Toast.makeText(getContext().getApplicationContext(), message, Toast.LENGTH_LONG).show();
	}

	@Override
	public void onPlaybackStopped() {
		clearAudioEffectsRestoreState();
		pendingPlaySeq++;
		clearStartingPlayback();
		var a = getActivity();
		if (a.getActiveFragment() instanceof SubtitlesFragment) a.goToCurrent();
	}

	@Override
	public void onRefresh() {
		ActivityFragment f = getActivity().getActiveFragment();
		if (f != null) f.onRefresh(getSwipeRefresh()::setRefreshing);
	}

	@Override
	public boolean canChildScrollUp(@NonNull SwipeRefreshLayout parent, @Nullable View child) {
		MainActivityDelegate a = getActivity();
		if (a.isMenuActive()) return true;
		ActivityFragment f = a.getActiveFragment();
		return (f != null) && f.canScrollUp();
	}

	public enum Mode {
		FRAME, VIDEO, BOTH
	}
}