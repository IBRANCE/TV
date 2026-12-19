# sources/ — 原生源层（宿主自实现站点，不依赖 jar）

## 这层是干什么的

宿主自己实现的站点源：`NativeSource.java`（接口：home / category / detail / search）、`NativeSources.java`（注册表 MAP + 统一分发 invoke）、实现类 `DoubanSource.java`、`CmsSource.java`（苹果CMS 采集站直连）。返回的是与 jar 源完全同形的 CatVod 契约 JSON，前端无需感知。

## 依赖谁、禁止依赖谁

- **允许**：`core.*`（实测只有 `core.Scrape`）、`org.json`、JDK。
- **禁止**：import `routes.` 的路由状态、不要触碰 `ApiServer` 的站点注册表——站点名注册在 `ApiServer.SITES`，本层只按 key 提供实现。

## 新增一个原生源放哪

- 三步（AGENTS §4.11）：① 实现 `NativeSource` 接口 → ② 在 `NativeSources.MAP` 注册 → ③ 站点名**必须**与 `SITES` 里的 key 完全一致。
- 路由优先级：`ApiServer.call()` 先查 `NativeSources.get(site)`，**早于** js / jar 分支；放后面同名站点会先撞 `csp_Xxx`（详情页永远空）。
- 可以只实现一部分：`search` 返回 `null` 表示不实现 → 有 jar 回退给 jar，没 jar 回空结构，**不能抛 500**；空列表显式返回 `{"list":[]}`，与 null 语义不同。
- 「公开 JSON 接口 + 不涉播放」的站点（豆瓣式榜单）适合做原生源；播放类仍走 jar。

## 改典型需求触层表

| 需求 | 触层 |
|---|---|
| 新增原生源 | 本目录实现类 + `NativeSources.MAP` + `ApiServer.SITES` 同名 key（§4.11）|
| 判某站点有没有实现 | `ApiServer.spiderClassPresent(site)`——**不要**用 `spiderJarPresent()`（它只探 Proxy/Bili 两个类；恒 true 的是 `crawler.Spider` 编译桩，§4.11）|
| 改苹果CMS 协议兼容 | `sources/CmsSource.java`（vod_play_from/`$$$` 透传规则在类注释里）|
| 改豆瓣榜单/分类 | `sources/DoubanSource.java`（search 未实现 → 回退 jar）|
