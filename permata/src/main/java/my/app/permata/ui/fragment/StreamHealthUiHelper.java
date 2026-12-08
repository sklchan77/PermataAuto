package my.app.permata.ui.fragment;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.documentfile.provider.DocumentFile;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import my.app.permata.R;
import my.app.permata.media.lib.MediaLib;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.lib.StandaloneStreamIo;
import my.app.permata.media.lib.StandaloneStreamItem;
import my.app.permata.media.lib.StreamHealthChecker;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.view.MediaItemListView;
import my.app.permata.ui.view.MediaItemView;
import my.app.permata.ui.view.MediaItemWrapper;
import my.app.permata.util.Utils;
import my.app.utils.log.Log;
import my.app.utils.ui.UiUtils;
import my.app.utils.ui.fragment.FilePickerFragment;
import my.app.utils.vfs.local.LocalFileSystem;

/**
 * Coordinates lightweight visible-row realtime checking, manual full-list checking,
 * safe "Select confirmed dead" / "Select live channels" highlighting, and universal
 * M3U export across FavoritesFragment, PlaylistsFragment, and TvFragment.
 */
public final class StreamHealthUiHelper {
	private static final long VISIBLE_CHECK_DEBOUNCE_MS = 350L;
	private static final int VISIBLE_PREFETCH_ROWS = 2;

	private final MediaLibFragment fragment;
	private final Handler handler = new Handler(Looper.getMainLooper());
	private final Runnable debouncedVisibleCheck = this::runVisibleCheckNow;
	private final RecyclerView.OnScrollListener scrollListener = new RecyclerView.OnScrollListener() {
		@Override
		public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
			if (newState == RecyclerView.SCROLL_STATE_IDLE) {
				scheduleVisibleCheck();
			} else {
				handler.removeCallbacks(debouncedVisibleCheck);
			}
		}
	};

	@Nullable
	private MediaItemListView attachedListView;
	private int currentEpoch;

	public StreamHealthUiHelper(@NonNull MediaLibFragment fragment) {
		this.fragment = fragment;
	}

	public void attach(@NonNull MediaItemListView listView) {
		detach();
		attachedListView = listView;
		listView.addOnScrollListener(scrollListener);
		currentEpoch = StreamHealthChecker.getInstance().nextEpoch();
		scheduleVisibleCheck();
	}

	public void detach() {
		handler.removeCallbacks(debouncedVisibleCheck);
		currentEpoch = StreamHealthChecker.getInstance().nextEpoch();
		if (attachedListView != null) {
			attachedListView.removeOnScrollListener(scrollListener);
			attachedListView = null;
		}
	}

	public void onHiddenChanged(boolean hidden) {
		if (hidden) {
			handler.removeCallbacks(debouncedVisibleCheck);
			currentEpoch = StreamHealthChecker.getInstance().nextEpoch();
		} else {
			currentEpoch = StreamHealthChecker.getInstance().nextEpoch();
			scheduleVisibleCheck();
		}
	}

	public void cancelCurrent() {
		handler.removeCallbacks(debouncedVisibleCheck);
		currentEpoch = StreamHealthChecker.getInstance().nextEpoch();
	}

	public void onListUpdated() {
		if (!fragment.isHidden()) {
			scheduleVisibleCheck();
		}
	}

	public void onAutoCheckPrefChanged(boolean enabled) {
		if (enabled) {
			if (!fragment.isHidden()) {
				currentEpoch = StreamHealthChecker.getInstance().nextEpoch();
				scheduleVisibleCheck();
			}
		} else {
			handler.removeCallbacks(debouncedVisibleCheck);
			currentEpoch = StreamHealthChecker.getInstance().nextEpoch();
		}
	}

	public void scheduleVisibleCheck() {
		handler.removeCallbacks(debouncedVisibleCheck);
		if (fragment.isHidden() || attachedListView == null) return;
		MainActivityDelegate a = getMainActivityQuietly();
		if (a == null || !a.getPrefs().getStreamHealthAutoCheckPref()) return;
		handler.postDelayed(debouncedVisibleCheck, VISIBLE_CHECK_DEBOUNCE_MS);
	}

	private void runVisibleCheckNow() {
		if (fragment.isHidden() || attachedListView == null) return;
		MainActivityDelegate a = getMainActivityQuietly();
		if (a == null || !a.getPrefs().getStreamHealthAutoCheckPref()) return;
		MediaLibFragment.ListAdapter adapter = fragment.getAdapter();
		if (adapter == null) return;
		if (adapter.getParent() instanceof MediaLib.StreamItem) return;

		List<MediaItemWrapper> list = adapter.getList();
		if (list.isEmpty()) return;

		int first = 0;
		int last = Math.min(list.size() - 1, 12);
		RecyclerView.LayoutManager lm = attachedListView.getLayoutManager();
		if (lm instanceof LinearLayoutManager) {
			LinearLayoutManager llm = (LinearLayoutManager) lm;
			int fv = llm.findFirstVisibleItemPosition();
			int lv = llm.findLastVisibleItemPosition();
			if (fv != RecyclerView.NO_POSITION && lv != RecyclerView.NO_POSITION) {
				first = Math.max(0, fv);
				last = Math.min(list.size() - 1, lv + VISIBLE_PREFETCH_ROWS);
			}
		}

		List<String> urls = new ArrayList<>();
		for (int i = first; i <= last; i++) {
			String url = StandaloneStreamItem.getStreamUrl(list.get(i).getItem());
			if (url != null) urls.add(url);
		}
		if (urls.isEmpty()) return;

		if (currentEpoch == 0) {
			currentEpoch = StreamHealthChecker.getInstance().nextEpoch();
		}
		final int epoch = currentEpoch;
		StreamHealthChecker.getInstance().checkVisible(
				a.getContext(), epoch, urls, (url, result) -> refreshRowsForUrl(url));
	}

	public void checkAllNow() {
		MainActivityDelegate a = getMainActivityQuietly();
		MediaLibFragment.ListAdapter adapter = fragment.getAdapter();
		if (a == null || adapter == null) return;
		if (adapter.getParent() instanceof MediaLib.StreamItem) return;
		Context ctx = a.getContext();

		List<String> urls = new ArrayList<>();
		for (MediaItemWrapper w : adapter.getList()) {
			String url = StandaloneStreamItem.getStreamUrl(w.getItem());
			if (url != null) urls.add(url);
		}
		if (urls.isEmpty()) {
			UiUtils.showInfo(ctx, ctx.getString(R.string.stream_health_no_streams));
			return;
		}

		handler.removeCallbacks(debouncedVisibleCheck);
		currentEpoch = StreamHealthChecker.getInstance().nextEpoch();
		final int epoch = currentEpoch;

		UiUtils.showInfo(ctx, ctx.getString(R.string.stream_health_checking_all, urls.size()));
		StreamHealthChecker.getInstance().checkBatch(
				ctx,
				epoch,
				urls,
				(url, result) -> refreshRowsForUrl(url),
				summary -> {
					if (summary.offlinePaused > 0 && summary.live == 0 && summary.deadConfirmed == 0) {
						UiUtils.showAlert(ctx, R.string.stream_health_offline);
					} else {
						UiUtils.showInfo(ctx, ctx.getString(
								R.string.stream_health_summary,
								summary.live,
								summary.congested,
								summary.geoBlocked,
								summary.deadConfirmed));
					}
				});
	}

	public void selectConfirmedDead() {
		MainActivityDelegate a = getMainActivityQuietly();
		MediaLibFragment.ListAdapter adapter = fragment.getAdapter();
		if (a == null || adapter == null) return;
		Context ctx = a.getContext();

		List<MediaItemWrapper> list = adapter.getList();
		StreamHealthChecker checker = StreamHealthChecker.getInstance();
		int deadCount = 0;

		for (MediaItemWrapper w : list) {
			if (!w.isSelectionSupported()) continue;
			String url = StandaloneStreamItem.getStreamUrl(w.getItem());
			if (url != null && checker.isConfirmedDead(url)) {
				deadCount++;
			}
		}

		if (deadCount == 0) {
			UiUtils.showInfo(ctx, ctx.getString(R.string.stream_health_no_dead));
			return;
		}

		// Activate selection mode, then tick ONLY confirmed dead items for manual user review
		adapter.getListView().select(true);
		for (MediaItemWrapper w : list) {
			String url = StandaloneStreamItem.getStreamUrl(w.getItem());
			boolean isDead = w.isSelectionSupported() && (url != null) && checker.isConfirmedDead(url);
			w.setSelected(isDead, true);
		}

		UiUtils.showInfo(ctx, ctx.getString(R.string.stream_health_selected_dead, deadCount));
	}

	public void selectLiveChannels() {
		MainActivityDelegate a = getMainActivityQuietly();
		MediaLibFragment.ListAdapter adapter = fragment.getAdapter();
		if (a == null || adapter == null) return;
		if (adapter.getParent() instanceof MediaLib.StreamItem) return;
		Context ctx = a.getContext();

		List<MediaItemWrapper> list = adapter.getList();
		StreamHealthChecker checker = StreamHealthChecker.getInstance();
		int liveCount = 0;

		for (MediaItemWrapper w : list) {
			if (!w.isSelectionSupported()) continue;
			String url = StandaloneStreamItem.getStreamUrl(w.getItem());
			if (url != null && checker.isLive(url)) {
				liveCount++;
			}
		}

		if (liveCount == 0) {
			UiUtils.showInfo(ctx, ctx.getString(R.string.stream_health_no_live));
			return;
		}

		// Activate selection mode, then tick ONLY verified LIVE channels for Favorites/Playlist/Export
		adapter.getListView().select(true);
		for (MediaItemWrapper w : list) {
			String url = StandaloneStreamItem.getStreamUrl(w.getItem());
			boolean isLive = w.isSelectionSupported() && (url != null) && checker.isLive(url);
			w.setSelected(isLive, true);
		}

		UiUtils.showInfo(ctx, ctx.getString(R.string.stream_health_selected_live, liveCount));
	}

	/**
	 * Exports a list of channels/tracks as a universal standard {@code .m3u} file via SAF
	 * or legacy file picker. Lives in {@code :permata} so feature modules like {@code :tv}
	 * do not need a direct {@code androidx.documentfile} dependency.
	 */
	public static void exportM3u(@NonNull MediaLibFragment fragment,
								 @Nullable String title,
								 @NonNull List<? extends Item> items) {
		MainActivityDelegate a = fragment.getMainActivity();
		Context ctx = a.getContext();
		String cleanTitle = (title == null || title.trim().isEmpty()) ? "Permata_Channels" : title.trim();
		StandaloneStreamIo.ExportResult res = StandaloneStreamIo.buildM3u(cleanTitle, items);
		if (res.count == 0) {
			UiUtils.showAlert(ctx, R.string.export_m3u_empty);
			return;
		}

		String safeBase = cleanTitle.replaceAll("[/\\\\:*?\"<>|]+", "_").trim();
		if (safeBase.isEmpty()) safeBase = "Permata_Channels";
		final String finalBase = safeBase;

		if (Utils.isSafSupported(a)) {
			a.startActivityForResult(() -> new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
					.onCompletion((d, err) -> {
						if (err != null) {
							UiUtils.showAlert(ctx, ctx.getString(R.string.export_m3u_failed, err));
							return;
						}
						if (d == null) return;
						Uri uri = d.getData();
						if (uri == null) return;
						try {
							DocumentFile dir = DocumentFile.fromTreeUri(ctx, uri);
							if (dir == null) return;
							String fileName = finalBase + ".m3u";
							for (int i = 1; dir.findFile(fileName) != null; i++) {
								fileName = finalBase + '_' + i + ".m3u";
							}
							DocumentFile f = dir.createFile("audio/x-mpegurl", fileName);
							if (f == null) {
								UiUtils.showAlert(ctx, ctx.getString(R.string.export_m3u_failed, "Failed to create file"));
								return;
							}
							try (OutputStream os = ctx.getContentResolver().openOutputStream(f.getUri())) {
								if (os == null) {
									UiUtils.showAlert(ctx, ctx.getString(R.string.export_m3u_failed, "Cannot open file"));
									return;
								}
								StandaloneStreamIo.writeUtf8(os, res.content);
							}
							UiUtils.showInfo(ctx, ctx.getString(R.string.export_m3u_ok, res.count, fileName));
						} catch (Exception ex) {
							Log.e(ex, "Failed to export M3U");
							UiUtils.showAlert(ctx, ctx.getString(R.string.export_m3u_failed, ex));
						}
					});
		} else {
			if (!(a.showFragment(my.app.utils.R.id.file_picker) instanceof FilePickerFragment pick))
				return;
			pick.setMode((byte) (FilePickerFragment.FOLDER | FilePickerFragment.WRITABLE));
			pick.setFileSystem(LocalFileSystem.getInstance());
			pick.setFileConsumer(folderRes -> {
				a.showFragment(fragment.getFragmentId());
				if (folderRes == null) return;
				File dir = folderRes.getLocalFile();
				if (dir == null) return;
				try {
					String fileName = finalBase + ".m3u";
					File f = new File(dir, fileName);
					for (int i = 1; f.exists(); i++) {
						fileName = finalBase + '_' + i + ".m3u";
						f = new File(dir, fileName);
					}
					try (OutputStream os = new FileOutputStream(f)) {
						StandaloneStreamIo.writeUtf8(os, res.content);
					}
					UiUtils.showInfo(ctx, ctx.getString(R.string.export_m3u_ok, res.count, fileName));
				} catch (Exception ex) {
					Log.e(ex, "Failed to export M3U");
					UiUtils.showAlert(ctx, ctx.getString(R.string.export_m3u_failed, ex));
				}
			});
		}
	}

	private void refreshRowsForUrl(@NonNull String url) {
		MediaLibFragment.ListAdapter adapter = fragment.getAdapter();
		if (adapter == null) return;
		MainActivityDelegate a = getMainActivityQuietly();
		MediaLib lib = (a != null) ? a.getLib() : null;

		for (MediaItemWrapper w : adapter.getList()) {
			Item item = w.getItem();
			if (!url.equals(StandaloneStreamItem.getStreamUrl(item))) continue;

			item.updateTitles();
			if (lib != null && item instanceof PlayableItem) {
				String origId = ((PlayableItem) item).getOrigId();
				if (origId != null) {
					Item orig = lib.getCachedItem(origId);
					if (orig != null && orig != item) orig.updateTitles();
				}
			}

			MediaItemView view = w.getView();
			if (view != null) {
				view.refresh();
			}
		}
	}

	@Nullable
	private MainActivityDelegate getMainActivityQuietly() {
		try {
			if (fragment.getContext() == null) return null;
			return fragment.getMainActivity();
		} catch (Throwable ignored) {
			return null;
		}
	}
}
