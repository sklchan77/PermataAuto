package my.app.permata.media.engine;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import my.app.permata.PermataApplication;
import my.app.utils.log.Log;

/**
 * Autonomous Network & Global Mirror Intelligence ("Phoenix v3").
 *
 * Provides two zero-dependency self-healing layers when a stream's saved origin fails:
 * 1. DNS-over-HTTPS (DoH) Multi-IP Resolver (Cloudflare 1.1.1.1 + Google 8.8.8.8):
 *    Bypasses ISP DNS poisoning, stale carrier DNS, and single dead CDN edges by resolving
 *    both IPv4 (A) and IPv6 (AAAA) records directly over HTTPS JSON.
 * 2. Three-Tier Autonomous Mirror Discovery (zero user intervention):
 *    - Tier A: Cross-playlist local mirror memory (indexes every channel across Favorites/TV/Playlists).
 *    - Tier B: Known multi-CDN origin path variants (e.g. CloudFront/backup mirrors for OSMF/Wowza relays).
 *    - Tier C: On-demand streaming lookup against the public global iptv-org directory
 *      (cached to app cacheDir for 24h, scanned line-by-line in <64 KB RAM) to automatically
 *      discover working alternate mirrors for any channel whose origin is down or carrier-blocked.
 */
public final class GlobalMirrorResolver {

	private static final long DOH_CACHE_TTL_MS = 15L * 60_000L; // 15 min
	private static final long DIRECTORY_CACHE_TTL_MS = 24L * 60L * 60L * 1000L; // 24 hours
	private static final String DIRECTORY_CACHE_FILENAME = "phoenix_global_iptv_index.m3u";
	private static final String IPTV_ORG_INDEX_URL = "https://iptv-org.github.io/iptv/index.m3u";
	private static final int DOH_TIMEOUT_MS = 1500;
	private static final int DIRECTORY_CONNECT_TIMEOUT_MS = 3500;
	private static final int DIRECTORY_READ_TIMEOUT_MS = 6000;
	private static final int MAX_LOCAL_INDEX_KEYS = 1024;

	private static final Pattern DOH_DATA_FIELD = Pattern.compile("\"data\"\\s*:\\s*\"([^\"]+)\"");
	private static final Pattern IPV4_LITERAL = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");
	private static final Pattern IPV6_LITERAL = Pattern.compile("^[0-9a-fA-F:]+$");

	private static final class DohEntry {
		final List<String> ips;
		final long resolvedAtMs;

		DohEntry(List<String> ips, long resolvedAtMs) {
			this.ips = ips;
			this.resolvedAtMs = resolvedAtMs;
		}
	}

	private static final ConcurrentHashMap<String, DohEntry> DOH_CACHE = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<String, Set<String>> GLOBAL_LOCAL_CATALOG = new ConcurrentHashMap<>();
	private static final Object DIRECTORY_LOCK = new Object();
	private static volatile long lastDirectoryDownloadAttemptMs = 0L;

	private GlobalMirrorResolver() {
	}

	/**
	 * Records a channel name -> stream URL into the cross-playlist local mirror memory
	 * so a broken Favorite can automatically heal using working mirrors from TV/Playlist tabs.
	 */
	public static void indexLocalChannel(@Nullable String channelName, @Nullable String rawUrl) {
		if (channelName == null || rawUrl == null) return;
		String cleanUrl = IptvStreamProfile.parse(rawUrl).cleanUrl;
		if (!IptvStreamProfile.isHttpScheme(Uri.parse(cleanUrl))) return;
		String norm = IptvStreamProfile.normalizeChannelName(channelName);
		if (norm.length() < 3) return;
		if (GLOBAL_LOCAL_CATALOG.size() >= MAX_LOCAL_INDEX_KEYS) {
			GLOBAL_LOCAL_CATALOG.clear();
		}
		Set<String> set = GLOBAL_LOCAL_CATALOG.computeIfAbsent(
				norm, k -> Collections.synchronizedSet(new LinkedHashSet<>()));
		synchronized (set) {
			if (set.size() < 12) {
				set.add(cleanUrl);
			}
		}
	}

	/**
	 * Resolves all candidate IPv4 & IPv6 addresses for {@code host} using Cloudflare & Google
	 * DNS-over-HTTPS (DoH) + system DNS, filtering out any already-failed IP.
	 */
	@NonNull
	public static List<String> resolveAlternateIpsViaDoH(@NonNull String host, @Nullable String failedIp) {
		if (isIpLiteral(host)) return Collections.emptyList();
		long now = SystemClock.elapsedRealtime();
		DohEntry cached = DOH_CACHE.get(host.toLowerCase(Locale.ROOT));
		List<String> allIps;
		if (cached != null && (now - cached.resolvedAtMs) < DOH_CACHE_TTL_MS) {
			allIps = cached.ips;
		} else {
			Set<String> found = new LinkedHashSet<>();
			boolean ipv6Avail = hasActiveGlobalIpv6();
			// 1. Cloudflare DoH (IPv4 first; AAAA only when device has real global IPv6)
			queryDohEndpoint("https://1.1.1.1/dns-query?name=", host, "A", found);
			if (ipv6Avail) {
				queryDohEndpoint("https://1.1.1.1/dns-query?name=", host, "AAAA", found);
			}
			// 2. Google DoH fallback only if Cloudflare yielded <= 1 distinct IP (or only failedIp)
			boolean hasNewAlt = false;
			for (String ip : found) {
				if (failedIp == null || !ip.equalsIgnoreCase(failedIp)) { hasNewAlt = true; break; }
			}
			if (!hasNewAlt) {
				queryDohEndpoint("https://dns.google/resolve?name=", host, "A", found);
				if (ipv6Avail) {
					queryDohEndpoint("https://dns.google/resolve?name=", host, "AAAA", found);
				}
			}
			// 3. System DNS all records (multi-A / dual-stack)
			try {
				InetAddress[] sysAddrs = InetAddress.getAllByName(host);
				if (sysAddrs != null) {
					for (InetAddress a : sysAddrs) {
						String ip = a.getHostAddress();
						if (ip != null && !ip.isEmpty()) {
							int pct = ip.indexOf('%');
							if (pct > 0) ip = ip.substring(0, pct);
							found.add(ip);
						}
					}
				}
			} catch (Throwable ignored) {
			}

			allIps = found.isEmpty() ? Collections.emptyList() : new ArrayList<>(found);
			if (DOH_CACHE.size() >= 256) DOH_CACHE.clear();
			DOH_CACHE.put(host.toLowerCase(Locale.ROOT), new DohEntry(allIps, now));
			if (!allIps.isEmpty()) {
				Log.i("[PHOENIX_DOH] Resolved ", host, " -> ", allIps);
			}
		}

		if (allIps.isEmpty()) return Collections.emptyList();
		List<String> filtered = new ArrayList<>(allIps.size());
		for (String ip : allIps) {
			if (failedIp == null || !ip.equalsIgnoreCase(failedIp)) {
				filtered.add(ip);
			}
		}
		return filtered;
	}

	private static void queryDohEndpoint(@NonNull String baseEndpoint, @NonNull String host,
										 @NonNull String recordType, @NonNull Set<String> out) {
		HttpURLConnection conn = null;
		try {
			String urlStr = baseEndpoint + URLEncoder.encode(host, "UTF-8") + "&type=" + recordType;
			conn = (HttpURLConnection) new URL(urlStr).openConnection();
			conn.setConnectTimeout(DOH_TIMEOUT_MS);
			conn.setReadTimeout(DOH_TIMEOUT_MS);
			conn.setRequestMethod("GET");
			conn.setRequestProperty("Accept", "application/dns-json");
			conn.setRequestProperty("User-Agent", "PermataAuto-DoH/1.0");
			int code = conn.getResponseCode();
			if (code == 200) {
				StringBuilder sb = new StringBuilder(512);
				try (BufferedReader br = new BufferedReader(
						new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
					String line;
					while ((line = br.readLine()) != null && sb.length() < 8192) {
						sb.append(line);
					}
				}
				String json = sb.toString();
				int ansIdx = json.indexOf("\"Answer\"");
				if (ansIdx >= 0) {
					Matcher m = DOH_DATA_FIELD.matcher(json.substring(ansIdx));
					while (m.find()) {
						String val = m.group(1).trim();
						if ("A".equals(recordType) && IPV4_LITERAL.matcher(val).matches()) {
							out.add(val);
						} else if ("AAAA".equals(recordType) && val.contains(":")
								&& IPV6_LITERAL.matcher(val).matches()) {
							out.add(val);
						}
					}
				}
			}
		} catch (Throwable ignored) {
		} finally {
			if (conn != null) {
				try { conn.disconnect(); } catch (Throwable ignored) {}
			}
		}
	}

	private static boolean hasActiveGlobalIpv6() {
		try {
			Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
			while (ifaces != null && ifaces.hasMoreElements()) {
				NetworkInterface nif = ifaces.nextElement();
				if (!nif.isUp() || nif.isLoopback()) continue;
				Enumeration<InetAddress> addrs = nif.getInetAddresses();
				while (addrs.hasMoreElements()) {
					InetAddress a = addrs.nextElement();
					if (a instanceof Inet6Address && !a.isLinkLocalAddress()
							&& !a.isLoopbackAddress() && !a.isSiteLocalAddress()) {
						return true;
					}
				}
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	public static boolean isIpLiteral(@Nullable String host) {
		if (host == null || host.isEmpty()) return false;
		if (IPV4_LITERAL.matcher(host).matches()) return true;
		String h = (host.startsWith("[") && host.endsWith("]")) ? host.substring(1, host.length() - 1) : host;
		return h.contains(":") && IPV6_LITERAL.matcher(h).matches();
	}

	/**
	 * Discovers alternate live mirror URLs for a failing stream across:
	 * 1. Cross-playlist local catalog memory,
	 * 2. Known resilient multi-CDN origin path variants (e.g. CloudFront alternates for OSMF relays),
	 * 3. On-demand global public iptv-org directory lookup (cached 24h on disk).
	 */
	@NonNull
	public static List<String> discoverExternalMirrors(
			@NonNull String failedCleanUrl,
			@Nullable String channelName,
			boolean allowOnlineDirectory) {
		Set<String> out = new LinkedHashSet<>();

		// Tier A: Cross-playlist local mirror memory
		String normName = IptvStreamProfile.normalizeChannelName(channelName);
		if (normName.length() >= 3) {
			Set<String> localMatches = GLOBAL_LOCAL_CATALOG.get(normName);
			if (localMatches != null) {
				synchronized (localMatches) {
					for (String u : localMatches) {
						if (!u.equals(failedCleanUrl)) out.add(u);
					}
				}
			}
		}

		// Tier B: Resilient multi-CDN path alternates for well-known OSMF / Wowza relays
		addKnownMultiCdnAlternates(failedCleanUrl, out);

		// Tier C: Global public iptv-org directory lookup (only when origin is unreachable/dead)
		if (allowOnlineDirectory && channelName != null && !channelName.trim().isEmpty()) {
			searchGlobalPublicDirectory(failedCleanUrl, channelName, out);
		}

		out.remove(failedCleanUrl);
		return out.isEmpty() ? Collections.emptyList() : new ArrayList<>(out);
	}

	private static void addKnownMultiCdnAlternates(@NonNull String url, @NonNull Set<String> out) {
		String low = url.toLowerCase(Locale.ROOT);
		// GOOD TV Taiwan (live.streamingfast.net/osmflivechN.m3u8) official CloudFront & backup HLS paths
		if (low.contains("streamingfast.net/osmflivech")) {
			int idx = low.indexOf("osmflivech");
			String tail = low.substring(idx + "osmflivech".length());
			int dot = tail.indexOf('.');
			String chNum = (dot > 0) ? tail.substring(0, dot) : tail;
			if (!chNum.isEmpty() && chNum.length() <= 2 && chNum.chars().allMatch(Character::isDigit)) {
				out.add("https://dqhxk7sbp7xog.cloudfront.net/hls-live/goodtv/_definst_/liveevent/live-ch" + chNum + "-2.m3u8");
				out.add("https://dqhxk7sbp7xog.cloudfront.net/hls-live/goodtv/_definst_/liveevent/live-ch" + chNum + "-1.m3u8");
				out.add("https://dqhxk7sbp7xog.cloudfront.net/osmflivech" + chNum + ".m3u8");
				out.add("http://live-350k.streamingfast.net/hls-live/goodtv/_definst_/liveevent/live-ch" + chNum + "-1.m3u8");
			}
		}
	}

	private static void searchGlobalPublicDirectory(@NonNull String failedCleanUrl,
													@NonNull String channelName,
													@NonNull Set<String> out) {
		File cacheFile = ensureGlobalDirectoryFile();
		if (cacheFile == null || !cacheFile.exists() || cacheFile.length() < 1024) return;

		Set<String> targetTokens = buildSearchVariants(channelName);
		if (targetTokens.isEmpty()) return;
		String targetChannelNum = extractChannelNumber(channelName);

		String failedHost = IptvStreamProfile.hostKey(Uri.parse(failedCleanUrl));
		try (BufferedReader br = new BufferedReader(
				new InputStreamReader(new FileInputStream(cacheFile), StandardCharsets.UTF_8), 32768)) {
			String line;
			boolean matchedExtInf = false;
			while ((line = br.readLine()) != null) {
				String trimmed = line.trim();
				if (trimmed.isEmpty()) continue;
				if (trimmed.startsWith("#EXTINF")) {
					matchedExtInf = extInfMatchesChannel(trimmed, targetTokens, targetChannelNum);
				} else if (!trimmed.startsWith("#")) {
					if (matchedExtInf) {
						matchedExtInf = false;
						String cand = IptvStreamProfile.parse(trimmed).cleanUrl;
						if (!cand.equals(failedCleanUrl) && IptvStreamProfile.isHttpScheme(Uri.parse(cand))) {
							String candHost = IptvStreamProfile.hostKey(Uri.parse(cand));
							// Prefer different host (avoids retrying the same timed-out server)
							if (failedHost == null || !failedHost.equals(candHost)) {
								out.add(cand);
								if (out.size() >= 8) break;
							}
						}
					}
				}
			}
		} catch (Throwable ex) {
			Log.w("[PHOENIX_DIR] Error scanning cached global directory: ", ex.getMessage());
		}
	}

	@NonNull
	private static Set<String> buildSearchVariants(@NonNull String channelName) {
		Set<String> keys = new LinkedHashSet<>();
		String norm = IptvStreamProfile.normalizeChannelName(channelName);
		if (norm.length() >= 3) keys.add(norm);

		// Extract primary ASCII brand part & CJK brand part when channel name is bilingual
		// e.g. "GOOD TV 好消息綜合台" -> ["good tv", "好消息綜合台", "好消息"]
		String asciiOnly = norm.replaceAll("[^a-z0-9 ]+", " ").replaceAll("\\s+", " ").trim();
		if (asciiOnly.length() >= 4) keys.add(asciiOnly);
		String cjkOnly = norm.replaceAll("[a-z0-9 ]+", " ").replaceAll("\\s+", " ").trim();
		if (cjkOnly.length() >= 2) keys.add(cjkOnly);
		return keys;
	}

	private static boolean extInfMatchesChannel(@NonNull String extInfLine,
												@NonNull Set<String> targetKeys,
												@Nullable String targetChannelNum) {
		int comma = extInfLine.lastIndexOf(',');
		if (comma < 0 || comma + 1 >= extInfLine.length()) return false;
		String display = extInfLine.substring(comma + 1).trim();
		if (display.isEmpty()) return false;
		String normDisplay = IptvStreamProfile.normalizeChannelName(display);
		if (normDisplay.isEmpty()) return false;

		// Strict channel-number guard across ALL matches (exact + prefix) so e.g.
		// "GOOD TV 二台(真理台)" (ch 2) NEVER accidentally matches "Good TV" (ch 1)!
		String displayNum = extractChannelNumber(display);
		if (targetChannelNum != null && displayNum != null && !targetChannelNum.equals(displayNum)) {
			return false;
		}
		if (targetChannelNum != null && !"1".equals(targetChannelNum) && displayNum == null) {
			return false;
		}

		for (String target : targetKeys) {
			if (normDisplay.equals(target)) return true;
			if (target.length() >= 5 && (normDisplay.startsWith(target + " ") || target.startsWith(normDisplay + " "))) {
				return true;
			}
		}
		return false;
	}

	@Nullable
	private static String extractChannelNumber(@NonNull String raw) {
		String s = raw.toLowerCase(Locale.ROOT);
		if (s.contains("二台") || s.contains("真理台") || s.contains("ch2") || s.contains("tv2") || s.contains("tv 2")) return "2";
		if (s.contains("三台") || s.contains("ch3") || s.contains("tv3") || s.contains("tv 3")) return "3";
		if (s.contains("一台") || s.contains("綜合台") || s.contains("综合台") || s.contains("ch1") || s.contains("tv1") || s.contains("tv 1")) return "1";
		String norm = IptvStreamProfile.normalizeChannelName(raw);
		int i = norm.length() - 1;
		while (i >= 0 && Character.isDigit(norm.charAt(i))) i--;
		if (i < norm.length() - 1) return norm.substring(i + 1);
		return null;
	}

	@Nullable
	private static File ensureGlobalDirectoryFile() {
		Context app = PermataApplication.get();
		if (app == null) return null;
		File cacheFile = new File(app.getCacheDir(), DIRECTORY_CACHE_FILENAME);
		long nowWall = System.currentTimeMillis();
		if (cacheFile.exists() && cacheFile.length() > 1024
				&& (nowWall - cacheFile.lastModified()) < DIRECTORY_CACHE_TTL_MS) {
			return cacheFile;
		}
		synchronized (DIRECTORY_LOCK) {
			nowWall = System.currentTimeMillis();
			if (cacheFile.exists() && cacheFile.length() > 1024
					&& (nowWall - cacheFile.lastModified()) < DIRECTORY_CACHE_TTL_MS) {
				return cacheFile;
			}
			long nowMono = SystemClock.elapsedRealtime();
			// Avoid hammering GitHub if offline (10-min cooldown between failed downloads)
			if (lastDirectoryDownloadAttemptMs > 0L && (nowMono - lastDirectoryDownloadAttemptMs) < 10L * 60_000L) {
				return cacheFile.exists() ? cacheFile : null;
			}
			lastDirectoryDownloadAttemptMs = nowMono;

			HttpURLConnection conn = null;
			File tmp = new File(app.getCacheDir(), DIRECTORY_CACHE_FILENAME + ".tmp");
			try {
				Log.i("[PHOENIX_DIR] Syncing global iptv-org mirror directory (24h cache)...");
				conn = (HttpURLConnection) new URL(IPTV_ORG_INDEX_URL).openConnection();
				conn.setConnectTimeout(DIRECTORY_CONNECT_TIMEOUT_MS);
				conn.setReadTimeout(DIRECTORY_READ_TIMEOUT_MS);
				conn.setRequestProperty("User-Agent", IptvStreamProfile.resolveBrowserUserAgent());
				if (conn.getResponseCode() == 200) {
					try (InputStream in = conn.getInputStream();
						 FileOutputStream fos = new FileOutputStream(tmp)) {
						byte[] buf = new byte[16384];
						int n;
						while ((n = in.read(buf)) > 0) {
							fos.write(buf, 0, n);
						}
					}
					if (tmp.length() > 4096) {
						if (cacheFile.exists()) cacheFile.delete();
						if (tmp.renameTo(cacheFile)) {
							Log.i("[PHOENIX_DIR] Cached global mirror directory (", cacheFile.length(), " bytes)");
							return cacheFile;
						}
					}
				}
			} catch (Throwable ex) {
				Log.w("[PHOENIX_DIR] Global directory sync skipped: ", ex.getMessage());
			} finally {
				if (tmp.exists()) tmp.delete();
				if (conn != null) {
					try { conn.disconnect(); } catch (Throwable ignored) {}
				}
			}
			return cacheFile.exists() ? cacheFile : null;
		}
	}

	/**
	 * Formats an IP literal for URL authority (brackets IPv6 addresses cleanly).
	 */
	@NonNull
	public static String formatHostLiteral(@NonNull String ip) {
		return (ip.contains(":") && !ip.startsWith("[")) ? ("[" + ip + "]") : ip;
	}

	/**
	 * Builds a direct-IP URL preserving path, query, and port from {@code originalUrl}.
	 */
	@Nullable
	public static String buildDirectIpUrl(@NonNull String originalUrl, @NonNull String targetIp) {
		try {
			URL u = new URL(originalUrl);
			int port = u.getPort();
			String portPart = (port > 0) ? (":" + port) : "";
			String file = (u.getFile() != null && !u.getFile().isEmpty()) ? u.getFile() : "/";
			return u.getProtocol() + "://" + formatHostLiteral(targetIp) + portPart + file;
		} catch (Exception ignored) {
			return null;
		}
	}

	/**
	 * Extracts the numeric IP address from a SocketTimeoutException message if present,
	 * e.g. {@code failed to connect to live.streamingfast.net/211.21.19.128 (port 443)}.
	 */
	@Nullable
	public static String extractFailedIpFromError(@Nullable Throwable ex) {
		if (ex == null || ex.getMessage() == null) return null;
		String msg = ex.getMessage();
		int slash = msg.indexOf('/');
		if (slash < 0) return null;
		int end = slash + 1;
		while (end < msg.length()) {
			char c = msg.charAt(end);
			if (Character.isDigit(c) || c == '.' || c == ':' || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
				end++;
			} else {
				break;
			}
		}
		String candidate = msg.substring(slash + 1, end);
		return isIpLiteral(candidate) ? candidate : null;
	}

	public static boolean isSniSupported() {
		return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N;
	}
}
