/**
 * 回归用：命名导出（`export function` / `export const`）必须挂到 module.exports。
 * 踩过（2026-12-20）：qist 的 _shanglei.js 顶层调 `gbkTool()`，转换只删了 export，
 * 名字留在作用域但没导出，`import {gbkTool}` 拿到 undefined → 整站加载失败。
 */
export function twice(s) {
  return String(s) + String(s)
}

export const NAME = 'named'
