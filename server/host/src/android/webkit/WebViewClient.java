package android.webkit;

import android.graphics.Bitmap;

/** JVM 宿主的最小 WebViewClient 桩。 */
public class WebViewClient {
    public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return false; }
    public boolean shouldOverrideUrlLoading(WebView view, String url) { return false; }
    public void onPageStarted(WebView view, String url, Bitmap favicon) { }
    public void onPageFinished(WebView view, String url) { }
    public void onLoadResource(WebView view, String url) { }
    public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) { }
    public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) { }
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) { return null; }
}
