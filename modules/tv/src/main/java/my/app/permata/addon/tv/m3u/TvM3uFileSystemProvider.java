package my.app.permata.addon.tv.m3u;

import static my.app.permata.addon.tv.m3u.TvM3uFile.CATCHUP_DAYS;
import static my.app.permata.addon.tv.m3u.TvM3uFile.CATCHUP_QUERY;
import static my.app.permata.addon.tv.m3u.TvM3uFile.CATCHUP_TYPE;
import static my.app.permata.addon.tv.m3u.TvM3uFile.CATCHUP_TYPE_APPEND;
import static my.app.permata.addon.tv.m3u.TvM3uFile.CATCHUP_TYPE_AUTO;
import static my.app.permata.addon.tv.m3u.TvM3uFile.CATCHUP_TYPE_DEFAULT;
import static my.app.permata.addon.tv.m3u.TvM3uFile.EPG_FILE_AGE;
import static my.app.permata.addon.tv.m3u.TvM3uFile.EPG_SHIFT;
import static my.app.permata.addon.tv.m3u.TvM3uFile.EPG_URL;
import static my.app.permata.addon.tv.m3u.TvM3uFile.LOGO_PREFER_EPG;
import static my.app.permata.addon.tv.m3u.TvM3uFile.LOGO_URL;
import static my.app.permata.vfs.m3u.M3uFile.NAME;
import static my.app.permata.vfs.m3u.M3uFile.URL;
import static my.app.utils.async.Completed.completedNull;
import static my.app.utils.net.http.HttpFileDownloader.AGENT;
import static my.app.utils.net.http.HttpFileDownloader.RESP_TIMEOUT;

import java.util.List;
import java.util.Objects;

import my.app.permata.BuildConfig;
import my.app.permata.addon.tv.R;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.vfs.m3u.M3uFile;
import my.app.permata.vfs.m3u.M3uFileSystemProvider;
import my.app.utils.async.FutureSupplier;
import my.app.utils.function.IntSupplier;
import my.app.utils.log.Log;
import my.app.utils.pref.BasicPreferenceStore;
import my.app.utils.pref.PrefCondition;
import my.app.utils.pref.PreferenceSet;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.pref.PreferenceStore.Pref;
import my.app.utils.text.TextUtils;
import my.app.utils.ui.fragment.FilePickerFragment;
import my.app.utils.vfs.VirtualFileSystem;

/**
 * @author sklchan77
 */
public class TvM3uFileSystemProvider extends M3uFileSystemProvider {
	private static final Pref<IntSupplier> FREE_TV_PRESET = Pref.i("FREE_TV_PRESET", 0);

	@Override
	public FutureSupplier<TvM3uFile> select(MainActivityDelegate a, List<? extends VirtualFileSystem> fs) {
		PreferenceStore ps = PrefsHolder.instance;
		ps.applyIntPref(FREE_TV_PRESET, 0);
		return requestPrefs(a, ps, true).thenRun(ps::removeBroadcastListeners).then(ok -> {
			if (!ok) return completedNull();
			return load(ps, TvM3uFileSystem.getInstance()).cast();
		});
	}

	public FutureSupplier<Boolean> edit(MainActivityDelegate a, TvM3uFile f) {
		BasicPreferenceStore ps = new BasicPreferenceStore();
		String url = f.getUrl();
		String epgUrl = f.getEpgUrl();
		float shift = f.getEpgShift();

		try (PreferenceStore.Edit e = ps.editPreferenceStore()) {
			e.setStringPref(NAME, f.getName());
			e.setStringPref(URL, f.getUrl());
			e.setStringPref(EPG_URL, f.getEpgUrl());
			e.setBooleanPref(LOGO_PREFER_EPG, f.isPreferEpgLogo());
			e.setFloatPref(EPG_SHIFT, f.getEpgShift());
			e.setIntPref(CATCHUP_TYPE, f.getCatchupType());
			e.setIntPref(CATCHUP_DAYS, f.getCatchupDays());
			e.setStringPref(CATCHUP_QUERY, f.getCatchupQuery());
			e.setStringPref(LOGO_URL, f.getLogoUrl());
			e.setStringPref(AGENT, f.getUserAgent());
			e.setIntPref(RESP_TIMEOUT, f.getResponseTimeout());
		}

		return requestPrefs(a, ps, false).thenRun(ps::removeBroadcastListeners).map(ok -> {
			if (!ok) return false;
			setPrefs(ps, f);

			if (!Objects.equals(url, f.getUrl())
					|| !Objects.equals(epgUrl, f.getEpgUrl())
					|| (shift != f.getEpgShift())) {
				Log.d("TV source has been modified - clearing stamps.");
				f.clearStamps();
			}

			return true;
		});
	}

	private FutureSupplier<Boolean> requestPrefs(MainActivityDelegate a, PreferenceStore ps, boolean showPresets) {
		PreferenceSet prefs = new PreferenceSet();
		PreferenceSet sub;

		if (showPresets) {
			prefs.addListPref(o -> {
				o.store = ps;
				o.pref = FREE_TV_PRESET;
				o.ctitle = "Quick Pick: Ready-Made Free TV";
				o.subtitle = my.app.permata.R.string.string_format;
				o.formatSubtitle = true;
				o.removeDefault = false;
				o.stringValues = KnownProviders.getPresetPickerLabels();
			});

			ps.addBroadcastListener((store, changed) -> {
				if (!changed.contains(FREE_TV_PRESET)) return;
				int idx = store.getIntPref(FREE_TV_PRESET);
				KnownProviders.Preset p = KnownProviders.getPreset(idx);

				if (p != null) {
					try (PreferenceStore.Edit e = store.editPreferenceStore()) {
						e.setStringPref(NAME, p.displayName);
						e.setStringPref(URL, p.url);
						if (p.epgUrl != null) e.setStringPref(EPG_URL, p.epgUrl);
						else e.removePref(EPG_URL);
					}
				} else if (KnownProviders.isPresetUrl(store.getStringPref(URL))) {
					try (PreferenceStore.Edit e = store.editPreferenceStore()) {
						e.removePref(NAME);
						e.removePref(URL);
						e.removePref(EPG_URL);
					}
				}
			});
		}

		prefs.addStringPref(o -> {
			o.store = ps;
			o.pref = NAME;
			o.title = my.app.permata.R.string.m3u_playlist_name;
		});
		prefs.addFilePref(o -> {
			o.store = ps;
			o.pref = URL;
			o.mode = FilePickerFragment.FILE;
			o.title = my.app.permata.R.string.m3u_playlist_location;
			o.stringHint = a.getString(my.app.permata.R.string.m3u_playlist_location_hint);
		});

		sub = prefs.subSet(o -> o.title = R.string.epg);
		sub.addStringPref(o -> {
			o.store = ps;
			o.pref = EPG_URL;
			o.title = R.string.epg_url;
			o.stringHint = "http://example.com/epg.xml.gz";
		});
		sub.addBooleanPref(o -> {
			o.store = ps;
			o.pref = LOGO_PREFER_EPG;
			o.title = R.string.logo_prefer_epg;
		});
		sub.addFloatPref(o -> {
			o.store = ps;
			o.pref = EPG_SHIFT;
			o.seekMin = -12;
			o.seekMax = 12;
			o.title = R.string.epg_time_shift;
		});

		sub = prefs.subSet(o -> o.title = R.string.catchup);
		sub.addListPref(o -> {
			o.store = ps;
			o.pref = CATCHUP_TYPE;
			o.title = R.string.catchup_type;
			o.subtitle = R.string.catchup_type_cur;
			o.formatSubtitle = true;
			o.values = new int[]{R.string.catchup_type_auto, R.string.catchup_type_append,
					R.string.catchup_type_default, R.string.catchup_type_shift, R.string.catchup_type_flussonic};
		});
		sub.addIntPref(o -> {
			o.store = ps;
			o.pref = CATCHUP_DAYS;
			o.seekMax = 30;
			o.title = R.string.catchup_days;
			o.visibility = new PrefCondition<>(ps, CATCHUP_TYPE,
					p -> ps.getIntPref(CATCHUP_TYPE) != CATCHUP_TYPE_AUTO);
		});
		sub.addStringPref(o -> {
			o.store = ps;
			o.pref = CATCHUP_QUERY;
			o.title = R.string.catchup_query;
			o.stringHint = "?timeshift=${start}&timenow=${timestamp}";
			o.visibility = new PrefCondition<>(ps, CATCHUP_TYPE,
					p -> ps.getIntPref(CATCHUP_TYPE) == CATCHUP_TYPE_APPEND);
		});
		sub.addStringPref(o -> {
			o.store = ps;
			o.pref = CATCHUP_QUERY;
			o.title = R.string.catchup_query;
			o.stringHint = "http://example.com/stream1_${offset}.m3u8";
			o.visibility = new PrefCondition<>(ps, CATCHUP_TYPE,
					p -> ps.getIntPref(CATCHUP_TYPE) == CATCHUP_TYPE_DEFAULT);
		});

		sub = prefs.subSet(o -> o.title = R.string.logo);
		sub.addFilePref(o -> {
			o.store = ps;
			o.pref = LOGO_URL;
			o.mode = FilePickerFragment.FILE;
			o.title = R.string.logo_location;
			o.stringHint = a.getString(R.string.logo_location_hint);
		});

		sub = prefs.subSet(o -> o.title = R.string.connection_settings);
		sub.addStringPref(o -> {
			o.store = ps;
			o.pref = AGENT;
			o.title = my.app.permata.R.string.m3u_playlist_agent;
			o.stringHint = "Permata/" + BuildConfig.VERSION_NAME;
		});
		sub.addIntPref(o -> {
			o.store = ps;
			o.pref = RESP_TIMEOUT;
			o.title = my.app.permata.R.string.m3u_playlist_timeout;
		});

		return requestPrefs(a, prefs, ps);
	}

	@Override
	protected boolean validate(PreferenceStore ps) {
		if (!super.validate(ps)) return false;
		String q;

		switch (ps.getIntPref(CATCHUP_TYPE)) {
			case CATCHUP_TYPE_APPEND:
				q = ps.getStringPref(CATCHUP_QUERY);
				return (q != null) && !TextUtils.isBlank(q);
			case CATCHUP_TYPE_DEFAULT:
				q = ps.getStringPref(CATCHUP_QUERY);
				return (q != null) && !TextUtils.isBlank(q) &&
						(q.startsWith("http://") || q.startsWith("https://"));
			default:
				return true;
		}
	}

	@Override
	protected void setPrefs(PreferenceStore ps, M3uFile m3u) {
		TvM3uFile f = (TvM3uFile) m3u;
		KnownProviders.configure(ps);
		super.setPrefs(ps, f);
		f.setVideo(true);
		f.setEpgUrl(ps.getStringPref(EPG_URL));
		f.setEpgShift(ps.getFloatPref(EPG_SHIFT));
		f.setCatchupQuery(ps.getStringPref(CATCHUP_QUERY));
		f.setCatchupType(ps.getIntPref(CATCHUP_TYPE));
		f.setCatchupDays(ps.getIntPref(CATCHUP_DAYS));
		f.setLogoUrl(ps.getStringPref(LOGO_URL));
		f.setPreferEpgLogo(ps.getBooleanPref(LOGO_PREFER_EPG));
		f.setEpgMaxAge(EPG_FILE_AGE);
		f.setResponseTimeout(ps.getIntPref(RESP_TIMEOUT));
	}

	public static void removeSource(TvM3uFile f) {
		Log.d("Removing TV source ", f);
		f.cleanUp();
	}

	protected String getTitle(MainActivityDelegate a) {
		return a.getString(R.string.add_tv_source);
	}

	private static final class PrefsHolder extends BasicPreferenceStore {
		static final PrefsHolder instance = new PrefsHolder();
	}
}
