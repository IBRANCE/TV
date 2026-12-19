package com.thegrizzlylabs.sardineandroid;

import java.io.IOException;
import java.util.List;

/**
 * WebDAV 客户端最小接口：源包里的 WebDAV 站点只调用 list/setCredentials（实测 0820 payload）。
 * 只声明用得到的方法，避免实现类被迫写成半个库。
 */
public interface Sardine {
    void setCredentials(String username, String password);

    List<DavResource> list(String url) throws IOException;
}
