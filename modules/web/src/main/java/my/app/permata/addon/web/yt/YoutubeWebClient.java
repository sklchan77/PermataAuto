package my.app.permata.addon.web.yt;
// [PERMATA_VER] YTWC-v1.1 | 2026-12-13 | Main-frame 404/HTTP/resource error interception -> YouTube history eviction

import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.webkit.WebResourceErrorCompat;

import my.app.permata.addon.AddonManager;
import my.app.permata.addon.web.PermataWebClient;
import my.app.permata.addon.web.WebBrowserFragment;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.utils.log.Log;

/**
 * @author sklchan77
 */
public class YoutubeWebClient extends PermataWebClient {
	public static final String MODULE_VER = "YTWC-v1.1";

	public YoutubeWebClient() {
		Log.i("[YT][VER] YoutubeWebClient=" + MODULE_VER);
	}

	@Nullable
	@Override
	public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
		if (request != null) {
			Uri uri = request.getUrl();
			YoutubeAddon addon = AddonManager.get().getAddon(YoutubeAddon.class);
			if (addon != null && uri != null) {
				if (YoutubeSponsorBlock.isProxyUri(uri)) {
					return YoutubeSponsorBlock.handleProxyRequest(uri, addon.getPreferenceStore());
				}
				if (addon.skipAd() && YoutubeAdBlock.shouldBlockRequest(uri)) {
					return YoutubeAdBlock.emptyResponseFor(uri);
				}
			}
		}
		return super.shouldInterceptRequest(view, request);
	}

	@Override
	public boolean shouldOverrideUrlLoading(@NonNull WebView view, @NonNull WebResourceRequest request) {
		if (!isYoutubeUri(request.getUrl())) {
			MainActivityDelegate a = MainActivityDelegate.get(view.getContext());

			try {
				if (!(a.showFragment(
						my.app.permata.R.id.web_browser_fragment) instanceof WebBrowserFragment f))
					return false;
				f.loadUrl(request.getUrl().toString());
				return true;
			} catch (IllegalArgumentException ex) {
				Log.d(ex);
			}
		}

		return false;
	}

	@Override
	public void onReceivedError(@NonNull WebView view, @NonNull WebResourceRequest request,
	                            @NonNull WebResourceErrorCompat error) {
		super.onReceivedError(view, request, error);
		if (request.isForMainFrame() && view instanceof YoutubeWebView yv) {
			String failedUrl = (request.getUrl() != null) ? request.getUrl().toString() : view.getUrl();
			Log.w("[YT][ERR][" + MODULE_VER + "] Main-frame WebResourceError on " + failedUrl);
			yv.onMainFrameNavigationError(failedUrl, "WebResourceError");
		}
	}

	@Override
	public void onReceivedHttpError(@NonNull WebView view, @NonNull WebResourceRequest request,
	                                @NonNull WebResourceResponse errorResponse) {
		super.onReceivedHttpError(view, request, errorResponse);
		if (request.isForMainFrame() && errorResponse.getStatusCode() >= 400 && view instanceof YoutubeWebView yv) {
			String failedUrl = (request.getUrl() != null) ? request.getUrl().toString() : view.getUrl();
			Log.w("[YT][ERR][" + MODULE_VER + "] Main-frame HTTP " + errorResponse.getStatusCode() + " on " + failedUrl);
			yv.onMainFrameNavigationError(failedUrl, "HTTP_" + errorResponse.getStatusCode());
		}
	}
}
