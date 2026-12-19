import { ref } from 'vue'
import { fetchChangelogHistory, formatNoteLines, type ChangelogEntry } from '@/api/changelog'
import { getPrefs } from '@/stores/prefs'
import { openExternal } from './common'
import { appVersion } from './pluginState'

/**
 * 关于域共享状态（二期拆分）：版本历史弹框开关、本版升级说明、项目外链常量。
 * openExternal / backupMsg 这类跨域小件在 common.ts（帮助域也用）。
 */

// ======================================================================
const PROJECT_URL = 'https://github.com/IBRANCE/TV'
const GUIDE_URL = 'https://ibrance.github.io/TV/'
const CHANGELOG_URL = 'https://ibrance.github.io/TV/reference/changelog.html'
function openProjectPage() {
  void openExternal(PROJECT_URL, '项目地址')
}
function openGuide() {
  void openExternal(GUIDE_URL, '教程地址')
}
function openChangelog() {
  void openExternal(CHANGELOG_URL, '更新日志地址')
}
// ---------------------------------------------------------------- 关于：版本历史弹框 + 本版说明
const aboutOpen = ref(false)
const aboutNotesOpen = ref(false)
const aboutNotesBusy = ref(false)
const aboutNotesErr = ref('')
const aboutNotes = ref<string[]>([])
let aboutNotesLoaded = false
/**
 * AboutSection 挂载时调用：弹层开关是模块级单例、弹层本身 Teleport to body，
 * 不复位就会在离开设置页再回来时自动重开（基线这些状态在父级 setup 里，
 * 卸载即销毁）。挂载即复位安全：aboutOpen / aboutNotesOpen 只由本区按钮打开，
 * 没有深链入口，不存在"刚被 URL 打开又被复位关掉"的顺序问题。
 *
 * aboutNotes / aboutNotesLoaded 故意不清：它们是"本版说明"的缓存，按版本取一次
 * 即可，清掉只会让每次进设置页都重拉一次更新日志。
 */
function initAboutState() {
  aboutOpen.value = false
  aboutNotesOpen.value = false
}
/** 当前版本的升级内容：从版本历史里按版本号取；没有就明说，不拿别的版本顶替 */
async function toggleAboutNotes() {
  const next = !aboutNotesOpen.value
  aboutNotesOpen.value = next
  if (!next || aboutNotesLoaded) return
  aboutNotesBusy.value = true
  aboutNotesErr.value = ''
  try {
    const list: ChangelogEntry[] = await fetchChangelogHistory(false, getPrefs().gitAccel)
    const want = appVersion.value.replace(/^v/i, '')
    const hit = list.find((x) => x.version === want)
    aboutNotes.value = hit ? formatNoteLines(hit.lines.join('\n')) : []
    aboutNotesErr.value = hit ? '' : `版本历史里还没有 v${want} 的说明`
    aboutNotesLoaded = true
  } catch (e: any) {
    aboutNotesErr.value = e?.message || String(e)
  } finally {
    aboutNotesBusy.value = false
  }
}

export {
  initAboutState,
  aboutOpen,
  aboutNotesOpen,
  aboutNotesBusy,
  aboutNotesErr,
  aboutNotes,
  toggleAboutNotes,
  openProjectPage,
  openGuide,
  openChangelog,
}
