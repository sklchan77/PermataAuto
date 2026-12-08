package my.app.permata.media.lib;

import static my.app.utils.async.Async.forEach;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedEmptyList;
import static my.app.utils.async.Completed.completedVoid;

import androidx.annotation.CallSuper;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import my.app.permata.media.lib.MediaLib.BrowsableItem;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.utils.async.FutureSupplier;
import my.app.utils.collection.CollectionUtils;
import my.app.utils.function.Supplier;
import my.app.utils.log.Log;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.text.SharedTextBuilder;
import my.app.utils.vfs.VirtualResource;


/**
 * @author sklchan77
 */
public abstract class ItemContainer<C extends Item> extends BrowsableItemBase {

	protected ItemContainer(String id, @Nullable BrowsableItem parent, @Nullable VirtualResource file) {
		super(id, parent, file);
	}

	protected abstract String getScheme();

	protected abstract void saveChildren(List<C> children);

	protected boolean useStandaloneStreams() {
		return false;
	}

	@NonNull
	@Override
	public DefaultMediaLib getLib() {
		return (DefaultMediaLib) super.getLib();
	}

	FutureSupplier<Item> getItem(String id) {
		assert id.startsWith(getScheme());

		return list().map(list -> {
			for (C i : list) if (id.equals(i.getId())) return i;
			return null;
		});
	}

	FutureSupplier<List<Item>> listChildren(PreferenceStore prefs, Pref<Supplier<String[]>> idsPref) {
		String[] ids = prefs.getStringArrayPref(idsPref);
		if ((ids == null) || (ids.length == 0)) return completedEmptyList();
		DefaultMediaLib lib = getLib();
		boolean standalone = useStandaloneStreams();
		List<Item> children = new ArrayList<>(ids.length);
		List<String> updatedIds = new ArrayList<>(ids.length);
		Set<String> seenChildIds = new HashSet<>(ids.length);
		Set<String> seenStreamUrls = standalone ? new HashSet<>(ids.length) : null;
		AtomicBoolean update = new AtomicBoolean();

		return forEach(oldId -> {
			if (oldId == null || oldId.isEmpty()) {
				update.set(true);
				return completedVoid();
			}
			return lib.getItem(oldId)
					.ifFail(err -> {
						Log.e(err, "Failed to get item: ", oldId);
						return null;
					})
					.then(c -> {
						if ((c == null) && standalone) {
							FutureSupplier<Item> fallback = StandaloneStreamItem
									.createFallbackFromLegacyId(lib, oldId)
									.map(s -> (Item) s)
									.ifFail(err -> {
										Log.e(err, "Fallback recovery failed for legacy item: ", oldId);
										return null;
									});
							return fallback;
						}
						return completed((Item) c);
					})
					.map(c -> {
						if (c == null) {
							Log.w("Item not found: ", oldId);
							updatedIds.add(oldId);
							return null;
						}

						C child = toChildItem(c);
						String childId = child.getId();
						String streamUrl = standalone ? StandaloneStreamItem.getStreamUrl(child) : null;

						if (!seenChildIds.add(childId)
								|| ((streamUrl != null) && !seenStreamUrls.add(streamUrl))) {
							Log.i("Removing duplicate entry from container: ", oldId);
							update.set(true);
							return null;
						}

						children.add(child);
						String newId = (child instanceof PlayableItem)
								? ((PlayableItem) child).getOrigId()
								: c.getId();
						updatedIds.add(newId);

						if (!newId.equals(oldId)) {
							Log.i("Item id has been migrated/updated: ", oldId, " -> ", newId);
							update.set(true);
						}
						return null;
					});
		}, ids).main().map(v -> {
			if (update.get()) {
				prefs.applyStringArrayPref(idsPref, updatedIds.toArray(new String[0]));
			}
			return children;
		});
	}

	public FutureSupplier<Void> addItem(C item) {
		return list().map(children -> {
			C i = toChildItem(item);
			if (containsEquivalent(children, i)) return null;

			List<C> newChildren = new ArrayList<>(children.size() + 1);
			newChildren.addAll(children);
			newChildren.add(i);
			itemAdded(i);
			setNewChildren(newChildren);
			saveChildren(newChildren);
			return null;
		});
	}

	public FutureSupplier<Void> addItems(List<C> items) {
		return list().map(list -> {
			List<C> newChildren = new ArrayList<>(list.size() + items.size());
			boolean added = false;
			newChildren.addAll(list);

			for (C i : items) {
				i = toChildItem(i);
				if (containsEquivalent(newChildren, i)) continue;
				newChildren.add(i);
				itemAdded(i);
				added = true;
			}

			if (!added) return null;

			setNewChildren(newChildren);
			saveChildren(newChildren);
			return null;
		});
	}

	public FutureSupplier<Void> removeItem(int idx) {
		return list().map(list -> {
			List<C> newChildren = new ArrayList<>(list);
			C removed = newChildren.remove(idx);
			setNewChildren(newChildren);
			saveChildren(newChildren);
			itemRemoved(removed);
			return null;
		});
	}

	public FutureSupplier<Void> removeItem(C item) {
		return list().map(list -> {
			List<C> newChildren = new ArrayList<>(list);
			C removed = removeEquivalent(newChildren, toChildItem(item));
			if (removed == null) return null;

			setNewChildren(newChildren);
			saveChildren(newChildren);
			itemRemoved(removed);
			return null;
		});
	}

	public FutureSupplier<Void> removeItems(List<C> items) {
		return list().map(list -> {
			List<C> newChildren = new ArrayList<>(list);
			List<C> removed = new ArrayList<>(items.size());

			for (C i : items) {
				C rem = removeEquivalent(newChildren, toChildItem(i));
				if (rem != null) removed.add(rem);
			}

			if (removed.isEmpty()) return null;
			setNewChildren(newChildren);
			saveChildren(newChildren);
			CollectionUtils.forEach(removed, this::itemRemoved);
			return null;
		});
	}

	protected void itemAdded(C i) {
	}

	@CallSuper
	protected void itemRemoved(C i) {
		getLib().removeFromCache(i);
	}

	public FutureSupplier<Void> moveItem(int fromPosition, int toPosition) {
		return list().map(list -> {
			List<C> newChildren = new ArrayList<>(list);
			CollectionUtils.move(newChildren, fromPosition, toPosition);
			setNewChildren(newChildren);
			saveChildren(newChildren);
			return null;
		});
	}

	@Override
	public boolean sortChildrenEnabled() {
		return false;
	}

	public boolean isChildItemId(String id) {
		return id.startsWith(getScheme());
	}

	public String toChildItemId(String id) {
		if (isChildItemId(id)) return id;
		SharedTextBuilder tb = SharedTextBuilder.get();
		return tb.append(getScheme()).append(':').append(id).releaseString();
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	private void setNewChildren(List<C> c) {
		super.setChildren((List) c);
	}

	private boolean containsEquivalent(List<C> list, C candidate) {
		if (list.contains(candidate)) return true;
		if (!useStandaloneStreams()) return false;
		String url = StandaloneStreamItem.getStreamUrl(candidate);
		if (url == null) return false;
		for (C existing : list) {
			if (url.equals(StandaloneStreamItem.getStreamUrl(existing))) return true;
		}
		return false;
	}

	@Nullable
	private C removeEquivalent(List<C> list, C candidate) {
		if (list.remove(candidate)) return candidate;
		if (!useStandaloneStreams()) return null;
		String url = StandaloneStreamItem.getStreamUrl(candidate);
		if (url == null) return null;
		for (int i = 0, s = list.size(); i < s; i++) {
			C existing = list.get(i);
			if (url.equals(StandaloneStreamItem.getStreamUrl(existing))) {
				return list.remove(i);
			}
		}
		return null;
	}

	@SuppressWarnings("unchecked")
	private C toChildItem(Item i) {
		String id = i.getId();
		if (isChildItemId(id)) return (C) i;
		if (!(i instanceof PlayableItem)) throw new IllegalArgumentException("Unsupported child: " + i);

		PlayableItem pi = (PlayableItem) i;
		if (useStandaloneStreams()) {
			pi = StandaloneStreamItem.fromPlayable(getLib(), pi);
		}
		return (C) pi.export(toChildItemId(pi.getOrigId()), this);
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	protected FutureSupplier<List<C>> list() {
		return (FutureSupplier) getUnsortedChildren().main();
	}
}
