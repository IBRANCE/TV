import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * 任务 #4：运行时模块元数据与兼容校验的结构门禁。
 *
 * 这些字段是跨进程契约（manifest → packages.json → Rust → 设置页），
 * 任一处漏写都表现为「界面看不到」「老客户端整份清单解析失败」，
 * 单测锁住两端命名与默认值。
 */
const WEB = join(__dirname, '..')
const REPO = join(WEB, '..', '..', '..')

function readRepo(rel: string): string {
  return readFileSync(join(REPO, rel), 'utf8')
}

function manifest(id: string): any {
  return JSON.parse(readRepo(`server/plugin-manifests/${id}.manifest.json`))
}

describe('插件 manifest 元数据', () => {
  const expected: Record<string, { version: string; compatId: string; caps: string[] }> = {
    drpy: { version: '0.1.13', compatId: 'meow.drpy.v1', caps: ['js', 'park', 'hgx'] },
    pyrt: { version: '0.1.10', compatId: 'meow.pyrt.v1', caps: ['py'] },
    'danmu-api': {
      version: '1.0.1',
      compatId: 'meow.danmu-api.v1',
      caps: ['danmaku'],
    },
  }

  for (const [id, want] of Object.entries(expected)) {
    it(`${id} 声明 pluginApi/compatId/capabilities 且版本单调`, () => {
      const m = manifest(id)
      expect(m.pluginApi).toBe(1)
      expect(m.compatId).toBe(want.compatId)
      expect(m.capabilities).toEqual(want.caps)
      expect(m.version).toBe(want.version)
    })
  }

  it('compatId 字符合法（只允许字母数字 . _ -，最长 64）', () => {
    for (const id of ['apiserver', 'drpy', 'pyrt', 'danmu-api']) {
      expect(manifest(id).compatId).toMatch(/^[A-Za-z0-9._-]{1,64}$/)
    }
  })

  it('apiserver 版本跟随应用版本（bump-version.sh 的清单）', () => {
    const app = JSON.parse(readRepo('client/package.json'))
    expect(manifest('apiserver').version).toBe(app.version)
    expect(manifest('apiserver').pluginApi).toBe(1)
  })

  it('pyrt 构建脚本直接拷贝 manifest（保留 pluginApi/compatId/capabilities）', () => {
    const sh = readRepo('server/build-plugin-pyrt-linux.sh')
    expect(sh).toContain('cp "$ROOT/plugin-manifests/pyrt.manifest.json" "$OUT/manifest.json"')
    expect(sh).not.toContain('cat > "$OUT/manifest.json"')
  })
})

describe('安装器双向兼容', () => {
  const rs = readRepo('client/apps/desktop/src-tauri/src/installer.rs')

  it('PackageInfo 增字段且缺省 plugin_api=1', () => {
    expect(rs).toContain('pub const PLUGIN_API: u32 = 1;')
    expect(rs).toContain('pub plugin_api: u32')
    expect(rs).toContain('pub compat_id: String')
    expect(rs).toContain('pub capabilities: Vec<String>')
    expect(rs).toMatch(/default = "default_plugin_api"[\s\S]{0,80}plugin_api/)
    // packages.json 用 snake_case；构建脚本写 camelCase 也要能读
    expect(rs).toContain('alias = "pluginApi"')
    expect(rs).toContain('alias = "compatId"')
  })

  it('plugin_api 不兼容在下载前拒绝，错误可读', () => {
    const gate = rs.indexOf('check_plugin_meta(&label, entry.plugin_api')
    const download = rs.indexOf('let zip_path = self.download(id, &entry)?')
    expect(gate).toBeGreaterThan(-1)
    expect(download).toBeGreaterThan(-1)
    expect(gate).toBeLessThan(download)
    expect(rs).toContain('插件需要更新的应用/插件 API 不兼容')
  })

  it('zip 导入走同一门禁（不能绕过）', () => {
    const body = rs.slice(rs.indexOf('fn import_zip_into'), rs.indexOf('fn uninstall'))
    expect(body).toContain('read_manifest_meta')
    expect(body).toContain('check_plugin_meta(&id')
  })

  it('compatId 有字符集/长度校验', () => {
    const i = rs.indexOf('pub(crate) fn valid_compat_id')
    expect(i).toBeGreaterThan(-1)
    const body = rs.slice(i, i + 500)
    expect(body).toContain('is_ascii_alphanumeric')
    expect(body).toContain('<= 64')
  })
})

describe('健康握手不改变 ready 判定', () => {
  const rs = readRepo('client/apps/desktop/src-tauri/src/plugins.rs')

  it('manifest 缺省 pluginApi=1 且兼容两种命名', () => {
    expect(rs).toContain('crate::installer::default_plugin_api')
    expect(rs).toContain('alias = "plugin_api"')
    expect(rs).toContain('alias = "compat_id"')
  })

  it('wait_healthy 成功才进 ready；握手解析是附加步骤', () => {
    const i = rs.indexOf('let healthy = wait_healthy')
    expect(i).toBeGreaterThan(-1)
    const body = rs.slice(i, i + 700)
    expect(body).toContain('if let Some(body) = healthy')
    expect(body).toContain('parse_health(&body, &manifest.compat_id)')
  })

  it('drpy /health 报 version/compatId/capabilities', () => {
    const js = readRepo('server/drpy/server.js')
    expect(js).toContain('compatId: PLUGIN_META.compatId')
    expect(js).toContain('version: PLUGIN_META.version')
    expect(js).toContain('capabilities: PLUGIN_META.capabilities')
    expect(js).toContain("capabilities: ['js', 'park', 'hgx']")
  })

  it('pyrt /health 报 version/compatId/capabilities（紧凑 JSON 保住 ok:true）', () => {
    const py = readRepo('server/pyrt/pyrt.py')
    expect(py).toContain('"compatId": _PLUGIN_META["compatId"]')
    expect(py).toContain('"version": _PLUGIN_META["version"]')
    expect(py).toContain('separators=(",", ":")')
  })
})

describe('设置页展示元数据', () => {
  const vue = readRepo('client/apps/web/src/components/settings/PluginSection.vue')

  it('展示兼容 ID、能力位与运行时不一致提示', () => {
    expect(vue).toContain('p.compat_id')
    expect(vue).toContain('p.capabilities.join')
    expect(vue).toContain('compat_mismatch')
  })

  it('元数据行单独换行，窄屏不挤占按钮', () => {
    const i = vue.indexOf('模块元数据（任务 #4）')
    expect(i).toBeGreaterThan(-1)
    const body = vue.slice(i, i + 500)
    expect(body).toContain('w-full')
    expect(body).toContain('max-sm:pl-0')
  })
})

describe('构建脚本把元数据带进 packages.json', () => {
  it('plugin_api/compat_id/capabilities 从包内 manifest 透传', () => {
    const sh = readRepo('server/build-release-linux.sh')
    expect(sh).toContain('plugin_api: pluginApi')
    expect(sh).toContain('compat_id: compatId')
    expect(sh).toContain('capabilities,')
  })
})
