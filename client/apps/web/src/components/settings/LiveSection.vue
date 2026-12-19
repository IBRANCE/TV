<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { addLiveSource, fetchLives, fetchLivePlaylist, removeLiveSource, resetBuiltinLives, type LiveSource } from '@/api'
import { getPrefs, savePrefs } from '@/stores/prefs'

const props = defineProps<{ activeSec: string }>()

watch(
  () => props.activeSec,
  (id) => {
    if (id === 'live') void ensureLives()
  },
)

// ---------------------------------------------------------------- 直播源
//
// 单独一张表（config.lives），和站点配置互不影响。原来是"想加一条直播源
// 只能导入整份配置"，代价是站点表被换掉；现在有独立端点就直接调。
const liveSources = ref<LiveSource[]>([])
/** 还没被删的内置源 URL（列表里这些条目打「内置」标签；可逐条删、删了不再来） */
const liveBuiltin = ref<string[]>([])
/**
 * 多源合并：配置了多条源时合成一个台列表（同名台合并成多线路）。
 * 关掉就是"列出多个源、一次只用一条"。
 */
const liveMerge = ref(getPrefs().liveMerge !== false)
function setLiveMerge(v: boolean) {
  liveMerge.value = v
  savePrefs({ liveMerge: v })
}
const liveBusy = ref('')
const liveMsg = ref('')
const liveName = ref('')
const liveUrlInput = ref('')

/** 正在编辑的源 url（空 = 没有在编辑） */
const liveEditing = ref('')
const liveEditName = ref('')
const liveEditUrl = ref('')
/** 每条源的测试结果：url → 文案（点「测试」才拉，不在打开页面时就拉） */
const liveTestMsg = ref<Record<string, string>>({})
const liveTestBusy = ref('')
/** 有内置源被删时才显示「恢复内置源」 */
const canResetBuiltin = computed(() => liveBuiltin.value.length < 2)

// ---------------------------------------------------------------- 直播源操作

/**
 * 直播源表变了的通知。
 *
 * <p>直播页的分组是持久缓存的（`meow.live.disk.v1`），不通知它就会出现
 * 「设置里删了源、直播页菜单里还在」「删掉重加、菜单两份」（2026-12-01
 * 论坛反馈）。直播页监听后整份作废缓存并按新源重建。
 */
function notifyLivesChanged() {
  try {
    window.dispatchEvent(new CustomEvent('meow:lives-changed'))
  } catch {
    /* 非浏览器环境（测试）忽略 */
  }
}

/** 读表失败的原因（空 = 正常）。别把它和"没有配置"混为一谈 */
const liveErr = ref('')

async function refreshLives() {
  try {
    const r = await fetchLives()
    liveSources.value = r.lives
    liveBuiltin.value = r.builtin
    liveErr.value = ''
  } catch (e: any) {
    /*
     * 读不到时**不能把列表画成"还没有配置直播源"**：冷启动阶段网关
     * 还没起来（TV 上预热十几秒），用户看到空列表会以为内置源没了，
     * 甚至去点「快捷添加」（2026-11-11 用户截图就是这个状态）。
     */
    liveErr.value = e?.message || '请求失败'
  }
}

/**
 * 直播源改成**进这一栏才拉**。
 *
 * 原来在 onMounted 里会直接拉一次 /api/live：只要打开设置页就打一次，
 * 而冷缓存时后端要现拉远端 m3u（实测有 6 秒量级的）。用户可能只想改个主题，
 * 不该为此付一次外网请求 + 大 JSON 解析。判据同「维护」分区：滚到/点到才拉。
 */
const livesLoaded = ref(false)

async function ensureLives() {
  if (livesLoaded.value) return
  livesLoaded.value = true
  await refreshLives()
}

async function doAddLive() {
  const url = liveUrlInput.value.trim()
  if (!/^https?:\/\//i.test(url)) {
    liveMsg.value = '请填 http(s) 开头的 m3u / txt 地址'
    return
  }
  liveBusy.value = 'add'
  liveMsg.value = ''
  try {
    const r = await addLiveSource({
      name: liveName.value.trim(),
      url,
      // 加源时先真拉一遍：解析不出频道就说明地址不是播放列表，
      // 存进去只会让直播页多一个打不开的源
      verify: true,
    })
    if (!r.ok) {
      liveMsg.value = r.msg || '这个地址解析不出频道，没保存'
      return
    }
    liveSources.value = r.lives || liveSources.value
    /*
     * POST 回来的 `lives` 可能只是**存储表**（老后端不带内置源，内置源是
     * GET 时虚拟补上的）→ 加完一条自定义源，列表里两条内置源会从界面上
     * 消失（用户以为是"被覆盖了"）。所以统一以 GET 的结果为准。
     */
    await refreshLives()
    notifyLivesChanged()
    liveName.value = ''
    liveUrlInput.value = ''
    liveMsg.value = r.duplicate
      ? '这个地址已经在了'
      : `已添加${r.channels ? `，解析出 ${r.channels} 个频道` : ''}`
  } catch (e: any) {
    liveMsg.value = e?.message || String(e)
  } finally {
    liveBusy.value = ''
  }
}

async function doRemoveLive(url: string) {
  liveBusy.value = url
  liveMsg.value = ''
  try {
    const r = await removeLiveSource(url)
    if (!r.ok) {
      liveMsg.value = r.msg || '删除失败'
      return
    }
    liveSources.value = r.lives || []
    // builtin 也要重读：删的正好是内置源时「内置」标签和「恢复」按钮都要跟着变
    await refreshLives()
    notifyLivesChanged()
    liveMsg.value = '已删除'
  } catch (e: any) {
    liveMsg.value = e?.message || String(e)
  } finally {
    liveBusy.value = ''
  }
}

/** 进入编辑态（改名 / 换地址） */
function startEditLive(l: LiveSource) {
  liveEditing.value = l.url
  liveEditName.value = l.name
  liveEditUrl.value = l.url
  liveTestMsg.value = { ...liveTestMsg.value, [l.url]: '' }
}

function cancelEditLive() {
  liveEditing.value = ''
  liveEditName.value = ''
  liveEditUrl.value = ''
}

/**
 * 保存编辑。
 *
 * <p>后端只有「POST 加/改名」和「DELETE 删」两个动作，所以：
 * <ul>
 *   <li>只改名字 → POST 同一个 url（后端发现重复会只更新 name）</li>
 *   <li>改了地址 → POST 新地址 + DELETE 旧地址</li>
 * </ul>
 * 先加后删：中间失败也不会先丢掉旧源。
 */
async function saveEditLive(oldUrl: string) {
  const name = liveEditName.value.trim()
  const url = liveEditUrl.value.trim()
  if (!/^https?:\/\//i.test(url)) {
    liveMsg.value = '地址要以 http(s) 开头'
    return
  }
  liveBusy.value = oldUrl
  liveMsg.value = ''
  try {
    // 改名不需要校验（没换地址）；换地址时先真拉一遍，解析不出频道就不换
    const changed = url !== oldUrl
    const r = await addLiveSource({
      name: name || '直播源',
      url,
      verify: changed,
    })
    if (!r.ok) {
      liveMsg.value = r.msg || '这个地址解析不出频道，没保存'
      return
    }
    if (changed) await removeLiveSource(oldUrl)
    cancelEditLive()
    await refreshLives()
    notifyLivesChanged()
    liveMsg.value = changed ? '已换地址' : '已改名'
  } catch (e: any) {
    liveMsg.value = e?.message || String(e)
  } finally {
    liveBusy.value = ''
  }
}

/**
 * 测试一条源：真拉一遍，报「几个台 + 更新于几天前」或具体错误。
 *
 * <p>为什么不在打开页面时自动测：一条 208KB（Guovin）要 6 秒，
 * 两条就是 12 秒，设置页会白等 —— 改成用户主动点。
 */
async function testLive(url: string) {
  liveTestBusy.value = url
  try {
    const r = await fetchLivePlaylist(url)
    if (r.ok) {
      let days: number | null = null
      if (r.updated) {
        const t = new Date(r.updated).getTime()
        if (Number.isFinite(t)) days = Math.floor((Date.now() - t) / 86400_000)
      }
      const stale = days != null && days >= 7
      liveTestMsg.value = {
        ...liveTestMsg.value,
        [url]:
          `可用 · ${r.channels || 0} 个台` +
          (days != null ? ` · ${days <= 0 ? '今天更新' : days + ' 天前更新'}` : '') +
          (stale ? '（已停更，考虑换源）' : ''),
      }
    } else {
      liveTestMsg.value = { ...liveTestMsg.value, [url]: `不可用：${r.msg || '解析失败'}` }
    }
  } catch (e: any) {
    liveTestMsg.value = { ...liveTestMsg.value, [url]: `不可用：${e?.message || '请求失败'}` }
  } finally {
    liveTestBusy.value = ''
  }
}

/** 恢复内置源：清掉逐条禁用标记（删错时不用手输 CDN 地址） */
async function doResetBuiltin() {
  liveBusy.value = '__reset__'
  liveMsg.value = ''
  try {
    const r = await resetBuiltinLives()
    if (!r.ok) {
      liveMsg.value = '恢复失败'
      return
    }
    await refreshLives()
    notifyLivesChanged()
    liveMsg.value = '已恢复内置源'
  } catch (e: any) {
    liveMsg.value = e?.message || String(e)
  } finally {
    liveBusy.value = ''
  }
}

/**
 * iptv-org 国家/地区快捷添加。
 *
 * <p>为什么做这个：iptv-org 按 **ISO 两位国家码** 分文件（`countries/<code>.m3u`），
 * 但用户在设置页无从知道码是什么，而且英国是 `uk` 不是 ISO 的 `gb`
 * （`gb.m3u` 404），手输还容易拼错。这里列实测可用的几条，点一下就加。
 *
 * <p>为什么不列港台：内置的 iptv-org 中文台用的是**语言包**
 * `languages/zho.m3u`，本来就把港澳台（和 CCTV-4 各洲版、CGTN 等海外
 * 中文台）一起收进来了，再加 `hk` / `tw` 只会在合并后多出一批重复线路。
 *
 * <p>`ch` 是 2026-11-10 实测台数，只用于按钮 tooltip；真实台数以添加时
 * 解析出的为准（iptv-org 每天在变）。
 */
const LIVE_COUNTRY_PRESETS = [
  { code: 'jp', label: '日本', ch: 9 },
  { code: 'kr', label: '韩国', ch: 72 },
  { code: 'th', label: '泰国', ch: 72 },
  { code: 'sg', label: '新加坡', ch: 9 },
  { code: 'us', label: '美国', ch: 1504 },
  { code: 'uk', label: '英国', ch: 309 },
  { code: 'de', label: '德国', ch: 305 },
  { code: 'fr', label: '法国', ch: 200 },
] as const

function countryPresetUrl(code: string) {
  return `https://iptv-org.github.io/iptv/countries/${code}.m3u`
}

/** 已加过的国家源（快捷行按钮置灰；网格里只淡化，仍可聚焦——见 addCountryLive 注释） */
function hasCountryPreset(code: string) {
  const url = countryPresetUrl(code)
  return liveSources.value.some((s) => s.url === url)
}

/**
 * 一键添加一个国家源。
 *
 * <p>★ 网格里的按钮**故意不设 disabled**（置灰靠 class），只在处理函数里
 * 挡重复/并发。原因：tv-nav 的 `usable()` 会把 disabled 元素踢出候选集，
 * 而网格是二维的 —— 从「爱尔兰」按 ↓ 时，若下方同列的「澳门」因为已添加
 * 而被 disabled，几何选焦会斜着跳到上一行的「澳大利亚」去
 * （2026-11-11 用户实测报障）。保持可聚焦，↓ 就永远落在同列下一格。
 */
async function addCountryLive(c: { code: string; label: string; ch?: number }) {
  const url = countryPresetUrl(c.code)
  if (liveBusy.value) return
  if (hasCountryPreset(c.code)) {
    liveMsg.value = `iptv-org ${c.label} 已经加过了`
    return
  }
  liveBusy.value = url
  liveMsg.value = ''
  try {
    // 和手输添加一样先真拉一遍：iptv-org 也有空文件/404 的国家
    const r = await addLiveSource({ name: `iptv-org ${c.label}`, url, verify: true })
    if (!r.ok) {
      liveMsg.value = r.msg || `iptv-org ${c.label} 解析不出频道，没保存`
      return
    }
    liveSources.value = r.lives || liveSources.value
    await refreshLives()
    notifyLivesChanged()
    liveMsg.value = `已添加 iptv-org ${c.label}${r.channels ? `，解析出 ${r.channels} 个频道` : ''}`
  } catch (e: any) {
    liveMsg.value = e?.message || String(e)
  } finally {
    liveBusy.value = ''
  }
}

/**
 * 「更多国家/地区」：iptv-org 有 250 个国家/地区文件，8 个快捷按钮不够用。
 *
 * <p>列表按需从 `iptv-org.github.io/api/countries.json`（19KB，CORS 开放）
 * 拉，不在打开设置页时就拉。这个接口的 code 直接用就能拼出
 * `countries/<code>.m3u` —— 注意它用的不是严格 ISO（英国是 `UK` 不是 `GB`，
 * 与 `uk.m3u` 实测一致），所以**别拿 ISO 表去校正**。
 *
 * <p>中文名只覆盖常用的一百多个；剩下的保留英文名 —— 为了一个按钮编造
 * 冷门国家的译名没有意义，用户看得懂 English name 就够。
 */
const COUNTRY_ZH: Record<string, string> = {
  AE: '阿联酋', AF: '阿富汗', AL: '阿尔巴尼亚', AM: '亚美尼亚', AO: '安哥拉',
  AR: '阿根廷', AT: '奥地利', AU: '澳大利亚', AZ: '阿塞拜疆', BA: '波黑',
  BD: '孟加拉国', BE: '比利时', BG: '保加利亚', BH: '巴林', BJ: '贝宁',
  BO: '玻利维亚', BR: '巴西', BY: '白俄罗斯', CA: '加拿大', CH: '瑞士',
  CI: '科特迪瓦', CL: '智利', CM: '喀麦隆', CN: '中国', CO: '哥伦比亚',
  CR: '哥斯达黎加', CU: '古巴', CY: '塞浦路斯', CZ: '捷克', DE: '德国',
  DK: '丹麦', DO: '多米尼加', DZ: '阿尔及利亚', EC: '厄瓜多尔', EE: '爱沙尼亚',
  EG: '埃及', ES: '西班牙', ET: '埃塞俄比亚', FI: '芬兰', FR: '法国',
  GB: '英国', GE: '格鲁吉亚', GH: '加纳', GR: '希腊', GT: '危地马拉',
  HK: '香港', HN: '洪都拉斯', HR: '克罗地亚', HU: '匈牙利', ID: '印度尼西亚',
  IE: '爱尔兰', IL: '以色列', IN: '印度', IQ: '伊拉克', IR: '伊朗',
  IS: '冰岛', IT: '意大利', JM: '牙买加', JO: '约旦', JP: '日本',
  KE: '肯尼亚', KG: '吉尔吉斯斯坦', KH: '柬埔寨', KP: '朝鲜', KR: '韩国',
  KW: '科威特', KZ: '哈萨克斯坦', LA: '老挝', LB: '黎巴嫩', LK: '斯里兰卡',
  LT: '立陶宛', LU: '卢森堡', LV: '拉脱维亚', LY: '利比亚', MA: '摩洛哥',
  MD: '摩尔多瓦', ME: '黑山', MK: '北马其顿', MM: '缅甸', MN: '蒙古',
  MO: '澳门', MT: '马耳他', MU: '毛里求斯', MV: '马尔代夫', MX: '墨西哥',
  MY: '马来西亚', MZ: '莫桑比克', NA: '纳米比亚', NG: '尼日利亚', NI: '尼加拉瓜',
  NL: '荷兰', NO: '挪威', NP: '尼泊尔', NZ: '新西兰', OM: '阿曼',
  PA: '巴拿马', PE: '秘鲁', PH: '菲律宾', PK: '巴基斯坦', PL: '波兰',
  PR: '波多黎各', PS: '巴勒斯坦', PT: '葡萄牙', PY: '巴拉圭', QA: '卡塔尔',
  RO: '罗马尼亚', RS: '塞尔维亚', RU: '俄罗斯', SA: '沙特阿拉伯', SD: '苏丹',
  SE: '瑞典', SG: '新加坡', SI: '斯洛文尼亚', SK: '斯洛伐克', SN: '塞内加尔',
  SO: '索马里', SY: '叙利亚', TH: '泰国', TJ: '塔吉克斯坦', TM: '土库曼斯坦',
  TN: '突尼斯', TR: '土耳其', TT: '特立尼达和多巴哥', TW: '台湾', TZ: '坦桑尼亚',
  UA: '乌克兰', UG: '乌干达', UK: '英国', US: '美国', UY: '乌拉圭',
  UZ: '乌兹别克斯坦', VE: '委内瑞拉', VN: '越南', YE: '也门', ZA: '南非',
  ZM: '赞比亚', ZW: '津巴布韦',
}

/** 全部国家/地区（按需加载；空 = 还没拉过） */
const allCountries = ref<{ code: string; label: string; flag: string }[]>([])
const countriesBusy = ref(false)
const countriesMsg = ref('')
const showAllCountries = ref(false)

async function toggleAllCountries() {
  showAllCountries.value = !showAllCountries.value
  if (!showAllCountries.value) return
  await loadAllCountries()
}

/** 只负责拉列表（失败后「重试」也走它）。拉过一次就复用 */
async function loadAllCountries() {
  if (allCountries.value.length || countriesBusy.value) return
  countriesBusy.value = true
  countriesMsg.value = ''
  // 网络不通时 fetch 可能一直挂着（国内直连 github.io 常见）→ 15 秒后主动放弃
  const ac = new AbortController()
  const timer = setTimeout(() => ac.abort(), 15000)
  try {
    const r = await fetch('https://iptv-org.github.io/api/countries.json', {
      cache: 'no-cache',
      signal: ac.signal,
    })
    if (!r.ok) throw new Error('HTTP ' + r.status)
    const arr = (await r.json()) as { code?: string; name?: string; flag?: string }[]
    const list = arr
      .filter((x) => x && typeof x.code === 'string')
      .map((x) => {
        const up = String(x.code).toUpperCase()
        return {
          code: up.toLowerCase(),
          label: COUNTRY_ZH[up] || x.name || up,
          flag: x.flag || '',
          zh: !!COUNTRY_ZH[up],
        }
      })
    // 有中文名的排前面（也就是用户最可能找的那批），组内按拼音/字母排
    list.sort((a, b) => (a.zh === b.zh ? a.label.localeCompare(b.label, 'zh-Hans-CN') : a.zh ? -1 : 1))
    allCountries.value = list
  } catch (e: any) {
    countriesMsg.value =
      (e?.name === 'AbortError' ? '拉取超时（15 秒）' : '国家列表拉取失败（' + (e?.message || '网络错误') + '）') +
      ' —— 可以直接手输 https://iptv-org.github.io/iptv/countries/<code>.m3u'
  } finally {
    clearTimeout(timer)
    countriesBusy.value = false
  }
}
</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">IPTV 播放列表 · 与站点配置互不影响</span>
      </div>
      <p class="text-[11px] leading-relaxed text-ink-3">
        直播只靠这里的播放列表。添加时会先拉一遍，解析不出频道就不保存。
      </p>
      <p class="mt-1 text-[11px] leading-relaxed text-ink-3">
        内置三条源：vbskycn 社区源、Guovin 每日更新、iptv-org 中文台。它们只是索引，
        频道数与可用性随上游变化；可逐条删除换成自己的（删了不会自己回来）。
      </p>
      <!-- 多条源时的显示方式：合并（一个台一行、多线路）还是选一条用 -->
      <label class="mt-2 flex cursor-pointer items-center gap-1.5 text-xs text-ink-2">
        <input
          :checked="liveMerge"
          type="checkbox"
          class="accent-accent"
          @change="setLiveMerge(($event.target as HTMLInputElement).checked)"
        />
        多源合并显示（同一个台的线路合在一起，不重复占列表）
      </label>
      <div class="mt-2 space-y-1">
        <template v-for="l in liveSources" :key="l.url">
          <!-- 编辑态：改名 / 换地址（换地址时会先真拉一遍再保存） -->
          <div
            v-if="liveEditing === l.url"
            class="flex flex-wrap items-center gap-2 rounded-md bg-field px-2.5 py-1.5"
          >
            <input
              v-model="liveEditName"
              placeholder="名称（可留空）"
              class="min-w-[8rem] flex-1 rounded border border-line bg-card px-2 py-1 text-xs text-ink outline-none focus:border-accent"
            />
            <input
              v-model="liveEditUrl"
              placeholder="https://example.com/live.m3u"
              class="min-w-[16rem] flex-[2] rounded border border-line bg-card px-2 py-1 font-mono text-xs text-ink outline-none focus:border-accent"
            />
            <button
              class="set-btn set-btn--primary shrink-0"
              :disabled="!!liveBusy"
              @click="saveEditLive(l.url)"
            >
              {{ liveBusy === l.url ? '保存中…' : '保存' }}
            </button>
            <button
              class="set-btn set-btn--ghost shrink-0"
              @click="cancelEditLive"
            >
              取消
            </button>
          </div>
          <!-- 展示态 -->
          <div
            v-else
            class="flex flex-wrap items-center gap-2 rounded-md bg-field px-2.5 py-1.5"
          >
            <span class="min-w-0 flex-1 truncate text-xs text-ink">{{ l.name }}</span>
            <span
              v-if="liveBuiltin.includes(l.url)"
              class="set-tag shrink-0"
            >
              内置
            </span>
            <span class="max-w-[36%] truncate font-mono text-[11px] text-ink-3">{{ l.url }}</span>
            <!-- 测试：真拉一遍，报台数 + 更新于几天前（不在打开页面时自动拉，208KB 要 6 秒） -->
            <button
              class="set-btn set-btn--ghost shrink-0"
              :disabled="!!liveBusy || !!liveTestBusy"
              @click="testLive(l.url)"
            >
              {{ liveTestBusy === l.url ? '测试中…' : '测试' }}
            </button>
            <button
              class="set-btn set-btn--ghost shrink-0"
              :disabled="!!liveBusy"
              @click="startEditLive(l)"
            >
              编辑
            </button>
            <button
              class="set-btn set-btn--ghost set-btn--danger shrink-0"
              :disabled="!!liveBusy"
              @click="doRemoveLive(l.url)" data-testid="settings-live-remove"
            >
              {{ liveBusy === l.url ? '删除中…' : '删除' }}
            </button>
          </div>
          <!-- 测试结果：可用时带「更新于 X 天前」，超 7 天提示已停更 -->
          <p
            v-if="liveTestMsg[l.url]"
            class="px-1 text-[11px]"
            :class="/^可用/.test(liveTestMsg[l.url]) && !/已停更/.test(liveTestMsg[l.url]) ? 'text-ok' : 'text-warn'"
          >
            {{ liveTestMsg[l.url] }}
          </p>
        </template>
        <p v-if="!liveSources.length && liveErr" class="text-[11px] text-warn">
          直播源读取失败（{{ liveErr }}）——后端可能还没起来。
          <button class="ml-1 underline" @click="refreshLives" data-testid="settings-live-refresh">重试</button>
        </p>
        <p v-else-if="!liveSources.length" class="text-[11px] text-ink-3">还没有配置直播源。</p>
        <!-- 删错内置源时的撤回入口：不用再去手输那些 CDN 地址 -->
        <button
          v-if="canResetBuiltin && liveSources.length"
          class="set-btn mt-1"
          :disabled="!!liveBusy"
          @click="doResetBuiltin" data-testid="settings-live-reset-builtin"
        >
          {{ liveBusy === '__reset__' ? '恢复中…' : '恢复内置源' }}
        </button>
      </div>
      <div class="mt-2 flex flex-wrap items-center gap-2.5">
        <input
          v-model="liveName" data-testid="settings-live-name"
          placeholder="名字（可留空）"
          class="w-36 shrink-0 rounded-md border border-line bg-field px-2.5 py-1.5 text-xs outline-none transition focus:border-accent"
        />
        <input
          v-model="liveUrlInput" data-testid="settings-live-url-input"
          placeholder="https://example.com/live.m3u"
          class="min-w-[16rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
          title="支持 m3u 与「频道名,地址」形状的 txt；分组用 #genre# 或 group-title"
          @keyup.enter="doAddLive"
        />
        <button
          class="set-btn set-btn--primary"
          :disabled="liveBusy === 'add'"
          @click="doAddLive" data-testid="settings-live-add"
        >
          {{ liveBusy === 'add' ? '校验中…' : '添加' }}
        </button>
      </div>
      <!-- iptv-org 国家快捷添加：国家码不好记（英国是 uk 不是 gb），点一下就加 -->
      <!--
        原来这两块标 live-country 是为了让上下键跨过"不同滚动区"的隔离进网格；
        但嵌套列会让焦点一旦进入就出不去（列内没有候选后只剩"列外"兜底，
        而兜底只认识顶栏/搜索框，回不到下面的「播放」分区）。
        外层整栏一列后，列内几何天然跨滚动区，网格逐行可达、出网格也能继续往下。
      -->
      <div class="mt-2 flex flex-wrap items-center gap-1.5">
        <span class="text-[11px] text-ink-3">快捷添加 iptv-org：</span>
        <button
          v-for="c in LIVE_COUNTRY_PRESETS"
          :key="c.code"
          class="set-chip"
          :disabled="!!liveBusy || hasCountryPreset(c.code)"
          :title="`${countryPresetUrl(c.code)}（实测 ${c.ch} 个台）`"
          @click="addCountryLive(c)"
        >
          {{ liveBusy === countryPresetUrl(c.code) ? '校验中…' : c.label }}
        </button>
        <button
          class="set-btn set-btn--ghost"
          @click="toggleAllCountries"
        >
          {{ showAllCountries ? '收起' : '更多国家/地区 ▾' }}
        </button>
      </div>
      <!-- 全部 250 个国家/地区：按需拉 countries.json，只在这个折叠区里渲染 -->
      <div v-if="showAllCountries" class="mt-1.5 rounded-md bg-field p-2">
        <p v-if="countriesBusy" class="text-[11px] text-ink-3">正在拉国家列表…</p>
        <p v-else-if="countriesMsg" class="text-[11px] text-warn">
          {{ countriesMsg }}
          <button class="ml-1 underline" @click="loadAllCountries">重试</button>
        </p>
        <div
          v-else
          class="grid max-h-56 grid-cols-2 gap-1 overflow-y-auto p-2 sm:grid-cols-3 lg:grid-cols-5"
        >
          <button
            v-for="c in allCountries"
            :key="c.code"
            class="flex min-w-0 items-center gap-1 truncate rounded px-1.5 py-1 text-left text-[11px] text-ink-2 transition hover:bg-accent/20 hover:text-accent"
            :class="hasCountryPreset(c.code) ? 'opacity-40' : ''"
            :title="hasCountryPreset(c.code) ? '已添加' : countryPresetUrl(c.code)"
            @click="addCountryLive(c)"
          >
            <span class="shrink-0">{{ c.flag }}</span>
            <span class="truncate">{{ c.label }}</span>
          </button>
        </div>
        <p class="mt-1 px-0.5 text-[10px] leading-relaxed text-ink-3">
          港澳台与海外中文台已经在内置的「iptv-org 中文台」里，再加对应国家会多出重复线路。
        </p>
      </div>
      <p v-if="liveMsg" class="mt-1.5 text-[11px] text-ink-3">{{ liveMsg }}</p>


</template>
