package my.app.permata.ui.fragment;

import static android.os.Build.VERSION.SDK_INT;
import static android.os.Build.VERSION_CODES.N;
import static java.nio.charset.StandardCharsets.UTF_8;
import static my.app.permata.media.pref.MediaPrefs.MEDIA_ENG_EXO;
import static my.app.permata.media.pref.MediaPrefs.MEDIA_ENG_MP;
import static my.app.permata.media.pref.MediaPrefs.MEDIA_ENG_VLC;
import static my.app.permata.media.pref.MediaPrefs.MEDIA_SCANNER_DEFAULT;
import static my.app.permata.media.pref.MediaPrefs.MEDIA_SCANNER_SYSTEM;
import static my.app.permata.media.pref.MediaPrefs.MEDIA_SCANNER_VLC;
import static my.app.permata.media.pref.MediaPrefs.SUB_LANG;
import static my.app.permata.media.pref.MediaPrefs.SUB_SIZE;
import static my.app.permata.ui.activity.MainActivityPrefs.VOICE_CONTROL_LANG;
import static my.app.permata.ui.activity.MainActivityPrefs.VOICE_CONTROL_SUBST;
import static my.app.permata.ui.activity.MainActivityPrefs.VOICE_CONTROl_ENABLED;
import static my.app.permata.ui.activity.MainActivityPrefs.VOICE_CONTROl_FB;
import static my.app.utils.async.Completed.completedVoid;
import static my.app.utils.ui.UiUtils.ID_NULL;
import static my.app.utils.ui.UiUtils.showAlert;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import my.app.permata.BuildConfig;
import my.app.permata.PermataApplication;
import my.app.permata.R;
import my.app.permata.action.Action;
import my.app.permata.action.Key;
import my.app.permata.addon.AddonInfo;
import my.app.permata.addon.AddonManager;
import my.app.permata.addon.PermataAddon;
import my.app.permata.addon.SubGenAddon;
import my.app.permata.media.lib.MediaLib;
import my.app.permata.media.lib.StreamHealthChecker;
import my.app.permata.media.pref.BrowsableItemPrefs;
import my.app.permata.media.pref.MediaLibPrefs;
import my.app.permata.media.pref.MediaPrefs;
import my.app.permata.media.pref.PlaybackControlPrefs;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.activity.MainActivityListener;
import my.app.permata.ui.activity.MainActivityPrefs;
import my.app.permata.ui.theme.CuratedThemeCatalog;
import my.app.permata.ui.theme.CustomThemeManager;
import my.app.permata.util.Utils;
import my.app.utils.app.App;
import my.app.utils.async.FutureSupplier;
import my.app.utils.collection.CollectionUtils;
import my.app.utils.function.BooleanSupplier;
import my.app.utils.function.Consumer;
import my.app.utils.function.DoubleSupplier;
import my.app.utils.function.IntSupplier;
import my.app.utils.log.Log;
import my.app.utils.misc.ChangeableCondition;
import my.app.utils.pref.PrefCondition;
import my.app.utils.pref.PrefUtils;
import my.app.utils.pref.PreferenceSet;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.pref.PreferenceStore.Pref;
import my.app.utils.pref.PreferenceView;
import my.app.utils.pref.PreferenceViewAdapter;
import my.app.utils.ui.UiUtils;
import my.app.utils.ui.fragment.FilePickerFragment;
import my.app.utils.vfs.local.LocalFileSystem;

/**
 * @author sklchan77
 */
public class SettingsFragment extends MainActivityFragment
		implements MainActivityListener, PreferenceStore.Listener {

	private static final int[] SUMMARY_SLOTS = new int[]{
			CustomThemeManager.SLOT_WINDOW_BG,
			CustomThemeManager.SLOT_BARS_BG,
			CustomThemeManager.SLOT_CONTROL_BG,
			CustomThemeManager.SLOT_MENU_BG,
			CustomThemeManager.SLOT_ACCENT
	};

	private static final int[] ZONE_WINDOW_SLOTS = new int[]{
			CustomThemeManager.SLOT_WINDOW_BG,
			CustomThemeManager.SLOT_LIST_TEXT,
			CustomThemeManager.SLOT_LIST_SUBTITLE,
			CustomThemeManager.SLOT_LIST_ICONS
	};
	private static final int[] ZONE_WINDOW_TITLES = new int[]{
			R.string.custom_theme_slot_window_bg,
			R.string.custom_theme_slot_list_text,
			R.string.custom_theme_slot_list_subtitle,
			R.string.custom_theme_slot_list_icons
	};

	private static final int[] ZONE_BARS_SLOTS = new int[]{
			CustomThemeManager.SLOT_BARS_BG,
			CustomThemeManager.SLOT_BARS_TEXT,
			CustomThemeManager.SLOT_BARS_ICONS
	};
	private static final int[] ZONE_BARS_TITLES = new int[]{
			R.string.custom_theme_slot_bars_bg,
			R.string.custom_theme_slot_bars_text,
			R.string.custom_theme_slot_bars_icons
	};

	private static final int[] ZONE_CONTROL_SLOTS = new int[]{
			CustomThemeManager.SLOT_CONTROL_BG,
			CustomThemeManager.SLOT_CONTROL_TEXT,
			CustomThemeManager.SLOT_CONTROL_ICONS
	};
	private static final int[] ZONE_CONTROL_TITLES = new int[]{
			R.string.custom_theme_slot_control_bg,
			R.string.custom_theme_slot_control_text,
			R.string.custom_theme_slot_control_icons
	};

	private static final int[] ZONE_MENU_SLOTS = new int[]{
			CustomThemeManager.SLOT_MENU_BG,
			CustomThemeManager.SLOT_MENU_TEXT,
			CustomThemeManager.SLOT_MENU_ICONS
	};
	private static final int[] ZONE_MENU_TITLES = new int[]{
			R.string.custom_theme_slot_menu_bg,
			R.string.custom_theme_slot_menu_text,
			R.string.custom_theme_slot_menu_icons
	};

	private final Map<PreferenceSet, Runnable> onEnterRefresh = new IdentityHashMap<>();
	private PreferenceViewAdapter adapter;
	private RecyclerView listView;
	private CustomThemeManager.SwatchItemDecoration swatchDecoration;
	private boolean reseedingDefaultM3u;

	@Override
	public int getFragmentId() {
		return R.id.settings_fragment;
	}

	@Override
	public CharSequence getTitle() {
		if (adapter != null) {
			var set = adapter.getPreferenceSet();
			if (set.getParent() != null) {
				var o = set.get();
				return (o.ctitle != null) ? o.ctitle : getResources().getString(o.title);
			}
		}
		return getResources().getString(R.string.settings);
	}

	@Nullable
	@Override
	public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
													 @Nullable Bundle savedInstanceState) {
		return inflater.inflate(my.app.utils.R.layout.pref_list_view, container, false);
	}

	@Override
	public void onSaveInstanceState(@NonNull Bundle outState) {
		if (adapter != null) outState.putInt("id", adapter.getPreferenceSet().getId());
	}

	@Override
	public void onViewCreated(@NonNull View view, @Nullable Bundle state) {
		super.onViewCreated(view, state);
		MainActivityDelegate.getActivityDelegate(requireContext()).onSuccess(a -> {
			swatchDecoration = new CustomThemeManager.SwatchItemDecoration(requireContext());
			adapter = createAdapter(a);
			a.addBroadcastListener(this);
			a.getPrefs().addBroadcastListener(this);

			listView = view.findViewById(my.app.utils.R.id.prefs_list_view);
			listView.setHasFixedSize(true);
			listView.setLayoutManager(new LinearLayoutManager(getContext()));
			listView.addItemDecoration(swatchDecoration);
			listView.setAdapter(adapter);
			swatchDecoration.setActiveSet(adapter.getPreferenceSet());

			if (state != null) {
				PreferenceSet p = adapter.getPreferenceSet().find(state.getInt("id", ID_NULL));
				if (p != null) adapter.setPreferenceSet(p);
			}
		});
	}

	@Override
	public void onDestroyView() {
		MainActivityDelegate.getActivityDelegate(requireContext()).onSuccess(this::cleanUp);
		super.onDestroyView();
	}

	private void cleanUp(MainActivityDelegate a) {
		a.removeBroadcastListener(this);
		a.getPrefs().removeBroadcastListener(this);
		PermataApplication.get().getAddonManager()
				.removeBroadcastListeners(l -> l instanceof AddonPrefsBuilder);
		if (listView != null && swatchDecoration != null) {
			listView.removeItemDecoration(swatchDecoration);
		}
		if (adapter != null) adapter.onDestroy();
		onEnterRefresh.clear();
		adapter = null;
		listView = null;
		swatchDecoration = null;
	}

	@Override
	public void onActivityEvent(MainActivityDelegate a, long e) {
		if (e == ACTIVITY_DESTROY) cleanUp(a);
	}

	@Override
	public void onPreferenceChanged(PreferenceStore store, List<Pref<?>> prefs) {
		MainActivityDelegate.getActivityDelegate(requireContext()).onSuccess(a -> {
			if (adapter == null) return;
			if (MainActivityPrefs.hasTextIconSizePref(a, prefs)) adapter.setSize(a.getTextIconSize());
			if (MainActivityPrefs.hasThemePref(a, prefs) && listView != null) {
				listView.invalidateItemDecorations();
			}
			if (prefs.contains(MainActivityPrefs.RESEED_DEFAULT_M3U)
					&& store.getBooleanPref(MainActivityPrefs.RESEED_DEFAULT_M3U)) {
				reseedDefaultM3u(a);
			}
			if (prefs.contains(MainActivityPrefs.STREAM_HEALTH_AUTO_CHECK)
					&& !store.getBooleanPref(MainActivityPrefs.STREAM_HEALTH_AUTO_CHECK)) {
				StreamHealthChecker.getInstance().cancelAll();
			}
		});
	}

	@Override
	public boolean isRootPage() {
		return (adapter == null) || (adapter.getPreferenceSet().getParent() == null);
	}

	@Override
	public boolean onBackPressed() {
		if (adapter == null) return false;
		PreferenceSet p = adapter.getPreferenceSet().getParent();
		if (p == null) return false;
		adapter.setPreferenceSet(p);
		return true;
	}

	public static void addDelayPrefs(PreferenceSet set, PreferenceStore store,
																	 Pref<IntSupplier> pref,
																	 @StringRes int title, ChangeableCondition visibility) {
		set.addIntPref(o -> {
			o.store = store;
			o.pref = pref;
			o.title = title;
			o.seekMin = -5000;
			o.seekMax = 5000;
			o.seekScale = 50;
			o.ems = 3;
			o.visibility = visibility;
		});
	}

	public static void addSubSizePrefs(PreferenceSet set, PreferenceStore store,
																		 ChangeableCondition visibility) {
		if (store instanceof MediaLib.PlayableItem p && !p.isVideo()) return;
		set.addFloatPref(o -> {
			o.store = store;
			o.pref = SUB_SIZE;
			o.title = R.string.subtitles_size;
			o.scale = 0.05f;
			o.seekMin = 10;
			o.seekMax = 40;
			o.visibility = visibility;
		});
	}

	public static void addAudioPrefs(PreferenceSet set, PreferenceStore store, boolean isCar) {
		addDelayPrefs(set, store, MediaLibPrefs.AUDIO_DELAY, R.string.audio_delay, null);

		if (BuildConfig.AUTO) {
			addDelayPrefs(set, store, MediaLibPrefs.AUDIO_DELAY_AA, R.string.audio_delay_aa, null);
		}

		if (!isCar) {
			set.addStringPref(o -> {
				Locale locale = Locale.getDefault();
				o.store = store;
				o.pref = MediaLibPrefs.AUDIO_LANG;
				o.title = R.string.preferred_audio_lang;
				o.stringHint = locale.getLanguage() + ' ' + locale.getISO3Language();
			});
			set.addStringPref(o -> {
				o.store = store;
				o.pref = MediaLibPrefs.AUDIO_KEY;
				o.title = R.string.preferred_audio_key;
				o.stringHint = "studio1 studio2 default";
			});
		}
	}

	public static void addSubtitlePrefs(Context ctx, PreferenceSet set, PreferenceStore store,
																			boolean isCar) {
		set.addBooleanPref(o -> {
			o.store = store;
			o.pref = MediaLibPrefs.SUB_ENABLED;
			o.title = R.string.display_subtitles;
		});

		var enabled = PrefCondition.create(store, MediaLibPrefs.SUB_ENABLED);
		addAutoSubPrefs(ctx, set, store, enabled.copy(), true);
		addDelayPrefs(set, store, MediaLibPrefs.SUB_DELAY, R.string.subtitle_delay, enabled.copy());
		addSubSizePrefs(set, store, enabled.copy());

		if (!isCar) {
			set.addStringPref(o -> {
				o.store = store;
				o.pref = MediaLibPrefs.SUB_LANG;
				o.title = R.string.preferred_sub_lang;
				o.stringHint = SUB_LANG.getDefaultValue().get();
				o.visibility = enabled.copy();
			});
			set.addStringPref(o -> {
				o.store = store;
				o.pref = MediaLibPrefs.SUB_KEY;
				o.title = R.string.preferred_sub_key;
				o.stringHint = "full, forced";
				o.visibility = enabled.copy();
			});
		}
	}

	public static void addAutoSubPrefs(Context ctx, PreferenceSet set, PreferenceStore ps,
																		 ChangeableCondition cond, boolean isGlobalSettings) {
		var subGen = PermataApplication.get().getAddonManager().getAddon(SubGenAddon.class);
		if (subGen == null) return;

		var subGenSet = set.subSet(o -> {
			o.title = R.string.subtitles_auto;
			o.visibility = cond;
			if (!isGlobalSettings) o.icon = R.drawable.subgen;
		});
		subGenSet.addBooleanPref(o -> {
			o.store = ps;
			o.title = R.string.enable;
			o.pref = SubGenAddon.ENABLED;
		});
		subGen.contributeSettings(ctx, ps, subGenSet, PrefCondition.create(ps, SubGenAddon.ENABLED),
				false);
	}

	private PreferenceViewAdapter createAdapter(MainActivityDelegate a) {
		MediaLibPrefs mediaPrefs = a.getMediaServiceBinder().getLib().getPrefs();
		int[] timeUnits =
				new int[]{R.string.time_unit_second, R.string.time_unit_minute,
						R.string.time_unit_percent};
		boolean isCar = a.isCarActivityNotMirror();
		PreferenceSet set = new PreferenceSet();
		PreferenceSet sub1;
		PreferenceSet sub2;

		sub1 = set.subSet(o -> o.title = R.string.interface_prefs);

		if (BuildConfig.AUTO && a.isCarActivityNotMirror()) {
			addAAInterface(a, sub1);
		} else {
			int phoneInterfaceStartIdx = 0;
			if (BuildConfig.AUTO) {
				addAAInterface(a, sub1.subSet(o -> o.title = R.string.interface_prefs_aa));
				phoneInterfaceStartIdx = 1;
			}
			addInterface(a, sub1, false, phoneInterfaceStartIdx, MainActivityPrefs.THEME_MAIN,
					MainActivityPrefs.HIDE_BARS, MainActivityPrefs.FULLSCREEN,
					MainActivityPrefs.SHOW_PG_UP_DOWN, null, MainActivityPrefs.NAV_BAR_POS,
					MainActivityPrefs.NAV_BAR_SIZE, MainActivityPrefs.TOOL_BAR_SIZE,
					MainActivityPrefs.CONTROL_PANEL_SIZE, MainActivityPrefs.TEXT_ICON_SIZE);
		}

		sub1.addBooleanPref(o -> {
			o.store = mediaPrefs;
			o.pref = BrowsableItemPrefs.SHOW_TRACK_ICONS;
			o.title = R.string.show_track_icons;
		});
		sub1.addListPref(o -> {
			o.store = a.getPrefs();
			o.pref = MainActivityPrefs.LOCALE;
			o.title = R.string.lang;
			o.subtitle = R.string.string_format;
			o.formatSubtitle = true;
			o.removeDefault = false;
			o.cmp = String::compareTo;
			o.stringValues = CollectionUtils.mapToArray(MainActivityPrefs.Lang.getValues(),
					v -> v.locale.getDisplayName(), String[]::new);
		});

		sub1 = set.subSet(o -> o.title = R.string.key_bindings);
		var actions = Action.getAll();
		var actionNames = new int[actions.size()];
		var actionOrdinals = new int[actions.size()];
		for (var action : actions) {
			actionNames[action.ordinal()] = action.getName();
			actionOrdinals[action.ordinal()] = action.ordinal();
		}

		for (var k : Key.getAll()) {
			sub2 = sub1.subSet(o -> o.ctitle = k.name());
			sub2.addListPref(o -> {
				o.store = Key.getPrefs();
				o.pref = k.getActionPref();
				o.title = R.string.key_on_click;
				o.subtitle = R.string.string_format;
				o.values = actionNames;
				o.valuesMap = actionOrdinals;
				o.formatSubtitle = true;
			});
			sub2.addListPref(o -> {
				o.store = Key.getPrefs();
				o.pref = k.getLongActionPref();
				o.title = R.string.key_on_long_click;
				o.subtitle = R.string.string_format;
				o.values = actionNames;
				o.valuesMap = actionOrdinals;
				o.formatSubtitle = true;
			});
			sub2.addListPref(o -> {
				o.store = Key.getPrefs();
				o.pref = k.getDblActionPref();
				o.title = R.string.key_on_dbl_click;
				o.subtitle = R.string.string_format;
				o.values = actionNames;
				o.valuesMap = actionOrdinals;
				o.formatSubtitle = true;
			});
		}

		sub1 = set.subSet(o -> o.title = R.string.playback_settings);
		sub1.addBooleanPref(o -> {
			o.store = mediaPrefs;
			o.pref = BrowsableItemPrefs.PLAY_NEXT;
			o.title = R.string.play_next_on_completion;
		});

		sub1 = set.subSet(o -> o.title = R.string.playback_control);

		sub2 = sub1.subSet(o -> o.title = R.string.rw_ff_click);
		sub2.addIntPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.RW_FF_TIME;
			o.title = R.string.time;
			o.seekMax = 60;
		});
		sub2.addListPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.RW_FF_TIME_UNIT;
			o.title = R.string.time_unit;
			o.subtitle = R.string.time_unit_sub;
			o.formatSubtitle = true;
			o.values = timeUnits;
		});

		sub2 = sub1.subSet(o -> o.title = R.string.rw_ff_long_click);
		sub2.addIntPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.RW_FF_LONG_TIME;
			o.title = R.string.time;
			o.seekMax = 60;
		});
		sub2.addListPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.RW_FF_LONG_TIME_UNIT;
			o.title = R.string.time_unit;
			o.subtitle = R.string.time_unit_sub;
			o.formatSubtitle = true;
			o.values = timeUnits;
		});

		sub2 = sub1.subSet(o -> o.title = R.string.prev_next_long_click);
		sub2.addIntPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.PREV_NEXT_LONG_TIME;
			o.title = R.string.time;
			o.seekMax = 60;
		});
		sub2.addListPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.PREV_NEXT_LONG_TIME_UNIT;
			o.title = R.string.time_unit;
			o.subtitle = R.string.time_unit_sub;
			o.formatSubtitle = true;
			o.values = timeUnits;
		});

		sub1.addBooleanPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.PLAY_PAUSE_STOP;
			o.title = R.string.play_pause_stop;
		});

		sub2 = sub1.subSet(o -> o.title = R.string.video_control);
		sub2.addIntPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.VIDEO_CONTROL_START_DELAY;
			o.title = R.string.video_control_start_delay;
			o.seekMax = 60;
		});
		sub2.addIntPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.VIDEO_CONTROL_TOUCH_DELAY;
			o.title = R.string.video_control_touch_delay;
			o.seekMax = 60;
		});
		sub2.addIntPref(o -> {
			o.store = a.getPlaybackControlPrefs();
			o.pref = PlaybackControlPrefs.VIDEO_CONTROL_SEEK_DELAY;
			o.title = R.string.video_control_seek_delay;
			o.seekMax = 60;
		});

		if (BuildConfig.AUTO) {
			sub2.addBooleanPref(o -> {
				o.store = a.getPlaybackControlPrefs();
				o.pref = PlaybackControlPrefs.VIDEO_AA_SHOW_STATUS;
				o.title = R.string.video_aa_show_status;
			});
		}

		if (!a.isCarActivityNotMirror()) {
			sub1 = set.subSet(o -> o.title = R.string.voice_control);
			sub1.addBooleanPref(o -> {
				o.title = R.string.enable;
				o.pref = VOICE_CONTROl_ENABLED;
				o.store = a.getPrefs();
			});
			sub1.addBooleanPref(o -> {
				o.title = R.string.voice_control_fb;
				o.subtitle = R.string.voice_control_sub_long;
				o.pref = VOICE_CONTROl_FB;
				o.store = a.getPrefs();
				o.visibility = PrefCondition.create(a.getPrefs(), VOICE_CONTROl_ENABLED);
			});
			sub1.addStringPref(o -> {
				o.title = R.string.voice_control_subst;
				o.subtitle = R.string.voice_control_subst_sub;
				o.hint = R.string.voice_control_subst_hint;
				o.pref = VOICE_CONTROL_SUBST;
				o.store = a.getPrefs();
				o.maxLines = 10;
				o.visibility = PrefCondition.create(a.getPrefs(), VOICE_CONTROl_ENABLED);
			});
			sub1.addTtsLocalePref(o -> {
				o.title = R.string.lang;
				o.subtitle = my.app.permata.R.string.string_format;
				o.pref = VOICE_CONTROL_LANG;
				o.store = a.getPrefs();
				o.formatSubtitle = true;
				o.visibility = PrefCondition.create(a.getPrefs(), VOICE_CONTROl_ENABLED);
			});
		}

		PrefCondition<BooleanSupplier> exoCond =
				PrefCondition.create(mediaPrefs, MediaLibPrefs.EXO_ENABLED);
		PrefCondition<BooleanSupplier> vlcCond =
				PrefCondition.create(mediaPrefs, MediaLibPrefs.VLC_ENABLED);
		Consumer<PreferenceView.ListOpts> initList = o -> {
			if (o.visibility == null) o.visibility = exoCond.or(vlcCond);

			o.values =
					new int[]{R.string.engine_mp_name, R.string.engine_exo_name, R.string.engine_vlc_name};
			o.valuesMap = new int[]{MEDIA_ENG_MP, MEDIA_ENG_EXO, MEDIA_ENG_VLC};
			o.valuesFilter = i -> {
				if (i == 1) return exoCond.get();
				if (i == 2) return vlcCond.get();
				return true;
			};
		};
		sub1 = set.subSet(o -> o.title = R.string.engine_prefs);
		sub1.addBooleanPref(o -> {
			o.store = mediaPrefs;
			o.removeDefault = false;
			o.pref = MediaLibPrefs.EXO_ENABLED;
			o.title = R.string.enable_exoplayer;
		});
		sub1.addBooleanPref(o -> {
			o.store = mediaPrefs;
			o.removeDefault = false;
			o.pref = MediaLibPrefs.VLC_ENABLED;
			o.title = R.string.enable_vlcplayer;
		});
		sub1.addListPref(o -> {
			o.store = mediaPrefs;
			o.removeDefault = false;
			o.pref = MediaLibPrefs.AUDIO_ENGINE;
			o.title = R.string.preferred_audio_engine;
			o.subtitle = R.string.string_format;
			o.formatSubtitle = true;
			o.initList = initList;
		});
		sub1.addListPref(o -> {
			o.store = mediaPrefs;
			o.removeDefault = false;
			o.pref = MediaLibPrefs.VIDEO_ENGINE;
			o.title = R.string.preferred_video_engine;
			o.subtitle = R.string.string_format;
			o.formatSubtitle = true;
			o.initList = initList;
		});
		sub1.addListPref(o -> {
			o.store = mediaPrefs;
			o.removeDefault = false;
			o.pref = MediaLibPrefs.MEDIA_SCANNER;
			o.title = R.string.preferred_media_scanner;
			o.subtitle = R.string.string_format;
			o.formatSubtitle = true;
			o.visibility = vlcCond;
			o.values = new int[]{R.string.preferred_media_scanner_default,
					R.string.preferred_media_scanner_system, R.string.engine_vlc_name};
			o.valuesMap = new int[]{MEDIA_SCANNER_DEFAULT, MEDIA_SCANNER_SYSTEM, MEDIA_SCANNER_VLC};
		});

		sub1 = set.subSet(o -> o.title = R.string.video_settings);
		sub1.addListPref(o -> {
			o.store = mediaPrefs;
			o.pref = MediaLibPrefs.VIDEO_SCALE;
			o.title = R.string.video_scaling;
			o.subtitle = R.string.string_format;
			o.formatSubtitle = true;
			o.values = new int[]{R.string.video_scaling_best, R.string.video_scaling_fill,
					R.string.video_scaling_orig, R.string.video_scaling_4, R.string.video_scaling_16};
		});
		sub1.addListPref(o -> {
			o.store = mediaPrefs;
			o.pref = MediaLibPrefs.HW_ACCEL;
			o.title = R.string.hw_accel;
			o.subtitle = R.string.string_format;
			o.formatSubtitle = true;
			o.values =
					new int[]{R.string.hw_accel_auto, R.string.hw_accel_full, R.string.hw_accel_decoding,
							R.string.hw_accel_disabled};
			o.visibility = vlcCond;
		});
		sub1.addListPref(o -> {
			o.store = a.getPrefs();
			o.pref = MainActivityPrefs.CLOCK_POS;
			o.title = R.string.clock_pos;
			o.subtitle = R.string.string_format;
			o.formatSubtitle = true;
			o.values =
					new int[]{R.string.clock_pos_none, R.string.clock_pos_left, R.string.clock_pos_right,
							R.string.clock_pos_center};
		});
		sub1.addBooleanPref(o -> {
			o.store = a.getPrefs();
			o.pref = MainActivityPrefs.SYS_BARS_ON_VIDEO_TOUCH;
			o.title = R.string.sys_bars_on_video_touch;
		});
		sub1.addBooleanPref(o -> {
			o.store = a.getPrefs();
			o.pref = MainActivityPrefs.LANDSCAPE_VIDEO;
			o.title = R.string.play_video_landscape;
		});
		sub1.addBooleanPref(o -> {
			o.store = a.getPrefs();
			o.pref = MainActivityPrefs.CHANGE_BRIGHTNESS;
			o.title = R.string.change_brightness;
		});
		sub1.addIntPref(o -> {
			o.store = a.getPrefs();
			o.pref = MainActivityPrefs.BRIGHTNESS;
			o.title = R.string.video_brightness;
			o.subtitle = R.string.change_brightness_sub;
			o.seekMin = 0;
			o.seekMax = 255;
			o.visibility = PrefCondition.create(a.getPrefs(), MainActivityPrefs.CHANGE_BRIGHTNESS);
		});

		sub2 = sub1.subSet(o -> {
			o.title = R.string.audio;
			o.visibility = vlcCond;
		});
		addAudioPrefs(sub2, mediaPrefs, isCar);

		sub1.addIntPref(o -> {
			o.store = mediaPrefs;
			o.pref = MediaPrefs.WATCHED_THRESHOLD;
			o.title = R.string.watched_threshold;
			o.subtitle = R.string.watched_threshold_sub;
			o.seekMin = 0;
			o.seekMax = 100;
			o.seekScale = 5;
		});

		sub1 = set.subSet(o -> o.title = R.string.subtitles);
		addSubtitlePrefs(a.getContext(), sub1, mediaPrefs, isCar);

		addAddons(set);

		sub1 = set.subSet(o -> o.title = R.string.other);
		sub1.addBooleanPref(o -> {
			o.store = a.getPrefs();
			o.pref = MainActivityPrefs.STREAM_HEALTH_AUTO_CHECK;
			o.title = R.string.stream_health_auto_check;
			o.subtitle = R.string.stream_health_auto_check_sub;
		});
		sub1.addBooleanPref(o -> {
			o.store = a.getPrefs();
			o.pref = MainActivityPrefs.RESEED_DEFAULT_M3U;
			o.title = R.string.reseed_default_m3u;
			o.subtitle = R.string.reseed_default_m3u_sub;
		});
		if (!a.isCarActivityNotMirror()) {
			sub1.addButton(o -> {
				o.title = R.string.export_prefs;
				o.subtitle = R.string.export_prefs_sub;
				o.onClick = () -> exportPrefs(a);
			});
			sub1.addButton(o -> {
				o.title = R.string.import_prefs;
				o.subtitle = R.string.import_prefs_sub;
				o.onClick = () -> importPrefs(a);
			});
		}
		if (BuildConfig.AUTO) {
			sub1.addBooleanPref(o -> {
				o.store = a.getPrefs();
				o.pref = MainActivityPrefs.CHECK_UPDATES;
				o.title = R.string.check_updates;
			});
			if (!a.isCarActivityNotMirror()) {
				sub1.addButton(o -> {
					o.title = R.string.open_log;
					o.onClick = () -> openLog(a);
				});
			}
		}

		return new PreferenceViewAdapter(set) {
			@Override
			public void setPreferenceSet(PreferenceSet set) {
				PreferenceSet prev = getPreferenceSet();
				if (set != null && set != prev) {
					Runnable refresh = onEnterRefresh.get(set);
					if (refresh != null) refresh.run();
				}
				super.setPreferenceSet(set);
				if (swatchDecoration != null) swatchDecoration.setActiveSet(set);
				if (listView != null) listView.invalidateItemDecorations();
				a.fireBroadcastEvent(FRAGMENT_CONTENT_CHANGED);
			}
		};
	}

	private void addAAInterface(MainActivityDelegate a, PreferenceSet ps) {
		if (BuildConfig.AUTO) {
			addInterface(a, ps, true, 0, MainActivityPrefs.THEME_AA, MainActivityPrefs.HIDE_BARS_AA,
					MainActivityPrefs.FULLSCREEN_AA, MainActivityPrefs.SHOW_PG_UP_DOWN_AA,
					MainActivityPrefs.USE_DPAD_CURSOR, MainActivityPrefs.NAV_BAR_POS_AA,
					MainActivityPrefs.NAV_BAR_SIZE_AA, MainActivityPrefs.TOOL_BAR_SIZE_AA,
					MainActivityPrefs.CONTROL_PANEL_SIZE_AA, MainActivityPrefs.TEXT_ICON_SIZE_AA);
		}
	}

	private void addInterface(MainActivityDelegate a, PreferenceSet ps, boolean isAutoPrefs,
														int startIndex,
														Pref<IntSupplier> theme,
														Pref<BooleanSupplier> hideBars, Pref<BooleanSupplier> fullScreen,
														Pref<BooleanSupplier> pgUpDown, Pref<BooleanSupplier> dpadCursor,
														Pref<IntSupplier> nbPos, Pref<DoubleSupplier> nbSize,
														Pref<DoubleSupplier> tbSize, Pref<DoubleSupplier> cpSize,
														Pref<DoubleSupplier> textIconSize) {
		ps.addListPref(o -> {
			o.store = a.getPrefs();
			o.pref = theme;
			o.title = R.string.theme;
			o.subtitle = R.string.theme_sub;
			o.formatSubtitle = true;
			o.values = new int[]{
					R.string.theme_dark,
					R.string.theme_light,
					R.string.theme_system,
					R.string.theme_black,
					R.string.theme_star_wars,
					R.string.theme_purple,
					R.string.theme_classic,
					R.string.theme_custom,
					R.string.theme_random,
					R.string.theme_solar_term
			};
		});

		addCustomThemeEditorSubmenu(a, ps, startIndex + 1, isAutoPrefs, theme);

		ps.addBooleanPref(o -> {
			o.store = a.getPrefs();
			o.pref = hideBars;
			o.title = R.string.hide_bars;
			o.subtitle = R.string.hide_bars_sub;
		});
		ps.addBooleanPref(o -> {
			o.store = a.getPrefs();
			o.pref = fullScreen;
			o.title = R.string.fullscreen_mode;
		});
		if (isAutoPrefs && MainActivityPrefs.COCKPIT_AUTO_START_AA != null) {
			ps.addBooleanPref(o -> {
				o.store = a.getPrefs();
				o.pref = MainActivityPrefs.COCKPIT_AUTO_START_AA;
				o.title = R.string.cockpit_auto_start_aa;
				o.subtitle = R.string.cockpit_auto_start_aa_sub;
			});
		}
		ps.addBooleanPref(o -> {
			o.store = a.getPrefs();
			o.pref = pgUpDown;
			o.title = R.string.show_pg_up_down;
		});
		if (dpadCursor != null) {
			ps.addBooleanPref(o -> {
				o.store = a.getPrefs();
				o.pref = dpadCursor;
				o.title = R.string.use_dpad_cursor;
			});
		}
		ps.addListPref(o -> {
			o.store = a.getPrefs();
			o.pref = nbPos;
			o.title = R.string.nav_bar_pos;
			o.subtitle = R.string.nav_bar_pos_sub;
			o.formatSubtitle = true;
			o.values = new int[]{R.string.nav_bar_pos_bottom, R.string.nav_bar_pos_left,
					R.string.nav_bar_pos_right};
		});
		ps.addFloatPref(o -> {
			o.store = a.getPrefs();
			o.pref = nbSize;
			o.title = R.string.nav_bar_size;
			o.scale = 0.05f;
			o.seekMin = 10;
			o.seekMax = 40;
		});
		ps.addFloatPref(o -> {
			o.store = a.getPrefs();
			o.pref = tbSize;
			o.title = R.string.tool_bar_size;
			o.scale = 0.05f;
			o.seekMin = 10;
			o.seekMax = 40;
		});
		ps.addFloatPref(o -> {
			o.store = a.getPrefs();
			o.pref = cpSize;
			o.title = R.string.control_panel_size;
			o.scale = 0.05f;
			o.seekMin = 10;
			o.seekMax = 40;
		});
		ps.addFloatPref(o -> {
			o.store = a.getPrefs();
			o.pref = textIconSize;
			o.title = R.string.text_icon_size;
			o.scale = 0.05f;
			o.seekMin = 10;
			o.seekMax = 40;
		});
	}

	private void addCustomThemeEditorSubmenu(MainActivityDelegate a,
											 PreferenceSet parentSet,
											 int parentRowIdx,
											 boolean isAutoPrefs,
											 Pref<IntSupplier> themePref) {
		if (swatchDecoration != null) {
			swatchDecoration.registerRow(parentSet, parentRowIdx, isAutoPrefs, SUMMARY_SLOTS);
		}
		PreferenceSet customSet = parentSet.subSet(o -> {
			o.title = R.string.custom_theme_customize;
			o.subtitle = R.string.custom_theme_customize_sub;
		});

		Runnable rebuild = () -> customSet.configure(s -> buildCustomThemeItems(a, s, isAutoPrefs, themePref));
		onEnterRefresh.put(customSet, rebuild);
	}

	private void buildCustomThemeItems(MainActivityDelegate a,
									   PreferenceSet s,
									   boolean isAutoPrefs,
									   Pref<IntSupplier> themePref) {
		if (swatchDecoration != null) {
			swatchDecoration.clearSet(s);
		}
		CustomThemeManager.Palette current = CustomThemeManager.getActiveCustomPalette(isAutoPrefs);
		int rowIdx = 0;

		// 1. Load Base Built-In, 100 Curated, or Saved Presets (category submenus with 5-color strips)
		if (swatchDecoration != null) {
			swatchDecoration.registerRow(s, rowIdx, isAutoPrefs, SUMMARY_SLOTS);
		}
		PreferenceSet loadSet = s.subSet(o -> {
			o.title = R.string.custom_theme_load_preset;
			o.csubtitle = current.name;
		});
		Runnable rebuildLoad = () -> loadSet.configure(sub -> buildLoadPresetItems(a, sub, isAutoPrefs, themePref));
		onEnterRefresh.put(loadSet, rebuildLoad);
		rowIdx++;

		// 2. Save Current Custom Palette as Named Preset
		s.addButton(o -> {
			o.title = R.string.custom_theme_save_preset;
			o.subtitle = R.string.custom_theme_save_preset_sub;
			o.onClick = () -> promptSaveCustomPreset(a, s, isAutoPrefs, themePref);
		});
		rowIdx++;

		// 3. Delete Saved / Curated Preset (category submenus with 5-color strips)
		List<CustomThemeManager.Palette> savedPresets = CustomThemeManager.getSavedPresets();
		if (!savedPresets.isEmpty()) {
			PreferenceSet deleteSet = s.subSet(o -> {
				o.title = R.string.custom_theme_delete_preset;
				o.subtitle = R.string.custom_theme_delete_preset_sub;
			});
			Runnable rebuildDelete = () -> deleteSet.configure(
					sub -> buildDeletePresetItems(a, sub, s, isAutoPrefs, themePref));
			onEnterRefresh.put(deleteSet, rebuildDelete);
			rowIdx++;
		}

		// 4. Restore 100 Curated Themes (non-destructive to user-saved presets)
		s.addButton(o -> {
			o.title = R.string.custom_theme_restore_curated;
			o.subtitle = R.string.custom_theme_restore_curated_sub;
			o.onClick = () -> {
				CustomThemeManager.restoreCuratedPresets();
				refreshSubmenuInPlace(a, s, sub -> buildCustomThemeItems(a, sub, isAutoPrefs, themePref));
				UiUtils.showInfo(a.getContext(), a.getContext().getString(R.string.custom_theme_curated_restored));
			};
		});
		rowIdx++;

		// 5. Five Logical Theme Zones (each Zone row displays all of its slot color chips)
		addZoneSubmenu(a, s, rowIdx++, isAutoPrefs, themePref,
				R.string.custom_theme_zone_window, R.string.custom_theme_zone_window_sub,
				ZONE_WINDOW_SLOTS, ZONE_WINDOW_TITLES);

		addZoneSubmenu(a, s, rowIdx++, isAutoPrefs, themePref,
				R.string.custom_theme_zone_bars, R.string.custom_theme_zone_bars_sub,
				ZONE_BARS_SLOTS, ZONE_BARS_TITLES);

		addZoneSubmenu(a, s, rowIdx++, isAutoPrefs, themePref,
				R.string.custom_theme_zone_control, R.string.custom_theme_zone_control_sub,
				ZONE_CONTROL_SLOTS, ZONE_CONTROL_TITLES);

		addZoneSubmenu(a, s, rowIdx++, isAutoPrefs, themePref,
				R.string.custom_theme_zone_menus, R.string.custom_theme_zone_menus_sub,
				ZONE_MENU_SLOTS, ZONE_MENU_TITLES);

		// Zone 5: Single Accent Slot directly accessible with color chip + hex
		if (swatchDecoration != null) {
			swatchDecoration.registerRow(s, rowIdx, isAutoPrefs, new int[]{CustomThemeManager.SLOT_ACCENT});
		}
		addColorSlotButton(a, s, isAutoPrefs, themePref, current,
				CustomThemeManager.SLOT_ACCENT, R.string.custom_theme_slot_accent,
				sub -> buildCustomThemeItems(a, sub, isAutoPrefs, themePref));
	}

	private void buildLoadPresetItems(MainActivityDelegate a,
									  PreferenceSet s,
									  boolean isAutoPrefs,
									  Pref<IntSupplier> themePref) {
		if (swatchDecoration != null) {
			swatchDecoration.clearSet(s);
		}
		Context ctx = a.getContext();
		int selectedThemePref = a.getPrefs().getIntPref(themePref);
		boolean isSolarMode = (selectedThemePref == MainActivityPrefs.THEME_SOLAR_TERM);
		boolean isCustomSelected = (selectedThemePref == MainActivityPrefs.THEME_CUSTOM) || isSolarMode;
		CustomThemeManager.Palette active = isSolarMode
				? CustomThemeManager.resolveTodaySolarTermPalette(isAutoPrefs)
				: CustomThemeManager.getActiveCustomPalette(isAutoPrefs);

		List<CustomThemeManager.Palette> savedPresets = CustomThemeManager.getSavedPresets();
		List<CustomThemeManager.Palette> userOnly = new ArrayList<>();
		Map<CuratedThemeCatalog.Category, List<CustomThemeManager.Palette>> byCategory =
				new EnumMap<>(CuratedThemeCatalog.Category.class);
		for (CuratedThemeCatalog.Category cat : CuratedThemeCatalog.Category.values()) {
			byCategory.put(cat, new ArrayList<>());
		}
		for (CustomThemeManager.Palette p : savedPresets) {
			CuratedThemeCatalog.Category cat = CuratedThemeCatalog.getCategoryForName(p.name);
			if (cat != null) {
				byCategory.get(cat).add(p);
			} else {
				userOnly.add(p);
			}
		}

		int rowIdx = 0;

		// 1. User's own custom-named presets (if any)
		if (!userOnly.isEmpty()) {
			addPresetCategorySubmenu(a, s, rowIdx++, R.string.custom_theme_cat_saved,
					userOnly, isCustomSelected, active, isAutoPrefs, themePref);
		}

		// 2. The 8 Curated Categories (100 themes total)
		for (CuratedThemeCatalog.Category cat : CuratedThemeCatalog.Category.values()) {
			List<CustomThemeManager.Palette> items = byCategory.get(cat);
			if (items == null || items.isEmpty()) continue;
			addPresetCategorySubmenu(a, s, rowIdx++, cat.titleRes,
					items, isCustomSelected, active, isAutoPrefs, themePref);
		}

		// 3. Built-In XML Themes submenu
		List<CustomThemeManager.BuiltInThemeInfo> builtIns = CustomThemeManager.BUILT_IN_THEMES;
		if (!builtIns.isEmpty()) {
			boolean isStrictCustom = (selectedThemePref == MainActivityPrefs.THEME_CUSTOM);
			CustomThemeManager.Palette preview = CustomThemeManager.extractBuiltInPalette(ctx, builtIns.get(0).themeId);
			boolean containsActive = false;
			for (CustomThemeManager.BuiltInThemeInfo info : builtIns) {
				String baseName = ctx.getString(info.nameRes);
				if (isStrictCustom && active.name.equalsIgnoreCase(baseName)) {
					containsActive = true;
					preview = active;
					break;
				}
			}
			if (swatchDecoration != null) {
				swatchDecoration.registerFixedRow(s, rowIdx, preview.getPreviewStripColors());
			}
			String countSub = ctx.getString(R.string.custom_theme_cat_count, builtIns.size());
			String finalSub = containsActive
					? ctx.getString(R.string.custom_theme_preset_active) + " • " + countSub
					: countSub;
			PreferenceSet builtInSet = s.subSet(o -> {
				o.title = R.string.custom_theme_cat_builtin;
				o.csubtitle = finalSub;
			});
			Runnable rebuildBuiltIn = () -> builtInSet.configure(
					sub -> buildBuiltInLoadItems(a, sub, isAutoPrefs, themePref));
			onEnterRefresh.put(builtInSet, rebuildBuiltIn);
		}
	}

	private void addPresetCategorySubmenu(MainActivityDelegate a,
										  PreferenceSet parentSet,
										  int parentRowIdx,
										  @StringRes int categoryTitleRes,
										  List<CustomThemeManager.Palette> items,
										  boolean isCustomSelected,
										  CustomThemeManager.Palette active,
										  boolean isAutoPrefs,
										  Pref<IntSupplier> themePref) {
		Context ctx = a.getContext();
		CustomThemeManager.Palette preview = items.get(0);
		boolean containsActive = false;
		for (CustomThemeManager.Palette p : items) {
			if (isCustomSelected && active.name.equalsIgnoreCase(p.name)) {
				containsActive = true;
				preview = p;
				break;
			}
		}
		if (swatchDecoration != null) {
			swatchDecoration.registerFixedRow(parentSet, parentRowIdx, preview.getPreviewStripColors());
		}
		String countSub = ctx.getString(R.string.custom_theme_cat_count, items.size());
		String finalSub = containsActive
				? ctx.getString(R.string.custom_theme_preset_active) + " • " + countSub
				: countSub;

		PreferenceSet catSet = parentSet.subSet(o -> {
			o.title = categoryTitleRes;
			o.csubtitle = finalSub;
		});
		Runnable rebuildCat = () -> catSet.configure(
				sub -> buildCategoryPresetItems(a, sub, categoryTitleRes, isAutoPrefs, themePref));
		onEnterRefresh.put(catSet, rebuildCat);
	}

	private void buildCategoryPresetItems(MainActivityDelegate a,
										  PreferenceSet s,
										  @StringRes int categoryTitleRes,
										  boolean isAutoPrefs,
										  Pref<IntSupplier> themePref) {
		if (swatchDecoration != null) {
			swatchDecoration.clearSet(s);
		}
		Context ctx = a.getContext();
		int selectedThemePref = a.getPrefs().getIntPref(themePref);
		boolean isSolarMode = (selectedThemePref == MainActivityPrefs.THEME_SOLAR_TERM);
		boolean isCustomSelected = (selectedThemePref == MainActivityPrefs.THEME_CUSTOM) || isSolarMode;
		CustomThemeManager.Palette active = isSolarMode
				? CustomThemeManager.resolveTodaySolarTermPalette(isAutoPrefs)
				: CustomThemeManager.getActiveCustomPalette(isAutoPrefs);
		boolean isUserSavedCat = (categoryTitleRes == R.string.custom_theme_cat_saved);

		List<CustomThemeManager.Palette> filtered = new ArrayList<>();
		for (CustomThemeManager.Palette p : CustomThemeManager.getSavedPresets()) {
			CuratedThemeCatalog.Category cat = CuratedThemeCatalog.getCategoryForName(p.name);
			if (isUserSavedCat) {
				if (cat == null) filtered.add(p);
			} else if (cat != null && cat.titleRes == categoryTitleRes) {
				filtered.add(p);
			}
		}

		int rowIdx = 0;
		for (CustomThemeManager.Palette preset : filtered) {
			if (swatchDecoration != null) {
				swatchDecoration.registerFixedRow(s, rowIdx, preset.getPreviewStripColors());
			}
			boolean isCurrent = isCustomSelected && active.name.equalsIgnoreCase(preset.name);
			boolean isTodaySolar = (categoryTitleRes == R.string.custom_theme_cat_solar_terms)
					&& CuratedThemeCatalog.isCurrentSolarTermName(preset.name);
			String tag = isUserSavedCat
					? ctx.getString(R.string.custom_theme_preset_saved_tag)
					: ctx.getString(R.string.custom_theme_preset_curated_tag);
			StringBuilder subBuilder = new StringBuilder();
			if (isCurrent) {
				subBuilder.append(ctx.getString(R.string.custom_theme_preset_active)).append(" • ");
			}
			if (isTodaySolar) {
				subBuilder.append(ctx.getString(R.string.custom_theme_solar_today)).append(" • ");
			}
			subBuilder.append(tag);
			String subText = subBuilder.toString();

			s.addButton(o -> {
				o.ctitle = preset.name;
				o.csubtitle = subText;
				o.onClick = () -> {
					CustomThemeManager.saveActiveCustomPalette(isAutoPrefs, preset.copy());
					ensureCustomThemeActive(a, themePref);
					refreshSubmenuInPlace(a, s,
							sub -> buildCategoryPresetItems(a, sub, categoryTitleRes, isAutoPrefs, themePref));
				};
			});
			rowIdx++;
		}
	}

	private void buildBuiltInLoadItems(MainActivityDelegate a,
									   PreferenceSet s,
									   boolean isAutoPrefs,
									   Pref<IntSupplier> themePref) {
		if (swatchDecoration != null) {
			swatchDecoration.clearSet(s);
		}
		Context ctx = a.getContext();
		CustomThemeManager.Palette active = CustomThemeManager.getActiveCustomPalette(isAutoPrefs);
		boolean isCustomSelected = a.getPrefs().getIntPref(themePref) == MainActivityPrefs.THEME_CUSTOM;

		int rowIdx = 0;
		for (CustomThemeManager.BuiltInThemeInfo info : CustomThemeManager.BUILT_IN_THEMES) {
			CustomThemeManager.Palette extracted = CustomThemeManager.extractBuiltInPalette(ctx, info.themeId);
			if (swatchDecoration != null) {
				swatchDecoration.registerFixedRow(s, rowIdx, extracted.getPreviewStripColors());
			}
			String baseName = ctx.getString(info.nameRes);
			String label = ctx.getString(R.string.custom_theme_builtin_prefix, baseName);
			boolean isCurrent = isCustomSelected && active.name.equalsIgnoreCase(baseName);
			String tag = ctx.getString(R.string.custom_theme_preset_builtin_tag);
			String subText = isCurrent
					? ctx.getString(R.string.custom_theme_preset_active) + " • " + tag
					: tag;
			s.addButton(o -> {
				o.ctitle = label;
				o.csubtitle = subText;
				o.onClick = () -> {
					CustomThemeManager.saveActiveCustomPalette(isAutoPrefs, extracted.copy());
					ensureCustomThemeActive(a, themePref);
					refreshSubmenuInPlace(a, s, sub -> buildBuiltInLoadItems(a, sub, isAutoPrefs, themePref));
				};
			});
			rowIdx++;
		}
	}

	private void buildDeletePresetItems(MainActivityDelegate a,
										PreferenceSet s,
										PreferenceSet parentSet,
										boolean isAutoPrefs,
										Pref<IntSupplier> themePref) {
		if (swatchDecoration != null) {
			swatchDecoration.clearSet(s);
		}
		List<CustomThemeManager.Palette> savedPresets = CustomThemeManager.getSavedPresets();
		List<CustomThemeManager.Palette> userOnly = new ArrayList<>();
		Map<CuratedThemeCatalog.Category, List<CustomThemeManager.Palette>> byCategory =
				new EnumMap<>(CuratedThemeCatalog.Category.class);
		for (CuratedThemeCatalog.Category cat : CuratedThemeCatalog.Category.values()) {
			byCategory.put(cat, new ArrayList<>());
		}
		for (CustomThemeManager.Palette p : savedPresets) {
			CuratedThemeCatalog.Category cat = CuratedThemeCatalog.getCategoryForName(p.name);
			if (cat != null) byCategory.get(cat).add(p);
			else userOnly.add(p);
		}

		int rowIdx = 0;
		if (!userOnly.isEmpty()) {
			addDeleteCategorySubmenu(a, s, parentSet, rowIdx++, R.string.custom_theme_cat_saved,
					userOnly, isAutoPrefs, themePref);
		}
		for (CuratedThemeCatalog.Category cat : CuratedThemeCatalog.Category.values()) {
			List<CustomThemeManager.Palette> items = byCategory.get(cat);
			if (items == null || items.isEmpty()) continue;
			addDeleteCategorySubmenu(a, s, parentSet, rowIdx++, cat.titleRes,
					items, isAutoPrefs, themePref);
		}
	}

	private void addDeleteCategorySubmenu(MainActivityDelegate a,
										  PreferenceSet deleteRootSet,
										  PreferenceSet customRootSet,
										  int rowIdx,
										  @StringRes int categoryTitleRes,
										  List<CustomThemeManager.Palette> items,
										  boolean isAutoPrefs,
										  Pref<IntSupplier> themePref) {
		Context ctx = a.getContext();
		if (swatchDecoration != null) {
			swatchDecoration.registerFixedRow(deleteRootSet, rowIdx, items.get(0).getPreviewStripColors());
		}
		PreferenceSet catSet = deleteRootSet.subSet(o -> {
			o.title = categoryTitleRes;
			o.csubtitle = ctx.getString(R.string.custom_theme_cat_count, items.size());
		});
		Runnable rebuildDelCat = () -> catSet.configure(
				sub -> buildDeleteCategoryItems(a, sub, deleteRootSet, customRootSet, categoryTitleRes, isAutoPrefs, themePref));
		onEnterRefresh.put(catSet, rebuildDelCat);
	}

	private void buildDeleteCategoryItems(MainActivityDelegate a,
										  PreferenceSet s,
										  PreferenceSet deleteRootSet,
										  PreferenceSet customRootSet,
										  @StringRes int categoryTitleRes,
										  boolean isAutoPrefs,
										  Pref<IntSupplier> themePref) {
		if (swatchDecoration != null) {
			swatchDecoration.clearSet(s);
		}
		Context ctx = a.getContext();
		boolean isUserSavedCat = (categoryTitleRes == R.string.custom_theme_cat_saved);

		List<CustomThemeManager.Palette> filtered = new ArrayList<>();
		for (CustomThemeManager.Palette p : CustomThemeManager.getSavedPresets()) {
			CuratedThemeCatalog.Category cat = CuratedThemeCatalog.getCategoryForName(p.name);
			if (isUserSavedCat) {
				if (cat == null) filtered.add(p);
			} else if (cat != null && cat.titleRes == categoryTitleRes) {
				filtered.add(p);
			}
		}

		int rowIdx = 0;
		for (CustomThemeManager.Palette preset : filtered) {
			if (swatchDecoration != null) {
				swatchDecoration.registerFixedRow(s, rowIdx, preset.getPreviewStripColors());
			}
			String presetName = preset.name;
			String tag = isUserSavedCat
					? ctx.getString(R.string.custom_theme_preset_saved_tag)
					: ctx.getString(R.string.custom_theme_preset_curated_tag);
			s.addButton(o -> {
				o.ctitle = presetName;
				o.csubtitle = tag;
				o.onClick = () -> {
					CustomThemeManager.deletePreset(presetName);
					boolean anyLeftInCat = false;
					List<CustomThemeManager.Palette> remaining = CustomThemeManager.getSavedPresets();
					for (CustomThemeManager.Palette p : remaining) {
						CuratedThemeCatalog.Category c = CuratedThemeCatalog.getCategoryForName(p.name);
						if ((isUserSavedCat && c == null)
								|| (!isUserSavedCat && c != null && c.titleRes == categoryTitleRes)) {
							anyLeftInCat = true;
							break;
						}
					}
					if (remaining.isEmpty()) {
						if (adapter != null) adapter.setPreferenceSet(customRootSet);
					} else if (!anyLeftInCat) {
						if (adapter != null) adapter.setPreferenceSet(deleteRootSet);
					} else {
						refreshSubmenuInPlace(a, s, sub -> buildDeleteCategoryItems(
								a, sub, deleteRootSet, customRootSet, categoryTitleRes, isAutoPrefs, themePref));
					}
				};
			});
			rowIdx++;
		}
	}

	private void addZoneSubmenu(MainActivityDelegate a,
								PreferenceSet parentSet,
								int parentRowIdx,
								boolean isAutoPrefs,
								Pref<IntSupplier> themePref,
								@StringRes int zoneTitleRes,
								@StringRes int zoneSubtitleRes,
								int[] slotIds,
								@StringRes int[] slotTitleRes) {
		if (swatchDecoration != null) {
			swatchDecoration.registerRow(parentSet, parentRowIdx, isAutoPrefs, slotIds);
		}
		PreferenceSet zoneSet = parentSet.subSet(o -> {
			o.title = zoneTitleRes;
			o.subtitle = zoneSubtitleRes;
		});
		Runnable rebuildZone = () -> zoneSet.configure(
				sub -> buildZoneSlotItems(a, sub, isAutoPrefs, themePref, slotIds, slotTitleRes));
		onEnterRefresh.put(zoneSet, rebuildZone);
	}

	private void buildZoneSlotItems(MainActivityDelegate a,
									PreferenceSet s,
									boolean isAutoPrefs,
									Pref<IntSupplier> themePref,
									int[] slotIds,
									@StringRes int[] slotTitleRes) {
		if (swatchDecoration != null) {
			swatchDecoration.clearSet(s);
		}
		CustomThemeManager.Palette current = CustomThemeManager.getActiveCustomPalette(isAutoPrefs);
		for (int i = 0; i < slotIds.length; i++) {
			int slot = slotIds[i];
			int titleRes = slotTitleRes[i];
			if (swatchDecoration != null) {
				swatchDecoration.registerRow(s, i, isAutoPrefs, new int[]{slot});
			}
			addColorSlotButton(a, s, isAutoPrefs, themePref, current, slot, titleRes,
					sub -> buildZoneSlotItems(a, sub, isAutoPrefs, themePref, slotIds, slotTitleRes));
		}
	}

	private void ensureCustomThemeActive(MainActivityDelegate a, Pref<IntSupplier> themePref) {
		if (a.getPrefs().getIntPref(themePref) != MainActivityPrefs.THEME_CUSTOM) {
			a.getPrefs().applyIntPref(themePref, MainActivityPrefs.THEME_CUSTOM);
		}
	}

	private void addColorSlotButton(MainActivityDelegate a,
									PreferenceSet s,
									boolean isAutoPrefs,
									Pref<IntSupplier> themePref,
									CustomThemeManager.Palette current,
									int slot,
									@StringRes int titleRes,
									Consumer<PreferenceSet> rebuilder) {
		int slotColor = current.getSlot(slot);
		s.addButton(o -> {
			o.title = titleRes;
			o.csubtitle = CustomThemeManager.toHex(slotColor);
			o.onClick = () -> {
				CustomThemeManager.Palette latest = CustomThemeManager.getActiveCustomPalette(isAutoPrefs);
				String dialogTitle = a.getContext().getString(titleRes);
				CustomThemeManager.showColorPickerDialog(a, dialogTitle, latest, slot, pickedColor -> {
					latest.setSlot(slot, pickedColor);
					CustomThemeManager.saveActiveCustomPalette(isAutoPrefs, latest);
					ensureCustomThemeActive(a, themePref);
					refreshSubmenuInPlace(a, s, rebuilder);
				});
			};
		});
	}

	private void promptSaveCustomPreset(MainActivityDelegate a,
										PreferenceSet s,
										boolean isAutoPrefs,
										Pref<IntSupplier> themePref) {
		CustomThemeManager.Palette active = CustomThemeManager.getActiveCustomPalette(isAutoPrefs);
		UiUtils.queryText(a.getContext(), R.string.custom_theme_preset_name, 0, active.name)
				.onSuccess(name -> {
					if (name == null || name.trim().isEmpty()) return;
					active.name = name.trim();
					CustomThemeManager.savePreset(active);
					CustomThemeManager.saveActiveCustomPalette(isAutoPrefs, active);
					ensureCustomThemeActive(a, themePref);
					refreshSubmenuInPlace(a, s, sub -> buildCustomThemeItems(a, sub, isAutoPrefs, themePref));
					UiUtils.showInfo(a.getContext(),
							a.getContext().getString(R.string.custom_theme_preset_saved, active.name));
				});
	}

	private void refreshSubmenuInPlace(MainActivityDelegate a,
									   PreferenceSet s,
									   Consumer<PreferenceSet> rebuilder) {
		int firstPos = RecyclerView.NO_POSITION;
		int firstOffset = 0;
		LinearLayoutManager lm = (listView != null && listView.getLayoutManager() instanceof LinearLayoutManager m)
				? m : null;
		if (lm != null) {
			firstPos = lm.findFirstVisibleItemPosition();
			View firstChild = (firstPos != RecyclerView.NO_POSITION) ? lm.findViewByPosition(firstPos) : null;
			if (firstChild != null) firstOffset = firstChild.getTop() - listView.getPaddingTop();
		}

		s.configure(rebuilder);
		if (adapter != null && adapter.getPreferenceSet() == s) {
			adapter.setPreferenceSet(s);
			if (lm != null && firstPos != RecyclerView.NO_POSITION) {
				final int restorePos = firstPos;
				final int restoreOffset = firstOffset;
				listView.post(() -> lm.scrollToPositionWithOffset(restorePos, restoreOffset));
			}
		}
		if (listView != null) {
			listView.post(() -> {
				if (listView != null) listView.invalidateItemDecorations();
				CustomThemeManager.applyIfCustom(a);
			});
		} else {
			CustomThemeManager.applyIfCustom(a);
		}
	}

	private void addAddons(PreferenceSet set) {
		AddonManager amgr = PermataApplication.get().getAddonManager();
		PreferenceSet sub = set.subSet(o -> o.title = R.string.addons);
		PreferenceStore store = PermataApplication.get().getPreferenceStore();

		for (AddonInfo addon : BuildConfig.ADDONS) {
			if (!addon.hasSettings) continue;
			AddonPrefsBuilder b = new AddonPrefsBuilder(amgr, addon, store);
			PreferenceSet sub1 = sub.subSet(b);
			sub1.configure(b::configure);
		}
	}

	private void exportPrefs(MainActivityDelegate a) {
		SimpleDateFormat fmt = new SimpleDateFormat("ddMMyy", Locale.getDefault());
		String pattern = "Permata_prefs_" + fmt.format(new Date());

		if (Utils.isSafSupported(a)) {
			a.startActivityForResult(() -> new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
					.onCompletion((d, err) -> {
						Context ctx = a.getContext();

						if (err != null) {
							UiUtils.showAlert(ctx, ctx.getString(R.string.export_prefs_failed, err));
							return;
						}

						if (d == null) return;
						Uri uri = d.getData();
						if (uri == null) return;

						try {
							DocumentFile dir = DocumentFile.fromTreeUri(ctx, uri);
							if (dir == null) return;

							File prefsDir = PrefUtils.getSharedPrefsFile(ctx, "permata").getParentFile();
							File[] files = (prefsDir == null) ? null :
									prefsDir.listFiles(n -> !n.getName().equals("image-cache.xml"));

							if ((files == null) || (files.length == 0)) {
								UiUtils.showAlert(ctx, R.string.prefs_not_found);
								return;
							}

							String name = pattern + ".zip";
							for (int i = 1; dir.findFile(name) != null; i++) name = pattern + '_' + i + ".zip";
							DocumentFile f = dir.createFile("application/zip", name);

							if (f == null) {
								UiUtils.showAlert(ctx,
										ctx.getString(R.string.export_prefs_failed, "Failed to create file"));
							} else {
								try (OutputStream os = ctx.getContentResolver().openOutputStream(f.getUri())) {
									exportPrefs(a, os, name);
								}
							}
						} catch (Exception ex) {
							Log.e(ex, "Failed to export preferences");
							UiUtils.showAlert(ctx, ctx.getString(R.string.export_prefs_failed, ex));
						}
					});
		} else {
			if (!(a.showFragment(my.app.utils.R.id.file_picker) instanceof FilePickerFragment pick))
				return;
			pick.setMode((byte) (FilePickerFragment.FOLDER | FilePickerFragment.WRITABLE));
			pick.setFileSystem(LocalFileSystem.getInstance());
			pick.setFileConsumer(res -> {
				a.showFragment(R.id.settings_fragment);
				if (res == null) return;
				File dir = res.getLocalFile();
				if (dir == null) return;
				try {
					String name = pattern + ".zip";
					File f = new File(dir, name);
					for (int i = 1; f.exists(); i++) {
						name = pattern + '_' + i + ".zip";
						f = new File(dir, name);
					}
					try (OutputStream os = new FileOutputStream(f)) {
						exportPrefs(a, os, name);
					}
				} catch (Exception ex) {
					Context ctx = a.getContext();
					Log.e(ex, "Failed to export preferences");
					UiUtils.showAlert(ctx, ctx.getString(R.string.export_prefs_failed, ex));
				}
			});
		}
	}

	private void exportPrefs(MainActivityDelegate a, OutputStream os, String fileName)
			throws IOException {
		Context ctx = a.getContext();
		File prefsDir = PrefUtils.getSharedPrefsFile(ctx, "permata").getParentFile();
		File[] files = (prefsDir == null) ? null :
				prefsDir.listFiles(n -> !n.getName().equals("image-cache" + ".xml"));

		if ((files == null) || (files.length == 0)) {
			UiUtils.showAlert(ctx, R.string.prefs_not_found);
			return;
		}

		List<String> names = new ArrayList<>(files.length);

		for (File pf : files) {
			String n = pf.getName();
			if (n.endsWith(".xml")) names.add(n.substring(0, n.length() - 4));
		}

		try (ZipOutputStream zos = (SDK_INT >= N) ? new ZipOutputStream(os, UTF_8) :
				new ZipOutputStream(os)) {
			PrefUtils.exportSharedPrefs(ctx, names, zos);
			UiUtils.showInfo(ctx, ctx.getString(R.string.export_prefs_ok, fileName));
		}
	}

	private void importPrefs(MainActivityDelegate a) {
		if (Utils.isSafSupported(a)) {
			a.startActivityForResult(
							() -> new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/zip"))
					.onCompletion((d, err) -> {
						Context ctx = a.getContext();

						if (err != null) {
							UiUtils.showAlert(ctx, ctx.getString(R.string.import_prefs_failed, err));
							return;
						}

						if (d == null) return;
						Uri uri = d.getData();
						if (uri == null) return;

						try {
							DocumentFile f = DocumentFile.fromSingleUri(ctx, uri);
							if (f == null) return;

							try (InputStream is = ctx.getContentResolver().openInputStream(f.getUri())) {
								importPrefs(a, is);
							}
						} catch (Exception ex) {
							Log.e(ex, "Failed to import preferences");
							UiUtils.showAlert(ctx, ctx.getString(R.string.import_prefs_failed, ex));
						}
					});
		} else {
			if (!(a.showFragment(my.app.utils.R.id.file_picker) instanceof FilePickerFragment pick))
				return;
			pick.setMode(FilePickerFragment.FILE);
			pick.setPattern(Pattern.compile(".+\\.zip"));
			pick.setFileSystem(LocalFileSystem.getInstance());
			pick.setFileConsumer(res -> {
				a.showFragment(R.id.settings_fragment);
				if (res == null) return;
				File f = res.getLocalFile();
				if (f == null) return;
				try (InputStream is = new FileInputStream(f)) {
					importPrefs(a, is);
				} catch (Exception ex) {
					Context ctx = a.getContext();
					Log.e(ex, "Failed to import preferences");
					UiUtils.showAlert(ctx, ctx.getString(R.string.import_prefs_failed, ex));
				}
			});
		}
	}

	private void importPrefs(MainActivityDelegate a, InputStream is) throws IOException {
		Context ctx = a.getContext();

		try (ZipInputStream zis = (SDK_INT >= N) ? new ZipInputStream(is, UTF_8) :
				new ZipInputStream(is)) {
			PrefUtils.importSharedPrefs(ctx, zis);
		}

		UiUtils.showInfo(ctx, ctx.getString(R.string.import_prefs_ok)).thenRun(() -> {
			App.get().getHandler().postDelayed(() -> System.exit(0), 1000);
			if (ctx instanceof Activity) ((Activity) ctx).finishAffinity();
			else System.exit(0);
		});
	}

	private void reseedDefaultM3u(MainActivityDelegate a) {
		if (reseedingDefaultM3u) return;
		reseedingDefaultM3u = true;

		Context ctx = a.getContext();
		SharedPreferences sp = ctx.getSharedPreferences("permata_default_m3u_seed", Context.MODE_PRIVATE);
		sp.edit()
				.putBoolean("reseed_tv_requested", true)
				.putBoolean("reseed_radio_requested", true)
				.apply();

		MediaLib lib = a.getMediaServiceBinder().getLib();
		FutureSupplier<Void> radioReseed = lib.getPlaylists().refresh()
				.then(v -> lib.getPlaylists().getUnsortedChildren())
				.map(children -> (Void) null)
				.ifFail(err -> {
					Log.e(err, "Failed to reseed default radio playlist");
					return null;
				});

		final boolean[] tvAddonPresent = new boolean[1];
		FutureSupplier<? extends MediaLib.Item> tvItemFuture = lib.getItem("TV");
		FutureSupplier<Void> tvReseed = (tvItemFuture == null) ? completedVoid() : tvItemFuture
				.then(item -> {
					if (item instanceof MediaLib.BrowsableItem) {
						tvAddonPresent[0] = true;
						MediaLib.BrowsableItem tvRoot = (MediaLib.BrowsableItem) item;
						return tvRoot.refresh()
								.then(v -> tvRoot.getUnsortedChildren())
								.map(children -> (Void) null);
					}
					return completedVoid();
				})
				.ifFail(err -> {
					Log.e(err, "Failed to reseed default TV source");
					return null;
				});

		radioReseed.then(v -> tvReseed).main().onCompletion((v, err) -> {
			reseedingDefaultM3u = false;
			a.getPrefs().applyBooleanPref(MainActivityPrefs.RESEED_DEFAULT_M3U, false);

			MediaLibFragment plFrag = a.getMediaLibFragment(R.id.playlists_fragment);
			if (plFrag != null) plFrag.reload();
			MediaLibFragment tvFrag = a.getMediaLibFragment(R.id.tv_fragment);
			if (tvFrag != null) tvFrag.reload();

			boolean radioOk = sp.getBoolean("default_radio_seeded_v1", false)
					&& !sp.getBoolean("reseed_radio_requested", false);
			boolean tvOk = !tvAddonPresent[0]
					|| (sp.getBoolean("default_tv_seeded_v1", false)
					&& !sp.getBoolean("reseed_tv_requested", false));

			if (radioOk && tvOk) {
				UiUtils.showInfo(ctx, ctx.getString(R.string.reseed_default_m3u_ok));
			} else {
				UiUtils.showAlert(ctx, "Reseed failed — check Permata.log for details.");
			}
		});
	}

	private void openLog(MainActivityDelegate a) {
		try {
			var i = new Intent(Intent.ACTION_SEND);
			var app = PermataApplication.get();
			var f = app.getLogFile();
			Uri u = (SDK_INT >= Build.VERSION_CODES.N) ?
					FileProvider.getUriForFile(app, app.getPackageName() + ".FileProvider", f) :
					Uri.fromFile(f);
			i.setType("text/plain");
			i.putExtra(Intent.EXTRA_STREAM, u);
			a.startActivity(Intent.createChooser(i, app.getString(R.string.open_log)));
		} catch (Exception err) {
			Log.e(err);
			showAlert(a.getContext(), err.getLocalizedMessage());
		}
	}

	private final class AddonPrefsBuilder
			implements Consumer<PreferenceView.Opts>, AddonManager.Listener {
		private final AddonManager amgr;
		private final AddonInfo info;
		private final PreferenceStore store;
		private PreferenceSet set;

		public AddonPrefsBuilder(AddonManager amgr, AddonInfo info, PreferenceStore store) {
			this.amgr = amgr;
			this.info = info;
			this.store = store;
			amgr.addBroadcastListener(this);
		}

		void configure(PreferenceSet set) {
			this.set = set;

			set.addBooleanPref(o -> {
				o.title = R.string.enable;
				o.pref = info.enabledPref;
				o.store = store;
			});

			PermataAddon a = amgr.getAddon(info.className);

			if (a != null) {
				ChangeableCondition cond = PrefCondition.create(store, info.enabledPref);
				a.contributeSettings(getContext(), store, set, cond);
			}
		}

		@Override
		public void accept(PreferenceView.Opts o) {
			o.title = info.addonName;
			o.icon = info.icon;
		}

		@Override
		public void onAddonChanged(AddonManager mgr, AddonInfo info, boolean installed) {
			if (set != null) set.configure(this::configure);
		}
	}
}