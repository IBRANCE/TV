# 自建源服务（静态目录）

源服务就是一个**只读静态站点**：nginx / Caddy / `python3 -m http.server` / 对象存储
把 `config.all.json`、爬虫 jar、直播 m3u 原样提供出去。它不解析配置、不代理请求、
不转码、不抓取。

客户端在 设置 →「搜索与源」→ 配置地址 填入口地址，点「读取」→「确认导入」。
同一局域网里的另一台电脑填同一个地址也能导入。

## 先选一条路

| 你的情况 | 做什么 |
|---|---|
| 只想先能用 | 导入现成的聚合源，见 [导入源包](/guide/source-pack) |
| 已有源包，想在本机/局域网提供 | 按本文摆目录，起一个静态服务器即可 |
| 想长期给多人用 | 放对象存储或自建 HTTP，配好缓存头与 MIME |

## 目录结构

```text
sources/
├── config.all.json        # 唯一入口；多仓时这里只放 {"urls":[…]} 索引
├── source-pack.json       # 产物清单（字节数 / md5 / sha256），校验脚本用
├── spider-dex.jar         # 主爬虫（dex）
├── live.m3u               # 直播清单（可选）
├── index.html             # 落地页（可选）
├── park-sources/          # Park 源脚本（可选）
│   ├── index.json
│   └── <key>.js
├── hgx-sources/           # HGhubX 源包（可选）
└── SHA256SUMS.txt         # 建议生成，校验脚本会核对
```

多仓（一份目录里装多个仓）：

```text
sources/
├── config.all.json        # {"urls":[…]}，指向下面各仓
├── source-pack.json       # artifacts 指向 packs/<id>/*
└── packs/
    ├── fatcat/            # 一个仓
    │   ├── config.all.json
    │   ├── spider-dex.jar
    │   └── park-sources/
    └── mine/              # 你自己的仓
        ├── config.all.json
        ├── spider-dex.jar
        └── park-sources/
```

规则：

- **每个仓自包含**：jar、脚本都放自己目录里，搬仓或单独更新不牵动别的仓。
- 根 `config.all.json` 只放 `urls`，不要把站点表塞进去。
- `packs/<id>/config.all.json` 是一个完整仓（`sites`、`lives`、`parses`、`rules` 等）。
- 仓地址写绝对 URL 最稳；写相对路径时按**索引自身的地址**解析（客户端支持）。
- jar 地址写**绝对 `http(s)` URL**（与本目录对外地址一致），带 `;md5;`；
  脚本 `api` / `ext` 可以写 `./js/x.js` 这种相对路径，导入时会按配置地址补全。

字段语义、`api` 形态、`parses` / `rules` 的取值见 [源包与配置格式](/ecosystem/source-format)。

## `source-pack.json`

机器可读清单。**客户端不读它**，它是给校验脚本与人工核对用的：

```json
{
  "schema": "meow-source-pack/1",
  "entry": "config.all.json",
  "primaryRuntime": "dex",
  "artifacts": [
    {
      "name": "spider-dex.jar",
      "role": "dex-spider",
      "bytes": 820924,
      "md5": "<md5>",
      "sha256": "<sha256>"
    }
  ]
}
```

- `schema` 必须是 `meow-source-pack/1`，`entry` 指向入口配置，`primaryRuntime` 只能是 `dex`
- `artifacts` 列上所有 jar；`bytes` / `md5` / `sha256` 写了就会被逐个核对
- `profiles` 可选（要维护多套配置分档时才填），列出的 `config` 必须存在
- 多仓时 `artifacts` 要覆盖 `packs/<id>/` 下的每个 jar

## 起一个静态服务器

临时用（局域网测试）：

```bash
cd sources
python3 -m http.server 8080
# 客户端填 http://192.168.1.20:8080/config.all.json
```

Python 自带的服务器不会给 `.jar` 设 MIME，但客户端只校验字节与 md5，
**MIME 不影响导入**。长期用建议 nginx / Caddy：

```nginx
server {
    listen 8080;
    root /srv/tv-sources;

    # 入口不留缓存：改了配置，下次导入就能拿到
    location = /config.all.json { add_header Cache-Control "no-cache"; }

    # jar 靠 URL 里的 ;md5; 或版本化文件名换新，可以长缓存
    location ~ \.jar$ {
        default_type application/java-archive;
        add_header Cache-Control "public, max-age=31536000, immutable";
    }

    # 不要 SPA fallback：找不到必须 404，否则客户端拿到 index.html 报「不是 JSON」
    location / { try_files $uri =404; }
}
```

对象存储（S3 / OSS / R2 / 自建 MinIO）：整目录上传，开公开读，按扩展名设
`Content-Type`（`.json` → `application/json`，`.jar` → `application/java-archive`），
**关掉错误页回落**，CDN 对 `config.all.json` 用短缓存或刷新。

::: tip 填地址的两个小细节
直接填 `…/config.all.json` 最省事。只填目录根也行：如果根路径返回的是网页，
客户端会自动再试一次 `<根>/tv`。
:::

## 校验脚本

仓库自带只读校验脚本（无第三方依赖）：

```bash
python3 deploy/source-pack/validate.py \
  --dir ./sources \
  --base-url http://192.168.1.20:8080
```

它检查：

- `source-pack.json` 的 `schema` / `entry` / `artifacts`（字节数、md5、sha256）
- `config.all.json` 的顶层 `spider`、站点 `jar` 是否是绝对 `http(s)`、是否 dex
- `;md5;` 是否存在、是否与本地文件一致
- `spiderJvm`（如果写了）是否是 class jar
- 站点 `key` 是否重复、是否缺 `api`，多仓每个仓能否映射到本地文件
- `SHA256SUMS.txt` 是否与实际文件一致
- `proxy` 形态等兼容性 warning

退出码非 0 即不通过。脚本**只校验不生成**，`SHA256SUMS.txt` 自己算：

```bash
cd sources && sha256sum *.jar > SHA256SUMS.txt
```

## 导入后自检

```bash
curl -I  http://192.168.1.20:8080/config.all.json
curl -s  http://192.168.1.20:8080/config.all.json | head
curl -I  http://192.168.1.20:8080/spider-dex.jar
```

然后在客户端：读取 → 看站点数与跳过原因 → 确认导入 → 回首页搜一个常见片名。

## 加一个仓

1. 新建 `sources/packs/mine/`，放 `config.all.json`、`spider-dex.jar`（按需）。
2. 在根 `config.all.json` 的 `urls` 里加一项：

```json
{
  "urls": [
    { "name": "我的仓", "url": "http://192.168.1.20:8080/packs/mine/config.all.json" },
    { "name": "默认仓", "url": "http://192.168.1.20:8080/packs/fatcat/config.all.json" }
  ]
}
```

3. 更新 `source-pack.json` 的 `artifacts`，跑一遍校验脚本。
4. 客户端重新读取这个索引地址 → 在多仓列表里挑一个仓 → 点「切到这个仓」→ 导入。

**同一时刻只有一个仓生效**：导入只加载第一个（或你选中的那个）仓，
其余仓是切换列表。想让某个仓默认生效就把它放在 `urls` 第一位。

## 加直播

源包里的 `lives` 表在桌面端**不会随导入写进本地**：导入只替换站点表、补顶层
`spider`，解析 / 规则 / 广告 / 代理 / hosts / doh / headers 这些表要选「替换」模式
才会覆盖（`lives` 不在其中）。多仓追加时，各仓配置里的 `lives` 会按 `url` 合并进来。

所以直播源请在客户端 设置 →「直播源」里手动填 m3u 地址：

```json
[{ "name": "我的直播", "type": 0, "url": "http://192.168.1.20:8080/live.m3u" }]
```

`type: 0` 是 m3u / txt；`type: 3` 是走 spider 的 `liveContent`（需要 jar 里有该实现）。
`live.m3u` 本身照常放在源目录里，由静态服务器提供。

## 边界

- 只做静态托管：**不解析配置、不代理请求、不转码、不抓取**。动态直播清单要靠外部
  脚本生成后替换文件。
- 不要把真实源包提交到公开库：`spider.jar`、真实 `config.sites.json` 一律不进 git。
- 源目录里不要放 `index.html` 兜底所有路径——`/config.all.json` 404 时返回网页，
  客户端只会报「不是 JSON 配置」，反而更难查。

## 相关文档

- 配置字段与 `api` 形态：[源包与配置格式](/ecosystem/source-format)
- 导入步骤与现成源：[导入源包](/guide/source-pack)
- 源包规范（更深的设计说明）：仓库 `deploy/source-pack/README.md`
