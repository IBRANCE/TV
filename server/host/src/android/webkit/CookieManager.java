package android.webkit;

/** JVM 宿主的最小 CookieManager 桩。 */
public class CookieManager {
    private static final CookieManager INSTANCE = new CookieManager();

    public static CookieManager getInstance() { return INSTANCE; }

    public void setAcceptCookie(boolean accept) { }
    public String getCookie(String url) { return ""; }
    public void setCookie(String url, String value) { }
    public void removeAllCookies(Object callback) { }
    public void flush() { }
    public boolean acceptCookie() { return true; }
}
