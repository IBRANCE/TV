#!/usr/bin/env node
// code-map.mjs（研究清单 #7）：仓库符号索引生成器，给 AI 提供「谁在用这个函数 / 这个域在哪个文件」的一次性查表入口。
// 纯 Node 零依赖，单独可跑：node deploy/scripts/code-map.mjs [--out tmp/code-map.json]
// 只做扫描不做断言（对并行会话的文件变动天然免疫），产物进 tmp/（gitignore，不入库）。
//
// 口径：
// - Vue：client/apps/web/src 下全部 .vue → 组件名（文件名）、defineProps/defineEmits 抽取的 props/emits。
//   泛型式（defineProps<{...}>，含 withDefaults 包裹）为主，运行时对象/数组式作兜底。
// - TS：compat/ api/ stores/ composables/ utils/ 的导出符号（function/const/let/var/class/type/interface/enum
//   + export {} 列表 + export default）。
// - 引用边：vue / ts 条目都带 refs（解析到 src 内真实文件的 import / export from /
//   动态 import / import.meta.glob），方便「谁在用这个符号/模块」一次查到。
// - Java：ApiServer.java → section 注释标记（// ---- 名字）、方法签名（全可见性，vis 字段区分）、SITES.put/EXT.put 键名、
//   显式路由 equals 字面量；routes/ core/ sources/ platform/ → 类名 + 方法（全可见性，vis 区分）。
//   匹配前先剥注释（javadoc 里的示例签名是文档不是代码）；但 SITES/EXT/路由的字符串字面量要保留，
//   所以这里用「剥注释留字符串」的变体，与 check-deps.mjs 的 stripJava（剥字符串留代码）方向相反。
//   两处都会把删掉的部分换成空格并保留换行 → 行号始终不变。

import { readdirSync, readFileSync, statSync, existsSync, mkdirSync, writeFileSync } from 'node:fs'
import { dirname, join, relative, resolve, basename } from 'node:path'
import { fileURLToPath } from 'node:url'
import process from 'node:process'

const HERE = dirname(fileURLToPath(import.meta.url))
const ROOT = resolve(HERE, '..', '..')
const WEB_SRC = join(ROOT, 'client/apps/web/src')
const SERVER_SHARED = join(ROOT, 'server/host/src/shared')
const TS_DIRS = ['compat', 'api', 'stores', 'composables', 'utils']

// ---------------------------------------------------------------- 参数

const argOut = (() => {
  const argv = process.argv.slice(2)
  const i = argv.indexOf('--out')
  if (i >= 0) return argv[i + 1]
  const eq = argv.find(a => a.startsWith('--out='))
  return eq ? eq.slice('--out='.length) : null
})()
const OUT_PATH = resolve(ROOT, argOut || 'tmp/code-map.json')

// ---------------------------------------------------------------- 通用工具

function walk(dir, ext) {
  if (!existsSync(dir)) return []
  const out = []
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, e.name)
    if (e.isDirectory()) out.push(...walk(p, ext))
    else if (p.endsWith(ext)) out.push(p)
  }
  return out
}

function rel(p) {
  const r = relative(ROOT, p)
  return r.startsWith(".") ? p : r
}

function lineAt(text, index) {
  return text.slice(0, index).split('\n').length
}

// 剥掉 Java/JS 注释但保留字符串字面量（check-deps.mjs 的 stripJava 是剥字符串留代码，方向相反）。
// 字符串内的 // 和 /* 不当注释；删掉的注释字符换空格、保留换行 → 行号不变。
function stripCommentsKeepStrings(text) {
  const chars = text.split('')
  const n = chars.length
  let mode = 'code' // code | line | block | str | chr | tpl
  let i = 0
  while (i < n) {
    const c = chars[i]
    const c2 = i + 1 < n ? chars[i + 1] : ''
    if (mode === 'code') {
      if (c === '/' && c2 === '/') { chars[i] = ' '; chars[i + 1] = ' '; mode = 'line'; i += 2; continue }
      if (c === '/' && c2 === '*') { chars[i] = ' '; chars[i + 1] = ' '; mode = 'block'; i += 2; continue }
      if (c === '"') { mode = 'str'; i++; continue }
      if (c === '\'') { mode = 'chr'; i++; continue }
      if (c === '`') { mode = 'tpl'; i++; continue }
      i++; continue
    }
    if (mode === 'line') {
      if (c === '\n') { mode = 'code'; i++; continue }
      chars[i] = ' '; i++; continue
    }
    if (mode === 'block') {
      if (c === '*' && c2 === '/') { chars[i] = ' '; chars[i + 1] = ' '; mode = 'code'; i += 2; continue }
      if (c !== '\n') chars[i] = ' '
      i++; continue
    }
    // 字符串/字符/模板：原样保留，转义成对跳过
    const q = mode === 'str' ? '"' : mode === 'chr' ? '\'' : '`'
    if (c === '\\') { i += 2; continue }
    if (c === q) { mode = 'code'; i++; continue }
    i++; continue
  }
  return chars.join('')
}

// 从 start（open 括号处）开始按括号配平截取 body（感知字符串），找不到配平返回 null
function balancedBody(text, start, open, close) {
  let depth = 0
  let i = start
  let mode = 'code'
  const n = text.length
  while (i < n) {
    const c = text[i]
    if (mode === 'code') {
      if (c === open) { depth++ }
      else if (c === close) {
        depth--
        if (depth === 0) return text.slice(start + 1, i)
      }
      else if (c === '"' || c === "'" || c === '`') mode = c
      i++; continue
    }
    if (c === '\\') { i += 2; continue }
    if (c === mode) { mode = 'code' }
    i++
  }
  return null
}

// defineProps / defineEmits 的泛型 body（defineXxx<{...}>）或运行时实参 body（defineXxx({...} / [...])）
function macroBodies(text, macro) {
  const out = []
  let from = 0
  for (;;) {
    const idx = text.indexOf(macro, from)
    if (idx < 0) break
    from = idx + macro.length
    let j = idx + macro.length
    while (j < text.length && /\s/.test(text[j])) j++
    let generic = null
    let args = null
    if (text[j] === '<') {
      generic = balancedBody(text, j, '<', '>')
      let k = j + (generic !== null ? generic.length + 2 : 1)
      while (k < text.length && /\s/.test(text[k])) k++
      if (text[k] === '(') args = balancedBody(text, k, '(', ')')
    } else if (text[j] === '(') {
      args = balancedBody(text, j, '(', ')')
    }
    if (generic === null && args === null) continue
    out.push({ line: lineAt(text, idx), generic, args })
  }
  return out
}

// 类型字面量 body 里取第一层（depth===1）的属性名；嵌套对象类型不误收
function topLevelKeys(body) {
  const keys = []
  let depth = 0
  let i = 0
  const n = body.length
  while (i < n) {
    const c = body[i]
    if (c === '"' || c === "'" || c === '`') {
      const q = c
      i++
      while (i < n) {
        if (body[i] === '\\') { i += 2; continue }
        if (body[i] === q) { i++; break }
        i++
      }
      continue
    }
    if (c === '{' || c === '(' || c === '[') { depth++; i++; continue }
    if (c === '}' || c === ')' || c === ']') { depth--; i++; continue }
    if (depth === 1) {
      const m = /^([A-Za-z_$][\w$]*)\s*\??\s*:/.exec(body.slice(i))
      if (m) {
        const prev = i > 0 ? body[i - 1] : ''
        if (!/[\w$]/.test(prev)) {
          keys.push(m[1])
          i += m[0].length
          continue
        }
      }
    }
    i++
  }
  return keys
}

function uniq(arr) {
  return [...new Set(arr)]
}

// 只取 Vue 的 script 块：模板里的同名字符串不是模块引用
function vueScriptSource(text) {
  return [...text.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/g)].map((m) => m[1]).join('\n')
}

// 把模块说明符解析到 src 内真实文件/目录；npm 包、虚拟模块跳过
function resolveWebSpec(fromFile, spec) {
  let base
  if (spec.startsWith('@/')) base = join(WEB_SRC, spec.slice(2))
  else if (spec.startsWith('./') || spec.startsWith('../')) base = resolve(dirname(fromFile), spec)
  else return null
  const magic = spec.search(/[*?[{]/)
  if (magic >= 0) {
    let prefix = spec.slice(0, magic)
    if (prefix.endsWith('/')) prefix = prefix.slice(0, -1)
    else prefix = prefix.slice(0, Math.max(0, prefix.lastIndexOf('/')))
    if (!prefix) return null
    let dir
    if (prefix === '@') dir = WEB_SRC
    else if (prefix.startsWith('@/')) dir = join(WEB_SRC, prefix.slice(2))
    else if (prefix.startsWith('./') || prefix.startsWith('../')) dir = resolve(dirname(fromFile), prefix)
    else return null
    return existsSync(dir) && statSync(dir).isDirectory() ? dir : null
  }
  const cands = [
    base,
    base + '.ts', base + '.js', base + '.vue', base + '.mjs',
    join(base, 'index.ts'), join(base, 'index.js'), join(base, 'index.vue'), join(base, 'index.mjs'),
  ]
  for (const c of cands) if (existsSync(c) && statSync(c).isFile()) return c
  return null
}

// 模块说明符：静态 import/export-from、副作用 import、动态 import、import.meta.glob
function moduleSpecs(source) {
  const out = new Set()
  const stripped = stripCommentsKeepStrings(source)
  const add = (m) => { if (m && m[1]) out.add(m[1]) }
  for (const m of stripped.matchAll(/\b(?:import|export)\b[\s\S]*?\bfrom\s*['\"]([^'\"]+)['\"]/g)) add(m)
  for (const m of stripped.matchAll(/\bimport\s*['\"]([^'\"]+)['\"]/g)) add(m)
  for (const m of stripped.matchAll(/\bimport\s*\(\s*['\"]([^'\"]+)['\"]\s*\)/g)) add(m)
  for (const m of stripped.matchAll(/\bimport\.meta\.glob(?:Eager)?\s*\(\s*['\"]([^'\"]+)['\"]/g)) add(m)
  return [...out]
}

function refsOf(file, source) {
  const refs = new Set()
  for (const spec of moduleSpecs(source)) {
    const target = resolveWebSpec(file, spec)
    if (!target) continue
    const r = relative(WEB_SRC, target)
    if (!r || r.startsWith('..')) continue
    refs.add(rel(target))
  }
  return [...refs].sort((a, b) => a.localeCompare(b))
}

// ---------------------------------------------------------------- Vue 扫描

function scanVue() {
  const files = walk(WEB_SRC, '.vue')
  const out = []
  let propCount = 0
  let emitCount = 0
  let refCount = 0
  for (const file of files) {
    const text = readFileSync(file, 'utf8')
    const script = vueScriptSource(text)
    const stripped = stripCommentsKeepStrings(script)

    const props = []
    let propsLine = null
    for (const b of macroBodies(stripped, 'defineProps')) {
      propsLine = propsLine === null ? b.line : propsLine
      if (b.generic) props.push(...topLevelKeys(b.generic))
      if (b.args) {
        const t = b.args.trim()
        if (t.startsWith('{')) props.push(...topLevelKeys(t))
        else if (t.startsWith('[')) props.push(...[...t.matchAll(/['\"]([\w$]+)['\"]/g)].map(m => m[1]))
      }
    }

    const emits = []
    let emitsLine = null
    for (const b of macroBodies(stripped, 'defineEmits')) {
      emitsLine = emitsLine === null ? b.line : emitsLine
      const bodies = [b.generic, b.args].filter(Boolean)
      for (const body of bodies) {
        for (const m of body.matchAll(/\(\s*(?:e|event)\s*:\s*['\"]([^'\"]+)['\"]/g)) emits.push(m[1])
        for (const m of body.matchAll(/([A-Za-z_$][\w$.:-]*)\s*:\s*\[/g)) {
          const at = body.indexOf(m[1])
          if (at > 0 && !/[\w$]/.test(body[at - 1])) emits.push(m[1])
        }
        for (const m of body.matchAll(/['\"]([\w:-]+)['\"]/g)) emits.push(m[1])
      }
    }

    const name = basename(file, '.vue')
    const dir = dirname(relative(WEB_SRC, file)).split('/')[0]
    const propsU = uniq(props)
    const emitsU = uniq(emits)
    const refs = refsOf(file, script)
    out.push({
      file: rel(file),
      name,
      dir,
      props: propsU,
      emits: emitsU,
      propsLine,
      emitsLine,
      refs,
    })
    propCount += propsU.length
    emitCount += emitsU.length
    refCount += refs.length
  }
  out.sort((a, b) => a.file.localeCompare(b.file))
  return { entries: out, counts: { components: out.length, props: propCount, emits: emitCount, refs: refCount } }
}

// ---------------------------------------------------------------- TS 扫描

const TS_DECL_RE = /^export\s+(?:default\s+)?(?:declare\s+)?(?:async\s+)?(function\*?|const|let|var|class|type|interface|enum)\s+([A-Za-z_$][\w$]*)/
const TS_LIST_RE = /^export\s*\{([^}]*)\}/

function scanTs() {
  const entries = []
  let exportCount = 0
  let refCount = 0
  for (const dir of TS_DIRS) {
    for (const file of walk(join(WEB_SRC, dir), '.ts')) {
      if (file.endsWith('.d.ts')) continue
      const source = readFileSync(file, 'utf8')
      const lines = source.split('\n')
      const exports = []
      for (let i = 0; i < lines.length; i++) {
        const line = lines[i]
        const dm = TS_DECL_RE.exec(line)
        if (dm) {
          exports.push({ name: dm[2], kind: dm[1].replace('*', ''), line: i + 1 })
          continue
        }
        const lm = TS_LIST_RE.exec(line)
        if (lm) {
          for (const item of lm[1].split(',')) {
            const nm = item.trim().match(/^(?:type\s+)?([A-Za-z_$][\w$]*)(?:\s+as\s+[A-Za-z_$][\w$]*)?$/)
            if (nm) exports.push({ name: nm[1], kind: 'list', line: i + 1 })
          }
          continue
        }
        if (/^export\s+default\b/.test(line)) exports.push({ name: 'default', kind: 'default', line: i + 1 })
      }
      exportCount += exports.length
      const refs = refsOf(file, source)
      refCount += refs.length
      entries.push({ file: rel(file), dir, exports, refs })
    }
  }
  entries.sort((a, b) => a.file.localeCompare(b.file))
  return { entries, counts: { files: entries.length, exports: exportCount, refs: refCount } }
}

// ---------------------------------------------------------------- Java 扫描

// section 注释标记：// ---- 名字（至少 6 个连字符，后面有非连字符内容）
function javaSections(rawLines) {
  const out = []
  for (let i = 0; i < rawLines.length; i++) {
    const m = /^\s*\/\/\s*-{6,}\s*([^\s-][^-]*?)\s*$/.exec(rawLines[i])
    if (m) out.push({ name: m[1], line: i + 1 })
  }
  return out
}

// 方法签名（在剥注释文本上匹配）。可见性全收（public/protected/private/包内）——「这个函数还有谁在用」
// 问的大多是 private 工具方法，只收 public 会漏（实测 fetchDanmakuAuto 就是 private static）；
// vis 字段区分，计数口径另出 publicMethods。匿名内部类回调方法（@Override）一并收，行号可定位。
// STMT_KEYWORDS 挡掉语句级误匹配：剥注释后 `return foo(...)` 调用行会被误读成「返回类型 return + 方法名 foo」。
// 间隔一律用 [ \t] 不用 \s：\s 会吞掉前导空行的换行，让匹配起点漂到更早的空行上，行号就错了（实测 fetchDanmakuAuto 漂了 2–10 行）。
const JAVA_METHOD_RE = /(?:^|\n)([ \t]*)(public|protected|private)?[ \t]*((?:static[ \t]+|final[ \t]+|synchronized[ \t]+|abstract[ \t]+|native[ \t]+|strictfp[ \t]+|default[ \t]+)*)(?:<[^>()\n]*>[ \t]*)?([A-Za-z_$][\w$.]*(?:<[^()\n]*?>)?(?:[ \t]*\[[ \t]*\])*)[ \t]+([A-Za-z_$][\w$]*)[ \t]*\(/g
const JAVA_CTOR_RE = /(?:^|\n)[ \t]*(public|protected|private)?[ \t]*([A-Z][\w$]*)[ \t]*\(/g
const STMT_KEYWORDS = new Set(['return', 'if', 'else', 'for', 'while', 'do', 'switch', 'case', 'catch', 'try', 'finally', 'throw', 'new', 'assert', 'break', 'continue', 'this', 'super'])

function javaMethods(stripped) {
  const out = []
  const seen = new Set()
  let m
  JAVA_METHOD_RE.lastIndex = 0
  while ((m = JAVA_METHOD_RE.exec(stripped))) {
    if (STMT_KEYWORDS.has(m[4])) continue
    const vis = m[2] || '(package)'
    const mods = (m[3] || '').trim()
    const sig = (vis + (mods ? ' ' + mods : '') + ' ' + m[4] + ' ' + m[5] + '(...)').replace(/\s+/g, ' ')
    // 匹配以行首前的 \n 开头，lineAt 不含该换行 → 行号要 +1；用 m.index+1 直接指向声明行行首
    const line = lineAt(stripped, m.index + 1)
    const key = m[5] + '@' + line
    if (seen.has(key)) continue
    seen.add(key)
    out.push({ name: m[5], kind: 'method', vis, mods: mods ? mods.split(/\s+/) : [], returns: m[4], sig, line })
  }
  JAVA_CTOR_RE.lastIndex = 0
  while ((m = JAVA_CTOR_RE.exec(stripped))) {
    const vis = m[1] || '(package)'
    out.push({ name: m[2], kind: 'constructor', vis, mods: [], returns: m[2], sig: vis + ' ' + m[2] + '(...)', line: lineAt(stripped, m.index + 1) })
  }
  return out.sort((a, b) => a.line - b.line)
}

function javaStringCalls(stripped, callee) {
  const out = []
  const re = new RegExp(callee + '\\.put\\(\\s*"([^"]*)"\\s*,\\s*"([^"]*)"', 'g')
  let m
  while ((m = re.exec(stripped))) out.push({ key: m[1], name: m[2], line: lineAt(stripped, m.index) })
  return out
}

// 显式路由：xxx.equals("/...") 或 "/...".equals(xxx)，按 path 去重取首现行
function javaRoutes(stripped) {
  const seen = new Map()
  const add = (path, idx) => {
    if (!seen.has(path)) seen.set(path, lineAt(stripped, idx))
  }
  let m
  const re1 = /[\w$]+\.equals\(\s*"(\/[^"]*)"\s*\)/g
  while ((m = re1.exec(stripped))) add(m[1], m.index)
  const re2 = /"(\/[^"]*)"\s*\.equals\(/g
  while ((m = re2.exec(stripped))) add(m[1], m.index)
  const out = []
  for (const [path, line] of [...seen.entries()].sort((a, b) => a[1] - b[1])) out.push({ path, line })
  return out
}

function scanJava() {
  const apiServerPath = join(SERVER_SHARED, 'ApiServer.java')
  const apiServer = { file: rel(apiServerPath), sections: [], methods: [], sites: [], exts: [], routes: [] }
  if (existsSync(apiServerPath)) {
    const raw = readFileSync(apiServerPath, 'utf8')
    const stripped = stripCommentsKeepStrings(raw)
    apiServer.sections = javaSections(raw.split('\n'))
    apiServer.methods = javaMethods(stripped)
    apiServer.sites = javaStringCalls(stripped, 'SITES')
    apiServer.exts = javaStringCalls(stripped, 'EXT')
    apiServer.routes = javaRoutes(stripped)
  }

  const classes = []
  let classMethodCount = 0
  for (const sub of ['routes', 'core', 'sources', 'platform']) {
    const dir = join(SERVER_SHARED, sub)
    for (const file of walk(dir, '.java')) {
      const raw = readFileSync(file, 'utf8')
      const stripped = stripCommentsKeepStrings(raw)
      const cm = /(?:^|\n)\s*(?:public\s+|final\s+|abstract\s+)*(class|interface|enum|record)\s+([A-Za-z_$][\w$]*)/.exec(stripped)
      const methods = javaMethods(stripped).filter(x => x.kind === 'method')
      const sections = javaSections(raw.split('\n'))
      const routes = javaRoutes(stripped)
      classMethodCount += methods.length
      classes.push({
        file: rel(file),
        dir: sub,
        class: cm ? cm[2] : basename(file, '.java'),
        classKind: cm ? cm[1] : null,
        sections,
        methods,
        routes,
      })
    }
  }
  classes.sort((a, b) => a.file.localeCompare(b.file))
  const counts = {
    files: (apiServer.file ? 1 : 0) + classes.length,
    apiServerSections: apiServer.sections.length,
    apiServerMethods: apiServer.methods.length,
    apiServerPublicMethods: apiServer.methods.filter(x => x.vis === 'public').length,
    sites: apiServer.sites.length,
    exts: apiServer.exts.length,
    routes: apiServer.routes.length,
    classFiles: classes.length,
    classMethods: classMethodCount,
    classPublicMethods: classes.reduce((n, c) => n + c.methods.filter(x => x.vis === 'public').length, 0),
  }
  return { apiServer, classes, counts }
}

// ---------------------------------------------------------------- 主流程

const vue = scanVue()
const ts = scanTs()
const java = scanJava()

const map = {
  generatedAt: new Date().toISOString(),
  counts: {
    vue: vue.counts,
    ts: ts.counts,
    java: java.counts,
  },
  vue: vue.entries,
  ts: ts.entries,
  java: { apiServer: java.apiServer, classes: java.classes },
}

mkdirSync(dirname(OUT_PATH), { recursive: true })
writeFileSync(OUT_PATH, JSON.stringify(map, null, 2) + '\n')

console.log('code-map 已生成 → ' + rel(OUT_PATH))
console.log('  vue  组件 ' + vue.counts.components + '（props ' + vue.counts.props + ' / emits ' + vue.counts.emits + ' / 引用边 ' + vue.counts.refs + '）')
console.log('  ts   文件 ' + ts.counts.files + '（导出符号 ' + ts.counts.exports + ' / 引用边 ' + ts.counts.refs + '）')
console.log('  java ApiServer：section ' + java.counts.apiServerSections + ' / 方法 ' + java.counts.apiServerMethods + '（public ' + java.counts.apiServerPublicMethods + '）/ SITES ' + java.counts.sites + ' / EXT ' + java.counts.exts + ' / 路由 ' + java.counts.routes)
console.log('  java 类文件 ' + java.counts.classFiles + '（方法 ' + java.counts.classMethods + '，public ' + java.counts.classPublicMethods + '）')
