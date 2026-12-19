/**
 * 直播空条目 + 片库弹框（2026-12-04 用户报障）。
 *
 *  1. 设置页出现一条空白直播源且删不掉：`livesWithBuiltin()` 原样拷贝空 URL 条目，
 *     DELETE 按 url 匹配 → 400。必须列表跳过、落盘清理。
 *  2. 片库添加弹框太透明：它用的是全局 `.glass-panel`（0.82 蒙层），
 *     本弹框改成实底；同时表单顺序改为"地址 → 账号 → 根路径（+浏览）"，
 *     因为「浏览目录」要用账号连。
 *  3. 地址支持简写：只填 IP/共享名时自动补 smb:// 或 http://。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const REPO = join(__dirname, '..', '..', '..', '..')
const server = readFileSync(join(REPO, 'server', 'host', 'src', 'shared', 'ApiServer.java'), 'utf8')
const dlg = readFileSync(
  join(REPO, 'client', 'apps', 'web', 'src', 'components', 'library', 'LibraryAddDialog.vue'),
  'utf8',
)

describe('直播源空条目', () => {
  it('列表跳过空 URL（否则出现删不掉的空白行）', () => {
    const at = server.indexOf('private static JSONArray livesWithBuiltin')
    expect(at).toBeGreaterThan(-1)
    const body = server.slice(at, at + 900)
    expect(body).toContain('String u = l.optString("url", "").trim()')
    expect(body).toContain('if (u.isEmpty()) continue;')
    expect(body).toContain('present.add(u)')
  })

  it('写回 lives 时清掉空条目（换端/再导入不会再冒出来）', () => {
    const at = server.indexOf('private static boolean saveLives')
    expect(at).toBeGreaterThan(-1)
    const body = server.slice(at, at + 900)
    expect(body).toContain('JSONArray clean = new JSONArray()')
    expect(body).toContain('if (l.optString("url", "").trim().isEmpty()) continue;')
    expect(body).toContain('saved.put("lives", clean)')
  })
})

describe('片库添加弹框', () => {
  it('用共享的厚玻璃底（glass-dialog），不再各自写透明度', () => {
    expect(dlg).not.toContain('glass-panel')
    expect(dlg).toContain('class="glass-dialog')
    expect(dlg).not.toContain('.lib-dialog')
  })

  it('表单顺序：地址 → 根路径 → 账号 → 浏览（本地目录同样根路径在前）', () => {
    const iAddr = dlg.indexOf('>地址<')
    const iRoot = dlg.indexOf('>根路径<')
    const iLocal = dlg.indexOf('@click="openPicker"')
    const iUser = dlg.indexOf('>用户名<')
    const iNet = dlg.indexOf('@click="openNetPicker"')
    expect(iAddr).toBeGreaterThan(-1)
    expect(iRoot).toBeGreaterThan(iAddr)
    // local 分支：根路径在「浏览目录」之前（之前漏改的就是这里）
    expect(iLocal).toBeGreaterThan(iRoot)
    expect(iUser).toBeGreaterThan(iRoot)
    expect(iNet).toBeGreaterThan(iUser)
  })

  it('地址支持简写：失焦/测试/保存前自动补协议', () => {
    expect(dlg).toContain('function normalizeBase(')
    expect(dlg).toContain("@blur=\"onBaseBlur\"")
    expect(dlg).toContain("v = 'smb://' + v.replace(/^\\/+/, '')")
    expect(dlg).toContain("v = 'http://' + v.replace(/^\\/+/, '')")
    // 三个动作前都要补全
    const occurrences = dlg.split('normalizeBase(form.value.base)').length - 1
    expect(occurrences).toBeGreaterThanOrEqual(3)
  })

  it('按类型给出最短可填写法', () => {
    expect(dlg).toContain('可只填 192.168.1.19')
    expect(dlg).toContain('192.168.1.19/视频')
    expect(dlg).toContain('可只填 192.168.1.19:5005')
  })
})

describe('SMB 共享 / 目录两级浏览', () => {
  const lib = readFileSync(
    join(REPO, 'server', 'host', 'src', 'shared', 'core', 'Library.java'),
    'utf8',
  )

  it('只填主机时后端先列共享，带共享名时才列目录', () => {
    expect(lib).toContain('smbHasShare(lib) ? listSmb(lib, rel) : listSmbShares(lib)')
    expect(lib).toContain('out.put("level", "shares")')
    expect(lib).toContain('out.put("level", "dirs")')
    // 共享枚举只在 JVM 端实现；TV 端反射不到时给一句人话
    expect(lib).toContain('当前端不支持列共享，请直接填共享名')
  })

  it('前端：共享是第一级，选中共享补 base，选中目录只回填 root', () => {
    expect(dlg).toContain("const pickerLevel = ref<'shares' | 'dirs'>('dirs')")
    expect(dlg).toContain('function smbHostBase(')
    expect(dlg).toContain('function smbBaseHasShare(')
    expect(dlg).toContain("pickerLevel.value = 'shares'")
    // 取消/返回不污染表单：临时 base 只在 chooseDir 回填
    expect(dlg).toContain('form.value.base = pickerBase.value')
  })

  it('列目录返回的 path 必须相对库根（带 root 会被再拼一次 → 电影/电影）', () => {
    const at = lib.indexOf('private static JSONObject listSmb')
    expect(at).toBeGreaterThan(-1)
    const body = lib.slice(at, lib.indexOf('private static boolean smbHasShare', at))
    // 前端把 entry.path 原样传回 list()，后端会再拼 root；这里不能再带 root
    expect(body).toContain('String relPath = smbRelPath(rel)')
    expect(body).toContain('o.put("path", relPath.isEmpty() ? name : relPath + "/" + name)')
    expect(body).not.toContain('o.put("path", sub.isEmpty()')
  })
})
