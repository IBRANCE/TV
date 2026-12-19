package com.thegrizzlylabs.sardineandroid;

/** WebDAV 目录项。字段直接对应 PROPFIND 的 href / resourcetype / getcontentlength。 */
public class DavResource {
    private final String path;
    private final String name;
    private final boolean directory;
    private final Long contentLength;

    public DavResource(String path, boolean directory, Long contentLength) {
        this.path = path;
        this.directory = directory;
        this.contentLength = contentLength;
        String trimmed = path == null ? "" : path;
        while (trimmed.endsWith("/") && trimmed.length() > 1) trimmed = trimmed.substring(0, trimmed.length() - 1);
        int slash = trimmed.lastIndexOf('/');
        this.name = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
    }

    public String getPath() { return path; }

    public String getName() { return name; }

    public boolean isDirectory() { return directory; }

    public Long getContentLength() { return contentLength; }
}
