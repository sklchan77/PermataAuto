package my.app.permata.addon.web.yt;
// [PERMATA_VER] YTJI-v2.1 | 2026-12-13 | YouTube JS-to-Java event, SponsorBlock & AdBlock log bridge

import my.app.permata.addon.web.PermataJsInterface;
import my.app.permata.addon.web.PermataWebView;
import my.app.utils.async.Completable;
import my.app.utils.async.Promise;
import my.app.utils.log.Log;

/**
 * @author sklchan77
 */
public class YoutubeJsInterface extends PermataJsInterface {
	public static final String MODULE_VER = "YTJI-v2.1";
	public static final int JS_VIDEO_FOUND = JS_LAST + 1;
	public static final int JS_VIDEO_PLAYING = JS_LAST + 2;
	public static final int JS_VIDEO_PAUSED = JS_LAST + 3;
	public static final int JS_VIDEO_ENDED = JS_LAST + 4;
	public static final int JS_VIDEO_QUALITIES = JS_LAST + 5;
	public static final int JS_FULL_SCREEN = JS_LAST + 6;
	public static final int JS_VIDEO_PROGRESS = JS_LAST + 7;
	public static final int JS_AD_LOG = JS_LAST + 8;
	public static final int JS_SB_FETCH = JS_LAST + 9;
	private final YoutubeMediaEngine engine;
	private Promise<String> result;

	public YoutubeJsInterface(PermataWebView webView, YoutubeMediaEngine engine) {
		super(webView);
		this.engine = engine;
		Log.i("[YT][VER] YoutubeJsInterface=" + MODULE_VER);
	}

	void pageRemoved() {
		engine.pageRemoved();
	}

	Promise<String> getResultPromise() {
		if (result != null) result.cancel();
		return result = new Promise<>();
	}

	protected void handleEvent(int event, String data) {
		switch (event) {
			case JS_VIDEO_FOUND:
				Log.d("Video found");
				break;
			case JS_VIDEO_PLAYING:
				Log.d("Video playing");
				engine.playing(data);
				break;
			case JS_VIDEO_PAUSED:
				Log.d("Video paused");
				engine.paused();
				break;
			case JS_VIDEO_ENDED:
				Log.d("Video ended");
				getYoutubeWebView().getAddon().clearLastVideo(data);
				engine.ended();
				break;
			case JS_VIDEO_PROGRESS:
				saveProgress(data);
				break;
			case JS_VIDEO_QUALITIES:
				Log.d("Video qualities: ", data);
				setResult(data);
				break;
			case JS_FULL_SCREEN:
				((YoutubeWebView) getWebView()).videoFullScreen = "VIDEO".equals(data);
				break;
			case JS_AD_LOG:
				if ((data != null) && !data.isEmpty()) Log.i(data);
				break;
			case JS_SB_FETCH:
				getYoutubeWebView().fetchSponsorBlockSegments(data);
				break;
			default:
				super.handleEvent(event, data);
		}
	}

	private YoutubeWebView getYoutubeWebView() {
		return (YoutubeWebView) getWebView();
	}

	// data: "<position in seconds>|<video url>"
	private void saveProgress(String data) {
		YoutubeUrls.Progress p = YoutubeUrls.parseProgress(data);
		if (p == null) {
			Log.e("Invalid video progress: ", data);
			return;
		}
		getYoutubeWebView().getAddon().saveLastVideo(p.url(), p.sec());
	}

	private void setResult(String data) {
		Completable<String> r = result;
		result = null;
		if (r != null) r.complete(data);
		else Log.e("Unknown result recipient: ", data);
	}
}
