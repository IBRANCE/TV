# 贡献指南

感谢参与。本项目只面向 **Linux x86_64 桌面版**，采用 GPL-3.0-only。
提交 Issue 或 PR 前，先看 [README](README.md) 与 [文档站](https://ibrance.github.io/TV/)。

## 环境

| 依赖 | 版本 | 用途 |
|---|---|---|
| Node.js | 22+ | 前端构建、drpy 运行时 |
| pnpm | 11（仓库锁定 `pnpm@11.9.0`） | 前端包管理 |
| Rust | stable | Tauri 桌面壳 |
| JDK | 21+ | 后端插件（`javac --release 21`） |
| Python 3 | 系统自带即可 | pyrt 插件与校验工具；不打包解释器 |

Tauri 2 的 Linux 构建依赖（Debian/Ubuntu）：

```bash
sudo apt install libwebkit2gtk-4.1-dev libayatana-appindicator3-dev \
  librsvg2-dev patchelf build-essential
```

## 常用验证

```bash
# 前端类型检查 + 构建
cd client/apps/web && pnpm build

# 前端测试
cd client/apps/web && npx vitest run

# 后端编译（改过 server/host 必须重编译）
bash server/build-plugin-linux.sh

# 分层依赖门禁（0=干净 1=违规 2=脚本环境错误）
node deploy/scripts/check-deps.mjs --strict

# 版本号一致性
bash deploy/scripts/bump-version.sh --check

# 文档 / 清单 / 载荷契约自检
bash deploy/scripts/verify.sh --fast

# 完整桌面 deb（web + apiserver + Tauri 壳）
bash client/apps/desktop/build-linux.sh
```

改了代码至少跑对应的最小验证；汇报时把「实测过」和「未实测」分开写。

## 代码风格

- 前端：单引号、不写分号、2 空格缩进、`<script setup lang="ts">`
- 后端：4 空格缩进、大括号同行、常量全大写
- Python：4 空格、`snake_case`
- 仓库没有 ESLint / Prettier，不要引入，也不要格式化未改动的文件

## 提交 PR

1. 一个 PR 只做一件事，说明改了什么、为什么改。
2. 写清验证命令与结果；涉及界面的改动附截图（可选）。
3. 不要提交源包、真实站点配置、token、Cookie、密钥或解密产物。
4. 不要提交 `data/`、`release/`、`tmp/`、`server/build/`、`plugins.d/` 等本地产物。
5. 大体积二进制走 Release 资产，不要塞进 Git。
6. 提交代码即视为同意以 GPL-3.0-only 分发你的贡献。

## 文档

- 技术文档正文在 `site/docs/dev/`，用户文档在 `site/docs/{guide,reference,ecosystem}/`。
- `site/docs/reference/changelog.md` 由根 `CHANGELOG.md` 生成，不要手改。
- 更新日志按 `1. 2. 3.` 编号，每条一句话、不超过 60 字、每版不超过 10 条。
- 引用代码写「文件 + 符号名」，不要写裸行号。

## 安全与敏感信息

漏洞请按 [SECURITY.md](SECURITY.md) 私下报告，不要发公开 Issue。
源包与站点配置由用户自行导入，仓库不分发任何内容源。
公开构建不包含 Guard 支持包；依赖它的加密源会提示「该源在当前构建不可用」。
