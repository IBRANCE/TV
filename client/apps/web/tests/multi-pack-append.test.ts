import { settingsSource } from './settings-source'
import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 2026-12-08 多包追加（方案 3）门禁。
 *
 * 目标：任意源包（自带顶层 jar + 站点 jar + 自己的全局表）通过「并入」
 * 叠加到当前配置后，每个包的站点仍按它自己的 jar/表工作；替换行为不变。
 * 这里锁住关键落点，防止后续重构把某一段删掉导致“能导入、一半站坏”。
 */
const ROOT = join(__dirname, '..')
const REPO = join(__dirname, '..', '..', '..', '..')
const read = (rel: string) => readFileSync(join(ROOT, rel), 'utf8')
const readRepo = (rel: string) => readFileSync(join(REPO, rel), 'utf8')

describe('多包追加：数据层', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')
  // 2026-12-17 多包数据层已搬到 routes/ConfigRoutes.java（路由字面量仍留主类）。
  const cr = readRepo('server/host/src/shared/routes/ConfigRoutes.java')

  it('追加包快照写入 _packs，站点标 _pack，顶层 jar 下放到站点', () => {
    // 同契约/不同文本：主类 sourceCheckUpdateJson 仍要调它，可见性放宽为 public。
    expect(cr).toContain('public static String packIdFor(')
    expect(cr).toContain('private static JSONObject snapshotPack(')
    expect(cr).toContain('saved.put("_packs", packs)')
    expect(cr).toContain('out.put("_pack", packId)')
    expect(cr).toContain('out.put("jar", packJar)')
    expect(cr).toContain('saved.remove("_packs")')
  })

  it('预览给出 stampCount/ownJarCount/packTables，供 UI 说明', () => {
    expect(cr).toContain('.put("stampCount", stampCount)')
    expect(cr).toContain('.put("ownJarCount", ownJarCount)')
    expect(cr).toContain('.put("packTables", packTables)')
    expect(cr).toContain('.put("packJvmOnly"')
    // js/py 站的 api 是脚本地址，不该被盖上包顶层 jar
    expect(cr).toContain('api.startsWith("csp_") && out.optString("jar", "").isEmpty()')
  })

  it('检查更新按包过滤，不把其他包的站算成 removed', () => {
    // 检查更新逻辑仍在主类；packIdFor 已搬到配置域，调用点带类限定（同契约/不同文本）。
    expect(server).toContain('String checkPackId = routes.ConfigRoutes.packIdFor(cfgBase)')
    expect(server).toContain('boolean samePack = checkPack != null ? checkPackId.equals(sp) : sp.isEmpty()')
    expect(server).toContain('.put("tablesChanged", tablesChanged)')
    // 追加包下放的 jar 不能被当成“每站都有更新”
    expect(server).toContain('if (newJar.isEmpty()) newJar = fresh.optString("spider", "")')
  })

  it('TV 同步合并后的 saved，而不是新包原文', () => {
    expect(cr).toContain('platform.Bridge.notifyConfigImported(saved.toString(), url, !isMerge)')
    expect(cr).toContain('if (isMerge) absolutizeSavedJars(saved)')
  })

  it('追加包的 lives 并入（按 url 去重）', () => {
    expect(cr).toContain('JSONArray packLives = packSnap.optJSONArray("lives")')
    expect(cr).toContain('seenLive.add(u)')
  })

  it('包清单 / 卸载 / 导出接口', () => {
    expect(server).toContain('"/api/config/packs"')
    expect(server).toContain('"/api/config/packs/remove"')
    expect(server).toContain('"/api/config/export"')
    expect(cr).toContain('private static JSONObject removeConfigPack(')
    expect(cr).toContain('private static JSONObject exportConfigJson(')
    expect(cr).toContain('private static void copyConfigTables(')
  })
})

describe('多包追加：运行时隔离', () => {
  const server = readRepo('server/host/src/shared/ApiServer.java')
  // 2026-12-17 jar proxy 域搬出 ApiServer → routes/JarProxyRoutes.java。
  const jarProxyRoutes = readRepo('server/host/src/shared/routes/JarProxyRoutes.java')
  const jars = readRepo('server/host/src/shared/core/Jars.java')
  const siteCtx = readRepo('server/host/src/shared/core/SiteCtx.java')

  it('Jars 按包建 loader，站点按 _pack/站点 jar 定位', () => {
    expect(jars).toContain('mountAllPacks()')
    expect(jars).toContain('SITE_LOADERS.put(siteKey, loader)')
    expect(jars).toContain('PACK_MAIN.get(pack)')
    expect(jars).toContain('class SiteJarLoader extends URLClassLoader')
    // 站点级 jar 的 spider 和 parser 都必须子优先，否则包主 jar 会盖掉
    expect(jars).toContain('name.startsWith("com.github.catvod.parser.")')
    expect(jars).toContain('loadForSite(String site, String fqcn)')
    // 同名类跨包不能按类名互相覆盖：站点键必须带 #n
    expect(jars).toContain('String siteKey = n == 1 ? cls : cls + "#" + n')
    expect(jars).toContain('SITE_LOADERS.get(exact)')
  })

  it('取类/取表按站点，不再全局先命中', () => {
    expect(server).toContain('core.Jars.loadForSite(k, "com.github.catvod.spider." + k)')
    expect(server).toContain('loadClassForSite(site, "com.github.catvod.parser.Json" + e.url)')
    expect(server).toContain('private static JSONArray tableForSite(String site, String name)')
    expect(server).toContain('private static String packOf(String site)')
    // 多实例键 AppRJ#2 必须精确命中 B 包，不能剥成 AppRJ 后落回基础包
    expect(server).toContain('SITE_PACK.getOrDefault(s, "")')
    expect(server).toContain('tableForSite(core.SiteCtx.site(), "rules")')
    // 其余四张表也必须走同一个按站点取表入口
    for (const t of ['headers', 'hosts', 'ads', 'doh']) {
      expect(server).toContain(`tableForSite(core.SiteCtx.site(), "${t}")`)
    }
    expect(siteCtx).toContain('ThreadLocal<String> PACK')
  })

  it('解析/分片代理带上 site，Proxy 多包依次尝试', () => {
    expect(server).toContain('String site = req.optString("site"')
    expect(server).toContain('List<ParseEntry> all = loadParses(site)')
    expect(server).toContain('core.SiteCtx.set(site, packOf(site))')
    expect(jarProxyRoutes).toContain('List<Class<?>> proxies = new ArrayList<>(core.Jars.proxyClasses())')
    expect(jars).toContain('public static List<Class<?>> proxyClasses()')
  })


})

describe('多包追加：UI 与顺序', () => {
  const view = settingsSource()
  const store = read('src/stores/app.ts')
  const header = read('src/components/layout/AppHeader.vue')
  const api = read('src/api/index.ts')

  it('并入不再因顶层 jar 不同而禁用，并说明新站用自己的程序包/表', () => {
    expect(view).toContain('const mergeBlocked = computed(')
    expect(view).toContain('新站会使用它自己的程序包和表')
    expect(view).toContain('cfgPreview.packJvmOnly')
    expect(view).not.toContain("if (importMode.value === 'merge' && mergeBlocked.value)")
  })

  it('同名冲突默认两个都要，并显示选中项白话说明', () => {
    expect(view).toContain("const importConflict = ref<ImportConflict>('both')")
    expect(view).toContain('两个都保留；冲突站并存，各自用自己的程序和表。')
    expect(view).toContain('保留现在的站；导入里与它冲突的站不加入。')
    expect(view).toContain('用导入的站替换现在的冲突站；旧站不再保留。')
    expect(view).toContain('同一个 key 但 api 不同时：{{ conflictHint }}')
  })

  it('替换模式的预览用替换口径，不写成“并”', () => {
    expect(view).toContain("importMode === 'replace' ? '这样替换会' : '这样并会'")
    expect(view).toContain('同名覆盖')
    expect(view).toContain("importMode === 'replace' ? '同名站' : '同名冲突'")
    expect(view).toContain("importMode === 'replace' ? '替换后' : '写入后'")
  })

  it('豆瓣固定第一，追加包按 packOrder 排序（站点选择弹窗沿用 sortedSites）', () => {
    expect(store).toContain("if (a.key === 'Douban' && b.key !== 'Douban') return -1")
    expect(store).toContain('const ap = a.packOrder ?? 0')
    expect(header).toContain('SitePickerDialog')
    expect(header).toContain(':sites="store.sortedSites"')
  })

  it('解析/代理请求带 site，后端按包取表', () => {
    expect(api).toContain('body: { url, flag, name, site }')
    expect(api).toContain("if (opts?.site) params.set('site', opts.site)")
  })

  it('设置页有源包清单、卸载与导出单包', () => {
    expect(view).toContain('fetchConfigPacks')
    expect(view).toContain('removeConfigPack')
    expect(view).toContain('导出范围')
    expect(view).toContain('完整多包只有 TV 自家端能按包取表')
  })
})
