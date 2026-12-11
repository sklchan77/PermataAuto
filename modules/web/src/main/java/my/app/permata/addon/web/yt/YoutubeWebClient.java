package my.app.permata.addon.web.yt;

import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import my.app.permata.addon.AddonManager;
import my.app.permata.addon.web.PermataWebClient;
import my.app.permata.addon.web.WebBrowserFragment;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.utils.log.Log;

/**
 * @author sklchan77
 */
public class YoutubeWebClient extends PermataWebClient {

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
}
