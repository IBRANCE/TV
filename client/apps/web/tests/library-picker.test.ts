import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

/**
 * 本地 / 服务器目录片库：来源、穿越、去重、TV 交互。
 *
 * 这些点每一条都是"少一行就静默失效"：根来源少一个变量 → 弹窗永远空；
 * 穿越少一道校验 → 能读根外任意文件；去重缺失 → 同一目录加两次、重复扫描。
 */
const HERE = dirname(fileURLToPath(import.meta.url))
const ROOT = join(HERE, '..', 'src')
/** 仓库根：web/tests → web → apps → client → root */
const REPO = join(HERE, '..', '..', '..', '..')

function src(rel: string): string {
  return readFileSync(join(ROOT, rel), 'utf8')
}

function repo(rel: string): string {
  return readFileSync(join(REPO, rel), 'utf8')
}

describe('片库根的来源与防护', () => {
  it('三种来源都读，且没有可浏览目录时返回空数组（不猜路径）', () => {
    const r = repo('server/host/src/shared/core/LibraryRoots.java')
    expect(r).toContain('MEOW_SHARE_PATHS')
    expect(r).toContain('MEOW_ALLOWED_PATHS')
    expect(r).toContain('MEOW_LIBRARY_ROOTS')
    // 空变量必须直接 return：猜 /vol1、/mnt 只会给出一堆死链接
    expect(r).toMatch(/if \(raw == null \|\| raw\.trim\(\)\.isEmpty\(\)\) return;/)
  })

  it('穿越防护两道：normalize 后仍在根内 + toRealPath 再复核（挡符号链接逃逸）', () => {
    const r = repo('server/host/src/shared/core/LibraryRoots.java')
    expect(r).toContain('!candidate.startsWith(root)')
    expect(r).toContain('toRealPath')
    expect(r).toMatch(/if \(!real\.startsWith\(realRoot\)\)/)
    // 本地块设备不能被当成共享名（否则整卷显示成 sda1）
    expect(r).toContain('dev.startsWith("//")')
  })

  it('网络挂载用共享名做 label（//host/视频 → 视频，而不是内部卷名）', () => {
    const r = repo('server/host/src/shared/core/LibraryRoots.java')
    expect(r).toContain('mountLabel')
    expect(r).toContain('/proc/mounts')
  })

  it('三端点在 lib 分支之前分发，且列目录有 3 秒上限', () => {
    const r = repo('server/host/src/shared/routes/LibraryRoutes.java')
    const iAction = r.indexOf('"roots".equals(action)')
    const iLib = r.indexOf('String libId = Api.trimToEmpty(q.get("lib"))')
    expect(iAction).toBeGreaterThan(0)
    // 放到 lib 分支后面就会被"没指定库→返回配置"吃掉，弹窗只能拿到 libs
    expect(iLib).toBeGreaterThan(iAction)
    expect(r).toContain('"capabilities".equals(action)')
    expect(r).toContain('lsWithTimeout')
    // 远程挂载（FUSE）可能卡住：没有超时就是前端永远转圈
    expect(r).toMatch(/TimeUnit\.MILLISECONDS/)
    // 守护线程池：卡死的列举不能拖累 JVM 退出
    expect(r).toContain('setDaemon(true)')
  })

  it('根去重：同根拒绝并指名冲突库，父子只警告', () => {
    const lib = repo('server/host/src/shared/core/Library.java')
    expect(lib).toContain('saveConfigEx')
    expect(lib).toContain('DUP_ROOT')
    expect(lib).toContain('overlaps')
    // 本地路径必须走真实路径归一化（/a 与 /a/ 与 /a/../a 是同一个）
    expect(lib).toContain('toRealPath')
  })
})

describe('选择目录弹窗：语义与 TV 交互', () => {
  it('本机选择器只在本机后端出现（远程后端读不到本机路径）', () => {
    const dlg = src('components/library/LibraryAddDialog.vue')
    expect(dlg).toMatch(/onDesktop && localBackend/)
    expect(dlg).toMatch(/localBackend && tvDirBridge\(\)/)
    expect(src('api/index.ts')).toContain('export function backendIsLocal')
  })

  it('文案跟着后端位置走：本地片库/服务器片库、本地目录/服务器目录', () => {
    expect(src('views/LibraryView.vue')).toContain("backendIsLocal() ? '本地片库' : '服务器片库'")
    expect(src('components/library/LibraryAddDialog.vue')).toContain("'服务器目录'")
  })


  })

