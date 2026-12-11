package my.app.permata.addon.web.yt;

import static my.app.permata.BuildConfig.AUTO;

import android.content.Context;

import androidx.annotation.IdRes;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.List;

import my.app.permata.PermataApplication;
import my.app.permata.addon.AddonInfo;
import my.app.permata.addon.PermataAddon;
import my.app.permata.addon.web.R;
import my.app.permata.addon.web.WebBrowserAddon;
import my.app.permata.ui.activity.MainActivityPrefs;
import my.app.utils.function.BooleanSupplier;
import my.app.utils.function.IntSupplier;
import my.app.utils.function.Supplier;
import my.app.utils.misc.ChangeableCondition;
import my.app.utils.pref.PreferenceSet;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.ui.fragment.ActivityFragment;

/**
 * @author sklchan77
 */
@Keep
@SuppressWarnings("unused")
public class YoutubeAddon extends WebBrowserAddon implements PreferenceStore.Listener {
	@NonNull
	private static final AddonInfo info = PermataAddon.findAddonInfo(YoutubeAddon.class.getName());
	public static final int YT_DARK_MODE_DISABLED = 0;
	public static final int YT_DARK_MODE_ENABLED = 1;
	public static final int YT_DARK_MODE_AUTO = 2;

	public static final int YT_RES_AUTO = 0;
	public static final int YT_RES_HIGHEST = 1;
	public static final int YT_RES_4320P = 2;
	public static final int YT_RES_2160P = 3;
	public static final int YT_RES_1440P = 4;
	public static final int YT_RES_1080P = 5;
	public static final int YT_RES_720P = 6;
	public static final int YT_RES_480P = 7;

	public static final int YT_RATIO_AUTO = 0;
	public static final int YT_RATIO_16_9 = 1;
	public static final int YT_RATIO_4_3 = 2;
	public static final int YT_RATIO_1_1 = 3;

	public static final int YT_LAYOUT_BEST_FIT = 0;
	public static final int YT_LAYOUT_FULL_FILLED = 1;
	public static final int YT_LAYOUT_ZOOM_STRETCHED = 2;

	private static final Pref<IntSupplier> YT_DARK_MODE = Pref.i("YT_DARK_MODE", YT_DARK_MODE_AUTO);
	private static final Pref<BooleanSupplier> YT_DESKTOP_VERSION = Pref.b("YT_DESKTOP_VERSION", false);
	private static final Pref<Supplier<String[]>> YT_BOOKMARKS = Pref.sa("YT_BOOKMARKS");
	private static final Pref<Supplier<String>> VIDEO_SCALE = Pref.s("VIDEO_SCALE", VideoScale.CONTAIN::prefName);
	private static final Pref<BooleanSupplier> YT_OPEN_ON_START = Pref.b("YT_OPEN_ON_START", false);
	private static final Pref<BooleanSupplier> YT_AUTO_HIGHEST_QUALITY =
			Pref.b("YT_AUTO_HIGHEST_QUALITY", false);
	private static final Pref<IntSupplier> YT_PREF_RESOLUTION = Pref.i("YT_PREF_RESOLUTION", YT_RES_AUTO);
	private static final Pref<IntSupplier> YT_PREF_RATIO = Pref.i("YT_PREF_RATIO", YT_RATIO_AUTO);
	private static final Pref<IntSupplier> YT_PREF_LAYOUT = Pref.i("YT_PREF_LAYOUT", YT_LAYOUT_BEST_FIT);
	private static final Pref<BooleanSupplier> YT_SKIP_ADD = AUTO ? Pref.b("YT_SKIP_ADD", true) : null;
	private static final Pref<BooleanSupplier> YT_RESUME_LAST = Pref.b("YT_RESUME_LAST", true);
	private static final Pref<Supplier<String>> YT_LAST_VIDEO_URL = Pref.s("YT_LAST_VIDEO_URL", (String) null);
	private static final Pref<IntSupplier> YT_LAST_VIDEO_POS = Pref.i("YT_LAST_VIDEO_POS", 0);
	private static final Pref<IntSupplier> YT_REOPEN_VIDEO_MIN =
			AUTO ? Pref.i("YT_REOPEN_VIDEO_MIN", 10) : null;
	private static final Pref<BooleanSupplier> YT_PLAYER_CONTROLS =
			Pref.b("YT_PLAYER_CONTROLS", false);
	private static final Pref<BooleanSupplier> YT_PAUSE_ON_LEAVE = Pref.b("YT_PAUSE_ON_LEAVE", !AUTO);
	private boolean ignorePrefChange;

	@IdRes
	@Override
	public int getAddonId() {
		return my.app.permata.R.id.youtube_fragment;
	}

	@NonNull
	public AddonInfo getInfo() {
		return info;
	}

	@NonNull
	@Override
	public ActivityFragment createFragment() {
		return new YoutubeFragment();
	}

	@Override
	public Pref<IntSupplier> getForceDarkPref() {
		return YT_DARK_MODE;
	}

	@Override
	public Pref<BooleanSupplier> getDesktopVersionPref() {
		return YT_DESKTOP_VERSION;
	}

	@Override
	public Pref<Supplier<String[]>> getBookmarksPref() {
		return YT_BOOKMARKS;
	}

	boolean skipAd() {
		return AUTO && (YT_SKIP_ADD != null) && getPreferenceStore().getBooleanPref(YT_SKIP_ADD);
	}

	boolean skipAdChanged(List<Pref<?>> prefs) {
		return AUTO && (YT_SKIP_ADD != null) && prefs.contains(YT_SKIP_ADD);
	}

	@Override
	public void contributeSettings(Context ctx, PreferenceStore store, PreferenceSet set,
																 ChangeableCondition visibility) {
		super.contributeSettings(ctx, store, set, visibility);
		getPreferenceStore().addBroadcastListener(this);
		MainActivityPrefs.get().addBroadcastListener(this);
		PermataApplication.get().getPreferenceStore().addBroadcastListener(this);

		set.addBooleanPref(o -> {
			o.store = getPreferenceStore();
			o.pref = YT_OPEN_ON_START;
			o.title = R.string.open_on_start;
			o.visibility = visibility;
		});
		set.addBooleanPref(o -> {
			o.store = getPreferenceStore();
			o.pref = YT_RESUME_LAST;
			o.title = R.string.resume_last_video;
			o.subtitle = R.string.resume_last_video_sub;
			o.visibility = visibility;
		});
		migrateDisplayAndQualityPrefs();

		set.addListPref(o -> {
			o.store = getPreferenceStore();
			o.pref = YT_PREF_RESOLUTION;
			o.title = R.string.youtube_pref_resolution;
			o.subtitle = R.string.youtube_pref_resolution_sub;
			o.visibility = visibility;
			o.formatSubtitle = true;
			o.values = new int[]{
					R.string.youtube_res_auto,
					R.string.youtube_res_highest,
					R.string.youtube_res_4320p,
					R.string.youtube_res_2160p,
					R.string.youtube_res_1440p,
					R.string.youtube_res_1080p,
					R.string.youtube_res_720p,
					R.string.youtube_res_480p
			};
		});
		set.addListPref(o -> {
			o.store = getPreferenceStore();
			o.pref = YT_PREF_RATIO;
			o.title = R.string.youtube_pref_ratio;
			o.subtitle = R.string.youtube_pref_ratio_sub;
			o.visibility = visibility;
			o.formatSubtitle = true;
			o.values = new int[]{
					R.string.youtube_ratio_auto,
					R.string.youtube_ratio_16_9,
					R.string.youtube_ratio_4_3,
					R.string.youtube_ratio_1_1
			};
		});
		set.addListPref(o -> {
			o.store = getPreferenceStore();
			o.pref = YT_PREF_LAYOUT;
			o.title = R.string.youtube_pref_layout;
			o.subtitle = R.string.youtube_pref_layout_sub;
			o.visibility = visibility;
			o.formatSubtitle = true;
			o.values = new int[]{
					R.string.youtube_layout_best_fit,
					R.string.youtube_layout_full_filled,
					R.string.youtube_layout_zoom_stretched
			};
		});
		set.addBooleanPref(o -> {
			o.store = getPreferenceStore();
			o.pref = YT_PLAYER_CONTROLS;
			o.title = R.string.youtube_player_controls;
			o.subtitle = R.string.youtube_player_controls_sub;
			o.visibility = visibility;
		});
		set.addBooleanPref(o -> {
			o.store = getPreferenceStore();
			o.pref = YT_PAUSE_ON_LEAVE;
			o.title = R.string.youtube_pause_on_leave;
			o.subtitle = R.string.youtube_pause_on_leave_sub;
			o.visibility = visibility;
		});

		if (AUTO) {
			set.addIntPref(o -> {
				o.store = getPreferenceStore();
				o.pref = YT_REOPEN_VIDEO_MIN;
				o.seekMax = 60;
				o.title = R.string.reopen_video_min;
				o.subtitle = R.string.reopen_video_min_sub;
				o.visibility = visibility;
			});
			set.addBooleanPref(o -> {
				o.store = getPreferenceStore();
				o.pref = YT_SKIP_ADD;
				o.title = R.string.try_to_skip_ad;
				o.visibility = visibility;
			});
		}

		YoutubeSponsorBlock.contributeSettings(getPreferenceStore(), set, visibility);
	}

	@Override
	public void onPreferenceChanged(PreferenceStore store, List<Pref<?>> prefs) {
		if (ignorePrefChange) return;
		ignorePrefChange = true;

		if (prefs.contains(getInfo().enabledPref)) {
			if (!store.getBooleanPref(getInfo().enabledPref)) {
				MainActivityPrefs ap = MainActivityPrefs.get();
				getPreferenceStore().applyBooleanPref(YT_OPEN_ON_START, false);
				if (getInfo().className.equals(ap.getShowAddonOnStartPref()))
					ap.setShowAddonOnStartPref(null);
			}
		} else if (prefs.contains(YT_OPEN_ON_START)) {
			MainActivityPrefs ap = MainActivityPrefs.get();
			if (store.getBooleanPref(YT_OPEN_ON_START)) {
				ap.setShowAddonOnStartPref(getInfo().className);
			} else if (getInfo().className.equals(ap.getShowAddonOnStartPref())) {
				ap.setShowAddonOnStartPref(null);
			}
		} else if (prefs.contains(MainActivityPrefs.SHOW_ADDON_ON_START)) {
			getPreferenceStore().applyBooleanPref(YT_OPEN_ON_START,
					getInfo().className.equals(MainActivityPrefs.get().getShowAddonOnStartPref()));
		} else if (prefs.contains(YT_PREF_RESOLUTION)) {
			getPreferenceStore().applyBooleanPref(YT_AUTO_HIGHEST_QUALITY,
					getPreferredResolutionPref() == YT_RES_HIGHEST);
		} else if (prefs.contains(YT_PREF_LAYOUT)) {
			getPreferenceStore().applyStringPref(VIDEO_SCALE, layoutToScale(getPreferredLayoutPref()).prefName());
		} else if (prefs.contains(VIDEO_SCALE)) {
			getPreferenceStore().applyIntPref(YT_PREF_LAYOUT, scaleToLayout(getScale()));
		}

		ignorePrefChange = false;
	}

	private void migrateDisplayAndQualityPrefs() {
		PreferenceStore ps = getPreferenceStore();
		boolean prevIgnore = ignorePrefChange;
		ignorePrefChange = true;
		try {
			if (!ps.hasPref(YT_PREF_RESOLUTION) && ps.getBooleanPref(YT_AUTO_HIGHEST_QUALITY)) {
				ps.applyIntPref(YT_PREF_RESOLUTION, YT_RES_HIGHEST);
			}
			if (!ps.hasPref(YT_PREF_LAYOUT) && ps.hasPref(VIDEO_SCALE)) {
				ps.applyIntPref(YT_PREF_LAYOUT, scaleToLayout(getScale()));
			}
		} finally {
			ignorePrefChange = prevIgnore;
		}
	}

	private static VideoScale layoutToScale(int layout) {
		switch (layout) {
			case YT_LAYOUT_FULL_FILLED:
				return VideoScale.COVER;
			case YT_LAYOUT_ZOOM_STRETCHED:
				return VideoScale.FILL;
			default:
				return VideoScale.CONTAIN;
		}
	}

	private static int scaleToLayout(VideoScale scale) {
		if (scale == VideoScale.COVER) return YT_LAYOUT_FULL_FILLED;
		if (scale == VideoScale.FILL) return YT_LAYOUT_ZOOM_STRETCHED;
		return YT_LAYOUT_BEST_FIT;
	}

	@Override
	public void uninstall() {
		getPreferenceStore().removeBroadcastListener(this);
		MainActivityPrefs.get().removeBroadcastListener(this);
		PermataApplication.get().getPreferenceStore().removeBroadcastListener(this);
	}

	VideoScale getScale() {
		switch (getPreferenceStore().getStringPref(VIDEO_SCALE)) {
			case "fill":
				return VideoScale.FILL;
			case "contain":
				return VideoScale.CONTAIN;
			case "cover":
				return VideoScale.COVER;
			default:
				return VideoScale.NONE;
		}
	}

	void setScale(VideoScale scale) {
		try (PreferenceStore.Edit e = getPreferenceStore().editPreferenceStore()) {
			e.setStringPref(VIDEO_SCALE, scale.prefName());
			e.setIntPref(YT_PREF_LAYOUT, scaleToLayout(scale));
		}
	}

	boolean pauseOnLeave() {
		return getPreferenceStore().getBooleanPref(YT_PAUSE_ON_LEAVE);
	}

	int getPreferredResolutionPref() {
		PreferenceStore ps = getPreferenceStore();
		if (!ps.hasPref(YT_PREF_RESOLUTION) && ps.getBooleanPref(YT_AUTO_HIGHEST_QUALITY)) {
			return YT_RES_HIGHEST;
		}
		return ps.getIntPref(YT_PREF_RESOLUTION);
	}

	@Nullable
	String getPreferredQualityId() {
		switch (getPreferredResolutionPref()) {
			case YT_RES_HIGHEST:
				return "highest";
			case YT_RES_4320P:
				return "highres";
			case YT_RES_2160P:
				return "hd2160";
			case YT_RES_1440P:
				return "hd1440";
			case YT_RES_1080P:
				return "hd1080";
			case YT_RES_720P:
				return "hd720";
			case YT_RES_480P:
				return "large";
			default:
				return null;
		}
	}

	boolean hasPreferredQuality() {
		return getPreferredQualityId() != null;
	}

	boolean autoHighestQuality() {
		return getPreferredResolutionPref() == YT_RES_HIGHEST;
	}

	int getPreferredRatioPref() {
		return getPreferenceStore().getIntPref(YT_PREF_RATIO);
	}

	@NonNull
	String getPreferredRatioCode() {
		switch (getPreferredRatioPref()) {
			case YT_RATIO_16_9:
				return "16:9";
			case YT_RATIO_4_3:
				return "4:3";
			case YT_RATIO_1_1:
				return "1:1";
			default:
				return "auto";
		}
	}

	int getPreferredLayoutPref() {
		PreferenceStore ps = getPreferenceStore();
		if (!ps.hasPref(YT_PREF_LAYOUT) && ps.hasPref(VIDEO_SCALE)) {
			return scaleToLayout(getScale());
		}
		return ps.getIntPref(YT_PREF_LAYOUT);
	}

	boolean youtubePlayerControls() {
		return getPreferenceStore().getBooleanPref(YT_PLAYER_CONTROLS);
	}

	// Minutes within which a new car screen reopens the last video, 0 for never
	int reopenVideoMinutes() {
		return AUTO ? getPreferenceStore().getIntPref(YT_REOPEN_VIDEO_MIN) : 0;
	}

	boolean preferredQualityChanged(List<Pref<?>> prefs) {
		return prefs.contains(YT_PREF_RESOLUTION) || prefs.contains(YT_AUTO_HIGHEST_QUALITY);
	}

	boolean displayPrefsChanged(List<Pref<?>> prefs) {
		return prefs.contains(YT_PREF_RATIO) || prefs.contains(YT_PREF_LAYOUT) || prefs.contains(VIDEO_SCALE);
	}

	/**
	 * The last watched video at its saved position, or null if resuming is disabled or there is nothing
	 * to resume. Unlike the activity state, this survives the process being killed when Android Auto
	 * disconnects.
	 */
	@Nullable
	YoutubeWebView.Video getLastVideo() {
		PreferenceStore ps = getPreferenceStore();
		if (!ps.getBooleanPref(YT_RESUME_LAST)) return null;
		String url = ps.getStringPref(YT_LAST_VIDEO_URL);
		if (!YoutubeUrls.isVideoUrl(url)) return null;
		return new YoutubeWebView.Video(url, ps.getIntPref(YT_LAST_VIDEO_POS) * 1000L, true);
	}

	void saveLastVideo(@Nullable String url, int posSec) {
		if (!getPreferenceStore().getBooleanPref(YT_RESUME_LAST) || !YoutubeUrls.isVideoUrl(url)) return;
		try (PreferenceStore.Edit e = getPreferenceStore().editPreferenceStore()) {
			e.setStringPref(YT_LAST_VIDEO_URL, url);
			e.setIntPref(YT_LAST_VIDEO_POS, posSec);
		}
	}

	// Only the saved video: another may have ended, e.g. a muted preview
	void clearLastVideo(@Nullable String endedUrl) {
		String id = YoutubeUrls.videoId(endedUrl);
		if (id.isEmpty() || !id.equals(YoutubeUrls.videoId(getPreferenceStore().getStringPref(YT_LAST_VIDEO_URL)))) return;
		try (PreferenceStore.Edit e = getPreferenceStore().editPreferenceStore()) {
			e.removePref(YT_LAST_VIDEO_URL);
			e.removePref(YT_LAST_VIDEO_POS);
		}
	}

	enum VideoScale {
		FILL, CONTAIN, COVER, NONE;

		String prefName() {
			return name().toLowerCase();
		}
	}
}
