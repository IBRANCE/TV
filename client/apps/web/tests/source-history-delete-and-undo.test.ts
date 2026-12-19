import { settingsSource } from './settings-source'
import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { canRestoreTo } from '../src/composables/useReturnRestore'

/**
 * 2026-12-07 用户反馈三件套的门禁：
 *
 *  1. 源配置历史加「删除」按钮（后端 DELETE + 前端行尾按钮）；
 *  2. 「可撤回」胶囊替代裸黄点（裸点被读成"有更新"，见当日聊天记录）；
 *  3. 返回位置恢复不再追着内容增长跳（偶发闪屏的根因，见
 *     useReturnRestore.ts 顶部注释）。
 */
const REPO = join(__dirname, '..', '..', '..', '..')
const read = (rel: string) => readFileSync(join(__dirname, '..', rel), 'utf8')
const readRepo = (rel: string) => readFileSync(join(REPO, rel), 'utf8')

describe('导入历史：单条删除', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')
  // 2026-12-17 导入历史已搬到 routes/ConfigRoutes.java（路由/鉴权仍读主类）。
  const cr = readRepo('server/host/src/shared/routes/ConfigRoutes.java')
  const api = read('src/api/index.ts')
  const settings = settingsSource()
  const dlg = read('src/components/common/SourceConfigDialog.vue')

  it('后端在历史路由上支持 DELETE，落 importHistoryRemove', () => {
    expect(server).toContain('"/api/config/history".equals(path)')
    expect(server).toContain('"DELETE".equalsIgnoreCase(ex.getRequestMethod())')
    expect(cr).toContain('importHistoryRemove(hq.get("url"))')
    expect(cr).toContain('private static String importHistoryRemove(String url)')
  })

  it('删除只动 config.import.history.json，不碰配置与备份', () => {
    const start = cr.indexOf('private static String importHistoryRemove(String url)')
    const body = cr.slice(start, start + 2400)
    expect(body).toContain('core.DataPaths.write(IMPORT_HISTORY,')
    expect(body, '删历史绝不能顺手动备份/配置').not.toContain('CONFIG_BACKUP')
    expect(body).not.toContain('config.sites.json')
  })

  it('DELETE 属于写操作：设了令牌的后端要过鉴权', () => {
    expect(server).toContain('|| path.equals("/api/config/history")')
  })

  it('前端 API 走 DELETE 并对 url 编码', () => {
    expect(api).toContain('export async function deleteConfigHistory(')
    expect(api).toContain("/api/config/history?url=${encodeURIComponent(url)}")
    expect(api).toContain("{ method: 'DELETE', timeout: 15_000 }")
  })


  it('弹框行结构：主按钮 + 行尾删除键（button 不能嵌套 button）', () => {
    expect(dlg).toContain("(e: 'remove-history', url: string)")
    expect(dlg).toContain(`@click.stop="emit('remove-history', e.url)"`)
    expect(dlg).toContain('data-cfg-history')
    expect(dlg).toContain('删除这条历史记录')
    expect(dlg, '旧行是整条 button，删除键必须独立').not.toContain(
      'class="flex w-full flex-col gap-0.5',
    )
  })
})

describe('「可撤回」胶囊替代裸黄点', () => {
  const settings = settingsSource()
  const tokens = read('src/styles/tokens.css')

  it('裸黄点已移除（会被读成"有更新"）', () => {
    expect(settings).not.toContain('h-1.5 w-1.5 rounded-full bg-warn')
  })

  it('胶囊自带文字并直达「上一次配置」页', () => {
    expect(settings).toContain(`@click="openSourcePanel('backup')"`)
    expect(settings).toContain('aria-label="上一次导入可撤回，点此查看"')
    expect(settings).toContain('可撤回')
  })

  it('读取在可撤回左侧（地址框旁先读取，可撤回退到最右）', () => {
    const iRead = settings.indexOf('@click="doPreviewImport()"')
    const iUndo = settings.indexOf(`@click="openSourcePanel('backup')"`)
    expect(iRead).toBeGreaterThan(-1)
    expect(iUndo).toBeGreaterThan(-1)
    expect(iRead).toBeLessThan(iUndo)
  })

  it('入场动画只在备份刚产生时播一次，平时静止', () => {
    expect(settings).toContain('backupFresh')
    expect(settings).toContain('meow.cfgBackup.seenAt')
    expect(tokens).toContain('@keyframes undo-pop')
    expect(tokens).toContain('.undo-pop')
  })

  it('reduce-motion 下不播（全局 0.01ms 规则覆盖）', () => {
    expect(tokens).toContain('prefers-reduced-motion: reduce')
    expect(tokens).toContain('animation-duration: 0.01ms')
  })
})

describe('返回位置恢复：只试一次，高度不够不追', () => {
  const restore = read('src/composables/useReturnRestore.ts')
  const home = read('src/views/HomeView.vue')

  it('高度门槛是可单测的纯函数', () => {
    // 900px 的目标位置，页面最大滚动 891px：差 9px，追不上去
    expect(canRestoreTo(900, 891)).toBe(false)
    // 容差 8px：892 就能落位
    expect(canRestoreTo(900, 892)).toBe(true)
    expect(canRestoreTo(0, 0)).toBe(true)
    expect(canRestoreTo(Number.NaN, 0)).toBe(true)
  })

  it('不再 2 秒重试 17 次；高度不够就放弃', () => {
    expect(restore, '旧的重试循环会把人拽到第 3/4 行').not.toContain('tries < 17')
    expect(restore).toContain('doc.scrollHeight - window.innerHeight')
    expect(restore).toContain('el.scrollHeight - el.clientHeight')
  })

  it('用户一操作（滚轮/触摸/按键）立即取消恢复', () => {
    expect(restore).toContain("window.addEventListener('wheel', onUserInput")
    expect(restore).toContain("window.removeEventListener('wheel', onUserInput, true)")
    expect(restore).toContain('touchstart')
  })

  it('首页仍然注册返回恢复（正常路径行为不变）', () => {
    expect(home).toContain("useReturnRestore('home')")
  })
})
