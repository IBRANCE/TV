## 改了什么

<!-- 一句话说明这个 PR 解决的问题；关联 Issue 写 Fixes #xxx -->

## 怎么验证的

<!-- 贴实际跑过的命令与结果；没实测的请注明 -->

- [ ] `cd client/apps/web && npx vue-tsc --noEmit`
- [ ] `cd client/apps/web && npx vitest run`
- [ ] `bash server/build-plugin-linux.sh`（改过 `server/host`）
- [ ] `node deploy/scripts/check-deps.mjs --strict`
- [ ] `bash deploy/scripts/verify.sh --fast`

## 影响范围

- [ ] 前端 / 桌面壳
- [ ] 后端宿主 / 路由
- [ ] 插件（drpy / pyrt / node / ffmpeg / danmu-api）
- [ ] 文档 / 构建脚本

## 敏感内容检查

- [ ] 未提交 spider jar、真实站点配置、源包、token、Cookie、密钥或解密产物
- [ ] 未提交 `data/`、`release/`、`tmp/`、`server/build/` 等本地产物

## 截图（可选）

<!-- 涉及界面的改动建议附前后对比 -->
