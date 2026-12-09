package my.app.permata.media.engine;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import my.app.permata.PermataApplication;
import my.app.utils.log.Log;

/**
 * Autonomous Self-Healing Playback Brain ("Phoenix Pipeline").
 *
 * Replaces ad-hoc per-channel patches with a closed-loop control system:
 *   Observe (video frames, audio track selection, stalls, errors)
 *     -> Diagnose (network/WAF vs manifest/demuxer vs missing audio codec vs video HW codec vs jitter)
 *     -> Heal (select next optimal decoding & proxy strategy automatically)
 *     -> Verify (require real video + audio + 10s smooth playback before rewarding)
 *     -> Learn (persist per-host strategy scores across app restarts with automatic rollback)
 */
public final class PlaybackBrain {

	public enum EngineKind {
		EXO,
		VLC
	}

	/**
	 * Ordered 8-rung self-healing strategy ladder spanning both ExoPlayer (Media3)
	 * and LibVLC (FFmpeg), with and without {@link LocalStreamHealerProxy}.
	 */
	public enum Strategy {
		// Phoenix v7.3 10-Rung Predictive Ladder:
		// Adds Broadcast Continuous MPEG-TS Stitcher rungs (EXO_PROXY_TS_STITCH & VLC_PROXY_TS_STITCH)
		// that convert choppy/lying Wowza/OSMF HLS into an unbroken CC+PCR+PTS-healed video/mp2t stream.
		EXO_PROXY_SANITIZED(EngineKind.EXO, true, false, false, false, false, 105),
		EXO_DIRECT(EngineKind.EXO, false, false, false, false, false, 90),
		EXO_PROXY_TOLERANT(EngineKind.EXO, true, true, true, false, false, 78),
		EXO_PROXY_TS_STITCH(EngineKind.EXO, true, true, false, false, true, 68),
		EXO_PROXY_SW_CODEC(EngineKind.EXO, true, true, true, true, false, 55),
		VLC_PROXY_TS_STITCH(EngineKind.VLC, true, true, false, false, true, 45),
		VLC_PROXY_HW_FULL(EngineKind.VLC, true, false, false, false, false, 38),
		VLC_PROXY_HW_NODR(EngineKind.VLC, true, true, false, false, false, 28),
		VLC_PROXY_SW_FFMPEG(EngineKind.VLC, true, true, false, true, false, 18),
		VLC_DIRECT_RAW(EngineKind.VLC, false, false, false, false, false, 10);

		public final EngineKind engine;
		public final boolean useProxy;
		public final boolean sanitizeManifest;
		public final boolean tolerantHls;
		public final boolean preferSoftwareDecode;
		public final boolean tsStitch;
		public final int basePriority;

		Strategy(EngineKind engine, boolean useProxy, boolean sanitizeManifest,
				 boolean tolerantHls, boolean preferSoftwareDecode, boolean tsStitch, int basePriority) {
			this.engine = engine;
			this.useProxy = useProxy;
			this.sanitizeManifest = sanitizeManifest;
			this.tolerantHls = tolerantHls;
			this.preferSoftwareDecode = preferSoftwareDecode;
			this.tsStitch = tsStitch;
			this.basePriority = basePriority;
		}
	}

	/**
	 * Diagnostic failure classes so the Brain skips irrelevant rungs instead of brute-forcing.
	 */
	public enum FailureCause {
		UPSTREAM_DEAD,        // Origin & all mirrors dead (404/410/500/DNS) -> abort fast
		NETWORK_OR_WAF,       // 401/403/406/451/HTTP2/timeout -> heal via LocalStreamHealerProxy
		MANIFEST_OR_DEMUXER,  // SampleQueueMappingException / ParserException / 0 video tracks
		AUDIO_UNSUPPORTED,    // Audio track present but unselected (e.g. AC-3/DTS/MP2/LATM) -> VLC
		VIDEO_DECODE_OR_BLACK,// MediaCodec error / 0 frames rendered / HW stall -> SW codec / VLC
		BUFFER_STALL_JITTER   // Repeated mid-stream pauses -> proxy prefetch / VLC proxy
	}

	// Bumped to v8 after fixing TS stitcher segment replay & enabling FLAG_DETECT_ACCESS_UNITS on EXO_PROXY_TS_STITCH
	private static final String PREFS_NAME = "phoenix_playback_brain_v8";
	private static final String[] SHARED_CDN_SUFFIXES = new String[]{
			"cloudfront.net", "akamaized.net", "akamaihd.net", "fastly.net",
			"amagi.tv", "wurl.tv", "jmp2.uk", "youtube.com", "youtu.be",
			"twitch.tv", "github.io", "pluto.tv", "samsung.wurl.tv"
	};
	private static final long MEMORY_TTL_MS = 7L * 24L * 60L * 60L * 1000L; // 7 days
	private static final int MAX_HOSTS = 256;

	private static final int REWARD_STABLE_PLAYBACK = 35;
	private static final int PENALTY_FAILURE = -45;
	private static final int PENALTY_JITTER = -25;
	private static final int MIN_SCORE = -120;
	private static final int MAX_SCORE = 220;

	private static final class HostMemory {
		final int[] scores = new int[Strategy.values().length];
		long updatedAtWallMs;

		HostMemory(long nowWallMs) {
			for (Strategy s : Strategy.values()) {
				scores[s.ordinal()] = s.basePriority;
			}
			this.updatedAtWallMs = nowWallMs;
		}
	}

	private static final ConcurrentHashMap<String, HostMemory> MEMORY = new ConcurrentHashMap<>();
	private static volatile boolean loaded = false;

	private PlaybackBrain() {
	}

	private static void ensureLoaded() {
		if (loaded) return;
		synchronized (MEMORY) {
			if (loaded) return;
			loaded = true;
			try {
				Context app = PermataApplication.get();
				if (app == null) return;
				SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
				long now = System.currentTimeMillis();
				Strategy[] all = Strategy.values();
				for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
					if (!(e.getValue() instanceof String raw)) continue;
					String[] parts = raw.split(",");
					if (parts.length < all.length + 1) continue;
					long savedAt = Long.parseLong(parts[0]);
					if ((now - savedAt) > MEMORY_TTL_MS || savedAt > now + 60_000L) continue;
					HostMemory hm = new HostMemory(savedAt);
					for (int i = 0; i < all.length; i++) {
						hm.scores[i] = Integer.parseInt(parts[i + 1]);
					}
					MEMORY.putIfAbsent(e.getKey(), hm);
				}
			} catch (Throwable ignored) {
			}
		}
	}

	private static void persistHost(@NonNull String hostKey, @NonNull HostMemory hm) {
		try {
			Context app = PermataApplication.get();
			if (app == null) return;
			StringBuilder sb = new StringBuilder(64);
			sb.append(hm.updatedAtWallMs);
			for (int sc : hm.scores) {
				sb.append(',').append(sc);
			}
			app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
					.edit()
					.putString(hostKey, sb.toString())
					.apply();
		} catch (Throwable ignored) {
		}
	}

	@NonNull
	private static HostMemory getOrCreateMemory(@NonNull String hostKey) {
		ensureLoaded();
		HostMemory hm = MEMORY.get(hostKey);
		if (hm != null) return hm;
		if (MEMORY.size() >= MAX_HOSTS) {
			MEMORY.clear();
		}
		HostMemory fresh = new HostMemory(System.currentTimeMillis());
		HostMemory existing = MEMORY.putIfAbsent(hostKey, fresh);
		return (existing != null) ? existing : fresh;
	}

	/**
	 * Returns true if the Brain's top-ranked strategy for this URI belongs to LibVLC.
	 * Allows ExoPlayerEngine to perform an instant 0ms handoff to VlcEngine for learned
	 * VLC-required hosts (e.g. non-MediaCodec audio/video or broken TS origins).
	 */
	/**
	 * Computes the learning key for a URI. For multi-tenant shared CDNs (CloudFront, Akamai,
	 * Amagi, jmp2.uk, etc.), scopes learning to {@code host/firstPathSegment} so one channel's
	 * codec quirk never poisons unrelated channels on the same CDN.
	 */
	@Nullable
	public static String scopeKey(@Nullable Uri uri) {
		String host = IptvStreamProfile.hostKey(uri);
		if (host == null || uri == null) return null;
		for (String suffix : SHARED_CDN_SUFFIXES) {
			if (host.equals(suffix) || host.endsWith("." + suffix)) {
				String path = uri.getPath();
				if (path != null && path.length() > 1) {
					int start = (path.charAt(0) == '/') ? 1 : 0;
					int slash = path.indexOf('/', start);
					String seg = (slash > start) ? path.substring(start, slash) : path.substring(start);
					if (!seg.isEmpty() && seg.length() <= 64) {
						return host + "/" + seg.toLowerCase(java.util.Locale.ROOT);
					}
				}
				break;
			}
		}
		return host;
	}

	/**
	 * Resets a host's learned strategy scores back to neutral if the locked engine fails all rungs,
	 * preventing any channel from ever getting permanently trapped in a broken engine.
	 */
	public static void resetKeyToNeutral(@Nullable Uri uri) {
		String key = scopeKey(uri);
		if (key == null) return;
		ensureLoaded();
		HostMemory fresh = new HostMemory(System.currentTimeMillis());
		MEMORY.put(key, fresh);
		persistHost(key, fresh);
		Log.i("[PHOENIX] Reset trapped strategy memory to neutral for ", key);
	}

	public static boolean prefersVlcForHost(@Nullable Uri uri) {
		if (uri == null) return false;
		if (IptvStreamProfile.isVlcPreferredProtocol(uri)) return true;
		String key = scopeKey(uri);
		if (key == null) return false;
		ensureLoaded();
		HostMemory hm = MEMORY.get(key);
		if (hm == null) return false;

		int bestExo = Integer.MIN_VALUE;
		int bestVlc = Integer.MIN_VALUE;
		synchronized (hm) {
			for (Strategy s : Strategy.values()) {
				int sc = hm.scores[s.ordinal()];
				if (s.engine == EngineKind.EXO) {
					if (sc > bestExo) bestExo = sc;
				} else {
					if (sc > bestVlc) bestVlc = sc;
				}
			}
		}
		return bestVlc > bestExo;
	}

	/**
	 * Selects the highest-scored initial strategy for a given engine & URI.
	 */
	@NonNull
	public static Strategy selectInitialStrategy(@NonNull EngineKind engine, @Nullable Uri uri) {
		if (uri == null || !IptvStreamProfile.isHttpScheme(uri)) {
			return (engine == EngineKind.EXO) ? Strategy.EXO_DIRECT : Strategy.VLC_DIRECT_RAW;
		}
		String key = scopeKey(uri);
		if (key == null) {
			return (engine == EngineKind.EXO) ? Strategy.EXO_PROXY_SANITIZED : Strategy.VLC_PROXY_HW_FULL;
		}
		HostMemory hm = getOrCreateMemory(key);
		Strategy best = (engine == EngineKind.EXO) ? Strategy.EXO_PROXY_SANITIZED : Strategy.VLC_PROXY_HW_FULL;
		int bestScore = Integer.MIN_VALUE;
		synchronized (hm) {
			for (Strategy s : Strategy.values()) {
				if (s.engine != engine) continue;
				int sc = hm.scores[s.ordinal()];
				if (sc > bestScore) {
					bestScore = sc;
					best = s;
				}
			}
		}
		// If host already has a learned mirror or verified non-default headers, skip EXO_DIRECT
		if (best == Strategy.EXO_DIRECT) {
			IptvStreamProfile.MirrorResolution mr = IptvStreamProfile.getLearnedMirror(uri.toString());
			if (mr != null) {
				return Strategy.EXO_PROXY_SANITIZED;
			}
		}
		return best;
	}

	/**
	 * Records a strategy failure, updates reinforcement scores, and computes the optimal
	 * next strategy within the current engine — or returns {@code null} when the engine
	 * should hand off to the companion engine (Exo -> VLC) or terminate on dead upstream.
	 */
	@Nullable
	public static Strategy recordFailureAndSelectNext(
			@Nullable Uri uri,
			@NonNull Strategy failedStrategy,
			@NonNull FailureCause cause,
			@NonNull Set<Strategy> attemptedInSession) {
		attemptedInSession.add(failedStrategy);

		// Do not waste decoder switches on a genuinely dead origin server
		if (cause == FailureCause.UPSTREAM_DEAD) {
			Log.w("[PHOENIX] Upstream dead for ", uri, " — aborting strategy ladder.");
			return null;
		}

		String key = scopeKey(uri);
		if (key != null && IptvStreamProfile.isHttpScheme(uri)) {
			HostMemory hm = getOrCreateMemory(key);
			int delta = (cause == FailureCause.BUFFER_STALL_JITTER) ? PENALTY_JITTER : PENALTY_FAILURE;
			synchronized (hm) {
				hm.scores[failedStrategy.ordinal()] = clamp(hm.scores[failedStrategy.ordinal()] + delta);
				// Root-cause cross-penalties so we don't repeat doomed rungs on next launch
				if (cause == FailureCause.AUDIO_UNSUPPORTED && failedStrategy.engine == EngineKind.EXO) {
					for (Strategy s : Strategy.values()) {
						if (s.engine == EngineKind.EXO) {
							hm.scores[s.ordinal()] = clamp(Math.min(hm.scores[s.ordinal()], 0));
						}
					}
					hm.scores[Strategy.VLC_PROXY_HW_FULL.ordinal()] =
							clamp(Math.max(hm.scores[Strategy.VLC_PROXY_HW_FULL.ordinal()], 90));
				}
				hm.updatedAtWallMs = System.currentTimeMillis();
			}
			persistHost(key, hm);
		}

		// Audio codec unsupported on ExoPlayer -> skip remaining Exo rungs and hand off to VLC immediately
		if (cause == FailureCause.AUDIO_UNSUPPORTED && failedStrategy.engine == EngineKind.EXO) {
			Log.i("[PHOENIX] Audio codec unsupported on ExoPlayer -> fast handoff to LibVLC for ", uri);
			return null;
		}

		// Choose best remaining untried strategy within the SAME engine tailored to the root cause
		List<Strategy> candidates = buildCauseOrderedCandidates(failedStrategy.engine, cause, uri);
		for (Strategy cand : candidates) {
			if (!attemptedInSession.contains(cand)) {
				Log.i("[PHOENIX] Escalating ", failedStrategy, " --(", cause, ")--> ", cand, " for ", uri);
				return cand;
			}
		}

		Log.i("[PHOENIX] Engine ", failedStrategy.engine, " rungs exhausted (", attemptedInSession,
				") for ", uri, " -> handoff/terminal.");
		return null;
	}

	/**
	 * Rewards a strategy after verified healthy playback (real video frames + audio + >=10s smooth).
	 */
	public static void recordStableSuccess(@Nullable Uri uri, @NonNull Strategy strategy) {
		String key = scopeKey(uri);
		if (key == null || !IptvStreamProfile.isHttpScheme(uri)) return;
		HostMemory hm = getOrCreateMemory(key);
		synchronized (hm) {
			int cur = hm.scores[strategy.ordinal()];
			int boosted = clamp(Math.max(cur + REWARD_STABLE_PLAYBACK, strategy.basePriority + 40));
			// Ensure the verified winner outranks all other strategies for this host
			int maxOther = Integer.MIN_VALUE;
			for (Strategy s : Strategy.values()) {
				if (s != strategy) {
					maxOther = Math.max(maxOther, hm.scores[s.ordinal()]);
				}
			}
			if (boosted <= maxOther) {
				boosted = clamp(maxOther + 15);
			}
			hm.scores[strategy.ordinal()] = boosted;
			hm.updatedAtWallMs = System.currentTimeMillis();
		}
		persistHost(key, hm);
		Log.i("[PHOENIX] Learned & locked winning strategy ", strategy, " for host ", key);
	}

	@NonNull
	public static Set<Strategy> newSessionAttemptSet() {
		return EnumSet.noneOf(Strategy.class);
	}

	@NonNull
	private static List<Strategy> buildCauseOrderedCandidates(
			@NonNull EngineKind engine, @NonNull FailureCause cause, @Nullable Uri uri) {
		boolean isHttp = IptvStreamProfile.isHttpScheme(uri);
		List<Strategy> out = new ArrayList<>(4);
		if (engine == EngineKind.EXO) {
			if (!isHttp) return out;
			switch (cause) {
				case NETWORK_OR_WAF:
					out.add(Strategy.EXO_PROXY_SANITIZED);
					out.add(Strategy.EXO_PROXY_TOLERANT);
					out.add(Strategy.EXO_PROXY_TS_STITCH);
					out.add(Strategy.EXO_DIRECT);
					break;
				case BUFFER_STALL_JITTER:
					out.add(Strategy.EXO_PROXY_TS_STITCH);
					out.add(Strategy.EXO_PROXY_SANITIZED);
					out.add(Strategy.EXO_PROXY_TOLERANT);
					break;
				case MANIFEST_OR_DEMUXER:
					out.add(Strategy.EXO_PROXY_TOLERANT);
					out.add(Strategy.EXO_PROXY_TS_STITCH);
					out.add(Strategy.EXO_PROXY_SANITIZED);
					break;
				case VIDEO_DECODE_OR_BLACK:
					out.add(Strategy.EXO_PROXY_SW_CODEC);
					out.add(Strategy.EXO_PROXY_TS_STITCH);
					out.add(Strategy.EXO_PROXY_TOLERANT);
					break;
				default:
					break;
			}
		} else {
			if (!isHttp) {
				out.add(Strategy.VLC_DIRECT_RAW);
				return out;
			}
			switch (cause) {
				case VIDEO_DECODE_OR_BLACK:
					out.add(Strategy.VLC_PROXY_HW_NODR);
					out.add(Strategy.VLC_PROXY_SW_FFMPEG);
					out.add(Strategy.VLC_PROXY_TS_STITCH);
					out.add(Strategy.VLC_DIRECT_RAW);
					break;
				case BUFFER_STALL_JITTER:
					out.add(Strategy.VLC_PROXY_TS_STITCH);
					out.add(Strategy.VLC_PROXY_HW_FULL);
					out.add(Strategy.VLC_PROXY_HW_NODR);
					out.add(Strategy.VLC_PROXY_SW_FFMPEG);
					break;
				case NETWORK_OR_WAF:
				case MANIFEST_OR_DEMUXER:
				default:
					out.add(Strategy.VLC_PROXY_TS_STITCH);
					out.add(Strategy.VLC_PROXY_HW_FULL);
					out.add(Strategy.VLC_PROXY_HW_NODR);
					out.add(Strategy.VLC_PROXY_SW_FFMPEG);
					out.add(Strategy.VLC_DIRECT_RAW);
					break;
			}
		}
		// Sort tie-breakers gently by persisted score when host memory exists
		String key = scopeKey(uri);
		HostMemory hm = (key != null) ? MEMORY.get(key) : null;
		if (hm != null && cause != FailureCause.VIDEO_DECODE_OR_BLACK) {
			synchronized (hm) {
				out.sort(Comparator.comparingInt((Strategy s) -> hm.scores[s.ordinal()]).reversed());
			}
		}
		return out;
	}

	private static int clamp(int score) {
		return Math.max(MIN_SCORE, Math.min(MAX_SCORE, score));
	}
}
