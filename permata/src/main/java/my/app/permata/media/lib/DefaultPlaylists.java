package my.app.permata.media.lib;

import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedNull;
import static my.app.utils.async.Completed.completedVoid;
import static my.app.utils.async.Completed.failed;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

import my.app.permata.R;
import my.app.permata.media.lib.MediaLib.BrowsableItem;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.lib.MediaLib.Playlist;
import my.app.permata.media.lib.MediaLib.Playlists;
import my.app.permata.media.pref.BrowsableItemPrefs;
import my.app.permata.media.pref.PlaylistsPrefs;
import my.app.permata.vfs.m3u.M3uFile;
import my.app.permata.vfs.m3u.M3uFileSystem;
import my.app.utils.async.Async;
import my.app.utils.async.FutureSupplier;
import my.app.utils.collection.CollectionUtils;
import my.app.utils.holder.Holder;
import my.app.utils.log.Log;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.text.SharedTextBuilder;

/**
 * @author sklchan77
 */
class DefaultPlaylists extends ItemContainer<Playlist> implements Playlists, PlaylistsPrefs {
	static final String ID = "Playlists";
	static final String SCHEME = "playlist";
	private static final String SEED_PREFS = "permata_default_m3u_seed";
	private static final String KEY_DEFAULT_RADIO_SEEDED = "default_radio_seeded_v1";
	private static final String KEY_RESEED_RADIO_REQUESTED = "reseed_radio_requested";
	private static final String KEY_DEFAULT_RADIO_M3U_ID = "default_radio_m3u_id";
	private static final String DEFAULT_RADIO_ASSET = "default_m3u/permata_default_radio.m3u";
	private static final String DEFAULT_RADIO_NAME = "Permata Default Radio";
	private final DefaultMediaLib lib;
	private volatile boolean defaultRadioChecked;
	private FutureSupplier<Void> defaultRadioSeedFuture;

	public DefaultPlaylists(DefaultMediaLib lib) {
		super(ID, null, null);
		this.lib = lib;
	}

	@Override
	protected FutureSupplier<String> buildTitle() {
		return completed(getLib().getContext().getString(R.string.playlists));
	}

	@Override
	protected FutureSupplier<String> buildSubtitle() {
		return completed("");
	}

	@NonNull
	@Override
	public DefaultMediaLib getLib() {
		return lib;
	}

	@Override
	public BrowsableItem getParent() {
		return null;
	}

	@NonNull
	@Override
	public PreferenceStore getParentPreferenceStore() {
		return getLib();
	}

	@NonNull
	@Override
	public BrowsableItem getRoot() {
		return this;
	}

	@NonNull
	@Override
	public BrowsableItemPrefs getPrefs() {
		return this;
	}

	private FutureSupplier<Void> ensureDefaultRadioSeeded() {
		Context ctx = getLib().getContext();
		SharedPreferences sp = ctx.getSharedPreferences(SEED_PREFS, Context.MODE_PRIVATE);
		boolean reseedRequested = sp.getBoolean(KEY_RESEED_RADIO_REQUESTED, false);
		if (defaultRadioChecked && !reseedRequested) return completedVoid();

		synchronized (this) {
			reseedRequested = sp.getBoolean(KEY_RESEED_RADIO_REQUESTED, false);
			if (defaultRadioChecked && !reseedRequested) return completedVoid();
			if (defaultRadioSeedFuture != null) return defaultRadioSeedFuture;

			if (!reseedRequested && sp.getBoolean(KEY_DEFAULT_RADIO_SEEDED, false)) {
				defaultRadioChecked = true;
				return completedVoid();
			}

			File dir = new File(ctx.getFilesDir(), "default_m3u");
			if (!dir.exists() && !dir.mkdirs()) {
				Log.w("Failed to create default_m3u directory for Radio playlist");
				sp.edit().putBoolean(KEY_RESEED_RADIO_REQUESTED, false).apply();
				return completedVoid();
			}
			File target = new File(dir, "permata_default_radio.m3u");

			try (InputStream in = ctx.getAssets().open(DEFAULT_RADIO_ASSET);
				 OutputStream out = new FileOutputStream(target)) {
				byte[] buf = new byte[8192];
				int n;
				while ((n = in.read(buf)) != -1) {
					out.write(buf, 0, n);
				}
				out.flush();
			} catch (Exception ex) {
				Log.w(ex, "Default Radio M3U asset not bundled or unreadable: ", DEFAULT_RADIO_ASSET);
				sp.edit().putBoolean(KEY_RESEED_RADIO_REQUESTED, false).apply();
				return completedVoid();
			}

			if (!target.isFile() || target.length() == 0) {
				sp.edit().putBoolean(KEY_RESEED_RADIO_REQUESTED, false).apply();
				return completedVoid();
			}

			final boolean isReseed = reseedRequested;
			final String prevM3uHostId = sp.getString(KEY_DEFAULT_RADIO_M3U_ID, null);
			M3uFileSystem m3uFs = M3uFileSystem.getInstance();
			M3uFile m3uFile = m3uFs.createLocalFile(DEFAULT_RADIO_NAME, target.getAbsolutePath(), false);
			String newM3uHostId = m3uFs.toId(m3uFile.getRid());
			String m3uId = M3uItem.SCHEME + ':' + newM3uHostId;
			M3uItem m3uItem = M3uItem.create(m3uId, getLib().getFolders(), m3uFile, getLib());

			defaultRadioSeedFuture = m3uItem.listChildren().main().map(items -> {
				List<String> trackIds = new ArrayList<>();
				for (Item it : items) {
					if (it instanceof M3uGroupItem) {
						for (M3uTrackItem t : ((M3uGroupItem) it).tracks) {
							trackIds.add(t.getOrigId());
						}
					} else if (it instanceof PlayableItem) {
						trackIds.add(((PlayableItem) it).getOrigId());
					}
				}

				if (trackIds.isEmpty()) {
					Log.w("Default Radio M3U parsed 0 tracks: ", target.getAbsolutePath());
					m3uFile.delete();
					sp.edit().putBoolean(KEY_RESEED_RADIO_REQUESTED, false).apply();
					synchronized (DefaultPlaylists.this) {
						defaultRadioSeedFuture = null;
					}
					return (Void) null;
				}

				int[] oldIds = getPlaylistIdsPref();
				DefaultPlaylist existingDefault = null;
				for (int existingId : oldIds) {
					SharedTextBuilder etb = SharedTextBuilder.get();
					etb.append(SCHEME).append(':').append(existingId).append(':');
					DefaultPlaylist existing = DefaultPlaylist.create(etb.releaseString(), this, existingId, getLib());
					if (DEFAULT_RADIO_NAME.equals(existing.getName())) {
						existingDefault = existing;
						break;
					}
				}

				if (existingDefault != null) {
					if (isReseed) {
						existingDefault.setPlaylistItemsPref(trackIds.toArray(new String[0]));
						existingDefault.refresh();
					}
				} else {
					int playlistId = getPlaylistsCounterPref() + 1;
					SharedTextBuilder tb = SharedTextBuilder.get();
					tb.append(SCHEME).append(':').append(playlistId).append(':');
					DefaultPlaylist pl = DefaultPlaylist.create(tb.releaseString(), this, playlistId, getLib());
					setPlaylistsCounterPref(playlistId);
					pl.setPlaylistNamePref(DEFAULT_RADIO_NAME);
					pl.setPlaylistItemsPref(trackIds.toArray(new String[0]));

					int[] newIds = Arrays.copyOf(oldIds, oldIds.length + 1);
					newIds[oldIds.length] = playlistId;
					setPlaylistIdsPref(newIds);
				}

				if (prevM3uHostId != null && !prevM3uHostId.equals(newM3uHostId)) {
					try {
						new M3uFile(m3uFs.toRid(prevM3uHostId)).delete();
					} catch (Exception ignored) {
					}
				}

				sp.edit()
						.putBoolean(KEY_DEFAULT_RADIO_SEEDED, true)
						.putBoolean(KEY_RESEED_RADIO_REQUESTED, false)
						.putString(KEY_DEFAULT_RADIO_M3U_ID, newM3uHostId)
						.apply();
				synchronized (DefaultPlaylists.this) {
					defaultRadioChecked = true;
					defaultRadioSeedFuture = null;
				}
				Log.i("Seeded/reseeded default playlist: ", DEFAULT_RADIO_NAME, " (", trackIds.size(), " tracks)");
				return (Void) null;
			}).ifFail(err -> {
				Log.e(err, "Failed to seed default radio playlist");
				m3uFile.delete();
				sp.edit().putBoolean(KEY_RESEED_RADIO_REQUESTED, false).apply();
				synchronized (DefaultPlaylists.this) {
					defaultRadioSeedFuture = null;
				}
				return null;
			});

			return defaultRadioSeedFuture;
		}
	}

	private List<Item> buildChildrenList() {
		int[] ids = getPlaylistIdsPref();
		DefaultMediaLib lib = getLib();
		List<Item> children = new ArrayList<>(ids.length);

		for (int id : ids) {
			SharedTextBuilder tb = SharedTextBuilder.get();
			tb.append(SCHEME).append(':').append(id).append(':');
			children.add(DefaultPlaylist.create(tb.releaseString(), this, id, lib));
		}

		return children;
	}

	@Override
	public FutureSupplier<List<Item>> listChildren() {
		SharedPreferences sp = getLib().getContext().getSharedPreferences(SEED_PREFS, Context.MODE_PRIVATE);
		if (defaultRadioChecked && !sp.getBoolean(KEY_RESEED_RADIO_REQUESTED, false)) {
			return completed(buildChildrenList());
		}
		return ensureDefaultRadioSeeded().main().map(v -> buildChildrenList());
	}

	@Override
	FutureSupplier<Item> getItem(String id) {
		assert id.startsWith(SCHEME);
		FutureSupplier<Item> none = completedNull();
		Holder<FutureSupplier<Item>> h = new Holder<>(none);

		return list().then(playlists -> {
			if (playlists.isEmpty()) return completedNull();
			Iterator<Playlist> plIt = playlists.iterator();

			return Async.iterate(() -> {
				if ((h.value != none) || !plIt.hasNext()) return null;
				Playlist pl = plIt.next();
				if (!id.startsWith(pl.getId())) return completedNull();
				if (id.equals(pl.getId())) return h.value = completed(pl);

				return pl.getUnsortedChildren().then(children -> {
					if (children.isEmpty()) return completedNull();
					Iterator<Item> chIt = children.iterator();

					return Async.iterate(() -> {
						if ((h.value != none) || !chIt.hasNext()) return null;
						Item c = chIt.next();
						if (id.equals(c.getId())) return h.value = completed(c);
						return completedNull();
					});
				});
			});
		}).then(v -> h.value);
	}

	@Override
	public boolean isPlaylistsItemId(String id) {
		return isChildItemId(id);
	}

	@Override
	public FutureSupplier<Playlist> addItem(CharSequence name) {
		String n = name.toString().trim();

		if (n.isEmpty() || (n.indexOf('/') != -1)) {
			Context ctx = getLib().getContext();
			String err = ctx.getResources().getString(R.string.err_invalid_playlist_name, n);
			return failed(new IllegalArgumentException(err));
		}

		return list().then(list -> {
			if (CollectionUtils.contains(list, c -> n.equals(((Playlist) c).getName()))) {
				Context ctx = getLib().getContext();
				String err = ctx.getResources().getString(R.string.err_playlist_exists, n);
				return failed(new IllegalArgumentException(err));
			}

			int playlistId = getPlaylistsCounterPref() + 1;
			SharedTextBuilder tb = SharedTextBuilder.get();
			tb.append(SCHEME).append(':').append(playlistId).append(':');
			DefaultPlaylist pl = DefaultPlaylist.create(tb.releaseString(), this, playlistId, getLib());
			setPlaylistsCounterPref(playlistId);
			pl.setPlaylistNamePref(n);
			return super.addItem(pl).map(v -> pl);
		});
	}

	@Override
	protected String getScheme() {
		return SCHEME;
	}

	@Override
	public FutureSupplier<Void> addItem(Playlist i) {
		throw new UnsupportedOperationException();
	}

	@Override
	public FutureSupplier<Void> addItems(List<Playlist> items) {
		throw new UnsupportedOperationException();
	}

	@Override
	protected void saveChildren(List<Playlist> children) {
		setPlaylistIdsPref(CollectionUtils.map(children, (i, t, a) -> a[i] = ((DefaultPlaylist) t).getPlaylistId(), int[]::new));
	}

	@Override
	public boolean getTitleSeqNumPref() {
		return false;
	}

	@Override
	protected void itemAdded(Playlist i) {
		getLib().getAtvInterface(a -> a.addChannel(i));
	}

	@Override
	protected void itemRemoved(Playlist i) {
		super.itemRemoved(i);
		getLib().getAtvInterface(a -> a.removeChannel(i));
	}
}
