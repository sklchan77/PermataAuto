package my.app.permata.media.lib;

import android.content.Context;

import androidx.annotation.NonNull;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import my.app.utils.log.Log;

/**
 * Provides the bundled Permata Default TV and Default Radio M3U playlists.
 * Tries {@code assets/default_m3u/*.m3u} first so external asset overrides work,
 * and transparently falls back to the compiled-in M3U payload if the asset files
 * are missing from the APK build.
 */
public final class DefaultM3uCatalog {
	public static final String DEFAULT_TV_ASSET = "default_m3u/permata_default_tv.m3u";
	public static final String DEFAULT_RADIO_ASSET = "default_m3u/permata_default_radio.m3u";

	private static final String FALLBACK_TV_M3U =
			"#EXTM3U\n" +
			"#PLAYLIST:Permata Auto Default TV\n" +
			"#EXT-X-MEDIA:TYPE=VIDEO\n" +
			"\n" +
			"#EXTINF:-1 tvg-id=\"TV1.my\" tvg-logo=\"https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/malaysia/tv1-my.png\" group-title=\"IPTV - Malaysia\",RTM TV1\n" +
			"https://d25tgymtnqzu8s.cloudfront.net/smil:tv1/playlist.m3u8?id=1\n" +
			"#EXTINF:-1 tvg-id=\"TV2.my\" tvg-logo=\"https://tv2.rtm.gov.my/assets/img/TV2.png\" group-title=\"IPTV - Malaysia\",RTM TV2\n" +
			"https://d25tgymtnqzu8s.cloudfront.net/smil:tv2/playlist.m3u8?id=2\n" +
			"#EXTINF:-1 tvg-id=\"Okey.my\" tvg-logo=\"https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/malaysia/okey-my.png\" group-title=\"IPTV - Malaysia\",RTM Okey\n" +
			"https://d25tgymtnqzu8s.cloudfront.net/smil:okey/playlist.m3u8?id=3\n" +
			"#EXTINF:-1 tvg-id=\"BeritaRTM.my\" tvg-logo=\"https://berita.rtm.gov.my/images/01-homepage/logo-berita.png\" group-title=\"IPTV - Malaysia\",Berita RTM\n" +
			"https://d25tgymtnqzu8s.cloudfront.net/smil:berita/playlist.m3u8?id=5\n" +
			"#EXTINF:-1 tvg-id=\"CNA.sg\" tvg-logo=\"https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/singapore/cna-sg.png\" group-title=\"IPTV - Asia-Pacific\",CNA (Channel NewsAsia)\n" +
			"https://d2e1asnsl7br7b.cloudfront.net/7782e205e72f43aeb4a48ec97f66ebbe/index_5.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"NHKWorldJapan.jp\" tvg-logo=\"https://upload.wikimedia.org/wikipedia/commons/thumb/7/7b/NHK_World.svg/424px-NHK_World.svg.png\" group-title=\"IPTV - Asia-Pacific\",NHK World-Japan\n" +
			"https://nhkwlive-ojp.akamaized.net/hls/live/2003459/nhkwlive-ojp-en/index_4M.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"Arirang.kr\" tvg-logo=\"https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/international/arirang-int.png\" group-title=\"IPTV - Asia-Pacific\",Arirang TV (Korea)\n" +
			"https://amdlive-ch01-ctnd-com.akamaized.net/arirang_1ch/smil:arirang_1ch.smil/playlist.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"RTHKTV31.hk\" tvg-logo=\"https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/hong-kong/rthk-tv-31-hk.png\" group-title=\"IPTV - Asia-Pacific\",RTHK TV 31 (Hong Kong)\n" +
			"https://rthktv31-live.akamaized.net/hls/live/2036818/RTHKTV31/master.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"RTHKTV32.hk\" tvg-logo=\"https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/hong-kong/rthk-tv-32-hk.png\" group-title=\"IPTV - Asia-Pacific\",RTHK TV 32 (Hong Kong)\n" +
			"https://rthktv32-live.akamaized.net/hls/live/2036819/RTHKTV32/master.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"ABCNews.au\" tvg-logo=\"https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/australia/abc-news-au.png\" group-title=\"IPTV - Asia-Pacific\",ABC News Australia\n" +
			"https://abc-iview-mediapackagestreams-2.akamaized.net/out/v1/6e1cc6d25ec0480ea099a5399d73bc4b/index.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"AlJazeera.qa@English\" tvg-logo=\"https://commons.wikimedia.org/wiki/Special:FilePath/Al_Jazeera_Media_Network_Logo_design.png\" group-title=\"IPTV - Global News\",Al Jazeera English\n" +
			"https://live-hls-web-aje.getaj.net/AJE/index.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"DWEnglish.de\" tvg-logo=\"https://commons.wikimedia.org/wiki/Special:FilePath/DW_Logo_2012.png?width=320\" group-title=\"IPTV - Global News\",DW English\n" +
			"https://dwamdstream102.akamaized.net/hls/live/2015525/dwstream102/index.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"France24.fr@English\" tvg-logo=\"https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/france/france-24-fr.png\" group-title=\"IPTV - Global News\",France 24 English\n" +
			"https://france24-hls-live.akamaized.net/hls/live/2025672/france24_en/master.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"TRTWorld.tr\" tvg-logo=\"https://commons.wikimedia.org/wiki/Special:FilePath/TRT_World_logosu.png?width=320\" group-title=\"IPTV - Global News\",TRT World\n" +
			"https://tv-trtworld.live.trt.com.tr/master_1080.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"CGTN.cn\" tvg-logo=\"https://upload.wikimedia.org/wikipedia/commons/thumb/8/81/CGTN.svg/1200px-CGTN.svg.png\" group-title=\"IPTV - Global News\",CGTN English\n" +
			"https://live.cgtn.com/1000/prog_index.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"NASATV.us\" tvg-logo=\"https://commons.wikimedia.org/wiki/Special:FilePath/NASA_TV.png\" group-title=\"IPTV - Documentary & Sports\",NASA TV Public HD\n" +
			"https://ntv1.akamaized.net/hls/live/2014075/NASA-NTV1-HLS/master.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"CGTNDocumentary.cn\" tvg-logo=\"https://upload.wikimedia.org/wikipedia/commons/thumb/8/81/CGTN.svg/1200px-CGTN.svg.png\" group-title=\"IPTV - Documentary & Sports\",CGTN Documentary\n" +
			"https://livedoc.cgtn.com/1000d/prog_index.m3u8\n" +
			"#EXTINF:-1 tvg-id=\"RedBullTV.at\" tvg-logo=\"https://tvlogo.org/international/red-bull-tv-int.png\" group-title=\"IPTV - Documentary & Sports\",Red Bull TV\n" +
			"https://rbmn-live.akamaized.net/hls/live/590964/BoRB-AT/master_1660.m3u8\n";

	private static final String FALLBACK_RADIO_M3U =
			"#EXTM3U\n" +
			"#PLAYLIST:Permata Auto Default Radio\n" +
			"#EXT-X-MEDIA:TYPE=AUDIO\n" +
			"\n" +
			"#EXTINF:-1 tvg-id=\"BFM899.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s98847/images/logod.png\" group-title=\"Radio - Malaysia (English)\",BFM 89.9\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/BFM.mp3\n" +
			"#EXTINF:-1 tvg-id=\"HITZ.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s81398/images/logod.png\" group-title=\"Radio - Malaysia (English)\",HITZ FM\n" +
			"https://stream.rcs.revma.com/488kt4sbv4uvv\n" +
			"#EXTINF:-1 tvg-id=\"MIX.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s14606/images/logod.png\" group-title=\"Radio - Malaysia (English)\",MIX FM\n" +
			"https://stream.rcs.revma.com/v5pq3htbv4uvv\n" +
			"#EXTINF:-1 tvg-id=\"LITE.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s14617/images/logod.png\" group-title=\"Radio - Malaysia (English)\",LITE FM\n" +
			"https://stream.rcs.revma.com/bn4ex8sbv4uvv\n" +
			"#EXTINF:-1 tvg-id=\"FlyFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s54528/images/logod.png\" group-title=\"Radio - Malaysia (English)\",Fly FM 95.8\n" +
			"https://stream.rcs.revma.com/q17aka9mtd3vv\n" +
			"#EXTINF:-1 tvg-id=\"TraxxFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s86856/images/logod.png\" group-title=\"Radio - Malaysia (English)\",Traxx FM (RTM)\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/TRAXX_FMAAC.aac\n" +
			"#EXTINF:-1 tvg-id=\"ERA.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s14615/images/logod.png\" group-title=\"Radio - Malaysia (Malay)\",ERA FM\n" +
			"https://stream.rcs.revma.com/crec9cmbv4uvv\n" +
			"#EXTINF:-1 tvg-id=\"SINAR.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s98853/images/logod.png\" group-title=\"Radio - Malaysia (Malay)\",SINAR FM\n" +
			"https://stream.rcs.revma.com/azatk0tbv4uvv\n" +
			"#EXTINF:-1 tvg-id=\"HotFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s66777/images/logod.png\" group-title=\"Radio - Malaysia (Malay)\",Hot FM 97.6\n" +
			"https://stream.rcs.revma.com/drakdf8mtd3vv\n" +
			"#EXTINF:-1 tvg-id=\"SuriaFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s98941/images/logod.png\" group-title=\"Radio - Malaysia (Malay)\",Suria FM\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/SURIA_FM.mp3\n" +
			"#EXTINF:-1 tvg-id=\"Zayan.my\" tvg-logo=\"https://commons.wikimedia.org/wiki/Special:FilePath/Zayan_(2017).svg?width=320\" group-title=\"Radio - Malaysia (Malay)\",Zayan FM\n" +
			"https://stream.rcs.revma.com/7ww2a4tbv4uvv\n" +
			"#EXTINF:-1 tvg-id=\"MolekFM.my\" tvg-logo=\"https://commons.wikimedia.org/wiki/Special:FilePath/Molek_FM_(2022).svg?width=320\" group-title=\"Radio - Malaysia (Malay)\",Molek FM\n" +
			"https://stream.rcs.revma.com/z56xa78mtd3vv\n" +
			"#EXTINF:-1 tvg-id=\"NasionalFM.my\" tvg-logo=\"https://en.wikipedia.org/wiki/Special:FilePath/Nasional_FM_Logo.PNG?width=320\" group-title=\"Radio - Malaysia (Malay)\",Nasional FM (RTM)\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/NASIONAL_FMAAC.aac\n" +
			"#EXTINF:-1 tvg-id=\"RadioKlasik.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s81761/images/logod.png\" group-title=\"Radio - Malaysia (Malay)\",Radio Klasik (RTM)\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/RADIO_KLASIK.mp3\n" +
			"#EXTINF:-1 tvg-id=\"MYFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s14771/images/logod.png\" group-title=\"Radio - Malaysia (Chinese)\",MY FM 101.8\n" +
			"https://stream.rcs.revma.com/hc3unrtbv4uvv\n" +
			"#EXTINF:-1 tvg-id=\"MELODY.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s178566/images/logod.png\" group-title=\"Radio - Malaysia (Chinese)\",MELODY FM\n" +
			"https://stream.rcs.revma.com/2u1n6dtbv4uvv\n" +
			"#EXTINF:-1 tvg-id=\"988FM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s8023/images/logod.png\" group-title=\"Radio - Malaysia (Chinese)\",988 FM\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/988_FMAAC.aac\n" +
			"#EXTINF:-1 tvg-id=\"EightFM.my\" tvg-logo=\"https://commons.wikimedia.org/wiki/Special:FilePath/8_FM_(Malaysian_radio_station)_logo.png?width=320\" group-title=\"Radio - Malaysia (Chinese)\",Eight FM\n" +
			"https://stream.rcs.revma.com/qp0xrd9mtd3vv\n" +
			"#EXTINF:-1 tvg-id=\"AiFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s88408/images/logod.png\" group-title=\"Radio - Malaysia (Chinese)\",Ai FM (RTM)\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/AI_FMAAC.aac\n" +
			"#EXTINF:-1 tvg-id=\"MinnalFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s8537/images/logod.png\" group-title=\"Radio - Malaysia (Tamil & State)\",Minnal FM (RTM Tamil)\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/MINNAL_FMAAC_SC\n" +
			"#EXTINF:-1 tvg-id=\"Raaga90s.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s14781/images/logod.png\" group-title=\"Radio - Malaysia (Tamil & State)\",RAAGA 90's Hits (Tamil)\n" +
			"https://stream.rcs.revma.com/1ut6qwtbv4uvv\n" +
			"#EXTINF:-1 tvg-id=\"MutiaraFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s122557/images/logod.png\" group-title=\"Radio - Malaysia (Tamil & State)\",Mutiara FM (RTM Penang)\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/MUTIARA_FMAAC.aac\n" +
			"#EXTINF:-1 tvg-id=\"KLFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s55245/images/logod.png\" group-title=\"Radio - Malaysia (Tamil & State)\",KL FM (RTM Kuala Lumpur)\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/KL_FMAAC.aac\n" +
			"#EXTINF:-1 tvg-id=\"AsyikFM.my\" tvg-logo=\"https://cdn-profiles.tunein.com/s8542/images/logod.png\" group-title=\"Radio - Malaysia (Tamil & State)\",Asyik FM (RTM)\n" +
			"https://playerservices.streamtheworld.com/api/livestream-redirect/ASYIK_FM.mp3\n" +
			"#EXTINF:-1 tvg-id=\"BBCWorldService.uk\" tvg-logo=\"https://cdn-profiles.tunein.com/s322318/images/logod.png\" group-title=\"Radio - Global News\",BBC World Service\n" +
			"http://stream.live.vc.bbcmedia.co.uk/bbc_world_service\n" +
			"#EXTINF:-1 tvg-id=\"RadioParadiseMain.us\" tvg-logo=\"https://cdn-profiles.tunein.com/s13606/images/logod.png\" group-title=\"Radio - Music & Driving\",Radio Paradise - Main Mix\n" +
			"https://stream.radioparadise.com/aac-320\n" +
			"#EXTINF:-1 tvg-id=\"RadioParadiseMellow.us\" tvg-logo=\"https://cdn-profiles.tunein.com/s13606/images/logod.png\" group-title=\"Radio - Music & Driving\",Radio Paradise - Mellow Mix\n" +
			"https://stream.radioparadise.com/mellow-320\n" +
			"#EXTINF:-1 tvg-id=\"RadioSwissJazz.ch\" tvg-logo=\"https://cdn-profiles.tunein.com/s6814/images/logod.png\" group-title=\"Radio - Music & Driving\",Radio Swiss Jazz\n" +
			"https://stream.srg-ssr.ch/srgssr/rsj/mp3/128\n" +
			"#EXTINF:-1 tvg-id=\"RadioSwissPop.ch\" tvg-logo=\"https://cdn-profiles.tunein.com/s25243/images/logod.png\" group-title=\"Radio - Music & Driving\",Radio Swiss Pop\n" +
			"https://stream.srg-ssr.ch/srgssr/rsp/mp3/128\n" +
			"#EXTINF:-1 tvg-id=\"RadioSwissClassic.ch\" tvg-logo=\"https://cdn-profiles.tunein.com/s25582/images/logod.png\" group-title=\"Radio - Music & Driving\",Radio Swiss Classic\n" +
			"https://stream.srg-ssr.ch/srgssr/rsc_de/mp3/128\n" +
			"#EXTINF:-1 tvg-id=\"FIP.fr\" tvg-logo=\"https://cdn-profiles.tunein.com/s111946/images/logod.png\" group-title=\"Radio - Music & Driving\",FIP Radio France\n" +
			"https://icecast.radiofrance.fr/fip-midfi.mp3?id=radiofrance\n" +
			"#EXTINF:-1 tvg-id=\"KEXP.us\" tvg-logo=\"https://cdn-profiles.tunein.com/s32537/images/logod.png\" group-title=\"Radio - Music & Driving\",KEXP 90.3 FM Seattle\n" +
			"https://kexp.streamguys1.com/kexp160.aac\n" +
			"#EXTINF:-1 tvg-id=\"SomaFMGrooveSalad.us\" tvg-logo=\"https://somafm.com/img3/groovesalad-400.jpg\" group-title=\"Radio - Ambient & Lounge\",SomaFM - Groove Salad\n" +
			"https://ice2.somafm.com/groovesalad-128-aac\n" +
			"#EXTINF:-1 tvg-id=\"SomaFMLush.us\" tvg-logo=\"https://somafm.com/img3/lush-400.jpg\" group-title=\"Radio - Ambient & Lounge\",SomaFM - Lush\n" +
			"https://ice2.somafm.com/lush-128-aac\n" +
			"#EXTINF:-1 tvg-id=\"SomaFMBossaBeyond.us\" tvg-logo=\"https://cdn-profiles.tunein.com/s324760/images/logod.png\" group-title=\"Radio - Ambient & Lounge\",SomaFM - Bossa Beyond\n" +
			"https://ice5.somafm.com/bossa-128-aac\n" +
			"#EXTINF:-1 tvg-id=\"SomaFMDroneZone.us\" tvg-logo=\"https://cdn-profiles.tunein.com/s51002/images/logod.png\" group-title=\"Radio - Ambient & Lounge\",SomaFM - Drone Zone\n" +
			"https://ice2.somafm.com/dronezone-128-aac\n";

	private DefaultM3uCatalog() {
	}

	@NonNull
	public static InputStream openDefaultTvStream(@NonNull Context ctx) {
		try {
			return ctx.getAssets().open(DEFAULT_TV_ASSET);
		} catch (Exception ex) {
			Log.i("Default TV asset not found in APK, using compiled-in catalog: ", DEFAULT_TV_ASSET);
			return new ByteArrayInputStream(FALLBACK_TV_M3U.getBytes(StandardCharsets.UTF_8));
		}
	}

	@NonNull
	public static InputStream openDefaultRadioStream(@NonNull Context ctx) {
		try {
			return ctx.getAssets().open(DEFAULT_RADIO_ASSET);
		} catch (Exception ex) {
			Log.i("Default Radio asset not found in APK, using compiled-in catalog: ", DEFAULT_RADIO_ASSET);
			return new ByteArrayInputStream(FALLBACK_RADIO_M3U.getBytes(StandardCharsets.UTF_8));
		}
	}
}
