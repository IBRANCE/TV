#!/usr/bin/env node
// 依赖方向门禁（研究清单 #1）：分层规则的可机检部分。
// 纯 Node 零依赖，单独可跑：node deploy/scripts/check-deps.mjs [--strict]；
// 退出码 0=干净 1=有违规 2=脚本环境错误。
// 规则成文在 site/docs/dev/architecture.md「分层与依赖规则」，两边以同一张表为准。
//
// 口径：
// - 前端解析 client/apps/web/src/**/*.{ts,vue} 的模块引用（vue 只取 script 块，
//   兼容 @/ 别名、相对路径与多行语句）。认这几种形态：
//     import … from 'x' / export { … } from 'x' / export * from 'x'
//     import('x')（await import、defineAsyncComponent(() => import(…))、路由懒加载同形）
//     import.meta.glob('x/**')（取通配符之前的静态目录归层）
//   import type / export type 是纯类型引入，运行期擦除，不计入违规——门禁拦的是
//   运行时循环依赖，不是编辑器引用。import.meta.env / import.meta.url 不是依赖。
// - 匹配前先做词法遮罩（maskJs）：注释、字符串与模板字面量的内容换成空格
//   （换行保留、长度不变），模块说明符本身另从原文取回。踩过：模板字符串里行首的
//   import x from 'y' 会被旧版行首正则当成真 import（误报）。正则字面量内容也遮掉，
//   避免其中的引号把后面的真代码一起吞掉。
// - 后端 grep 级：先剥掉注释与字符串字面量再匹配（javadoc 里的「ApiServer」
//   是文档不是依赖，实测 routes/ 里全是这类注释，裸 grep 会大面积误报）。
//   扫描范围 server/host/src/shared/{routes,core,sources,platform} 下的 *.java，
//   每个目录各跑自己的向上依赖规则（platform 是最底层，不许反向依赖）。
// - 扫描文件数为 0 一律按脚本错误（exit 2）处理，不当「无违规」：
//   踩过——walk() 早期只收 .ts/.vue，后端调用点于是永远拿到 0 个 .java，
//   两条后端规则从未执行，verify.sh 却照报「依赖方向门禁 OK」（空转假绿）。
// - 存量违规进 WHITELIST（文件 + 目标文件定位，不锁行号），每条注明归属任务；
//   新增违规直接红。每次跑都做 stale 检测：一条都没命中的白名单条目会提示
//   「已失效，可删除」，默认只警告；加 --strict 才按失败 exit 1。

import { readdirSync, readFileSync, statSync, existsSync } from 'node:fs'
import { dirname, join, relative, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import process from 'node:process'

const HERE = dirname(fileURLToPath(import.meta.url))
const ROOT = resolve(HERE, '..', '..')
const WEB_SRC = join(ROOT, 'client/apps/web/src')
const SERVER_SHARED = join(ROOT, 'server/host/src/shared')

// ---------------------------------------------------------------- 分层规则

// 前端五层（见 architecture.md 9.2）：compat → utils → api → stores → composables/components → views
// 键=源层，值=该层禁止 import 的目标层（下层不得反向依赖上层；views 同层也禁）
const FORBIDDEN = {
  api: ['stores', 'views', 'components', 'composables'],
  utils: ['api', 'stores', 'views', 'components', 'composables'],
  compat: ['api', 'stores', 'composables', 'components', 'views', 'utils'],
  composables: ['components', 'views'],
  stores: ['composables', 'components', 'views'],
  components: ['views'],
  views: ['views'],
}

// --strict：白名单 stale 也按失败处理（默认只警告，避免日常 verify 被未清理条目打扰）
const STRICT = process.argv.includes('--strict')

// 存量违规白名单：file + target 双键定位（不锁行号，行号会漂）。
// 每条都必须在本轮结果里命中；没命中的会提示「已失效，可删除」（--strict 时 exit 1）。
const WHITELIST = [
  {
    file: 'client/apps/web/src/views/MeView.vue',
    target: 'client/apps/web/src/views/HistoryView.vue',
    note: '内嵌子视图（embedded 复用），待架构裁定：可改 props 或下沉 components',
  },
  {
    file: 'client/apps/web/src/views/MeView.vue',
    target: 'client/apps/web/src/views/FavoritesView.vue',
    note: '内嵌子视图（embedded 复用），待架构裁定：可改 props 或下沉 components',
  },
]

// ---------------------------------------------------------------- 前端 import 扫描

// 递归列文件。match 默认前端 ts/vue；后端必须显式传 BACKEND_EXT——
// 参数默认值就是那条空转假绿的修复点，别再把它写死成 ts/vue。
const FRONTEND_EXT = /\.(ts|vue)$/
const BACKEND_EXT = /\.java$/

function walk(dir, match = FRONTEND_EXT) {
  const out = []
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, e.name)
    if (e.isDirectory()) out.push(...walk(p, match))
    else if (match.test(e.name) && !e.name.endsWith('.d.ts')) out.push(p)
  }
  return out
}

// 层 = src 下第一级目录名；直接放在 src 顶层的文件（main.ts / App.vue 等）是组装根，不判层
function layerOf(file) {
  const rel = relative(WEB_SRC, file)
  if (!rel || rel.startsWith('..') || !rel.includes('/')) return null
  return rel.split('/')[0]
}

// 解析 import 说明符到真实文件；解析不了（npm 包 / 虚拟模块 / css）返回 null
function resolveSpec(fromFile, spec) {
  let base
  if (spec.startsWith('@/')) base = join(WEB_SRC, spec.slice(2))
  else if (spec.startsWith('./') || spec.startsWith('../')) base = resolve(dirname(fromFile), spec)
  else return null
  const cands = [
    base,
    base + '.ts', base + '.js', base + '.vue', base + '.mjs',
    join(base, 'index.ts'), join(base, 'index.js'), join(base, 'index.vue'), join(base, 'index.mjs'),
  ]
  for (const c of cands) if (existsSync(c) && statSync(c).isFile()) return c
  return null
}

// glob 的目标是目录（如 @/views/**/*.vue 的基址），目录没有末级文件名，单独判层
function layerOfDir(dir) {
  const rel = relative(WEB_SRC, dir)
  if (!rel || rel.startsWith('..')) return null
  return rel.split('/')[0]
}

// import.meta.glob 的模式不是文件：取第一个通配符之前的静态目录当目标层。
// 基址落在 src 根（@/**）时归不到单一层，按「解析不了」跳过（宁漏不误报）。
function resolveGlobSpec(fromFile, pattern) {
  const magic = pattern.search(/[*?[{]/)
  if (magic < 0) return resolveSpec(fromFile, pattern)
  let prefix = pattern.slice(0, magic)
  if (prefix.endsWith('/')) prefix = prefix.slice(0, -1)
  else {
    const cut = prefix.lastIndexOf('/')
    if (cut <= 0) return null
    prefix = prefix.slice(0, cut)
  }
  if (!prefix) return null
  let base
  if (prefix === '@') base = WEB_SRC
  else if (prefix.startsWith('@/')) base = join(WEB_SRC, prefix.slice(2))
  else if (prefix.startsWith('./') || prefix.startsWith('../')) base = resolve(dirname(fromFile), prefix)
  else return null
  if (!existsSync(base) || !statSync(base).isDirectory()) return null
  return base
}

// vue 单文件组件只取 script 块，返回 { lineOffset, body }。
// lineOffset = script 开标签之前的行数：body 第 1 行就落在开标签那一行。
// 实测：旧版把开标签行号（1 起）当 baseLine 再加 body 行号，整体 +1
// （MeView.vue 实际 4/5 行被报成 5/6）。
function scriptBlocks(text) {
  const blocks = []
  const re = /<script\b[^>]*>([\s\S]*?)<\/script>/g
  let m
  while ((m = re.exec(text))) {
    blocks.push({ lineOffset: text.slice(0, m.index).split('\n').length - 1, body: m[1] })
  }
  return blocks
}

// 词法遮罩：注释、字符串/模板字面量的内容换成空格（换行保留、长度不变），
// 代码骨架原样留下；单/双引号字符串另存 token，供从原文取回模块说明符。
// 正则字面量也按启发式遮掉内容：否则 /['"]/ 这种会把后面的真代码整段吞进字符串。
function maskJs(text) {
  const chars = text.split('')
  const strings = []
  const n = chars.length
  // 上下文栈：code（记花括号深度；模板插值里的代码也是 code）+ template（模板文本）
  const stack = [{ kind: 'code', depth: 0 }]

  const blank = (from, to) => {
    for (let k = from; k < to && k < n; k++) if (chars[k] !== '\n') chars[k] = ' '
  }

  let i = 0
  while (i < n) {
    const ctx = stack[stack.length - 1]
    const c = chars[i]
    const c2 = i + 1 < n ? chars[i + 1] : ''

    if (ctx.kind === 'template') {
      if (c === '\\') { blank(i, i + 2); i += 2; continue }
      if (c === '`') { stack.pop(); i++; continue }
      if (c === '$' && c2 === '{') {
        // 模板插值里是代码：保留 $ 与 { 两个字符，内部照常扫描，} 负责出栈
        stack.push({ kind: 'code', depth: 0, templateExpr: true })
        i += 2
        continue
      }
      if (c !== '\n') chars[i] = ' '
      i++
      continue
    }

    // code
    if (c === '/' && c2 === '/') {
      let j = i
      while (j < n && chars[j] !== '\n') { chars[j] = ' '; j++ }
      i = j
      continue
    }
    if (c === '/' && c2 === '*') {
      chars[i] = ' '
      chars[i + 1] = ' '
      let j = i + 2
      while (j < n && !(chars[j] === '*' && chars[j + 1] === '/')) {
        if (chars[j] !== '\n') chars[j] = ' '
        j++
      }
      if (j < n) { chars[j] = ' '; chars[j + 1] = ' '; j += 2 }
      i = j
      continue
    }
    if (c === "'" || c === '"') {
      const start = i
      let j = i + 1
      while (j < n) {
        if (chars[j] === '\\') { j += 2; continue }
        if (chars[j] === '\n') break // 不合法字符串：别越过行尾吞代码
        if (chars[j] === c) break
        j++
      }
      if (j < n && chars[j] === c) {
        strings.push({ start, end: j + 1, value: text.slice(start + 1, j) })
        blank(start + 1, j)
        i = j + 1
      } else {
        blank(i + 1, j)
        i = j
      }
      continue
    }
    if (c === '`') { stack.push({ kind: 'template' }); i++; continue }
    if (c === '/') {
      if (regexAllowed(chars, i)) {
        let j = i + 1
        let inClass = false
        while (j < n) {
          const d = chars[j]
          if (d === '\\') { j += 2; continue }
          if (d === '\n') break
          if (d === '[') inClass = true
          else if (d === ']') inClass = false
          else if (d === '/' && !inClass) break
          j++
        }
        if (j < n && chars[j] === '/') {
          blank(i + 1, j)
          j++
          while (j < n && /[a-z]/.test(chars[j])) j++
          i = j
          continue
        }
      }
      i++
      continue
    }
    if (c === '{') { ctx.depth++; i++; continue }
    if (c === '}') {
      if (ctx.depth > 0) { ctx.depth--; i++; continue }
      if (ctx.templateExpr) { stack.pop(); i++; continue }
      i++
      continue
    }
    i++
  }
  return { masked: chars.join(''), strings }
}

const REGEX_PREV_CHAR = new Set(['(', ',', '=', ':', '[', '!', '&', '|', '?', '{', ';', '+', '-', '*', '%', '<', '>', '~', '^'])
const REGEX_PREV_WORD = new Set(['return', 'typeof', 'case', 'in', 'of', 'new', 'delete', 'void', 'instanceof', 'do', 'else', 'yield', 'await', 'throw'])

// 这个 / 是正则开头还是除号？看前一个有效字符/关键字（启发式；判错最坏是遮掉一段代码）
function regexAllowed(chars, i) {
  let j = i - 1
  while (j >= 0 && /\s/.test(chars[j])) j--
  if (j < 0) return true
  if (REGEX_PREV_CHAR.has(chars[j])) return true
  if (!/[A-Za-z0-9_$]/.test(chars[j])) return false
  let k = j
  while (k >= 0 && /[A-Za-z0-9_$]/.test(chars[k])) k--
  return REGEX_PREV_WORD.has(chars.slice(k + 1, j + 1).join(''))
}

function skipSpace(s, i) {
  while (i < s.length && /\s/.test(s[i])) i++
  return i
}

function prevSignificant(s, i) {
  let j = i - 1
  while (j >= 0 && /\s/.test(s[j])) j--
  return j < 0 ? '' : s[j]
}

function startsWithWord(s, i, word) {
  return s.startsWith(word, i) && !/[A-Za-z0-9_$]/.test(s[i + word.length] || '')
}

function stringsIn(strings, from, to) {
  const out = []
  for (const s of strings) if (s.start >= from && s.end <= to) out.push(s)
  return out
}

// 语句结束：深度 0 的 ; 或换行。允许裸换行续到下一行的 from / , / )（多行 import 常见）
function statementEnd(masked, start) {
  let depth = 0
  for (let i = start; i < masked.length; i++) {
    const c = masked[i]
    if (c === '(' || c === '[' || c === '{') { depth++; continue }
    if (c === ')' || c === ']' || c === '}') { if (depth > 0) depth--; continue }
    if (depth > 0) continue
    if (c === ';') return i
    if (c !== '\n') continue
    const next = skipSpace(masked, i + 1)
    if (next >= masked.length) return i
    if (startsWithWord(masked, next, 'from')) continue
    if (/^[,)\]}]/.test(masked.slice(next, next + 1))) continue
    return i
  }
  return masked.length
}

// 只有 type 项的 { ... } 子句 = 纯类型引入（import type / import { type A, type B }）
function clauseIsTypeOnly(clause) {
  const t = clause.trim()
  if (!t.startsWith('{')) return false
  const close = t.lastIndexOf('}')
  if (close < 0) return false
  const parts = t.slice(1, close).split(',').map(x => x.trim()).filter(Boolean)
  if (!parts.length) return false
  return parts.every(p => /^type\s+[A-Za-z_$]/.test(p))
}

// 类型位置的 import('x')（typeof import / Omit<import(...)>）运行期擦除，与 import type 同口径
function typeOfDynamicImport(masked, at) {
  const before = masked.slice(Math.max(0, at - 240), at)
  const line = before.slice(before.lastIndexOf('\n') + 1)
  if (/\btypeof\s*$/.test(line)) return true
  // type X = import('x')：整行都在类型别名里，不能只看相邻 token
  if (/\btype\s+[A-Za-z_$][\w$]*\s*(?:<[^<>]*>)?\s*=/.test(line)) return true
  const prev = prevSignificant(masked, at)
  // 多行的泛型参数（Record<..., import('x')>）看最近一段文本是否属于类型工具
  if (prev === ',' || prev === '[') {
    return /\b(?:Omit|Pick|Partial|Required|Readonly|Record|Exclude|Extract|NonNullable|ReturnType|InstanceType|Parameters|ConstructorParameters|Awaited|Array|ReadonlyArray|Promise|PromiseLike)\s*</.test(before)
  }
  return prev === '<' || prev === '|' || prev === '&'
}

// import.meta.glob(第一参数, ...) 里的全部字符串（数组形态也算）；第二个 options 不算依赖
function firstCallArgStrings(masked, openParen, strings) {
  const out = []
  let depth = 0
  for (let i = openParen + 1; i < masked.length; i++) {
    const c = masked[i]
    if (c === ')') {
      if (depth === 0) break
      depth--
      continue
    }
    if (c === ',' && depth === 0) break
    if (c === '(' || c === '[' || c === '{') { depth++; continue }
    if (c === ']' || c === '}') { if (depth > 0) depth--; continue }
    const tok = strings.find(s => s.start === i)
    if (tok) { out.push(tok); i = tok.end - 1 }
  }
  return out
}

function parseImportAt(masked, at, strings, out) {
  const kwEnd = at + 'import'.length
  const p = skipSpace(masked, kwEnd)

  // import('x')：动态导入。await import / defineAsyncComponent(() => import(...)) /
  // 路由懒加载语法相同，统一在这里收。
  if (masked[p] === '(') {
    const q = skipSpace(masked, p + 1)
    const tok = strings.find(s => s.start === q)
    if (tok) out.push({ index: at, spec: tok.value, typeOnly: typeOfDynamicImport(masked, at), kind: 'dynamic' })
    return
  }

  // import.meta.glob / import.meta.globEager；import.meta.env / url 不是依赖
  if (masked[p] === '.') {
    let j = skipSpace(masked, p + 1)
    if (!startsWithWord(masked, j, 'meta')) return
    j = skipSpace(masked, j + 'meta'.length)
    if (masked[j] !== '.') return
    j = skipSpace(masked, j + 1)
    const name = startsWithWord(masked, j, 'globEager') ? 'globEager'
      : startsWithWord(masked, j, 'glob') ? 'glob' : ''
    if (!name) return
    j = skipSpace(masked, j + name.length)
    if (masked[j] !== '(') return
    for (const tok of firstCallArgStrings(masked, j, strings)) {
      out.push({ index: at, spec: tok.value, typeOnly: false, kind: 'glob' })
    }
    return
  }

  // 静态 import ... from 'x' / 副作用 import 'x'
  const end = statementEnd(masked, kwEnd)
  const first = skipSpace(masked, kwEnd)
  let tok = null
  let fromAt = -1
  for (const s of stringsIn(strings, kwEnd, end)) {
    const before = masked.slice(kwEnd, s.start)
    const fm = before.match(/\bfrom\s*$/)
    if (fm) { tok = s; fromAt = kwEnd + fm.index; break }
    if (s.start === first) { tok = s; break }
  }
  if (!tok) return
  let typeOnly = /^\s*type\b/.test(masked.slice(kwEnd, end))
  if (!typeOnly && fromAt >= 0) typeOnly = clauseIsTypeOnly(masked.slice(kwEnd, fromAt))
  out.push({ index: at, spec: tok.value, typeOnly, kind: 'static' })
}

function parseExportAt(masked, at, strings, out) {
  let p = skipSpace(masked, at + 'export'.length)
  let typeOnly = false
  if (startsWithWord(masked, p, 'type')) {
    const q = skipSpace(masked, p + 'type'.length)
    if (masked[q] === '*' || masked[q] === '{') { typeOnly = true; p = q }
  }
  // 只处理 re-export：export * / export { ... } from；export const/function/default 不是依赖
  if (masked[p] !== '*' && masked[p] !== '{') return
  const end = statementEnd(masked, p)
  for (const s of stringsIn(strings, p, end)) {
    const before = masked.slice(p, s.start)
    const fm = before.match(/\bfrom\s*$/)
    if (!fm) continue
    const clause = masked.slice(p, p + fm.index)
    out.push({ index: at, spec: s.value, typeOnly: typeOnly || clauseIsTypeOnly(clause), kind: 'export' })
    return
  }
}

// 在遮罩后的代码上找 import/export 关键字，再各自解析；遮罩保证字符串/注释里的不算
function parseModules(masked, strings) {
  const out = []
  const re = /\b(import|export)\b/g
  let m
  while ((m = re.exec(masked))) {
    const at = m.index
    if (prevSignificant(masked, at) === '.') continue // obj.import / obj?.export 这类属性访问
    if (m[1] === 'import') parseImportAt(masked, at, strings, out)
    else parseExportAt(masked, at, strings, out)
  }
  return out
}

function scanFrontend() {
  const violations = []
  let scanned = 0
  if (!existsSync(WEB_SRC)) return { violations, scanned }
  for (const file of walk(WEB_SRC, FRONTEND_EXT)) {
    scanned++
    const fromLayer = layerOf(file)
    if (!fromLayer || !FORBIDDEN[fromLayer]) continue
    const text = readFileSync(file, 'utf8')
    const chunks = file.endsWith('.vue')
      ? scriptBlocks(text).map(b => ({ lineOffset: b.lineOffset, body: b.body }))
      : [{ lineOffset: 0, body: text }]
    for (const chunk of chunks) {
      const { masked, strings } = maskJs(chunk.body)
      for (const imp of parseModules(masked, strings)) {
        if (imp.typeOnly) continue // 类型引入运行期擦除，不算依赖方向违规
        const target = imp.kind === 'glob' ? resolveGlobSpec(file, imp.spec) : resolveSpec(file, imp.spec)
        if (!target) continue
        const toLayer = imp.kind === 'glob' ? layerOfDir(target) : layerOf(target)
        if (!toLayer) continue
        // 同层也要判：FORBIDDEN.views 显式写着 ['views']，旧版这里
        // toLayer === fromLayer 提前 continue，导致 views→views 规则从未生效
        // （实测 MeView.vue import HistoryView/FavoritesView 两处被静默放过）。
        // 其余层同层 import 不在 FORBIDDEN 里，下面 includes 自然放行。
        if (!FORBIDDEN[fromLayer].includes(toLayer)) continue
        violations.push({
          file,
          line: chunk.lineOffset + lineAt(chunk.body, imp.index),
          target,
          rule: fromLayer + '→' + toLayer,
          kind: imp.kind,
        })
      }
    }
  }
  return { violations, scanned }
}

// ---------------------------------------------------------------- 后端 grep 级检查

// 剥掉 Java 注释与字符串/字符字面量（删掉的字符换成空格，保留换行 → 行号不变），
// 避免 javadoc / 日志文案里的「ApiServer」字样被当成代码引用
function stripJava(text) {
  const chars = text.split('')
  const n = chars.length
  let i = 0
  let mode = 'code' // code | line | block | str | chr
  while (i < n) {
    const c = chars[i]
    const c2 = i + 1 < n ? chars[i + 1] : ''
    if (mode === 'code') {
      if (c === '/' && c2 === '/') { chars[i] = ' '; chars[i + 1] = ' '; mode = 'line'; i += 2; continue }
      if (c === '/' && c2 === '*') { chars[i] = ' '; chars[i + 1] = ' '; mode = 'block'; i += 2; continue }
      if (c === '"') { mode = 'str'; i++; continue }
      if (c === '\'') { mode = 'chr'; i++; continue }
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
    // str / chr：转义成对跳过，字符串内换行（编译不合法）原样保留
    const q = mode === 'str' ? '"' : '\''
    if (c === '\\') {
      chars[i] = ' '
      if (i + 1 < n && chars[i + 1] !== '\n') chars[i + 1] = ' '
      i += 2; continue
    }
    if (c === q) { mode = 'code'; i++; continue }
    if (c !== '\n') chars[i] = ' '
    i++; continue
  }
  return chars.join('')
}

function lineAt(text, index) {
  return text.slice(0, index).split('\n').length
}

// 后端规则：按「下层不得反向依赖上层」逐层扫描。
// sources 可依赖 core，但不得回头碰 routes / 组装根；platform 是最底层，谁都不能反向依赖。
const BACKEND_RULES = [
  { dir: 'routes', patterns: [/\bApiServer\b/], label: 'routes → ApiServer（routes 不得引用宿主主类，走 bind() 回调）' },
  { dir: 'core', patterns: [/\broutes\s*\./], label: 'core → routes.（core 不得反向依赖路由层）' },
  {
    dir: 'sources',
    patterns: [/\broutes\s*\./, /\bApiServer\b/],
    label: 'sources → routes/ApiServer（源实现不得反向依赖路由层或宿主主类）',
  },
  {
    dir: 'platform',
    patterns: [/\broutes\s*\./, /\bcore\s*\./, /\bsources\s*\./, /\bApiServer\b/],
    label: 'platform → routes/core/sources/ApiServer（platform 是最底层）',
  },
]

function scanBackend() {
  const violations = []
  const emptyDirs = []
  let scanned = 0
  for (const rule of BACKEND_RULES) {
    const dir = join(SERVER_SHARED, rule.dir)
    const files = existsSync(dir) ? walk(dir, BACKEND_EXT) : []
    // 单个规则目录 0 文件也是一条规则空转（总数为 0 之外的另一半漏洞：
    // core/ 被搬走或改名时总数仍 >0，这条规则照样跳过）。留给主流程判 exit 2。
    if (!files.length) emptyDirs.push(relative(ROOT, dir))
    scanned += files.length
    for (const file of files) {
      const stripped = stripJava(readFileSync(file, 'utf8'))
      for (const pattern of rule.patterns) {
        const re = new RegExp(pattern.source, 'g')
        let m
        while ((m = re.exec(stripped))) {
          violations.push({ file, line: lineAt(stripped, m.index), target: rule.label, rule: rule.dir })
        }
      }
    }
  }
  return { violations, scanned, emptyDirs }
}

// ---------------------------------------------------------------- 主流程

function rel(p) {
  return relative(ROOT, p) || p
}

const frontend = scanFrontend()
const backend = scanBackend()
const counts = `前端扫描 ${frontend.scanned} 文件 / 后端扫描 ${backend.scanned} 文件`

// 零文件自检：walk() 的扩展名判据或目录路径写错时，规则会在 0 个文件上「通过」。
// 踩过：walk() 只收 .ts/.vue，scanBackend 里再 `if (!file.endsWith('.java')) continue`
// 于是后端永远 0 个文件、两条后端规则从未执行，verify.sh 仍报「依赖方向门禁 OK」。
// 空扫描不是「无违规」，按脚本环境错误退出，防这类假绿再回来。
if (!frontend.scanned || !backend.scanned || backend.emptyDirs.length) {
  console.error(`依赖方向门禁自检失败：${counts}`)
  for (const d of backend.emptyDirs) console.error(`  后端规则目录扫到 0 个 .java：${d}`)
  console.error('  扫描到 0 个文件 ≠ 无违规，这是规则空转（脚本环境错误）。')
  console.error(`  前端应扫到 ${rel(WEB_SRC)} 下的 .ts/.vue（排除 .d.ts）`)
  console.error(`  后端应扫到 ${rel(SERVER_SHARED)}/{routes,core,sources,platform} 下的 .java`)
  console.error('  先确认目录存在，再看 walk() 收到的扩展名判据是否匹配到了文件。')
  process.exit(2)
}

const all = [...frontend.violations, ...backend.violations]
const active = []
const passed = []
const whitelistHits = new Set()
for (const v of all) {
  const hit = WHITELIST.find(w => w.file === rel(v.file) && w.target === rel(v.target))
  if (hit) {
    whitelistHits.add(hit)
    passed.push({ ...v, note: hit.note })
  } else active.push(v)
}

for (const v of passed) {
  console.log('白名单放行  ' + rel(v.file) + ':' + v.line + ' → ' + rel(v.target) + '（' + v.note + '）')
}

// stale 检测：白名单条目本轮一条都没命中 = 对应违规已修掉/规则已变。
// 留着会静默放行未来同类回退，所以提示删除；默认只警告，--strict 才红。
const stale = WHITELIST.filter(w => !whitelistHits.has(w))
for (const w of stale) {
  console.log('白名单条目已失效，可删除  ' + w.file + ' → ' + w.target + '（' + w.note + '）')
}

if (active.length) {
  console.log('\n' + counts)
  console.log('依赖方向违规 ' + active.length + ' 处：')
  for (const v of active) {
    console.log('  ' + rel(v.file) + ':' + v.line + ' → ' + rel(v.target) + '（' + v.rule + '）')
  }
  console.log('\n规则见 site/docs/dev/architecture.md「分层与依赖规则」；存量白名单在本脚本 WHITELIST。')
  process.exit(1)
}

if (stale.length && STRICT) {
  console.log('\n' + counts)
  console.log('白名单失效 ' + stale.length + ' 条（--strict 按失败处理）：从 WHITELIST 删掉，或补回被误删的规则。')
  process.exit(1)
}

const staleHint = stale.length ? '；白名单失效 ' + stale.length + ' 条待清理' : ''
console.log(all.length
  ? '依赖方向检查通过（' + all.length + ' 处命中全部在白名单内' + staleHint + '）｜' + counts
  : '依赖方向检查通过（无违规' + staleHint + '）｜' + counts)
