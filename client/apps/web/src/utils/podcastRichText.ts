/**
 * 播客简介 / 单集描述的富文本净化。
 *
 * <p><b>为什么需要</b>：RSS 的 description 大量是 HTML 片段（`<p>` / `<br>` /
 * `<strong>` / `<a>` / 列表等），直接插值会把标签源码当正文显示；直接 `v-html`
 * 又等于把第三方 Feed 当可信脚本。这里用白名单把解析结果重新序列化成安全
 * HTML，未知标签剥壳保留文字，危险标签连内容一起丢弃。
 *
 * <p>存量 IndexedDB 里存的是裁剪过的原始 HTML（`MAX_EPISODE_DESC` / `MAX_SHOW_DESC`
 * 可能把标签或实体截断在中间），所以解析前先去掉末尾不完整的标签，再交给
 * DOMParser 容错补齐未闭合标签。
 */

const ALLOWED_TAGS = new Set([
  'p',
  'div',
  'br',
  'strong',
  'b',
  'em',
  'i',
  'u',
  's',
  'del',
  'ins',
  'sub',
  'sup',
  'ul',
  'ol',
  'li',
  'blockquote',
  'h1',
  'h2',
  'h3',
  'h4',
  'h5',
  'h6',
  'code',
  'pre',
  'hr',
])

/** 整个子树都不能显示：脚本/样式/嵌入内容/表单控件，不是“剥壳留字”的对象 */
const DROP_TAGS = new Set([
  'script',
  'style',
  'iframe',
  'frame',
  'frameset',
  'object',
  'embed',
  'applet',
  'svg',
  'math',
  'template',
  'noscript',
  'form',
  'input',
  'button',
  'select',
  'textarea',
  'audio',
  'video',
  'source',
  'track',
  'canvas',
  'link',
  'meta',
  'base',
  'title',
  'head',
])

const BLOCK_BREAK_TAGS = new Set([
  'p',
  'div',
  'li',
  'blockquote',
  'h1',
  'h2',
  'h3',
  'h4',
  'h5',
  'h6',
  'pre',
  'tr',
  'hr',
])

/** 描述在模板里会被反复渲染（进度事件、筛选切换），解析结果按原文缓存 */
const CACHE_LIMIT = 512
const htmlCache = new Map<string, string>()
const textCache = new Map<string, string>()

function memo(cache: Map<string, string>, raw: string, build: (s: string) => string): string {
  const hit = cache.get(raw)
  if (hit !== undefined) return hit
  const out = build(raw)
  if (cache.size >= CACHE_LIMIT) {
    const oldest = cache.keys().next().value
    if (oldest !== undefined) cache.delete(oldest)
  }
  cache.set(raw, out)
  return out
}

function escapeText(s: string): string {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

function escapeAttr(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
}

/** 去掉 CDATA 包装；正常 XML 解析已剥掉，这里兜底源里被二次转义/原样带进来的情况 */
function unwrapCdata(s: string): string {
  return s.replace(/<!\[CDATA\[([\s\S]*?)\]\]>/g, '$1')
}

/**
 * 末尾若停在半个标签上（`<p>正文<strong` / `<a href="https://...`），
 * 从最后一个 `<` 切掉，否则 HTML 解析器会把半截标签当正文显示出来。
 * `1 < 2` 这类裸小于号后面不是字母/`!`/`/`，不动。
 */
function trimIncompleteTag(s: string): string {
  const lt = s.lastIndexOf('<')
  if (lt < 0) return s
  if (s.indexOf('>', lt) >= 0) return s
  if (/^<(?:!--|\/?[a-zA-Z])/.test(s.slice(lt))) return s.slice(0, lt)
  return s
}

/** 只接受绝对 http(s) 链接（a 额外允许 mailto），挡掉 javascript:/data: 等协议 */
function safeUrl(raw: string | null, allowMailto: boolean): string {
  const value = (raw || '').trim()
  if (!value || /[\u0000-\u0020\u007f]/.test(value)) return ''
  if (/^https?:\/\//i.test(value)) return value
  if (allowMailto && /^mailto:/i.test(value)) return value
  return ''
}

function serializeNode(node: Node): string {
  if (node.nodeType === 3) {
    // 文本节点由当前 DOMParser 解码后再按 HTML 转义，源码里的 `&lt;` 不会重新变成标签
    return escapeText(node.nodeValue || '')
  }
  if (node.nodeType !== 1) return ''
  const el = node as Element
  const tag = el.tagName.toLowerCase()
  if (DROP_TAGS.has(tag)) return ''
  if (tag === 'br') return '<br>'
  if (tag === 'hr') return '<hr>'
  if (tag === 'img') {
    const src = safeUrl(el.getAttribute('src'), false)
    if (!src) return ''
    const alt = el.getAttribute('alt') || ''
    return `<img src="${escapeAttr(src)}" alt="${escapeAttr(alt)}" loading="lazy" decoding="async" referrerpolicy="no-referrer">`
  }
  let children = ''
  for (let i = 0; i < el.childNodes.length; i++) {
    children += serializeNode(el.childNodes[i])
  }
  if (tag === 'a') {
    const href = safeUrl(el.getAttribute('href'), true)
    if (!href) return children
    return `<a href="${escapeAttr(href)}" target="_blank" rel="noopener noreferrer nofollow">${children}</a>`
  }
  if (!ALLOWED_TAGS.has(tag)) return children
  return `<${tag}>${children}</${tag}>`
}

function sanitizeWithDom(raw: string): string {
  const doc = new DOMParser().parseFromString(trimIncompleteTag(raw), 'text/html')
  const body = doc.body
  // 没有任何元素（纯文本 / 只有实体）时按纯文本处理：保留换行，同时完成实体解码
  if (!body.children.length) {
    const text = body.textContent || ''
    return escapeText(text).replace(/\r\n?|\n/g, '<br>')
  }
  let out = ''
  for (let i = 0; i < body.childNodes.length; i++) {
    out += serializeNode(body.childNodes[i])
  }
  return out
}

/** 把 Feed 描述转成可安全交给 v-html 的 HTML；无富文本时返回纯文本（换行转 `<br>`）。 */
export function sanitizePodcastHtml(raw: string | null | undefined): string {
  const value = typeof raw === 'string' ? unwrapCdata(raw) : ''
  if (!value.trim()) return ''
  return memo(htmlCache, value, (s) => {
    if (typeof DOMParser === 'undefined') {
      return escapeText(trimIncompleteTag(s)).replace(/\r\n?|\n/g, '<br>')
    }
    return sanitizeWithDom(s)
  })
}

function collectText(node: Node): string {
  if (node.nodeType === 3) return node.nodeValue || ''
  if (node.nodeType !== 1) return ''
  const el = node as Element
  const tag = el.tagName.toLowerCase()
  if (DROP_TAGS.has(tag)) return ''
  if (tag === 'br') return '\n'
  if (tag === 'hr') return '\n'
  if (tag === 'img') return el.getAttribute('alt') || ''
  let inner = ''
  for (let i = 0; i < el.childNodes.length; i++) {
    inner += collectText(el.childNodes[i])
  }
  return BLOCK_BREAK_TAGS.has(tag) ? `\n${inner}\n` : inner
}

function tidyText(s: string): string {
  return s
    .replace(/\r\n?/g, '\n')
    .replace(/[ \t\u00a0]+/g, ' ')
    .replace(/ *\n */g, '\n')
    .replace(/\n{2,}/g, '\n')
    .trim()
}

/** 描述对应的纯文本：搜索、摘要等只需要文字的地方用，不包含标签与危险标签内容。 */
export function podcastPlainText(raw: string | null | undefined): string {
  const value = typeof raw === 'string' ? unwrapCdata(raw) : ''
  if (!value.trim()) return ''
  return memo(textCache, value, (s) => {
    if (typeof DOMParser === 'undefined') {
      const stripped = s
        .replace(/<!--[\s\S]*?-->/g, ' ')
        .replace(/<(script|style|iframe|noscript)[^>]*>[\s\S]*?<\/\1\s*>/gi, ' ')
        .replace(/<\s*br\s*\/?>/gi, '\n')
        .replace(/<\/?(?:p|div|li|blockquote|h[1-6]|pre|tr|hr)\b[^>]*>/gi, '\n')
        .replace(/<[^>]*>/g, '')
      return tidyText(stripped)
    }
    const doc = new DOMParser().parseFromString(trimIncompleteTag(s), 'text/html')
    return tidyText(collectText(doc.body))
  })
}
