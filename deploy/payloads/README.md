# 载荷契约（payload contract）

这里回答一个问题：**某个插件的源码目录里，哪些文件应该进分发包？**

2026-12-12 的 drpy 0.9.26 事故（插件包漏了 `sync-http*.js`）不是某一次手滑，
而是每个端各写一份“复制哪些文件”的清单。清单会漂移，新增文件就会被静默漏掉。
现在把“文件集”收敛到这里：**一份契约，所有构建入口共用**。

## 文件

| 文件 | 对应单元 | 源目录 |
|---|---|---|
| `drpy.json` | drpy 插件 | `server/drpy` |
| `pyrt.json` | pyrt 插件 | `server/pyrt` |
| `park.json` | Park/HGhubX 共享引擎子集 | `server/drpy` |
| `danmu.json` | danmu 插件（可选，源码不入库） | `research/upstream/danmu_api` |

`deploy/units.json` 里每个插件用 `payload` 指向契约；没有契约的单元必须写
`payloadWhy` 说明原因（如 apiserver 全量编译、ffmpeg 单文件）。

## 字段

```json
{
  "id": "drpy",
  "source": "server/drpy",
  "include": ["*"],
  "exclude": ["tests/*", "node_modules/*"],
  "required": ["server.js", "sync-http.js", "manifest.json"],
  "compare": ["server.js", "sync-http.js"],
  "artifact": ["drpy-*.zip", "*_drpy_*.zip"],
  "optionalSource": false,
  "optionalArtifact": false
}
```

- `include` / `exclude`：shell 通配符；`*` 可以跨目录，所以 `"*"` = 整棵树；大小写不敏感。
- **不变量**：源目录里的每个文件，必须被 `include` 命中，或被 `exclude` 明确排除。
  两边都没命中的文件 = “谁都没管”，`verify.sh` 直接 FAIL。
- `required`：产物里必须存在的文件。`manifest.json` 这类生成文件只查存在。
- `compare`：要和源码逐字节比对的文件；不写则比对所有 `include` 命中的源码文件。
  生成文件（如 Park 的精简 `package.json`）不要放进 `compare`。
- `compareExclude`：从 `compare` 里排除的模式。目前只用于 `package-lock.json`：
  `npm ci/install` 会重写 lock 的换行和 resolved 字段，它不是源码事实；但
  `required` 里仍要求它存在。
- `artifact`：本地/CI 产物的文件名通配符，可写多个（如 `drpy-*.zip`）。
- `optionalSource`：源码不入库（danmu），不存在时跳过而不是红。
- `optionalArtifact`：插件本身可选（pyrt 在无 Python 构建机上会跳过），没有产物时跳过。

## 三个门禁

```bash
# 1. 静态审计：源文件是否都被契约覆盖（verify.sh 每次都会跑）
bash deploy/scripts/verify-payloads.sh --audit-only

# 2. 插件产物对账：zip 里每个文件是否真在、内容是否和源码一致
bash deploy/scripts/verify-payloads.sh --artifact-dir server/release

```

`deploy/scripts/build-plugins-linux.sh` 构建完插件后跑第 2 步；`deploy/scripts/release-linux.sh`
在打包清单前再跑一次。发版前必须对账，不能靠“我记得加了”。

## 新增文件时怎么做

1. 普通运行期文件放在 `source` 目录下：`include` 是整棵树时会自动进包。
2. 如果它是测试/私有源/缓存：在 `exclude` 里明确排除。
3. 如果它只属于某个子载荷（如 Park 共享引擎）：确认 `include` 模式能命中；
   命中不了就加模式，不能让它处于“未归属”状态。
4. 跑 `bash deploy/scripts/verify.sh --fast`；再跑 `bash deploy/scripts/build-plugins-linux.sh`。
5. **不需要为了“文件进了包”而强行升版本**：版本号仍按现有规则走
   （`check-plugin-versions.sh` 只在源码相对上一版有改动时要求升版本）。
   契约校验看内容，不看版本号；没改内容的插件可以继续用旧版本。

## 当前构建链怎么取文件

- `server/build-plugin-drpy-linux.sh`：整棵 `server/drpy` 复制（排除 tests / 私有源 / node_modules），再 `npm install --omit=dev` 把依赖装进包。
- `server/build-plugin-pyrt-linux.sh`：整棵 `server/pyrt` 复制（排除 tests / 私有源），vendor 里的纯 Python 依赖随包；解释器用系统 `python3`。
- `server/build-plugin-danmu-linux.sh`：上游 `research/upstream/danmu_api` 整目录复制，裁剪服务端无关目录；可选。
- `server/build-plugin-node-linux.sh`：单文件 `node` + 生成的 manifest。
- `server/build-plugin-ffmpeg-linux.sh`：单文件 `ffmpeg` + 生成的 manifest。
- `server/build-plugin-linux.sh`：Java 全量编译，没有源码文件集。

任何构建脚本再出现“手写文件清单”，都应改成“整目录 + 排除”或从本目录契约取，
否则下一次新增文件还会重演。
