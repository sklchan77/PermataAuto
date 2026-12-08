package my.app.permata.media.lib;

import static my.app.utils.async.Async.forEach;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.text.TextUtils.indexOfChar;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import my.app.permata.media.engine.IptvStreamProfile;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.lib.MediaLib.Playlist;
import my.app.utils.app.App;
import my.app.utils.async.FutureSupplier;
import my.app.utils.log.Log;
import my.app.utils.vfs.VirtualResource;

/**
 * Universal standard {@code .m3u} import/export utilities for standalone
 * Favorites and Playlists. Exported files work in Permata Auto as well as
 * VLC, Kodi, TiviMate, IPTV Smarters, and any standard M3U media player.
 */
public final class StandaloneStreamIo {

	private StandaloneStreamIo() {
	}

	public static final class ParsedM3u {
		@Nullable
		public final String title;
		@NonNull
		public final List<String> standaloneIds;

		ParsedM3u(@Nullable String title, @NonNull List<String> standaloneIds) {
			this.title = title;
			this.standaloneIds = standaloneIds;
		}
	}

	public static final class ExportResult {
		public final int count;
		@NonNull
		public final String content;

		ExportResult(int count, @NonNull String content) {
			this.count = count;
			this.content = content;
		}
	}

	public static final class ImportPlaylistResult {
		@NonNull
		public final String playlistName;
		public final int importedCount;

		ImportPlaylistResult(@NonNull String playlistName, int importedCount) {
			this.playlistName = playlistName;
			this.importedCount = importedCount;
		}
	}

	@NonNull
	public static ExportResult buildM3u(@NonNull String playlistTitle, @NonNull List<? extends Item> items) {
		StringBuilder sb = new StringBuilder(Math.max(256, items.size() * 140));
		sb.append("#EXTM3U\n");
		sb.append("#PLAYLIST:").append(cleanLine(playlistTitle)).append("\n\n");

		int count = 0;
		for (Item item : items) {
			if (!(item instanceof PlayableItem)) continue;
			PlayableItem pi = (PlayableItem) item;
			String url = StandaloneStreamItem.getStreamUrl(pi);
			if (url == null) {
				VirtualResource res = pi.getResource();
				if (res != null) url = res.getRid().toString();
			}
			if (url == null || url.trim().isEmpty()) continue;

			String name = cleanLine(pi.getName());
			String logo = StandaloneStreamItem.extractLogo(pi);
			boolean video = pi.isVideo();

			sb.append("#EXTINF:-1");
			if (logo != null && !logo.isEmpty()) {
				sb.append(" tvg-logo=\"").append(cleanAttr(logo)).append('"');
			}
			sb.append(',').append(name).append('\n');
			sb.append("#EXT-X-MEDIA:TYPE=").append(video ? "VIDEO" : "AUDIO").append('\n');
			sb.append(url.trim()).append('\n');
			count++;
		}

		return new ExportResult(count, sb.toString());
	}

	public static void writeUtf8(@NonNull OutputStream os, @NonNull String content) throws IOException {
		os.write(content.getBytes(StandardCharsets.UTF_8));
		os.flush();
	}

	@NonNull
	public static ParsedM3u parseM3uStream(@NonNull InputStream in, boolean defaultVideo) throws IOException {
		String playlistTitle = null;
		String logoUrlBase = null;
		String cover = null;
		Boolean defaultMediaVideo = null;
		boolean first = true;

		String name = null;
		String group = null;
		String logo = null;
		Boolean trackVideo = null;
		Map<String, String> vlcHeaders = null;

		Set<String> seenUrls = new LinkedHashSet<>();
		List<String> ids = new ArrayList<>();

		try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
			read:
			for (String raw = r.readLine(); raw != null; raw = r.readLine()) {
				String l = raw.trim();
				if (!l.isEmpty() && l.charAt(0) == '\uFEFF') {
					l = l.substring(1).trim();
				}
				if (l.isEmpty()) continue;

				if (l.startsWith("#EXTM3U")) {
					for (int off = 7, len = l.length(); off < len; ) {
						int i = l.indexOf('=', off);
						if (i == -1) continue read;
						String key = l.substring(off, i).trim();
						if ((++i != len) && (l.charAt(i) == '"')) {
							off = i + 1;
							i = l.indexOf('"', off);
							if (i == -1) i = len;
						} else {
							off = i;
							i = indexOfChar(l, " \t", off, len);
							if (i == -1) i = len;
						}
						if ("logo-url".equals(key) || "url-logo".equals(key)) {
							logoUrlBase = trimOrNull(l.substring(off, i));
						}
						off = i + 1;
					}
					continue;
				} else if (l.startsWith("#PLAYLIST:")) {
					playlistTitle = trimOrNull(l.substring(10));
					continue;
				} else if (l.startsWith("#EXTINF:")) {
					first = false;
					int len = l.length();
					int i = indexOfChar(l, " \t,", 8, len);
					if (i == -1) continue;

					if (l.charAt(i) == ',') {
						name = trimOrNull(l.substring(i + 1));
						continue;
					}

					for (; ; ) {
						int start = i + 1;
						i = indexOfChar(l, "=,", start, len);
						if (i == -1) continue read;
						if (l.charAt(i) != '=') {
							name = trimOrNull(l.substring(i + 1));
							continue read;
						}
						String key = l.substring(start, i).trim();
						i = l.indexOf('"', i + 1);
						if (i == -1) continue read;
						start = i + 1;
						i = l.indexOf('"', start);
						if (i == -1) continue read;
						String val = trimOrNull(l.substring(start, i));

						switch (key) {
							case "logo":
							case "tvg-logo":
								logo = val;
								break;
							case "group-title":
								group = val;
								break;
						}
					}
				} else if (l.startsWith("#EXTGRP:")) {
					group = trimOrNull(l.substring(8));
					continue;
				} else if (l.startsWith("#EXTIMG:")) {
					if (first) cover = trimOrNull(l.substring(8));
					else logo = trimOrNull(l.substring(8));
					continue;
				} else if (l.startsWith("#EXTVLCOPT:")) {
					String opt = l.substring(11).trim();
					int eq = opt.indexOf('=');
					if (eq > 0) {
						String ok = opt.substring(0, eq).trim();
						String ov = opt.substring(eq + 1).trim();
						if (!ov.isEmpty()) {
							if (vlcHeaders == null) vlcHeaders = new LinkedHashMap<>();
							vlcHeaders.put(ok, ov);
						}
					}
					continue;
				} else if (l.startsWith("#KODIPROP:")) {
					String opt = l.substring(10).trim();
					if (opt.startsWith("inputstream.adaptive.stream_headers=")) {
						if (vlcHeaders == null) vlcHeaders = new LinkedHashMap<>();
						IptvStreamProfile.parseHeaderQueryString(opt.substring(36).trim(), vlcHeaders);
					}
					continue;
				} else if (l.startsWith("#EXT-X-MEDIA:")) {
					Boolean t = null;
					if (l.contains("TYPE=AUDIO")) t = Boolean.FALSE;
					else if (l.contains("TYPE=VIDEO")) t = Boolean.TRUE;
					if (t != null) {
						if (first) defaultMediaVideo = t;
						else trackVideo = t;
					}
					continue;
				} else if (l.startsWith("#")) {
					continue;
				}

				IptvStreamProfile.ParsedRequest parsedReq = IptvStreamProfile.parse(l);
				String cleanUrl = parsedReq.cleanUrl;
				if (!parsedReq.explicitHeaders.isEmpty()) {
					if (vlcHeaders == null) vlcHeaders = new LinkedHashMap<>();
					vlcHeaders.putAll(parsedReq.explicitHeaders);
				}
				if (StandaloneStreamItem.isStandaloneUrl(cleanUrl) && seenUrls.add(cleanUrl)) {
					if (vlcHeaders != null && !vlcHeaders.isEmpty()) {
						IptvStreamProfile.registerExplicitHeaders(cleanUrl, vlcHeaders);
					}
					String effLogo = (logo != null) ? logo : cover;
					if ((effLogo != null) && (logoUrlBase != null) && !effLogo.contains("://")) {
						effLogo = logoUrlBase + '/' + effLogo;
					}
					boolean effVideo;
					if (trackVideo != null) {
						effVideo = trackVideo;
					} else if (defaultMediaVideo != null) {
						effVideo = defaultMediaVideo;
					} else {
						boolean hintAudio = (group != null && group.toLowerCase(Locale.ROOT).contains("radio"))
								|| (playlistTitle != null && playlistTitle.toLowerCase(Locale.ROOT).contains("radio"));
						effVideo = StandaloneStreamItem.guessIsVideo(cleanUrl, !hintAudio && defaultVideo);
					}
					String sid = StandaloneStreamItem.encodeId(effVideo, name, effLogo, cleanUrl);
					ids.add(sid);
				}

				name = group = logo = null;
				trackVideo = null;
				vlcHeaders = null;
			}
		}

		return new ParsedM3u(playlistTitle, ids);
	}

	@NonNull
	public static FutureSupplier<Integer> importM3uIntoFavorites(@NonNull MediaLib mediaLib,
																 @NonNull InputStream in) {
		DefaultMediaLib lib = (DefaultMediaLib) mediaLib;
		return App.get().execute(() -> parseM3uStream(in, true))
				.then(parsed -> resolveAll(lib, parsed.standaloneIds))
				.then(items -> {
					if (items.isEmpty()) return completed(0);
					return lib.getFavorites().addItems(items).map(v -> items.size());
				});
	}

	@NonNull
	public static FutureSupplier<Integer> importM3uIntoPlaylist(@NonNull MediaLib mediaLib,
																@NonNull Playlist playlist,
																@NonNull InputStream in) {
		DefaultMediaLib lib = (DefaultMediaLib) mediaLib;
		DefaultPlaylist pl = (DefaultPlaylist) playlist;
		return App.get().execute(() -> parseM3uStream(in, false))
				.then(parsed -> resolveAll(lib, parsed.standaloneIds))
				.then(items -> {
					if (items.isEmpty()) return completed(0);
					return pl.addItems(items).map(v -> items.size());
				});
	}

	@NonNull
	public static FutureSupplier<ImportPlaylistResult> importM3uAsNewPlaylist(@NonNull MediaLib mediaLib,
																			  @Nullable String fallbackName,
																			  @NonNull InputStream in) {
		DefaultMediaLib lib = (DefaultMediaLib) mediaLib;
		return App.get().execute(() -> parseM3uStream(in, false))
				.then(parsed -> {
					if (parsed.standaloneIds.isEmpty()) {
						return completed(new ImportPlaylistResult("", 0));
					}
					String baseName = sanitizePlaylistName(
							(parsed.title != null && !parsed.title.isEmpty()) ? parsed.title : fallbackName);
					return resolveAll(lib, parsed.standaloneIds).then(items -> {
						if (items.isEmpty()) return completed(new ImportPlaylistResult("", 0));
						return lib.getPlaylists().getUnsortedChildren().main().then(existing -> {
							String uniqueName = makeUniquePlaylistName(baseName, existing);
							return lib.getPlaylists().addItem(uniqueName).then(pl -> {
								if (pl == null) return completed(new ImportPlaylistResult(uniqueName, 0));
								return ((DefaultPlaylist) pl).addItems(items)
										.map(v -> new ImportPlaylistResult(uniqueName, items.size()));
							});
						});
					});
				});
	}

	private static FutureSupplier<List<PlayableItem>> resolveAll(DefaultMediaLib lib, List<String> ids) {
		List<PlayableItem> out = new ArrayList<>(ids.size());
		return forEach(id -> StandaloneStreamItem.create(lib, id)
				.ifFail(err -> {
					Log.w(err, "Failed resolving imported stream: ", id);
					return null;
				}).map(item -> {
					if (item != null) out.add(item);
					return null;
				}), ids).main().map(v -> out);
	}

	@NonNull
	private static String sanitizePlaylistName(@Nullable String raw) {
		String s = (raw == null) ? "" : raw.trim();
		if (s.toLowerCase(Locale.ROOT).endsWith(".m3u8")) s = s.substring(0, s.length() - 5);
		else if (s.toLowerCase(Locale.ROOT).endsWith(".m3u")) s = s.substring(0, s.length() - 4);
		s = s.replace('/', '-').replace('\\', '-').trim();
		return s.isEmpty() ? "Imported Playlist" : s;
	}

	@NonNull
	private static String makeUniquePlaylistName(@NonNull String base, @NonNull List<Item> existing) {
		String candidate = base;
		for (int suffix = 2; ; suffix++) {
			boolean taken = false;
			for (Item it : existing) {
				if (it instanceof Playlist && candidate.equalsIgnoreCase(((Playlist) it).getName())) {
					taken = true;
					break;
				}
			}
			if (!taken) return candidate;
			candidate = base + " (" + suffix + ')';
		}
	}

	@NonNull
	private static String cleanLine(@Nullable String s) {
		if (s == null) return "";
		return s.replace('\r', ' ').replace('\n', ' ').trim();
	}

	@NonNull
	private static String cleanAttr(@Nullable String s) {
		return cleanLine(s).replace("\"", "");
	}

	@Nullable
	private static String trimOrNull(@Nullable String s) {
		if (s == null) return null;
		String t = s.trim();
		return t.isEmpty() ? null : t;
	}
}
