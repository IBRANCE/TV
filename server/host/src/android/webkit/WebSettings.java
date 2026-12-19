package android.webkit;

/** JVM 宿主的最小 WebSettings 桩：全部空实现。 */
public class WebSettings {
    public void setJavaScriptEnabled(boolean b) { }
    public void setJavaScriptCanOpenWindowsAutomatically(boolean b) { }
    public void setDomStorageEnabled(boolean b) { }
    public void setDatabaseEnabled(boolean b) { }
    public void setAllowFileAccess(boolean b) { }
    public void setAllowContentAccess(boolean b) { }
    public void setAllowFileAccessFromFileURLs(boolean b) { }
    public void setAllowUniversalAccessFromFileURLs(boolean b) { }
    public void setSupportZoom(boolean b) { }
    public void setBuiltInZoomControls(boolean b) { }
    public void setDisplayZoomControls(boolean b) { }
    public void setUseWideViewPort(boolean b) { }
    public void setLoadWithOverviewMode(boolean b) { }
    public void setMixedContentMode(int mode) { }
    public void setUserAgentString(String ua) { }
    public String getUserAgentString() { return ""; }
    public void setCacheMode(int mode) { }
    public void setMediaPlaybackRequiresUserGesture(boolean b) { }
    public void setSupportMultipleWindows(boolean b) { }
    public void setDefaultTextEncodingName(String e) { }
    public void setTextZoom(int z) { }
}
