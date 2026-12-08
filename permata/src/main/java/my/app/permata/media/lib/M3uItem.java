package my.app.permata.media.lib;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedNull;
import static my.app.utils.text.TextUtils.indexOfChar;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import my.app.permata.BuildConfig;
import my.app.permata.R;
import my.app.permata.media.lib.MediaLib.BrowsableItem;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.vfs.m3u.M3uFile;
import my.app.permata.vfs.m3u.M3uFileSystem;
import my.app.utils.app.App;
import my.app.utils.async.FutureRef;
import my.app.utils.async.FutureSupplier;
import my.app.utils.collection.CollectionUtils;
import my.app.utils.log.Log;
import my.app.utils.text.SharedTextBuilder;
import my.app.utils.text.TextUtils;
import my.app.utils.vfs.VfsManager;
import my.app.utils.vfs.VirtualFile;
import my.app.utils.vfs.VirtualFolder;
import my.app.utils.vfs.VirtualResource;

/**
 * @author sklchan77
 */
public class M3uItem extends BrowsableItemBase {
	public static final String SCHEME = "m3u";
	private FutureSupplier<Uri> iconUri;
	private final FutureRef<Data> data = new FutureRef<Data>() {
		@Override
		protected FutureSupplier<Data> create() {
			return App.get().execute(M3uItem.this::parse)
					.ifFail(err -> {
						Log.e(err, "Failed to load M3U: ", getResource().getName());
						return new Data(getResource().getName(), "", emptyList(), emptyMap(), null);
					});
		}
	};

	protected M3uItem(String id, BrowsableItem parent, VirtualFile m3uFile) {
		super(id, parent, m3uFile);
	}

	private static String dedup(Map<String, String> pool, String s) {
		if (s == null) return null;
		String existing = pool.get(s);
		if (existing != null) return existing;
		pool.put(s, s);
		return s;
	}

	private Data parse() {
		String id = getId();
		VirtualFile m3uFile = (VirtualFile) getResource();
		VirtualFolder dir = m3uFile.getParent().peek();
		Map<String, M3uGroupItem> groups = new LinkedHashMap<>();
		ArrayList<M3uTrackItem> tracks = new ArrayList<>();
		Map<String, List<M3uTrackItem>> uriToTrack = new HashMap<>();
		Map<String, String> stringPool = new HashMap<>(256);
		String idPath = id.substring(getScheme().length());
		VfsManager vfs = getLib().getVfsManager();

		String m3uName = null;
		String m3uAlbum = null;
		String m3uArtist = null;
		String m3uGenre = null;
		String logoUrlBase = null;
		String cover = null;
		String catchup = null;
		String catchupDays = null;
		String catchupSource = null;
		byte m3uType = isVideo(m3uFile) ? M3uTrackItem.TYPE_VIDEO : M3uTrackItem.TYPE_UNKNOWN;

		String name = null;
		String group = null;
		String album = null;
		String artist = null;
		String genre = null;
		String logo = null;
		String tvgId = null;
		String tvgName = null;
		String trackCatchup = null;
		String trackCatchupDays = null;
		String trackCatchupSource = null;
		long duration = 0;
		byte type = M3uTrackItem.TYPE_UNKNOWN;
		boolean first = true;

		try (BufferedReader r = new BufferedReader(createReader(m3uFile))) {
			read:
			for (String l = r.readLine(); l != null; l = r.readLine()) {
				l = l.trim();

				if (l.isEmpty()) {
					continue;
				} else if (l.startsWith("#EXTM3U")) {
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

						switch (key) {
							case "logo-url":
							case "url-logo":
								logoUrlBase = dedup(stringPool, trim(l.substring(off, i)));
								break;
							case "url-epg":
							case "url-tvg":
							case "tvg-url":
							case "x-tvg-url":
								setTvgUrl(trim(l.substring(off, i)));
								break;
							case "catchup":
								catchup = trackCatchup = dedup(stringPool, trim(l.substring(off, i)));
								break;
							case "catchup-days":
								catchupDays = trackCatchupDays = dedup(stringPool, trim(l.substring(off, i)));
								break;
							case "catchup-source":
								catchupSource = trackCatchupSource = dedup(stringPool, trim(l.substring(off, i)));
								break;
						}

						off = i + 1;
					}

					continue;
				} else if (l.startsWith("#EXTINF:")) {
					first = false;
					int len = l.length();
					int i = indexOfChar(l, " \t,", 8, len);
					if (i == -1) continue;

					duration = TextUtils.toLong(l, 8, i, 0);

					if (l.charAt(i) == ',') {
						name = l.substring(i + 1);
						continue;
					}

					for (; ; ) {
						int start = i + 1;
						i = indexOfChar(l, "=,", start, len);
						if (i == -1) continue read;
						if (l.charAt(i) != '=') {
							name = l.substring(i + 1);
							continue read;
						}

						String key = l.substring(start, i).trim();
						i = l.indexOf('\"', i + 1);
						if (i == -1) continue read;

						start = i + 1;
						i = l.indexOf('\"', start);
						if (i == -1) continue read;

						switch (key) {
							case "logo":
							case "tvg-logo":
								logo = dedup(stringPool, trim(l.substring(start, i)));
								break;
							case "tvg-id":
								tvgId = dedup(stringPool, trim(l.substring(start, i)));
								break;
							case "tvg-name":
								tvgName = trim(l.substring(start, i));
								break;
							case "group-title":
								group = dedup(stringPool, trim(l.substring(start, i)));
								break;
							case "catchup":
								trackCatchup = dedup(stringPool, trim(l.substring(start, i)));
								break;
							case "tvg-rec":
							case "catchup-days":
								trackCatchupDays = dedup(stringPool, trim(l.substring(start, i)));
								break;
							case "catchup-source":
								trackCatchupSource = dedup(stringPool, trim(l.substring(start, i)));
								break;
						}
					}
				} else if (l.startsWith("#EXTGRP:")) {
					group = dedup(stringPool, trim(l.substring(8)));
					continue;
				} else if (l.startsWith("#PLAYLIST:")) {
					m3uName = trim(l.substring(10));
					continue;
				} else if (l.startsWith("#EXTALB:")) {
					if (first) m3uAlbum = dedup(stringPool, trim(l.substring(8)));
					else album = dedup(stringPool, trim(l.substring(8)));
					continue;
				} else if (l.startsWith("#EXTART:")) {
					if (first) m3uArtist = dedup(stringPool, trim(l.substring(8)));
					else artist = dedup(stringPool, trim(l.substring(8)));
					continue;
				} else if (l.startsWith("#EXTGENRE:")) {
					if (first) m3uGenre = dedup(stringPool, trim(l.substring(8)));
					else genre = dedup(stringPool, trim(l.substring(8)));
					continue;
				} else if (l.startsWith("#EXTIMG:")) {
					if (first) cover = dedup(stringPool, trim(l.substring(8)));
					else logo = dedup(stringPool, trim(l.substring(8)));
					continue;
				} else if (l.startsWith("#EXT-X-MEDIA:")) {
					byte t = 0;
					if (l.contains("TYPE=AUDIO")) t = M3uTrackItem.TYPE_AUDIO;
					else if (l.contains("TYPE=VIDEO")) t = M3uTrackItem.TYPE_VIDEO;

					if (t != 0) {
						if (first) m3uType = t;
						else type = t;
					}

					continue;
				} else if ((name == null) || l.startsWith("#")) {
					continue;
				}

				VirtualResource file = vfs.resolve(l, dir).get(null);

				if (file != null) {
					M3uTrackItem track;

					if (album == null) album = m3uAlbum;
					if (artist == null) artist = m3uArtist;
					if (genre == null) genre = m3uGenre;
					if (type == 0) type = m3uType;
					if (logo == null) logo = cover;
					else if ((logoUrlBase != null) && !logo.contains("://")) logo = dedup(stringPool, logoUrlBase + '/' + logo);
					// Avoid storing duplicate tvgName when it is identical to the channel name
					if ((tvgName != null) && tvgName.equals(name)) tvgName = null;

					if (group == null) {
						track = createTrack(this, -1, tracks.size(), idPath, file, name, album, artist,
								genre, logo, tvgId, tvgName, duration, type, trackCatchup, trackCatchupDays,
								trackCatchupSource);
						tracks.add(track);
					} else {
						M3uGroupItem g = groups.get(group);

						if (g == null) {
							g = createGroup(idPath, group, groups.size());
							groups.put(group, g);
						}

						track = createTrack(g, g.getGroupId(), g.tracks.size(), idPath, file, name, album,
								artist, genre, logo, tvgId, tvgName, duration, type, trackCatchup,
								trackCatchupDays, trackCatchupSource);
						g.tracks.add(track);
					}

					String ridStr = track.getResource().getRid().toString();
					if (ridStr.equals(l)) ridStr = l;
					CollectionUtils.compute(uriToTrack, ridStr, (u, t) -> {
						if (t == null) return Collections.singletonList(track);
						List<M3uTrackItem> values = new ArrayList<>(t.size() + 1);
						values.addAll(t);
						values.add(track);
						return values;
					});
				}

				name = group = album = artist = genre = logo = tvgId = tvgName = null;
				trackCatchup = catchup;
				trackCatchupDays = catchupDays;
				trackCatchupSource = catchupSource;
				duration = 0;
				type = 0;
			}
		} catch (Exception ex) {
			Log.e(ex, "Failed to parse m3u file: ", m3uFile);
		} finally {
			stringPool.clear();
		}

		tracks.trimToSize();
		int ngroups = groups.size();
		int ntracks = tracks.size();
		List<Item> children = new ArrayList<>(ngroups + ntracks);

		if (ngroups > 0) {
			for (M3uGroupItem g : groups.values()) {
				if (g.tracks instanceof ArrayList) {
					((ArrayList<?>) g.tracks).trimToSize();
				}
				g.init();
				children.add(g);
			}
		}

		if (ntracks > 0) {
			children.addAll(tracks);
		}

		String title = (m3uName == null) ? m3uFile.getName() : m3uName;
		String subtitle = createSubtitle(ngroups, ntracks);
		return new Data(title, subtitle, children, uriToTrack, cover);
	}

	@NonNull
	static M3uItem create(String id, BrowsableItem parent, VirtualFile m3uFile,
												DefaultMediaLib lib) {
		synchronized (lib.cacheLock()) {
			Item i = lib.getFromCache(id);

			if (i != null) {
				M3uItem c = (M3uItem) i;
				if (BuildConfig.D && !parent.equals(c.getParent())) throw new AssertionError();
				if (BuildConfig.D && !m3uFile.equals(c.getResource())) throw new AssertionError();
				return c;
			} else {
				return new M3uItem(id, parent, m3uFile);
			}
		}
	}

	static FutureSupplier<Item> create(DefaultMediaLib lib, String id) {
		assert id.startsWith(SCHEME);

		synchronized (lib.cacheLock()) {
			Item i = lib.getFromCache(id);
			if (i != null) return completed(i);
		}

		M3uFileSystem fs = M3uFileSystem.getInstance();
		return fs.getResource(fs.toRid(id.substring(SCHEME.length() + 1)))
				.ifFail(err -> {
					Log.e(err, "Failed to load resource");
					return null;
				}).main().then(r -> {
					if (r != null) return completed(create(id, lib.getFolders(), r, lib));

					SharedTextBuilder tb = SharedTextBuilder.get();
					tb.append(FileItem.SCHEME).append(id, SCHEME.length(), id.length());

					return lib.getItem(tb.releaseString()).map(i -> {
						if (!(i instanceof FileItem)) {
							Log.w("Resource not found: ", id);
							return null;
						}

						FileItem file = (FileItem) i;
						BrowsableItem parent = file.getParent();
						return create(id, parent, (VirtualFile) file.getResource(), lib);
					});
				});
	}

	static boolean isM3uFile(String name) {
		return name.endsWith(".m3u");
	}

	protected FutureRef<Data> getData() {
		return data;
	}

	protected String getScheme() {
		return SCHEME;
	}

	protected M3uGroupItem createGroup(String idPath, String name, int groupId) {
		SharedTextBuilder tb = SharedTextBuilder.get();
		tb.append(M3uGroupItem.SCHEME).append(':').append(groupId).append(idPath).append(':').append(name);
		return new M3uGroupItem(tb.releaseString(), this, name, groupId);
	}

	protected M3uTrackItem createTrack(BrowsableItem parent, int groupNumber, int trackNumber,
																		 String idPath, VirtualResource file, String name, String album,
																		 String artist, String genre, String logo, String tvgId,
																		 String tvgName, long duration, byte type,
																		 String catchup, String catchupDays, String catchupSource) {
		SharedTextBuilder tb = SharedTextBuilder.get();
		tb.append(M3uTrackItem.SCHEME).append(':').append(groupNumber).append(':')
				.append(trackNumber).append(idPath).append(':').append(file.getRid());
		return new M3uTrackItem(tb.releaseString(), parent, trackNumber, file, name, album, artist,
				genre, logo, tvgId, tvgName, duration, type);
	}

	protected String createSubtitle(int ngroups, int ntracks) {
		return getLib().getContext().getResources().getString(R.string.folder_subtitle,
				ntracks, ngroups);
	}

	@NonNull
	@Override
	public String getName() {
		Data d = getData().get().peek();
		return (d == null) || (d.name == null) ? super.getName() : d.name;
	}

	@NonNull
	@Override
	public FutureSupplier<Uri> getIconUri() {
		if (iconUri == null) {
			return getData().get().then(d -> {
				if (d.cover == null) {
					return iconUri = completedNull();
				} else if (d.cover.contains(":/")) {
					return iconUri = completed(Uri.parse(d.cover));
				} else {
					return getResource().getParent().then(folder -> {
						if (folder == null) return iconUri = completedNull();
						return getLib().getVfsManager().resolve(d.cover, folder).then(file ->
								iconUri = (file != null) ? completed(file.getRid().toAndroidUri()) : completedNull());
					});
				}
			});
		}

		return iconUri;
	}

	public FutureSupplier<? extends M3uTrackItem> getTrack(int id) {
		return getData().get().map(d -> {
			for (Item c : d.items) {
				if (c instanceof M3uTrackItem) {
					M3uTrackItem t = (M3uTrackItem) c;
					if (t.getTrackNumber() == id) return t;
				}
			}
			return null;
		});
	}

	public FutureSupplier<? extends M3uTrackItem> getTrack(int gid, int tid, @Nullable String uri) {
		if (uri != null) {
			return getData().get().then(d -> {
				List<M3uTrackItem> tracks = d.uriToTrack.get(uri);
				if (tracks == null) return getTrack(gid, tid, null).cast();
				for (M3uTrackItem t : tracks) {
					if (t.getTrackNumber() == tid) return completed(t);
				}
				return completed(tracks.get(0));
			});
		}
		if (gid == -1) return getTrack(tid);
		return getGroup(gid, null).map(g -> (g != null) ? g.getTrack(tid) : null);
	}

	public FutureSupplier<? extends M3uGroupItem> getGroup(int id, @Nullable String name) {
		return getData().get().map(d -> {
			M3uGroupItem group = null;

			for (Item c : d.items) {
				if (c instanceof M3uGroupItem) {
					M3uGroupItem g = (M3uGroupItem) c;
					if (g.getGroupId() == id) {
						if ((name == null) || name.equals(g.getName())) return g;
						group = g;
						break;
					}
				}
			}

			if (name == null) return null;

			for (Item c : d.items) {
				if (c instanceof M3uGroupItem) {
					M3uGroupItem g = (M3uGroupItem) c;
					if (name.equals(g.getName())) return g;
				}
			}

			return group;
		});
	}

	@Override
	public int getIcon() {
		return R.drawable.m3u;
	}

	@Override
	public FutureSupplier<List<Item>> listChildren() {
		return getData().get().map(d -> d.items);
	}

	@Override
	protected FutureSupplier<String> buildSubtitle() {
		return getData().get().map(d -> d.subtitle);
	}

	@NonNull
	@Override
	public FutureSupplier<Void> refresh() {
		FutureRef<Data> ref = getData();
		if (ref.peek() == null) return super.refresh();

		return ref.get().main().then(d -> {
			ref.clear();
			DefaultMediaLib lib = (DefaultMediaLib) getLib();

			synchronized (lib.cacheLock()) {
				lib.removeFromCache(this);

				for (Item i : d.items) {
					if (i instanceof M3uGroupItem) {
						for (M3uTrackItem t : ((M3uGroupItem) i).tracks) {
							lib.removeFromCache(t);
						}
					}

					lib.removeFromCache(i);
				}
			}

			return super.refresh();
		});
	}

	protected Reader createReader(VirtualFile f) throws IOException {
		InputStream in = f.getInputStream().asInputStream();
		String enc = null;
		String cs = null;

		if (f instanceof M3uFile) {
			M3uFile m3u = (M3uFile) f;
			enc = m3u.getContentEncoding();
			cs = m3u.getCharacterEncoding();
		}

		if (enc != null) {
			if ("gzip".equals(enc)) {
				in = new GZIPInputStream(in);
			} else if ("deflate".equals(enc)) {
				in = new InflaterInputStream(in);
			} else {
				throw new IOException("Unsupported content encoding: " + enc);
			}
		}

		return new InputStreamReader(in, (cs == null) ? "UTF-8" : cs);
	}

	protected void setTvgUrl(String url) {
	}

	private boolean isVideo(VirtualFile f) {
		return (f instanceof M3uFile) && ((M3uFile) f).isVideo();
	}

	private static String trim(String s) {
		return (s == null) || (s = s.trim()).isEmpty() ? null : s;
	}

	protected static final class Data {
		protected final String name;
		protected final String subtitle;
		protected final List<Item> items;
		protected final Map<String, List<M3uTrackItem>> uriToTrack;
		protected final String cover;

		Data(String name, String subtitle, List<Item> items, Map<String, List<M3uTrackItem>> uriToTrack, String cover) {
			this.name = name;
			this.subtitle = subtitle;
			this.items = items;
			this.uriToTrack = uriToTrack;
			this.cover = cover;
		}
	}
}
