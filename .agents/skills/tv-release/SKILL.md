---
name: tv-release
description: 发布TV Linux 桌面版时使用：确定版本号、写更新说明、通过 CI 构建 deb / Arch pacman 包与插件、核对 draft Release 与 packages.json。用户说“发版/发个版/出新资产/提交推送并 tag”时先读本技能。
metadata:
  type: skill
  version: "2.1.0"
---

# TV发版（Linux 桌面版）

本技能只做**路由和门禁**。完整契约在 `deploy/README.md`（唯一操作手册），
本技能不复制它；两者冲突以 `deploy/README.md` 和代码为准。

## 先确认三件事（缺一不可）

1. **用户明确要求发版**。不要主动运行 `release.yml`（会建 draft Release，见 `AGENTS.md §5.0`）。
2. **要发哪个版本号**。看 `client/package.json` 当前值，下一版按语义递增；
   没有用户指定就默认 patch +1。
3. **发到哪里**：本地产物 / GitHub Release。只构建不上传，用户收不到；上传前要确认。

## 版本号与更新说明

```bash
bash deploy/scripts/bump-version.sh --check              # 校验一致性（7 处）
bash deploy/scripts/bump-version.sh --version x.y.z      # 一次改齐
```

- **禁止手改版本号**。`ApiServer.java` 运行期读 `VERSION`，不在替换清单里，单独 grep 必漏。
- `CHANGELOG.md` 顶部写 `## x.y.z` 小节：`1. 2. 3.` 编号、每条 ≤60 字、≤10 条、
  面向用户（不写类名 / `fix:`）。**格式靠人工 review**（`verify.sh` 不卡条数/字数），
  它只校验首节版本号与 `history.json` 首条一致。
- `history.json` 是应用内「版本历史」的数据源，必须同步补一条（工具目前不自动生成）。
- 更新说明只写“用户能感知的变化”，内部重构不写。
- 站点更新日志页由 `site/scripts/sync-docs.mjs` 从 CHANGELOG 生成，页面按「已有发布资产」
  过滤；文档站由 `pages.yml` 在 push 到 `main` 时重建，不需要打 tag。

## 标准流程（CI）

```bash
# 1. 自检（纯 bash；发版路径用完整版，含源目录审计）
bash deploy/scripts/verify.sh

# 2. 写 CHANGELOG + bump 版本后，提交并 push 到 main
git status --short
git add <本次文件>                 # 不要 git add -A
git commit -m "chore(release): x.y.z"
git push origin main

# 3. 需要先验 CI 链路又不建 Release 时，勾 dry_run；正式发版用第二条
gh workflow run release.yml --ref main -f dry_run=true
gh workflow run release.yml --ref main

# 4. 等 workflow 成功，下载 draft 资产核对 SHA256SUMS，再安装验收
#    Debian/Ubuntu：sudo apt install ./TV_x.y.z_amd64.deb
#    Arch/Omarchy： sudo pacman -U ./tv_x.y.z-1-x86_64.pkg.tar.zst
# 启动 → 设置里装插件 → 导入源包 → 搜索/播放一条
```

本地 `release-linux.sh` 仍可随时跑，但只用于离线构建与本机验收，产物不上传：

```
release/vx.y.z/
├── TV_x.y.z_amd64.deb
├── tv_x.y.z-1-x86_64.pkg.tar.zst   # 仅 x86_64 + makepkg 的构建机产出
├── apiserver-*.zip / drpy-*.zip / pyrt-*.zip / ffmpeg-*.zip / node-*.zip
│   （danmu-api 是可选增强件，公开构建不含）
├── packages.json
└── SHA256SUMS.txt
```

## 发布 GitHub Release

发版路径是 CI：`release.yml` 成功后生成 **draft** Release（tag `v<版本>`，绑定构建
commit），核对资产后由维护者手动 Publish。tag push 不触发任何工作流。
同一版本/tag 已存在时工作流会硬失败；重发必须先 bump 版本号。
手工补发时也用同一 tag 约定：

```bash
gh release create vx.y.z <资产...> \
  --title "TV x.y.z" --draft --notes-file <说明>
# 检查资产名、大小、sha256，再 Publish
```

- `packages.json` **必须上传**，客户端按固定名查找。
- Linux 安装包不承诺应用内自动升级；新版 deb / pacman 包覆盖安装，数据目录保留。
- 应用内「检查更新」读 `packages.json`，当前主要服务插件清单。

## CI 要点（每次发版都要维护者同意）

`.github/workflows/release.yml` 做 Linux 单链：deb + Arch 包 + 插件 + `packages.json`。
**仅 `workflow_dispatch` 手动触发**（Actions → Run workflow），只从 `main` 构建；
`inputs.version` 必须与 `client/package.json` 一致（留空则读文件），不一致直接失败；
`dry_run=true` 只构建并汇总 `tv-release` artifact，不建 Release。
正式发版只建 **draft** Release，不会自动发布。只跑校验用 `ci.yml`。

## 会重复踩的坑

- **tag 建在 commit 之后**：先 commit 再 tag，否则 tag 指向旧代码。
- **并行会话**：`git add -A` 会把别人的未提交改动带进来；逐个 `git add`。
- **CHANGELOG 第一条**必须是要发的版本，`verify.sh` 只比对最上面那一节的版本号。
- **插件改了源码没升版本**：客户端只按版本号判断更新，等于没发。
  `release-linux.sh` 与 `release.yml` 已自动跑 `detect-changed-plugins.sh` +
  `check-plugin-versions.sh`；手查时三个参数都要给：
  `check-plugin-versions.sh --changed-ids <ids> --version <壳版本> --baseline <上一版 packages.json>`。
- **deb / pacman 包缺系统 Java**：安装包不带 JRE，目标机必须有 Java 21+。
  Arch 侧用虚拟依赖 `java-runtime>=21`，装任一提供它的 JDK/JRE 即可。
- **`release/` 是 gitignore 的**：产物不进 git；需要留档就上传 Release。

## 更多细节

- 完整契约、产物矩阵、排障：`deploy/README.md`
- 构建单元唯一真源：`deploy/units.json`
- 载荷契约：`deploy/payloads/README.md`
- 客户端更新源与清单读取：`site/docs/dev/build-release.md`
- 真机验收：`.agents/skills/tv-control/SKILL.md`
