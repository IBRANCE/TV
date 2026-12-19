import { describe, expect, it } from 'vitest'
import { podcastPlainText, sanitizePodcastHtml } from '@/utils/podcastRichText'

function toDom(html: string): HTMLElement {
  const div = document.createElement('div')
  div.innerHTML = html
  return div
}

describe('播客富文本净化', () => {
  it('常见 RSS HTML 渲染成真实元素而不是源码', () => {
    const out = sanitizePodcastHtml(
      '<p>Hello，欢迎收听</p><br><p>今集<strong>重点</strong>与<em>补充</em></p>',
    )
    expect(out).not.toContain('&lt;p')
    const root = toDom(out)
    expect(root.querySelectorAll('p')).toHaveLength(2)
    expect(root.querySelector('strong')?.textContent).toBe('重点')
    expect(root.querySelector('em')?.textContent).toBe('补充')
    expect(root.querySelectorAll('br')).toHaveLength(1)
    expect(root.textContent).toContain('Hello，欢迎收听')
  })

  it('支持列表、引用、标题、代码与分隔线', () => {
    const source = [
      '<h2>本期看点</h2>',
      '<ul><li>第一点</li><li><b>第二点</b></li></ul>',
      '<ol><li>一</li><li>二</li></ol>',
      '<blockquote><p>引用的话</p></blockquote>',
      '<pre><code>const a = 1 &lt; 2</code></pre>',
      '<hr>',
    ].join('')
    const root = toDom(sanitizePodcastHtml(source))
    expect(root.querySelector('h2')?.textContent).toBe('本期看点')
    expect(root.querySelectorAll('ul > li')).toHaveLength(2)
    expect(root.querySelectorAll('ol > li')).toHaveLength(2)
    expect(root.querySelector('blockquote p')?.textContent).toBe('引用的话')
    expect(root.querySelector('pre code')?.textContent).toBe('const a = 1 < 2')
    expect(root.querySelector('hr')).toBeTruthy()
  })

  it('解码 HTML 实体并把未知标签剥壳保留文字', () => {
    const root = toDom(
      sanitizePodcastHtml('<custom-tag><span>Tom &amp; Jerry &lt;3 &#39;ok&#39;</span></custom-tag>'),
    )
    expect(root.textContent).toBe("Tom & Jerry <3 'ok'")
    expect(root.querySelector('custom-tag')).toBeNull()
    expect(root.querySelector('span')).toBeNull()
  })

  it('清洗脚本、事件属性、javascript 链接与 iframe', () => {
    const out = sanitizePodcastHtml(
      [
        '<script>alert(1)</script>',
        '<style>body{display:none}</style>',
        '<iframe src="https://evil.example">fallback</iframe>',
        '<img src="x" onerror="alert(1)">',
        '<img src="https://cdn.example/a.jpg" alt="封面" onload="hack()">',
        '<a href="javascript:alert(1)" onclick="x()">危险链接</a>',
        '<a href="jav&#x09;ascript:alert(1)">变形协议</a>',
        '<a href="https://ok.example/p?a=1&amp;b=2" onclick="x()">正常链接</a>',
        '<p onmouseover="bad()">正文</p>',
      ].join(''),
    )
    expect(out).not.toContain('<script')
    expect(out).not.toContain('<style')
    expect(out).not.toContain('<iframe')
    expect(out).not.toContain('onerror')
    expect(out).not.toContain('onload')
    expect(out).not.toContain('onclick')
    expect(out).not.toContain('onmouseover')
    expect(out).not.toContain('javascript:')
    expect(out).not.toContain('alert(1)')
    expect(out).not.toContain('display:none')

    const root = toDom(out)
    expect(root.querySelector('script')).toBeNull()
    expect(root.querySelector('iframe')).toBeNull()
    expect(root.textContent).not.toContain('fallback')
    expect(root.textContent).toContain('危险链接')
    expect(root.textContent).toContain('变形协议')
    expect(root.querySelector('a[href^="javascript"]')).toBeNull()

    const img = root.querySelector('img')
    expect(img?.getAttribute('src')).toBe('https://cdn.example/a.jpg')
    expect(img?.getAttribute('alt')).toBe('封面')
    expect(img?.attributes.length).toBe(5)

    const link = root.querySelector('a')
    expect(link?.getAttribute('href')).toBe('https://ok.example/p?a=1&b=2')
    expect(link?.getAttribute('target')).toBe('_blank')
    expect(link?.getAttribute('rel')).toContain('noopener')
    expect(link?.getAttribute('rel')).toContain('noreferrer')
    expect(root.querySelector('p')?.textContent).toBe('正文')
  })

  it('只允许安全协议的链接与图片，其余降级为文字或丢弃', () => {
    const root = toDom(
      sanitizePodcastHtml(
        [
          '<a href="mailto:hi@example.com">写信</a>',
          '<a href="/relative">站内</a>',
          '<a href="data:text/html,evil">数据</a>',
          '<img src="data:image/svg+xml,<svg onload=alert(1)>">',
          '<img src="//cdn.example/x.png">',
        ].join(''),
      ),
    )
    const anchors = root.querySelectorAll('a')
    expect(anchors).toHaveLength(1)
    expect(anchors[0].getAttribute('href')).toBe('mailto:hi@example.com')
    expect(root.textContent).toContain('站内')
    expect(root.textContent).toContain('数据')
    expect(root.querySelectorAll('img')).toHaveLength(0)
  })

  it('容错未闭合与末尾被截断的标签', () => {
    const unclosed = toDom(sanitizePodcastHtml('<p>第一段<strong>加粗没闭合'))
    expect(unclosed.querySelector('p')?.textContent).toBe('第一段加粗没闭合')
    expect(unclosed.querySelector('strong')?.textContent).toBe('加粗没闭合')

    const cutTag = toDom(
      sanitizePodcastHtml('<p>正文</p><p><a href="https://example.com/very-long-lin'),
    )
    expect(cutTag.textContent).toBe('正文')
    expect(cutTag.querySelector('a')).toBeNull()
    expect(cutTag.textContent).not.toContain('href')

    const cutName = toDom(sanitizePodcastHtml('<p>前文<strong'))
    expect(cutName.textContent).toBe('前文')
    expect(cutName.textContent).not.toContain('<strong')

    // 裸小于号不是标签开头，不能被裁掉
    expect(toDom(sanitizePodcastHtml('<p>2 &lt; 3 且 4 < 5</p>')).textContent).toBe(
      '2 < 3 且 4 < 5',
    )
  })

  it('剥掉 CDATA 包装后再按富文本渲染', () => {
    const root = toDom(sanitizePodcastHtml('<![CDATA[<p>CDATA <b>内容</b></p>]]>'))
    expect(root.querySelector('p b')?.textContent).toBe('内容')
    expect(root.textContent).not.toContain('CDATA[')
  })

  it('纯文本按换行渲染为 br，并解码实体', () => {
    const out = sanitizePodcastHtml('第一行\n第二行 &amp; 更多\r\n第三行')
    expect(out).toBe('第一行<br>第二行 &amp; 更多<br>第三行')
    const root = toDom(out)
    expect(root.querySelectorAll('br')).toHaveLength(2)
    expect(root.textContent).toBe('第一行第二行 & 更多第三行')
  })

  it('空输入与纯空标签返回空串', () => {
    expect(sanitizePodcastHtml('')).toBe('')
    expect(sanitizePodcastHtml(null)).toBe('')
    expect(sanitizePodcastHtml(undefined)).toBe('')
    expect(sanitizePodcastHtml('   ')).toBe('')
    expect(sanitizePodcastHtml('<p></p>')).toBe('<p></p>')
  })

  it('纯文本提取不含标签与危险标签内容，段落间保留换行', () => {
    const text = podcastPlainText(
      '<p>Hello</p><script>steal()</script><p>今集 <strong>重点</strong></p><br><p>结尾</p>',
    )
    expect(text).toBe('Hello\n今集 重点\n结尾')
    expect(text).not.toContain('<')
    expect(text).not.toContain('steal')
    expect(podcastPlainText('<p>Tom &amp; Jerry</p>')).toBe('Tom & Jerry')
    expect(podcastPlainText('纯文本\n第二行')).toBe('纯文本\n第二行')
    expect(podcastPlainText('')).toBe('')
  })
})
