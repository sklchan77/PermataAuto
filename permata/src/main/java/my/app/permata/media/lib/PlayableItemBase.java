package my.app.permata.media.lib;

import static java.util.Objects.requireNonNull;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedVoid;

import android.support.v4.media.MediaMetadataCompat;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

import my.app.permata.media.engine.MetadataBuilder;
import my.app.permata.media.lib.MediaLib.BrowsableItem;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.pref.BrowsableItemPrefs;
import my.app.permata.media.pref.PlayableItemPrefs;
import my.app.utils.async.Completable;
import my.app.utils.async.FutureSupplier;
import my.app.utils.async.Promise;
import my.app.utils.text.SharedTextBuilder;
import my.app.utils.text.TextUtils;
import my.app.utils.vfs.VirtualResource;

/**
 * @author sklchan77
 */
public abstract class PlayableItemBase extends ItemBase implements PlayableItem, PlayableItemPrefs {
	@SuppressWarnings({"unchecked", "rawtypes"})
	private static final AtomicReferenceFieldUpdater<PlayableItemBase, FutureSupplier<MediaMetadataCompat>> META =
			(AtomicReferenceFieldUpdater) AtomicReferenceFieldUpdater.newUpdater(PlayableItemBase.class, FutureSupplier.class, "meta");

	@Keep
	@SuppressWarnings({"unused", "FieldCanBeLocal"})
	private volatile FutureSupplier<MediaMetadataCompat> meta;

	public PlayableItemBase(String id, @NonNull BrowsableItem parent, @NonNull VirtualResource file) {
		super(id, parent, file);
	}

	@NonNull
	@Override
	public BrowsableItem getParent() {
		return requireNonNull(super.getParent());
	}

	@NonNull
	@Override
	public PlayableItemPrefs getPrefs() {
		return this;
	}

	@NonNull
	@Override
	public FutureSupplier<MediaMetadataCompat> getMediaData() {
		FutureSupplier<MediaMetadataCompat> m = META.get(this);
		if (isMediaDataValid(m)) return m.fork();

		Promise<MediaMetadataCompat> load = new Promise<>();

		for (; !META.compareAndSet(this, m, load); m = META.get(this)) {
			if (m != null) return m.fork();
		}

		loadMeta().thenReplaceOrClear(META, this, load);
		m = META.get(this);
		return ((m != null) ? m : load).fork();
	}

	protected boolean isMediaDataValid(FutureSupplier<MediaMetadataCompat> d) {
		return d != null;
	}

	@NonNull
	@Override
	public FutureSupplier<Void> setDuration(long duration) {
		return getMediaData().then(md -> {
			MediaMetadataCompat.Builder b = new MediaMetadataCompat.Builder(md);
			b.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, duration);
			setMeta(completed(b.build()));
			updateTitles();
			getLib().getMetadataRetriever().updateDuration(this, duration);
			return completedVoid();
		});
	}

	@NonNull
	@Override
	public PlayableItem export(String exportId, BrowsableItem parent) {
		return ExportedItem.create(this, exportId, parent);
	}

	@NonNull
	protected FutureSupplier<MediaMetadataCompat> loadMeta() {
		return getLib().getMetadataRetriever().getMediaMetadata(this).then(this::buildMeta);
	}

	@NonNull
	protected FutureSupplier<MediaMetadataCompat> buildMeta(MetadataBuilder meta) {
		if (meta.getImageUri() == null) {
			return getParent().getIconUri().then(icon -> {
				if (icon != null) meta.setImageUri(icon.toString());
				return completed(meta.build());
			});
		} else {
			return completed(meta.build());
		}
	}

	protected void setMeta(FutureSupplier<MediaMetadataCompat> m) {
		reset();
		META.set(this, m);
		m.thenReplaceOrClear(META, this);
	}

	@SuppressWarnings("unchecked")
	protected void setMeta(MetadataBuilder mb) {
		FutureSupplier<MediaMetadataCompat> old = META.get(this);
		if (isMediaDataValid(old)) return;

		FutureSupplier<MediaMetadataCompat> m = buildMeta(mb);

		if (META.compareAndSet(this, old, m)) {
			m.onSuccess(md -> {
				if (!META.compareAndSet(this, m, completed(md))) return;
				if (old instanceof Completable<?>) ((Completable<MediaMetadataCompat>) old).complete(md);
			});
		} else {
			m.cancel();
		}
	}

	@Override
	protected void reset() {
		super.reset();
		meta = null;
	}

	@Override
	protected FutureSupplier<String> buildSubtitle() {
		return getMediaData().map(md -> {
			try (SharedTextBuilder tb = SharedTextBuilder.get()) {
				String base = buildSubtitle(md, tb);
				String streamUrl = StandaloneStreamItem.getStreamUrl(this);
				String badge = (streamUrl != null)
						? StreamHealthChecker.getInstance().getDisplayBadge(streamUrl)
						: null;
				if ((badge == null) || badge.isEmpty()) return base;
				if ((base == null) || base.isEmpty()) return badge;
				return base + "  •  " + badge;
			}
		});
	}

	protected FutureSupplier<String> buildTitle(int seqNum, BrowsableItemPrefs parentPrefs) {
		if (parentPrefs.getTitleNamePref()) {
			return getMediaData().map(md -> {
				try (SharedTextBuilder tb = SharedTextBuilder.get()) {
					if (seqNum != 0) tb.append(seqNum).append(". ");
					tb.append(getTitle(md));
					if (parentPrefs.getTitleFileNamePref()) tb.append(" - ").append(getResource().getName());
					return tb.toString();
				}
			});
		} else {
			try (SharedTextBuilder tb = SharedTextBuilder.get()) {
				if (seqNum != 0) tb.append(seqNum).append(". ");
				tb.append(getResource().getName());
				return completed(tb.toString());
			}
		}
	}

	protected String buildSubtitle(MediaMetadataCompat md, SharedTextBuilder tb) {
		BrowsableItemPrefs prefs = requireNonNull(getParent()).getPrefs();
		String s;

		if (prefs.getSubtitleNamePref()) {
			tb.append(getTitle(md));
		}

		if (prefs.getSubtitleFileNamePref()) {
			if (tb.length() != 0) tb.append(" - ");
			tb.append(getResource().getName());
		}

		if (prefs.getSubtitleAlbumPref()) {
			s = md.getString(MediaMetadataCompat.METADATA_KEY_ALBUM);
			if ((s != null) && !s.isEmpty()) {
				if (tb.length() != 0) tb.append(" - ");
				tb.append(s);
			}
		}

		if (prefs.getSubtitleArtistPref()) {
			s = md.getString(MediaMetadataCompat.METADATA_KEY_ARTIST);
			if (s == null) s = md.getString(MediaMetadataCompat.METADATA_KEY_ALBUM_ARTIST);
			if ((s != null) && !s.isEmpty()) {
				if (tb.length() != 0) tb.append(" - ");
				tb.append(s);
			}
		}

		if (prefs.getSubtitleDurationPref()) {
			long dur = md.getLong(MediaMetadataCompat.METADATA_KEY_DURATION);
			if (tb.length() != 0) tb.append(" - ");
			TextUtils.timeToString(tb, (int) (dur / 1000));
		}

		return tb.toString();
	}

	private String getTitle(MediaMetadataCompat md) {
		String title = md.getString(MediaMetadataCompat.METADATA_KEY_TITLE);
		if ((title == null) || (title = title.trim()).isEmpty()) {
			title = md.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE);
			return ((title == null) || (title = title.trim()).isEmpty()) ? getResource().getName() : title;
		}
		return title;
	}
}
