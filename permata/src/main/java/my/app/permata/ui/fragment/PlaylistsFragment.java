package my.app.permata.ui.fragment;

import static java.util.Objects.requireNonNull;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.documentfile.provider.DocumentFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.regex.Pattern;

import my.app.permata.R;
import my.app.permata.media.lib.MediaLib;
import my.app.permata.media.lib.MediaLib.BrowsableItem;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.media.lib.MediaLib.Playlist;
import my.app.permata.media.lib.MediaLib.Playlists;
import my.app.permata.media.lib.StandaloneStreamIo;
import my.app.permata.media.pref.PlaylistPrefs;
import my.app.permata.media.pref.PlaylistsPrefs;
import my.app.permata.media.service.PermataServiceUiBinder;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.activity.MainActivityPrefs;
import my.app.permata.ui.view.MediaItemListView;
import my.app.permata.util.Utils;
import my.app.utils.log.Log;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.ui.UiUtils;
import my.app.utils.ui.fragment.FilePickerFragment;
import my.app.utils.ui.menu.OverlayMenu;
import my.app.utils.ui.menu.OverlayMenuItem;
import my.app.utils.vfs.local.LocalFileSystem;

/**
 * @author sklchan77
 */
public class PlaylistsFragment extends MediaLibFragment {
	private static final int ID_EXPORT_PLAYLIST_M3U = View.generateViewId();
	private static final int ID_IMPORT_INTO_PLAYLIST_M3U = View.generateViewId();
	private static final int ID_IMPORT_NEW_PLAYLIST_M3U = View.generateViewId();
	private static final int ID_CHECK_STREAM_HEALTH = View.generateViewId();
	private static final int ID_SELECT_CONFIRMED_DEAD = View.generateViewId();

	private final StreamHealthUiHelper healthHelper = new StreamHealthUiHelper(this);

	@Override
	protected ListAdapter createAdapter(PermataServiceUiBinder b) {
		return new PlaylistsAdapter(getMainActivity(), b.getLib().getPlaylists());
	}

	@Override
	public int getFragmentId() {
		return R.id.playlists_fragment;
	}

	@Override
	public CharSequence getFragmentTitle() {
		return getResources().getString(R.string.playlists);
	}

	@Override
	public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
		super.onViewCreated(view, savedInstanceState);
		getMainActivityDelegate().onSuccess(a -> {
			View v = getView();
			if (v instanceof MediaItemListView) {
				healthHelper.attach((MediaItemListView) v);
			}
		});
	}

	@Override
	public void onHiddenChanged(boolean hidden) {
		super.onHiddenChanged(hidden);
		healthHelper.onHiddenChanged(hidden);
	}

	@Override
	public void onDestroyView() {
		healthHelper.detach();
		super.onDestroyView();
	}

	@Override
	public void navBarItemReselected(int itemId) {
		getAdapter().setParent(getLib().getPlaylists());
	}

	@Override
	public void contributeToNavBarMenu(OverlayMenu.Builder builder) {
		super.contributeToNavBarMenu(builder);
		PlaylistsAdapter a = getAdapter();

		if (a.getListView().isSelectionActive() && a.hasSelected()) {
			OverlayMenu.Builder b = builder.withSelectionHandler(this::navBarMenuItemSelected);
			b.addItem(R.id.favorites_add, R.drawable.favorite, R.string.favorites_add);
			b.addItem(R.id.playlist_remove_item, R.drawable.playlist_remove, R.string.playlist_remove_item);
		} else {
			OverlayMenu.Builder b = builder.withSelectionHandler(this::navBarMenuItemSelected);
			if (a.getParent() instanceof Playlist) {
				if (a.hasSelectable()) {
					b.addItem(ID_CHECK_STREAM_HEALTH, R.drawable.refresh, R.string.stream_health_check_now);
					b.addItem(ID_SELECT_CONFIRMED_DEAD, my.app.utils.R.drawable.check_box, R.string.stream_health_select_dead);
				}
				if (!getMainActivity().isCarActivityNotMirror()) {
					b.addItem(ID_EXPORT_PLAYLIST_M3U, R.drawable.m3u, R.string.playlist_export_m3u);
					b.addItem(ID_IMPORT_INTO_PLAYLIST_M3U, R.drawable.m3u, R.string.playlist_import_items_m3u);
				}
			} else if (!getMainActivity().isCarActivityNotMirror()) {
				b.addItem(ID_IMPORT_NEW_PLAYLIST_M3U, R.drawable.m3u, R.string.playlist_import_m3u);
			}
		}
	}

	public boolean navBarMenuItemSelected(OverlayMenuItem item) {
		int itemId = item.getItemId();
		if (itemId == R.id.playlist_remove_item) {
			getMainActivity().removeFromPlaylist((Playlist) getAdapter().getParent(), getAdapter().getSelectedItems());
			return true;
		} else if (itemId == ID_CHECK_STREAM_HEALTH) {
			healthHelper.checkAllNow();
			return true;
		} else if (itemId == ID_SELECT_CONFIRMED_DEAD) {
			healthHelper.selectConfirmedDead();
			return true;
		} else if (itemId == ID_EXPORT_PLAYLIST_M3U) {
			BrowsableItem p = getAdapter().getParent();
			if (p instanceof Playlist) exportPlaylistM3u(getMainActivity(), (Playlist) p);
			return true;
		} else if (itemId == ID_IMPORT_INTO_PLAYLIST_M3U) {
			BrowsableItem p = getAdapter().getParent();
			if (p instanceof Playlist) importIntoPlaylistM3u(getMainActivity(), (Playlist) p);
			return true;
		} else if (itemId == ID_IMPORT_NEW_PLAYLIST_M3U) {
			importNewPlaylistM3u(getMainActivity());
			return true;
		}
		return super.navBarMenuItemSelected(item);
	}

	private void exportPlaylistM3u(MainActivityDelegate a, Playlist playlist) {
		Context ctx = a.getContext();
		playlist.getUnsortedChildren().main().onSuccess(items -> {
			String plName = playlist.getName();
			StandaloneStreamIo.ExportResult res = StandaloneStreamIo.buildM3u(plName, items);
			if (res.count == 0) {
				UiUtils.showAlert(ctx, R.string.export_m3u_empty);
				return;
			}
			String safeBase = plName.replaceAll("[/\\\\:*?\"<>|]+", "_").trim();
			if (safeBase.isEmpty()) safeBase = "Permata_Playlist";

			if (Utils.isSafSupported(a)) {
				final String finalBase = safeBase;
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
								Log.e(ex, "Failed to export playlist M3U");
								UiUtils.showAlert(ctx, ctx.getString(R.string.export_m3u_failed, ex));
							}
						});
			} else {
				final String finalBase = safeBase;
				if (!(a.showFragment(my.app.utils.R.id.file_picker) instanceof FilePickerFragment pick))
					return;
				pick.setMode((byte) (FilePickerFragment.FOLDER | FilePickerFragment.WRITABLE));
				pick.setFileSystem(LocalFileSystem.getInstance());
				pick.setFileConsumer(folderRes -> {
					a.showFragment(getFragmentId());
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
						Log.e(ex, "Failed to export playlist M3U");
						UiUtils.showAlert(ctx, ctx.getString(R.string.export_m3u_failed, ex));
					}
				});
			}
		});
	}

	private void importIntoPlaylistM3u(MainActivityDelegate a, Playlist playlist) {
		Context ctx = a.getContext();
		if (Utils.isSafSupported(a)) {
			a.startActivityForResult(() -> new Intent(Intent.ACTION_OPEN_DOCUMENT)
							.addCategory(Intent.CATEGORY_OPENABLE)
							.setType("*/*"))
					.onCompletion((d, err) -> {
						if (err != null) {
							UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, err));
							return;
						}
						if (d == null) return;
						Uri uri = d.getData();
						if (uri == null) return;
						try {
							InputStream is = ctx.getContentResolver().openInputStream(uri);
							if (is == null) return;
							StandaloneStreamIo.importM3uIntoPlaylist(requireNonNull(getLib()), playlist, is)
									.main().onCompletion((count, ierr) -> {
										if (ierr != null) {
											UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, ierr));
										} else if ((count == null) || (count == 0)) {
											UiUtils.showAlert(ctx, R.string.import_m3u_empty);
										} else {
											getAdapter().reload();
											UiUtils.showInfo(ctx, ctx.getString(R.string.import_m3u_ok, count));
										}
									});
						} catch (Exception ex) {
							Log.e(ex, "Failed to import M3U into playlist");
							UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, ex));
						}
					});
		} else {
			if (!(a.showFragment(my.app.utils.R.id.file_picker) instanceof FilePickerFragment pick))
				return;
			pick.setMode(FilePickerFragment.FILE);
			pick.setPattern(Pattern.compile(".+\\.m3u8?", Pattern.CASE_INSENSITIVE));
			pick.setFileSystem(LocalFileSystem.getInstance());
			pick.setFileConsumer(fileRes -> {
				a.showFragment(getFragmentId());
				if (fileRes == null) return;
				File f = fileRes.getLocalFile();
				if (f == null) return;
				try {
					InputStream is = new FileInputStream(f);
					StandaloneStreamIo.importM3uIntoPlaylist(requireNonNull(getLib()), playlist, is)
							.main().onCompletion((count, ierr) -> {
								if (ierr != null) {
									UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, ierr));
								} else if ((count == null) || (count == 0)) {
									UiUtils.showAlert(ctx, R.string.import_m3u_empty);
								} else {
									getAdapter().reload();
									UiUtils.showInfo(ctx, ctx.getString(R.string.import_m3u_ok, count));
								}
							});
				} catch (Exception ex) {
					Log.e(ex, "Failed to import M3U into playlist");
					UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, ex));
				}
			});
		}
	}

	private void importNewPlaylistM3u(MainActivityDelegate a) {
		Context ctx = a.getContext();
		if (Utils.isSafSupported(a)) {
			a.startActivityForResult(() -> new Intent(Intent.ACTION_OPEN_DOCUMENT)
							.addCategory(Intent.CATEGORY_OPENABLE)
							.setType("*/*"))
					.onCompletion((d, err) -> {
						if (err != null) {
							UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, err));
							return;
						}
						if (d == null) return;
						Uri uri = d.getData();
						if (uri == null) return;
						try {
							DocumentFile doc = DocumentFile.fromSingleUri(ctx, uri);
							String fallbackName = (doc != null) ? doc.getName() : null;
							InputStream is = ctx.getContentResolver().openInputStream(uri);
							if (is == null) return;
							StandaloneStreamIo.importM3uAsNewPlaylist(requireNonNull(getLib()), fallbackName, is)
									.main().onCompletion((res, ierr) -> {
										if (ierr != null) {
											UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, ierr));
										} else if ((res == null) || (res.importedCount == 0)) {
											UiUtils.showAlert(ctx, R.string.import_m3u_empty);
										} else {
											getAdapter().reload();
											UiUtils.showInfo(ctx, ctx.getString(
													R.string.import_m3u_playlist_ok, res.playlistName, res.importedCount));
										}
									});
						} catch (Exception ex) {
							Log.e(ex, "Failed to import playlist M3U");
							UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, ex));
						}
					});
		} else {
			if (!(a.showFragment(my.app.utils.R.id.file_picker) instanceof FilePickerFragment pick))
				return;
			pick.setMode(FilePickerFragment.FILE);
			pick.setPattern(Pattern.compile(".+\\.m3u8?", Pattern.CASE_INSENSITIVE));
			pick.setFileSystem(LocalFileSystem.getInstance());
			pick.setFileConsumer(fileRes -> {
				a.showFragment(getFragmentId());
				if (fileRes == null) return;
				File f = fileRes.getLocalFile();
				if (f == null) return;
				try {
					InputStream is = new FileInputStream(f);
					StandaloneStreamIo.importM3uAsNewPlaylist(requireNonNull(getLib()), f.getName(), is)
							.main().onCompletion((res, ierr) -> {
								if (ierr != null) {
									UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, ierr));
								} else if ((res == null) || (res.importedCount == 0)) {
									UiUtils.showAlert(ctx, R.string.import_m3u_empty);
								} else {
									getAdapter().reload();
									UiUtils.showInfo(ctx, ctx.getString(
											R.string.import_m3u_playlist_ok, res.playlistName, res.importedCount));
								}
							});
				} catch (Exception ex) {
					Log.e(ex, "Failed to import playlist M3U");
					UiUtils.showAlert(ctx, ctx.getString(R.string.import_m3u_failed, ex));
				}
			});
		}
	}

	@Override
	protected boolean isSupportedItem(MediaLib.Item i) {
		return getPlaylists().isPlaylistsItemId(i.getId());
	}

	private Playlists getPlaylists() {
		return getLib().getPlaylists();
	}

	@Override
	public void onPreferenceChanged(PreferenceStore store, List<PreferenceStore.Pref<?>> prefs) {
		if (prefs.contains(MainActivityPrefs.STREAM_HEALTH_AUTO_CHECK)) {
			healthHelper.onAutoCheckPrefChanged(store.getBooleanPref(MainActivityPrefs.STREAM_HEALTH_AUTO_CHECK));
			return;
		}
		PlaylistsAdapter a = getAdapter();
		if (a.isCallbackCall() || (a.getParent() == null)) return;

		if (prefs.contains(PlaylistsPrefs.PLAYLIST_IDS) && (a.getParent() == getLib().getPlaylists())) {
			a.reload();
		} else if (prefs.contains(PlaylistPrefs.PLAYLIST_ITEMS)) {
			a.reload();
		} else {
			super.onPreferenceChanged(store, prefs);
		}
	}

	private class PlaylistsAdapter extends ListAdapter {

		PlaylistsAdapter(MainActivityDelegate activity, BrowsableItem parent) {
			super(activity, parent);
		}

		@Override
		protected void setChildren(List<? extends Item> children) {
			super.setChildren(children);
			if (getParent() instanceof Playlist) {
				healthHelper.onListUpdated();
			} else {
				healthHelper.cancelCurrent();
			}
		}

		@Override
		protected void onItemDismiss(int position) {
			BrowsableItem p = getParent();
			if (p instanceof Playlist) ((Playlist) p).removeItem(position);
			else ((Playlists) p).removeItem(position);
			super.onItemDismiss(position);
		}

		@Override
		protected boolean onItemMove(int fromPosition, int toPosition) {
			BrowsableItem p = getParent();
			if (p instanceof Playlist) ((Playlist) p).moveItem(fromPosition, toPosition);
			else ((Playlists) p).moveItem(fromPosition, toPosition);
			return super.onItemMove(fromPosition, toPosition);
		}
	}
}
