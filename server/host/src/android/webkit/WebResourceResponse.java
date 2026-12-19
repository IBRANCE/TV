package android.webkit;

import java.io.InputStream;

/** JVM 宿主的最小 WebResourceResponse 桩。 */
public class WebResourceResponse {
    private String mimeType = "text/html";
    private String encoding = "utf-8";
    private InputStream data;

    public WebResourceResponse() {
    }

    public WebResourceResponse(String mimeType, String encoding, InputStream data) {
        this.mimeType = mimeType;
        this.encoding = encoding;
        this.data = data;
    }

    public void setMimeType(String mimeType) { this.mimeType = mimeType; }
    public String getMimeType() { return mimeType; }
    public void setEncoding(String encoding) { this.encoding = encoding; }
    public String getEncoding() { return encoding; }
    public void setData(InputStream data) { this.data = data; }
    public InputStream getData() { return data; }
    public void setStatusCodeAndReasonPhrase(int code, String reason) { }
}
