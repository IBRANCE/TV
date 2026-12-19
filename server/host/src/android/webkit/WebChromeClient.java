package android.webkit;

/** JVM 宿主的最小 WebChromeClient 桩。 */
public class WebChromeClient {
    public void onProgressChanged(WebView view, int newProgress) { }
    public void onReceivedTitle(WebView view, String title) { }
    public boolean onJsAlert(WebView view, String url, String message, Object result) { return false; }
    public boolean onJsConfirm(WebView view, String url, String message, Object result) { return false; }
}
