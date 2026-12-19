#!/usr/bin/env node
/**
 * 构建前的生成步骤。
 *
 * 技术文档已经迁到 site/docs/dev/ 并纳入版本管理，不再需要复制与链接重写。
 * 这里只做两件事：
 *   - 更新日志：从仓库 CHANGELOG.md 裁出面向用户的正文
 *   - 品牌资源：从 client/brand/ 复制到 docs/public/
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync, copyFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { execFileSync } from 'node:child_process'

const here = dirname(fileURLToPath(import.meta.url))
const repoRoot = join(here, '..', '..')
const siteRoot = join(here, '..')

const REPO = 'IBRANCE/TV'

/**
 * 发版信息：只认形成发版资产的 `release-v*` tag。
 * 只取当前 HEAD 可达的 tag；没有 tag（浅克隆等）时返回空表，调用方回退为「不过滤」。
 */
function releaseInfo() {
  let out = ''
  try {
    // 用 execFileSync 而不是 execSync：不经过 shell，避免 Windows/管道差异。
    out = execFileSync(
      'git',
      ['for-each-ref', '--merged=HEAD', '--format=%(refname:short) %(creatordate:short)', 'refs/tags'],
      { cwd: repoRoot, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] },
    )
  } catch {
    return { dates: {}, released: new Set(), tags: {} }
  }

  const dates = {}
  const tags = {}
  for (const line of out.split('\n')) {
    const parts = line.trim().split(/\s+/)
    if (parts.length < 2) continue
    const tag = parts[0]
    const date = parts[1]
    if (!tag.startsWith('release-')) continue
    const ver = tag.slice('release-'.length).replace(/^v/, '')
    if (!/^\d+\.\d+\.\d+(?:-fix\d+)?$/.test(ver)) continue
    // 同一版本可能有多次 tag；保留最新一条（for-each-ref 按 refname 排序，后写覆盖）
    dates[ver] = date
    tags[ver] = tag
  }
  return { dates, released: new Set(Object.keys(tags)), tags }
}

function syncChangelog() {
  const src = join(repoRoot, 'CHANGELOG.md')
  if (!existsSync(src)) throw new Error('缺少 CHANGELOG.md')

  const raw = readFileSync(src, 'utf8')
  // 第一个版本小节之前是「怎么写」等维护说明，对访客是噪音
  const start = raw.search(/^## \d/m)
  if (start < 0) throw new Error('CHANGELOG.md 里找不到版本小节')

  const { dates, released, tags } = releaseInfo()
  const blocks = []
  for (const block of raw.slice(start).trim().split(/\n(?=## )/)) {
    const m = /^## (\d+\.\d+\.\d+(?:-fix\d+)?)[ \t]*\r?\n/.exec(block)
    if (!m) continue
    blocks.push({ ver: m[1], rest: block.slice(m[0].length).trim() })
  }
  // 只在「当前 CHANGELOG 的某些版本确实打过发版 tag」时过滤；
  // 否则版本号重新编号（旧 tag 仍留在仓库）会把当前版本全部滤掉。
  const filterByTag = blocks.some((b) => released.has(b.ver))
  const kept = []
  for (const { ver, rest } of blocks) {
    // 没形成发版资产的版本不进站点（如只写进 CHANGELOG、未打 release tag 的修正版）
    if (filterByTag && !released.has(ver)) continue
    const date = dates[ver]
    const tag = tags[ver]
    // 版本号做成 GitHub Release 链接（点标题直达对应版本的资产）
    const heading = tag
      ? `## [${ver}](https://github.com/${REPO}/releases/tag/${tag})`
      : `## ${ver}`
    kept.push(heading + (date ? `\n\n<p class="cl-date">${date}</p>` : '') + '\n\n' + rest)
  }
  if (kept.length === 0) throw new Error('过滤后没有任何版本可展示（tag 或 CHANGELOG 异常）')
  const versions = kept.join('\n\n')
  const page = `---
outline: [2, 3]
editLink: false
pageClass: changelog-page
---

# 更新日志

> 本页由仓库根目录的 [CHANGELOG.md](https://github.com/${REPO}/blob/main/CHANGELOG.md)
> 自动生成，**改它请改那份文件**，不要改这里。客户端内的更新弹框读的也是同一份。
> 本页只列已形成发版资产的版本；日期取自发版 tag，点版本号直达对应的 GitHub Release 资产。

版本号与打包产物的对应关系见 [下载与版本](../reference/downloads.md)；兼容性见 [版本兼容矩阵](../reference/compatibility.md)；排查见 [诊断手册](../reference/diagnostics.md)。

${versions}
`
  mkdirSync(join(siteRoot, 'docs', 'reference'), { recursive: true })
  writeFileSync(join(siteRoot, 'docs', 'reference', 'changelog.md'), page, 'utf8')
  console.log('[sync] CHANGELOG.md → docs/reference/changelog.md')
}

function copyBrand() {
  const publicDir = join(siteRoot, 'docs', 'public')
  mkdirSync(publicDir, { recursive: true })
  for (const name of ['logo.svg', 'logo-192.png', 'logo-512.png']) {
    const src = join(repoRoot, 'client', 'brand', name)
    if (existsSync(src)) copyFileSync(src, join(publicDir, name))
  }
  console.log('[sync] 品牌资源 → docs/public/')
}

syncChangelog()
copyBrand()
