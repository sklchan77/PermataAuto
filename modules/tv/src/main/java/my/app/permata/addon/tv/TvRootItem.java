package my.app.permata.addon.tv;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import my.app.permata.addon.tv.m3u.TvM3uEpgItem;
import my.app.permata.addon.tv.m3u.TvM3uFile;
import my.app.permata.addon.tv.m3u.TvM3uFileSystem;
import my.app.permata.addon.tv.m3u.TvM3uFileSystemProvider;
import my.app.permata.addon.tv.m3u.TvM3uGroupItem;
import my.app.permata.addon.tv.m3u.TvM3uItem;
import my.app.permata.addon.tv.m3u.TvM3uTrackItem;
import my.app.permata.media.lib.DefaultM3uCatalog;
import my.app.permata.media.lib.DefaultMediaLib;
import my.app.permata.media.lib.ItemContainer;
import my.app.permata.media.lib.MediaLib;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.utils.async.FutureSupplier;
import my.app.utils.collection.CollectionUtils;
import my.app.utils.function.IntSupplier;
import my.app.utils.function.Supplier;
import my.app.utils.log.Log;
import my.app.utils.pref.PreferenceStore;

import static my.app.utils.async.Async.forEach;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedVoid;
import static my.app.utils.collection.CollectionUtils.contains;

/**
 * @author sklchan77
 */
public class TvRootItem extends ItemContainer<TvM3uItem> implements TvItem {
	public static final String ID = "TV";
	private static final String SEED_PREFS = "permata_default_m3u_seed";
	private static final String KEY_DEFAULT_TV_SEEDED = "default_tv_seeded_v1";
	private static final String KEY_RESEED_TV_REQUESTED = "reseed_tv_requested";
	private static final String KEY_DEFAULT_TV_SRC_ID = "default_tv_src_id";
	private static final String DEFAULT_TV_ASSET = "default_m3u/permata_default_tv.m3u";
	private static final String DEFAULT_TV_NAME = "Permata Default TV";
	private static final Pref<IntSupplier> SOURCE_COUNTER = Pref.i("SOURCE_COUNTER", 0).withInheritance(false);
	private static final Pref<Supplier<int[]>> SOURCE_IDS = Pref.ia("SOURCE_IDS", () -> new int[0]).withInheritance(false);
	private final DefaultMediaLib lib;
	private volatile boolean defaultTvChecked;

	public TvRootItem(DefaultMediaLib lib) {
		super(ID, null, null);
		this.lib = lib;
	}

	@Nullable
	public FutureSupplier<? extends Item> getItem(@Nullable String scheme, String id) {
		if (scheme == null) return ID.equals(id) ? completed(this) : null;

		switch (scheme) {
			case TvM3uItem.SCHEME:
				return create(toSourceId(id));
			case TvM3uGroupItem.SCHEME:
				return TvM3uGroupItem.create(this, id);
			case TvM3uTrackItem.SCHEME:
				return TvM3uTrackItem.create(this, id);
			case TvM3uEpgItem.SCHEME:
				return TvM3uEpgItem.create(this, id);
			default:
				return null;
		}
	}


	@Override
	protected FutureSupplier<String> buildTitle() {
		return completed(getLib().getContext().getString(my.app.permata.R.string.addon_name_tv));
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
	public MediaLib.BrowsableItem getParent() {
		return null;
	}

	@NonNull
	@Override
	public PreferenceStore getParentPreferenceStore() {
		return getLib();
	}

	@NonNull
	@Override
	public MediaLib.BrowsableItem getRoot() {
		return this;
	}

	@Override
	public boolean sortChildrenEnabled() {
		return false;
	}

	@Override
	public boolean getTitleSeqNumPref() {
		return false;
	}

	private void ensureDefaultTvSourceSeeded() {
		Context ctx = getLib().getContext();
		SharedPreferences sp = ctx.getSharedPreferences(SEED_PREFS, Context.MODE_PRIVATE);
		boolean reseedRequested = sp.getBoolean(KEY_RESEED_TV_REQUESTED, false);
		if (defaultTvChecked && !reseedRequested) return;

		synchronized (this) {
			reseedRequested = sp.getBoolean(KEY_RESEED_TV_REQUESTED, false);
			if (defaultTvChecked && !reseedRequested) return;
			if (!reseedRequested && sp.getBoolean(KEY_DEFAULT_TV_SEEDED, false)) {
				defaultTvChecked = true;
				return;
			}

			File dir = new File(ctx.getFilesDir(), "default_m3u");
			if (!dir.exists() && !dir.mkdirs()) {
				Log.w("Failed to create default_m3u directory for TV source");
				sp.edit().putBoolean(KEY_RESEED_TV_REQUESTED, false).apply();
				return;
			}
			File target = new File(dir, "permata_default_tv.m3u");

			try (InputStream in = DefaultM3uCatalog.openDefaultTvStream(ctx);
				 OutputStream out = new FileOutputStream(target)) {
				byte[] buf = new byte[8192];
				int n;
				while ((n = in.read(buf)) != -1) {
					out.write(buf, 0, n);
				}
				out.flush();
			} catch (Exception ex) {
				Log.w(ex, "Failed to write Default TV M3U: ", DEFAULT_TV_ASSET);
				sp.edit().putBoolean(KEY_RESEED_TV_REQUESTED, false).apply();
				return;
			}

			if (!target.isFile() || target.length() == 0) {
				sp.edit().putBoolean(KEY_RESEED_TV_REQUESTED, false).apply();
				return;
			}

			int[] oldIds = getIntArrayPref(SOURCE_IDS);
			int existingSrcId = sp.getInt(KEY_DEFAULT_TV_SRC_ID, -1);
			if (existingSrcId <= 0 || !contains(oldIds, existingSrcId)) {
				existingSrcId = -1;
				for (int sid : oldIds) {
					String m3uHostId = getStringPref(Pref.s("M3UID#" + sid));
					if (m3uHostId != null) {
						TvM3uFile f = new TvM3uFile(TvM3uFileSystem.getInstance().toRid(m3uHostId));
						String url = f.getUrl();
						if (DEFAULT_TV_NAME.equals(f.getName())
								|| (url != null && url.endsWith("/default_m3u/permata_default_tv.m3u"))) {
							existingSrcId = sid;
							break;
						}
					}
				}
			}

			if (existingSrcId > 0) {
				String existingM3uId = getStringPref(Pref.s("M3UID#" + existingSrcId));
				if (existingM3uId != null) {
					TvM3uFile existingFile = new TvM3uFile(TvM3uFileSystem.getInstance().toRid(existingM3uId));
					existingFile.setUrl(target.getAbsolutePath());
					TvM3uItem.create(this, existingSrcId, existingM3uId).onSuccess(it -> {
						if (it != null) it.refresh();
					});
				}
				sp.edit()
						.putBoolean(KEY_DEFAULT_TV_SEEDED, true)
						.putBoolean(KEY_RESEED_TV_REQUESTED, false)
						.putInt(KEY_DEFAULT_TV_SRC_ID, existingSrcId)
						.apply();
				defaultTvChecked = true;
				Log.i("Refreshed existing default TV source in-place (srcId=", existingSrcId, ")");
				return;
			}

			TvM3uFile m3u = TvM3uFileSystem.getInstance().createLocalFile(
					DEFAULT_TV_NAME, target.getAbsolutePath(), true);
			int counter = getIntPref(SOURCE_COUNTER) + 1;
			Pref<Supplier<String>> idPref = Pref.s("M3UID#" + counter);
			int[] newIds = Arrays.copyOf(oldIds, oldIds.length + 1);
			newIds[oldIds.length] = counter;

			try (PreferenceStore.Edit e = editPreferenceStore()) {
				e.setIntPref(SOURCE_COUNTER, counter);
				e.setStringPref(idPref, TvM3uFileSystem.getInstance().toId(m3u.getRid()));
			}
			applyIntArrayPref(SOURCE_IDS, newIds);
			sp.edit()
					.putBoolean(KEY_DEFAULT_TV_SEEDED, true)
					.putBoolean(KEY_RESEED_TV_REQUESTED, false)
					.putInt(KEY_DEFAULT_TV_SRC_ID, counter)
					.apply();
			defaultTvChecked = true;
			Log.i("Seeded default TV source: ", DEFAULT_TV_NAME, " (srcId=", counter, ")");
		}
	}

	@Override
	protected FutureSupplier<List<Item>> listChildren() {
		ensureDefaultTvSourceSeeded();
		int[] ids = getIntArrayPref(SOURCE_IDS);
		List<Integer> idList = new ArrayList<>(ids.length);
		for (int i : ids) idList.add(i);
		List<Item> children = new ArrayList<>(ids.length);
		return forEach(id -> {
			FutureSupplier<TvM3uItem> f = create(id);
			if (f != null) return f.onSuccess(i -> {
				if (i != null) children.add(i);
			});
			return completedVoid();
		}, idList).map(v -> children);
	}

	@Override
	protected String getScheme() {
		return TvM3uItem.SCHEME;
	}

	@Override
	protected void saveChildren(List<TvM3uItem> children) {
		applyIntArrayPref(SOURCE_IDS, CollectionUtils.map(children,
				(i, t, a) -> a[i] = toSourceId(t.getId()), int[]::new));
	}

	@Override
	public boolean isChildItemId(String id) {
		return id.startsWith(TvM3uTrackItem.SCHEME)
				|| id.startsWith(TvM3uGroupItem.SCHEME)
				|| id.startsWith(TvM3uItem.SCHEME);
	}

	public void addSource(TvM3uFile m3u) {
		int counter = getIntPref(SOURCE_COUNTER) + 1;
		Pref<Supplier<String>> id = Pref.s("M3UID#" + counter);

		try (PreferenceStore.Edit e = editPreferenceStore()) {
			e.setIntPref(SOURCE_COUNTER, counter);
			e.setStringPref(id, TvM3uFileSystem.getInstance().toId(m3u.getRid()));
		}

		addItem(TvM3uItem.create(this, m3u, counter));
	}

	@Override
	protected void itemRemoved(TvM3uItem i) {
		super.itemRemoved(i);
		TvM3uFileSystemProvider.removeSource(i.getResource());
	}

	private FutureSupplier<TvM3uItem> create(int srcId) {
		if (!contains(getIntArrayPref(SOURCE_IDS), srcId)) return null;
		String m3uId = getStringPref(Pref.s("M3UID#" + srcId));
		if (m3uId == null) return null;
		return TvM3uItem.create(this, srcId, m3uId).onFailure(err -> {
			Log.e(err, "Failed to load source: ", m3uId);
			if (err instanceof MalformedURLException) removeSource(srcId);
		}).ifNull(() -> {
			Log.e("Failed to load source: ", m3uId);
			removeSource(srcId);
			return null;
		});
	}

	private void removeSource(int srcId) {
		int[] ids = getIntArrayPref(SOURCE_IDS);
		if (ids.length == 0) return;

		int[] newIds = new int[ids.length - 1];
		boolean removed = false;

		for (int i = 0, j = 0; i < ids.length; i++) {
			if (ids[i] == srcId) removed = true;
			else if (j < newIds.length) newIds[j++] = ids[i];
			else return;
		}

		if (removed) {
			Log.i("Removing source: ", srcId);
			applyIntArrayPref(SOURCE_IDS, newIds);
		}
	}

	private int toSourceId(String id) {
		return Integer.parseInt(id.substring(6));
	}
}
