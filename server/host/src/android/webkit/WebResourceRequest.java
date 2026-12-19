package android.webkit;

import android.net.Uri;
import java.util.Map;

/** JVM 宿主的最小 WebResourceRequest 桩。 */
public interface WebResourceRequest {
    Uri getUrl();
    boolean isForMainFrame();
    boolean isRedirect();
    boolean hasGesture();
    String getMethod();
    Map<String, String> getRequestHeaders();
}
