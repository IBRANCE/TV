#!/usr/bin/env node
/**
 * 从 logo.svg 生成全部图标资产。
 *
 *   node brand/build-icons.mjs
 *
 * 生成：
 *   apps/web/public/  icon.png / icon-192 / icon-maskable-512 / apple-touch-icon / favicon-16,32 / favicon.ico
 *   apps/web/public/  splash-paw.png（从同一份 logo 反推的白色剪影）
 *   brand/            logo-{1024,512,256,192,128,64,48,32,16}.png + tauri-icon.png
 *   apps/desktop/src-tauri/icons/  Linux PNG（32/128/128@2x/icon 等）
 *
 * 扫光动图 logo-anim.webp 由 brand/build-logo-anim.py 生成（sharp 不能写多帧 WebP）：
 *   node brand/build-icons.mjs && python3 brand/build-logo-anim.py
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
const svgText = svg.toString('utf8')
// 第一处 fill 是瓷砖底色，第二处是图形色；splash 的白色剪影靠这两个值反推
const fills = [...svgText.matchAll(/fill="(#[0-9a-fA-F]{6})"/g)].map((m) => m[1])
if (fills.length < 2) throw new Error('logo.svg: 需要至少两个 fill 颜色')
const [TILE_COLOR, MARK_COLOR] = fills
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

// 可遮罩图标：把圆角瓷砖换成满幅底色，狗爪仍在安全区内；
// 系统裁成圆形 / 方圆时不会切到爪子。
const maskable = svgText.replace(
  /(<clipPath id="tile">\s*<rect[^>]*?)rx="\d+"\s+ry="\d+"/,
  '$1rx="0" ry="0"',
)
if (maskable === svgText) throw new Error('logo.svg: 未找到瓷砖圆角，maskable 生成失败')
await sharp(Buffer.from(maskable), { density: 512 })
  .resize(512, 512)
  .png()
  .toFile(path.join(PUB, 'icon-maskable-512.png'))
console.log('web    icon-maskable-512.png 512')

// 启动页白色剪影：把 logo 的底色投到透明、图形投到白色，播放镂空自然成为洞。
// 这样换配色 / 换图形时不需要再单独维护一张 splash 图。
const hexToRgb = (hex) => {
  const n = Number.parseInt(hex.slice(1), 16)
  return [(n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff]
}
const tileRgb = hexToRgb(TILE_COLOR)
const markRgb = hexToRgb(MARK_COLOR)
const axis = markRgb.map((v, i) => v - tileRgb[i])
const axisLen = axis.reduce((sum, v) => sum + v * v, 0)
const raster = await sharp(svg, { density: 512 })
  .resize(512, 512)
  .ensureAlpha()
  .raw()
  .toBuffer({ resolveWithObject: true })
const silhouette = Buffer.alloc(raster.info.width * raster.info.height * 4)
for (let i = 0; i < raster.data.length; i += 4) {
  const srcAlpha = raster.data[i + 3] / 255
  // 图形色在“底色→图形色”方向上的投影 = 图形覆盖率
  let coverage = 0
  for (let c = 0; c < 3; c++) coverage += (raster.data[i + c] - tileRgb[c]) * axis[c]
  coverage = Math.max(0, Math.min(1, coverage / axisLen)) * srcAlpha
  const a = Math.round(coverage * 255)
  silhouette[i] = a ? 255 : 0
  silhouette[i + 1] = a ? 255 : 0
  silhouette[i + 2] = a ? 255 : 0
  silhouette[i + 3] = a
}
const trimmed = await sharp(silhouette, {
  raw: { width: raster.info.width, height: raster.info.height, channels: 4 },
})
  .trim({ background: { r: 0, g: 0, b: 0, alpha: 0 } })
  .png()
  .toBuffer({ resolveWithObject: true })
const side = Math.max(trimmed.info.width, trimmed.info.height)
const pad = 12
const canvas = side + pad * 2
const left = Math.floor((canvas - trimmed.info.width) / 2)
const top = Math.floor((canvas - trimmed.info.height) / 2)
await sharp(trimmed.data)
  .extend({
    top,
    bottom: canvas - trimmed.info.height - top,
    left,
    right: canvas - trimmed.info.width - left,
    background: { r: 0, g: 0, b: 0, alpha: 0 },
  })
  .png()
  .toFile(path.join(PUB, 'splash-paw.png'))
console.log('web    splash-paw.png', `${canvas}x${canvas}`)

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
