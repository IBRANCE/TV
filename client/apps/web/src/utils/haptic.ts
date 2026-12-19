/**
 * 触觉反馈（2026-12-02）：关键动作给一下短震动（安卓 WebView / 安卓浏览器
 * 的 navigator.vibrate；iOS WKWebView 没有该 API，静默跳过）。
 *
 * ★ 只给「值得」的动作：收藏切换、危险操作确认。滥用会让用户把所有震动
 *   都当成噪音（apple-design §13：utility——反馈要花在刀刃上）。
 */
export function haptic(pattern: number | number[] = 10): void {
  try {
    navigator.vibrate?.(pattern)
  } catch {
    /* 不支持就当没有 */
  }
}
