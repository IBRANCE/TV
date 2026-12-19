package android.webkit;

import android.content.Context;
import android.view.View;

/**
 * JVM 宿主的最小 WebView 桩。
 *
 * <p>Guard 载荷里少数站点会走 WebView（如 NmyswvGuard 的登录/解析页）。
 * 无头宿主画不出网页，但把类与常用方法补齐，至少不再 `NoClassDefFoundError`，
 * 让其它不依赖页面渲染的分支继续跑。
 */
public class WebView extends View {
    private final WebSettings settings = new WebSettings();
    private WebViewClient client;
    private WebChromeClient chrome;
    private String url = "";

    public WebView() { super(); }
    public WebView(Context c) { super(c); }
    public WebView(Context c, Object attrs) { super(c); }

    public WebSettings getSettings() { return settings; }
    public void setWebViewClient(WebViewClient c) { this.client = c; }
    public WebViewClient getWebViewClient() { return client; }
    public void setWebChromeClient(WebChromeClient c) { this.chrome = c; }
    public WebChromeClient getWebChromeClient() { return chrome; }
    public void loadUrl(String u) { this.url = u; }
    public void loadUrl(String u, Object headers) { this.url = u; }
    public void loadData(String data, String mime, String encoding) { }
    public void loadDataWithBaseURL(String base, String data, String mime, String enc, String history) { }
    public void reload() { }
    public void stopLoading() { }
    public void destroy() { }
    public boolean canGoBack() { return false; }
    public void goBack() { }
    public String getUrl() { return url; }
    public void addJavascriptInterface(Object o, String name) { }
    public void removeJavascriptInterface(String name) { }
    public void evaluateJavascript(String script, Object callback) { }
    public void setBackgroundColor(int color) { }
    public void setLayerType(int layerType, Object paint) { }
    public static void setWebContentsDebuggingEnabled(boolean enabled) { }
}
