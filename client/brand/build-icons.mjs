#!/usr/bin/env node
/**
 * 从 logo.svg 生成全部图标资产。
 *
 *   node brand/build-icons.mjs
 *
 * 生成：
 *   apps/web/public/  icon.png / icon-192 / apple-touch-icon / favicon-16,32 / favicon.ico
 *   brand/            logo-{1024,512,256,192,128,64,48,32,16}.png + tauri-icon.png
 *   apps/desktop/src-tauri/icons/  Linux PNG（32/128/128@2x/icon 等）
 *
 * 目标平台只有 Linux x86_64 桌面版：桌面端图标直接生成 PNG，
 * 不再跑 `npx tauri icon`（那会一并产出 Windows .ico / macOS .icns / Android 目录）。
 * 注意 web 的 `favicon.ico` 是浏览器图标，与桌面端平台图标无关，保留。
 */
import sharp from 'sharp'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const SVG = path.join(ROOT, 'brand', 'logo.svg')
const PUB = path.join(ROOT, 'apps', 'web', 'public')
const BRAND = path.join(ROOT, 'brand')
const TAURI_ICONS = path.join(ROOT, 'apps', 'desktop', 'src-tauri', 'icons')

const svg = fs.readFileSync(SVG)
const render = (size) => sharp(svg, { density: 512 }).resize(size, size).png()

/** ICO 容器：直接内嵌 PNG（Vista+ 与所有主流浏览器都支持） */
function buildIco(pngs, sizes) {
  const header = Buffer.alloc(6)
  header.writeUInt16LE(0, 0)
  header.writeUInt16LE(1, 2)
  header.writeUInt16LE(pngs.length, 4)
  const entries = Buffer.alloc(16 * pngs.length)
  let offset = 6 + 16 * pngs.length
  pngs.forEach((buf, i) => {
    const s = sizes[i]
    const e = 16 * i
    entries.writeUInt8(s >= 256 ? 0 : s, e)
    entries.writeUInt8(s >= 256 ? 0 : s, e + 1)
    entries.writeUInt16LE(1, e + 4)
    entries.writeUInt16LE(32, e + 6)
    entries.writeUInt32LE(buf.length, e + 8)
    entries.writeUInt32LE(offset, e + 12)
    offset += buf.length
  })
  return Buffer.concat([header, entries, ...pngs])
}

// ---- Web ----
const webTargets = [
  ['icon.png', 512],
  ['icon-192.png', 192],
  ['apple-touch-icon.png', 180],
  ['favicon-32.png', 32],
  ['favicon-16.png', 16],
]
for (const [name, size] of webTargets) {
  await render(size).toFile(path.join(PUB, name))
  console.log('web   ', name, size)
}

const icoSizes = [16, 24, 32, 48]
const icoPngs = await Promise.all(icoSizes.map((s) => render(s).toBuffer()))
fs.writeFileSync(path.join(PUB, 'favicon.ico'), buildIco(icoPngs, icoSizes))
console.log('web    favicon.ico', icoSizes.join('/'))

// ---- 品牌源 ----
for (const s of [1024, 512, 256, 192, 128, 64, 48, 32, 16]) {
  await render(s).toFile(path.join(BRAND, `logo-${s}.png`))
}
await render(1024).toFile(path.join(BRAND, 'tauri-icon.png'))
console.log('brand  logo-{1024..16}.png + tauri-icon.png')

// ---- Linux 桌面端（只出 PNG）----
// 供 tauri.conf 的 bundle.icon 使用；标准三件套 + icon.png 兜底。
const desktopTargets = [
  ['16x16.png', 16],
  ['32x32.png', 32],
  ['48x48.png', 48],
  ['64x64.png', 64],
  ['128x128.png', 128],
  ['128x128@2x.png', 256],
  ['256x256.png', 256],
  ['icon.png', 512],
]
for (const [name, size] of desktopTargets) {
  await render(size).toFile(path.join(TAURI_ICONS, name))
  console.log('icon  ', name, size)
}
