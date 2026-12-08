package my.app.permata.addon.tv.m3u;

import static my.app.permata.vfs.m3u.M3uFile.URL;
import static my.app.utils.text.TextUtils.isNullOrBlank;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import my.app.utils.pref.PreferenceStore;

/**
 * @author sklchan77
 */
class KnownProviders {

	static final class Preset {
		final String pickerLabel;
		final String displayName;
		final String url;
		@Nullable
		final String epgUrl;

		Preset(@NonNull String pickerLabel,
			   @NonNull String displayName,
			   @NonNull String url,
			   @Nullable String epgUrl) {
			this.pickerLabel = pickerLabel;
			this.displayName = displayName;
			this.url = url;
			this.epgUrl = epgUrl;
		}
	}

	private static final String CUSTOM_PICKER_LABEL = "Custom — Type my own TV link or pick a file";

	private static final Preset[] FREE_TV_PRESETS = new Preset[]{
			// By Country (lightweight regional free-to-air lists)
			new Preset(
					"Malaysia — Free Local TV Channels",
					"Malaysia Free TV",
					"https://iptv-org.github.io/iptv/countries/my.m3u",
					null),
			new Preset(
					"Singapore — Free Local TV Channels",
					"Singapore Free TV",
					"https://iptv-org.github.io/iptv/countries/sg.m3u",
					null),
			new Preset(
					"Hong Kong — Free Local TV Channels",
					"Hong Kong Free TV",
					"https://iptv-org.github.io/iptv/countries/hk.m3u",
					null),
			new Preset(
					"Indonesia — Free Local TV Channels",
					"Indonesia Free TV",
					"https://iptv-org.github.io/iptv/countries/id.m3u",
					null),
			new Preset(
					"Japan — Free Local TV Channels",
					"Japan Free TV",
					"https://iptv-org.github.io/iptv/countries/jp.m3u",
					null),

			// By Language
			new Preset(
					"Malay Language — Free TV Channels",
					"Malay Language TV",
					"https://iptv-org.github.io/iptv/languages/msa.m3u",
					null),
			new Preset(
					"Chinese Language — Free TV Channels",
					"Chinese Language TV",
					"https://iptv-org.github.io/iptv/languages/zho.m3u",
					null),
			new Preset(
					"Tamil Language — Free TV Channels",
					"Tamil Language TV",
					"https://iptv-org.github.io/iptv/languages/tam.m3u",
					null),
			new Preset(
					"English Language — Free TV Channels",
					"English Language TV",
					"https://iptv-org.github.io/iptv/languages/eng.m3u",
					null),

			// By Topic
			new Preset(
					"World News — Live 24/7 News Channels",
					"World News TV",
					"https://iptv-org.github.io/iptv/categories/news.m3u",
					null),
			new Preset(
					"Documentaries — Science & Nature TV",
					"Documentaries TV",
					"https://iptv-org.github.io/iptv/categories/documentary.m3u",
					null),
			new Preset(
					"Music TV — Live Music Video Channels",
					"Music TV Channels",
					"https://iptv-org.github.io/iptv/categories/music.m3u",
					null),
			new Preset(
					"Sports — Free Live Sports Channels",
					"Free Sports TV",
					"https://iptv-org.github.io/iptv/categories/sports.m3u",
					null),
			new Preset(
					"Movies — Free Live Movie Channels",
					"Free Movies TV",
					"https://iptv-org.github.io/iptv/categories/movies.m3u",
					null)
	};

	@NonNull
	static String[] getPresetPickerLabels() {
		String[] labels = new String[FREE_TV_PRESETS.length + 1];
		labels[0] = CUSTOM_PICKER_LABEL;
		for (int i = 0; i < FREE_TV_PRESETS.length; i++) {
			labels[i + 1] = FREE_TV_PRESETS[i].pickerLabel;
		}
		return labels;
	}

	@Nullable
	static Preset getPreset(int pickerIndex) {
		int idx = pickerIndex - 1;
		if ((idx < 0) || (idx >= FREE_TV_PRESETS.length)) return null;
		return FREE_TV_PRESETS[idx];
	}

	static boolean isPresetUrl(@Nullable String url) {
		if (isNullOrBlank(url)) return false;
		for (Preset p : FREE_TV_PRESETS) {
			if (p.url.equals(url)) return true;
		}
		return false;
	}

	static void configure(PreferenceStore ps) {
		String playlistUrl = ps.getStringPref(URL);
		if (isNullOrBlank(playlistUrl)) return;
		String host = Uri.parse(playlistUrl).getHost();
		if (host == null) return;
		int i1 = host.lastIndexOf('.');

		if (i1 != -1) {
			int i2 = host.lastIndexOf('.', i1 - 1);
			host = (i2 == -1) ? host.substring(0, i1) : host.substring(i2 + 1, i1);
		} else {
			return;
		}

		switch (host) {
			case "edem":
			case "iedem":
			case "edemtv":
			case "ilooktv":
			case "ilook-tv":
				configure(ps, "http://epg.it999.ru/epg2.xml.gz", TvM3uFile.CATCHUP_TYPE_SHIFT);
		}
	}

	static void configure(PreferenceStore ps, String epg, int catchup) {
		configure(ps, epg, catchup, null);
	}

	static void configure(PreferenceStore ps, String epg, int catchup, String q) {
		try (PreferenceStore.Edit e = ps.editPreferenceStore()) {
			if (isNullOrBlank(ps.getStringPref(TvM3uFile.EPG_URL))) {
				e.setStringPref(TvM3uFile.EPG_URL, epg);
			}
			if (ps.getIntPref(TvM3uFile.CATCHUP_TYPE) == TvM3uFile.CATCHUP_TYPE_AUTO) {
				e.setIntPref(TvM3uFile.CATCHUP_TYPE, catchup);
			}
			if ((q != null) && isNullOrBlank(ps.getStringPref(TvM3uFile.CATCHUP_QUERY))) {
				e.setStringPref(TvM3uFile.CATCHUP_QUERY, q);
			}
		}
	}
}
