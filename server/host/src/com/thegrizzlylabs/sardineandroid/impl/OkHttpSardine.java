package com.thegrizzlylabs.sardineandroid.impl;

import com.thegrizzlylabs.sardineandroid.DavResource;
import com.thegrizzlylabs.sardineandroid.Sardine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用 JDK 的 HttpURLConnection 发 PROPFIND，不走 okhttp —— companion 里同时存在
 * okhttp 3.x / 4.x 两套 classpath，WebDAV 客户端没必要掺进去。
 */
public class OkHttpSardine implements Sardine {
    private static final Pattern RESPONSE = Pattern.compile(
            "<(?:[A-Za-z0-9]+:)?response[^>]*>([\\s\\S]*?)</(?:[A-Za-z0-9]+:)?response>");
    private static final Pattern HREF = Pattern.compile(
            "<(?:[A-Za-z0-9]+:)?href[^>]*>([\\s\\S]*?)</(?:[A-Za-z0-9]+:)?href>");
    private static final Pattern LENGTH = Pattern.compile(
            "<(?:[A-Za-z0-9]+:)?getcontentlength[^>]*>([\\s\\S]*?)</(?:[A-Za-z0-9]+:)?getcontentlength>");
    private static final String BODY = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:resourcetype/>"
            + "<d:getcontentlength/></d:prop></d:propfind>";

    private String authorization;

    @Override
    public void setCredentials(String username, String password) {
        String raw = (username == null ? "" : username) + ":" + (password == null ? "" : password);
        authorization = "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public List<DavResource> list(String url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("PROPFIND");
        conn.setRequestProperty("Depth", "1");
        conn.setRequestProperty("Content-Type", "application/xml; charset=utf-8");
        if (authorization != null) conn.setRequestProperty("Authorization", authorization);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setDoOutput(true);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(BODY.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        if (code == 401 || code == 403) throw new IOException("WebDAV 认证失败 " + code);
        if (code >= 400) throw new IOException("WebDAV 返回 " + code);
        String xml;
        try (InputStream in = conn.getInputStream()) {
            xml = readAll(in);
        } finally {
            conn.disconnect();
        }
        List<DavResource> items = new ArrayList<>();
        Matcher m = RESPONSE.matcher(xml);
        boolean first = true;
        String base = new URL(url).getPath();
        while (m.find()) {
            // 第一个 response 是目录自身，列表里不要
            if (first) { first = false; continue; }
            String chunk = m.group(1);
            Matcher href = HREF.matcher(chunk);
            if (!href.find()) continue;
            String path = href.group(1).trim();
            try {
                path = java.net.URLDecoder.decode(path, StandardCharsets.UTF_8);
            } catch (Throwable ignored) {
            }
            boolean dir = chunk.toLowerCase().contains("collection");
            Long len = null;
            Matcher lm = LENGTH.matcher(chunk);
            if (lm.find()) {
                try {
                    len = Long.parseLong(lm.group(1).trim());
                } catch (Throwable ignored) {
                }
            }
            if (base != null && path.equals(base)) continue;
            items.add(new DavResource(path, dir, len));
        }
        return items;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
