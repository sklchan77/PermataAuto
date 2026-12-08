package my.app.permata.media.lib;

import static my.app.permata.util.Utils.isVideoMimeType;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedNull;
import static my.app.utils.io.FileUtils.getFileExtension;
import static my.app.utils.io.FileUtils.getMimeTypeFromExtension;

import android.net.Uri;
import android.support.v4.media.MediaMetadataCompat;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.Locale;

import my.app.permata.R;
import my.app.permata.media.engine.MetadataBuilder;
import my.app.permata.media.lib.MediaLib.BrowsableItem;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.utils.async.FutureSupplier;
import my.app.utils.function.Supplier;
import my.app.utils.log.Log;
import my.app.utils.net.http.HttpFileDownloader;
import my.app.utils.text.SharedTextBuilder;
import my.app.utils.vfs.VirtualResource;

/**
 * Self-contained network stream item (scheme: {@code stream:}) that embeds
 * type, title, logo URL, and stream URL directly in its item ID so Favorites
 * and Playlists require zero external TV/M3U source references and can be
 * shared freely between users.
 *
 * Format: {@code stream:<v|a>|<urlEncodedName>|<urlEncodedLogo>|<streamUrl>}
 */
public class StandaloneStreamItem extends PlayableItemBase {
	public static final String SCHEME = "stream";
	static final String SCHEME_PREFIX = SCHEME + ':';

	private final String name;
	@Nullable
	private final String logo;
	private final boolean video;
	private final String streamUrl;

	private StandaloneStreamItem(String id, BrowsableItem parent, VirtualResource file,
								 String name, @Nullable String logo, boolean video, String streamUrl) {
		super(id, parent, file);
		this.name = (name != null && !name.isEmpty()) ? name : deriveNameFromUrl(streamUrl);
		this.logo = (logo != null && !logo.isEmpty()) ? logo : null;
		this.video = video;
		this.streamUrl = streamUrl;
	}

	static final class Parsed {
		final boolean video;
		final String name;
		@Nullable
		final String logo;
		final String url;

		Parsed(boolean video, String name, @Nullable String logo, String url) {
			this.video = video;
			this.name = name;
			this.logo = logo;
			this.url = url;
		}
	}

	public static boolean isStandaloneUrl(@Nullable String url) {
		if (url == null || url.isEmpty()) return false;
		String l = url.toLowerCase(Locale.ROOT);
		return l.startsWith("http://")
				|| l.startsWith("https://")
				|| l.startsWith("rtsp://")
				|| l.startsWith("rtmp://")
				|| l.startsWith("rtmps://")
				|| l.startsWith("mms://")
				|| l.startsWith("mmsh://")
				|| l.startsWith("udp://")
				|| l.startsWith("rtp://");
	}

	@NonNull
	public static String encodeId(boolean video, @Nullable String name,
								  @Nullable String logo, @NonNull String streamUrl) {
		String cleanName = (name != null) ? name.trim() : "";
		if (cleanName.isEmpty()) cleanName = deriveNameFromUrl(streamUrl);
		String cleanLogo = sanitizeLogoUrl(logo);
		return SCHEME_PREFIX
				+ (video ? 'v' : 'a')
				+ '|' + percentEncode(cleanName)
				+ '|' + percentEncode(cleanLogo)
				+ '|' + streamUrl.trim();
	}

	@Nullable
	static Parsed parseId(@Nullable String id) {
		if (id == null || !id.startsWith(SCHEME_PREFIX)) return null;
		int p1 = id.indexOf('|', SCHEME_PREFIX.length());
		if (p1 == -1) return null;
		int p2 = id.indexOf('|', p1 + 1);
		if (p2 == -1) return null;
		int p3 = id.indexOf('|', p2 + 1);
		if (p3 == -1) return null;

		String typeTok = id.substring(SCHEME_PREFIX.length(), p1);
		boolean video = !"a".equalsIgnoreCase(typeTok);
		String name = percentDecode(id.substring(p1 + 1, p2));
		String logo = sanitizeLogoUrl(percentDecode(id.substring(p2 + 1, p3)));
		String url = id.substring(p3 + 1).trim();
		if (url.isEmpty()) return null;
		if (name.isEmpty()) name = deriveNameFromUrl(url);
		return new Parsed(video, name, logo.isEmpty() ? null : logo, url);
	}

	@NonNull
	public static FutureSupplier<StandaloneStreamItem> create(@NonNull DefaultMediaLib lib, @NonNull String id) {
		synchronized (lib.cacheLock()) {
			Item cached = lib.getFromCache(id);
			if (cached instanceof StandaloneStreamItem) {
				return completed((StandaloneStreamItem) cached);
			}
		}

		Parsed parsed = parseId(id);
		if (parsed == null) {
			Log.w("Invalid standalone stream id: ", id);
			return completedNull();
		}

		return lib.getVfsManager().resolve(parsed.url, null).map(file -> {
			if (file == null) {
				Log.w("Unable to resolve standalone stream URL: ", parsed.url);
				return null;
			}
			synchronized (lib.cacheLock()) {
				Item cached = lib.getFromCache(id);
				if (cached instanceof StandaloneStreamItem) {
					return (StandaloneStreamItem) cached;
				}
				return new StandaloneStreamItem(id, lib.getFolders(), file,
						parsed.name, parsed.logo, parsed.video, parsed.url);
			}
		});
	}

	/**
	 * Converts a network-stream {@link PlayableItem} (such as {@code TvM3uTrackItem}
	 * or {@code M3uTrackItem}) into a self-contained {@link StandaloneStreamItem}.
	 * Local files and non-network VFS resources are returned unchanged.
	 */
	@NonNull
	static PlayableItem fromPlayable(@NonNull DefaultMediaLib lib, @NonNull PlayableItem pi) {
		if (pi instanceof StandaloneStreamItem) return pi;
		String origId = pi.getOrigId();
		if (origId != null && origId.startsWith(SCHEME_PREFIX)) return pi;

		VirtualResource res = pi.getResource();
		if (res == null) return pi;
		String url = res.getRid().toString();
		if (!isStandaloneUrl(url)) return pi;

		String name = pi.getName();
		String logo = extractLogo(pi);
		boolean video = pi.isVideo();
		String sid = encodeId(video, name, logo, url);

		synchronized (lib.cacheLock()) {
			Item cached = lib.getFromCache(sid);
			if (cached instanceof StandaloneStreamItem) {
				return (StandaloneStreamItem) cached;
			}
			return new StandaloneStreamItem(sid, lib.getFolders(), res, name, logo, video, url);
		}
	}

	/**
	 * Recovers a playable {@link StandaloneStreamItem} from a legacy reference ID
	 * (such as {@code tvm3ut:4:0:11:https://...} or {@code m3ut:0:1:2:https://...})
	 * when the original TV/M3U source is missing on the device (e.g. imported backup).
	 */
	@NonNull
	static FutureSupplier<StandaloneStreamItem> createFallbackFromLegacyId(
			@NonNull DefaultMediaLib lib, @Nullable String legacyId) {
		if (legacyId == null || legacyId.isEmpty()) return completedNull();
		if (legacyId.startsWith(SCHEME_PREFIX)) return create(lib, legacyId);

		int urlIdx = findNetworkUrlIndex(legacyId);
		if (urlIdx < 0) return completedNull();

		String url = legacyId.substring(urlIdx).trim();
		if (!isStandaloneUrl(url)) return completedNull();

		boolean video = legacyId.startsWith("tvm3ut:") || guessIsVideo(url, true);
		String name = deriveNameFromUrl(url);
		String sid = encodeId(video, name, null, url);
		return create(lib, sid);
	}

	@Nullable
	public static String getStreamUrl(@Nullable Item item) {
		if (item == null) return null;
		if (item instanceof StandaloneStreamItem) return ((StandaloneStreamItem) item).streamUrl;
		if (item instanceof PlayableItem) {
			PlayableItem pi = (PlayableItem) item;
			String origId = pi.getOrigId();
			if (origId != null && origId.startsWith(SCHEME_PREFIX)) {
				Parsed p = parseId(origId);
				if (p != null) return p.url;
			}
			VirtualResource res = pi.getResource();
			if (res != null) {
				String u = res.getRid().toString();
				if (isStandaloneUrl(u)) return u;
			}
		}
		return null;
	}

	@Nullable
	static String extractLogo(@Nullable PlayableItem pi) {
		if (pi == null) return null;
		if (pi instanceof StandaloneStreamItem) return ((StandaloneStreamItem) pi).logo;

		String origId = pi.getOrigId();
		if (origId != null && origId.startsWith(SCHEME_PREFIX)) {
			Parsed p = parseId(origId);
			if (p != null) return p.logo;
		}

		if (pi instanceof M3uTrackItem) {
			String l = sanitizeLogoUrl(((M3uTrackItem) pi).getLogo());
			if (!l.isEmpty()) return l;
		}

		MediaMetadataCompat md = pi.getMediaData().peek();
		if (md != null) {
			String[] keys = new String[]{
					MediaMetadataCompat.METADATA_KEY_ART_URI,
					MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI,
					MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI
			};
			for (String k : keys) {
				String l = sanitizeLogoUrl(md.getString(k));
				if (!l.isEmpty()) return l;
			}
		}
		return null;
	}

	static boolean guessIsVideo(@NonNull String url, boolean defaultVideo) {
		String l = url.toLowerCase(Locale.ROOT);
		int q = l.indexOf('?');
		String clean = (q > 0) ? l.substring(0, q) : l;

		if (clean.endsWith(".mp3") || clean.endsWith(".aac") || clean.endsWith(".ogg")
				|| clean.endsWith(".opus") || clean.endsWith(".flac") || clean.endsWith(".m4a")
				|| clean.endsWith(".wav") || clean.endsWith(".pls")) {
			return false;
		}
		if (l.contains("streamtheworld.com") || l.contains("stream.rcs.revma.com")
				|| l.contains("somafm.com") || l.contains("radioparadise.com")
				|| l.contains("icecast.") || l.contains("bbcmedia.co.uk")
				|| l.contains("stream.srg-ssr.ch") || l.contains("streamguys1.com")) {
			return false;
		}
		if (clean.endsWith(".m3u8") || clean.endsWith(".mpd") || clean.endsWith(".ts")
				|| clean.endsWith(".mp4") || clean.endsWith(".mkv")) {
			return true;
		}
		String ext = getFileExtension(clean);
		if (ext != null) {
			String mime = getMimeTypeFromExtension(ext);
			if (mime != null) {
				if (isVideoMimeType(mime)) return true;
				if (mime.startsWith("audio/")) return false;
			}
		}
		return defaultVideo;
	}

	@NonNull
	static String deriveNameFromUrl(@NonNull String url) {
		try {
			Uri u = Uri.parse(url);
			String path = u.getPath();
			if (path != null) {
				String[] segs = path.split("/");
				for (int i = segs.length - 1; i >= 0; i--) {
					String s = segs[i];
					if (s == null || s.isEmpty()) continue;
					String low = s.toLowerCase(Locale.ROOT);
					if (low.equals("playlist.m3u8") || low.equals("index.m3u8")
							|| low.equals("master.m3u8") || low.equals("manifest.mpd")
							|| low.equals("manifest.m3u8") || low.equals("main.m3u8")
							|| low.equals("prog_index.m3u8") || low.equals("hls")
							|| low.equals("live") || low.equals("playlist")) {
						continue;
					}
					int dot = s.lastIndexOf('.');
					if (dot > 0) s = s.substring(0, dot);
					if (s.startsWith("smil:")) s = s.substring(5);
					s = s.replace('_', ' ').replace('-', ' ').trim();
					if (s.length() >= 2 && s.length() <= 48) return s;
				}
			}
			String host = u.getHost();
			if (host != null && !host.isEmpty()) return host;
		} catch (Exception ignored) {
		}
		return "Live Stream";
	}

	private static int findNetworkUrlIndex(@NonNull String s) {
		String[] schemes = new String[]{"https://", "http://", "rtsp://", "rtmp://", "rtmps://", "mms://", "mmsh://"};
		int best = -1;
		for (String sc : schemes) {
			int idx = s.indexOf(sc);
			if (idx >= 0 && (best == -1 || idx < best)) best = idx;
		}
		return best;
	}

	@NonNull
	private static String sanitizeLogoUrl(@Nullable String logo) {
		if (logo == null) return "";
		String t = logo.trim();
		String low = t.toLowerCase(Locale.ROOT);
		if (low.startsWith("http://") || low.startsWith("https://")) return t;
		return "";
	}

	@NonNull
	private static String percentEncode(@Nullable String s) {
		if (s == null || s.isEmpty()) return "";
		try {
			return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
		} catch (UnsupportedEncodingException ex) {
			return "";
		}
	}

	@NonNull
	private static String percentDecode(@Nullable String s) {
		if (s == null || s.isEmpty()) return "";
		try {
			return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
		} catch (Exception ex) {
			return s;
		}
	}

	@NonNull
	@Override
	public String getName() {
		return name;
	}

	@Nullable
	public String getLogo() {
		return logo;
	}

	@NonNull
	public String getStreamUrl() {
		return streamUrl;
	}

	@Override
	public boolean isVideo() {
		return video;
	}

	@Override
	public boolean isStream() {
		return true;
	}

	@Override
	public boolean isSeekable() {
		return false;
	}

	@Nullable
	@Override
	public String getUserAgent() {
		Supplier<String> def = HttpFileDownloader.AGENT.getDefaultValue();
		String ua = (def != null) ? def.get() : null;
		if ((ua != null) && !(ua = ua.trim()).isEmpty()) return ua;
		return "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";
	}

	@Override
	public int getIcon() {
		return video ? R.drawable.tv : super.getIcon();
	}

	@NonNull
	@Override
	protected FutureSupplier<MediaMetadataCompat> loadMeta() {
		return buildMeta(new MetadataBuilder());
	}

	@NonNull
	@Override
	protected FutureSupplier<MediaMetadataCompat> buildMeta(MetadataBuilder meta) {
		meta.putString(MediaMetadataCompat.METADATA_KEY_TITLE, name);
		if (logo != null) meta.setImageUri(logo);
		return super.buildMeta(meta);
	}

	@Override
	protected String buildSubtitle(MediaMetadataCompat md, SharedTextBuilder tb) {
		return "";
	}

	@Override
	public String getOrigId() {
		String id = getId();
		if (id.startsWith(SCHEME_PREFIX)) return id;
		int idx = id.indexOf(SCHEME_PREFIX);
		return (idx >= 0) ? id.substring(idx) : id;
	}
}
