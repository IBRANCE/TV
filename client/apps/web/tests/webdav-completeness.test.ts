/**
 * WebDAV 完整性（2026-12-04 用户问：功能是否齐全、对谁生效）。
 *
 * 三条事实要在源码里钉住：
 *  1. 真正连 WebDAV 的是**后端**（本页只存连接信息），界面上必须写清出站方；
 *  2. 片库配置备份原有实现、没有入口（死代码），必须有可点的上传/读回；
 *  3. 目录留空不能拼出 `base//path`；备份成功消息不能被刷新列表立刻清掉。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const REPO = join(__dirname, '..', '..', '..', '..')
// 任务 #3 拆分后：设置页分区模板分散在 components/settings/ —— 断言数据源拼接父文件与全部子组件/共享模块（研究 §4 纪律 4：readFileSync 型测试随搬移改路径）
const view = [
  readFileSync(join(REPO, 'client', 'apps', 'web', 'src', 'views', 'SettingsView.vue'), 'utf8'),
  ...['NetdiskSection.vue', 'PluginSection.vue', 'LiveSection.vue', 'PlaySection.vue', 'DanmakuSection.vue', 'AppearanceSection.vue', 'DesktopSection.vue', 'StorageSection.vue', 'SyncSection.vue', 'AiSection.vue', 'NetSection.vue', 'MaintSection.vue', 'prefsState.ts', 'common.ts', 'pluginState.ts', 'policyState.ts'].map((f) =>
    readFileSync(join(REPO, 'client', 'apps', 'web', 'src', 'components', 'settings', f), 'utf8'),
  ),
].join('\n')
const sync = readFileSync(join(REPO, 'client', 'apps', 'web', 'src', 'stores', 'sync.ts'), 'utf8')
const prefs = readFileSync(join(REPO, 'client', 'apps', 'web', 'src', 'stores', 'prefs.ts'), 'utf8')
const routes = readFileSync(join(REPO, 'server', 'host', 'src', 'shared', 'routes', 'LibraryRoutes.java'), 'utf8')

describe('WebDAV 完整性', () => {
  it('后端代理支持 WebDAV 的方法（PROPFIND 必须走 OkHttp）', () => {
    expect(routes).toContain('public static void handleWebdav(')
    expect(routes).toContain('if ("PROPFIND".equals(method))')
    expect(routes).toContain('rb.header("Depth", depth)')
    // HttpURLConnection 发不出 PROPFIND —— 注释里写明了原因，别被"优化"回去
    expect(routes).toContain('OkHttp')
  })

  it('界面写明请求由哪个后端发出', () => {
    expect(view).toContain('const davEgress = computed(')
    expect(view).toContain('真正连 WebDAV 的是后端（当前：')
    expect(view).toContain('{{ davEgress }}')
  })

  it('片库配置备份有入口，不是死代码', () => {
    expect(view).toContain('pushLibraryConfig')
    expect(view).toContain('fetchLibraryBackup')
    expect(view).toContain('上传片库配置')
    expect(view).toContain('读回核对')
    expect(view).toContain('当前后端的库地址/账号/子目录，不含密码')
  })

  it('目录留空时不拼出双斜杠', () => {
    expect(sync).toContain('function davUrl(base: string, dir: string, path: string)')
    expect(sync).toContain('return d ? `${b}/${d}${p}` : `${b}${p}`')
    expect(prefs).toContain('const url = dir ? `${base}/${dir}` : base')
  })

  it('备份成功后刷新列表不清掉成功消息', () => {
    expect(view).toContain('async function refreshSnapshots(clearMsg = true)')
    expect(view).toContain('if (clearMsg) {')
    expect(view).toContain('await refreshSnapshots(false)')
    // withSyncStatus 的 meow:synced 回调也会刷新列表，必须同样保消息
    const at = view.indexOf('function onSynced()')
    expect(at).toBeGreaterThan(-1)
    expect(view.slice(at, at + 500)).toContain('refreshSnapshots(false)')
  })

  it('快照还原只还原设置（历史走独立文件）', () => {
    expect(sync).toContain('applyBackup(backup, { prefsOnly: true })')
  })
})
