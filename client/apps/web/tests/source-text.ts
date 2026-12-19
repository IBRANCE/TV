/**
 * 源码断言的公共预处理（2026-12-17 P0 假绿修复）。
 *
 * ★ 为什么必须先剥 HTML 注释：PlayView 的 #overlay 里每个渲染点旁边都有一段
 *   「为什么必须留在播放器子树里」的解释注释，注释正文里就写着组件名
 *   （如 <SilentHintBar …/>）。把真实节点换成**内容一模一样的 HTML 注释**后，
 *   原来的 toContain / indexOf 断言全部照旧命中 —— 测试全绿，页面上的浮层其实
 *   早就不存在（rv-tests 实测复现）。
 *
 * 规则：任何「源码里有这个标签/这段代码」的断言，匹配前都要先过这一层。
 */
export function stripHtmlComments(source: string): string {
  return source.replace(/<!--[\s\S]*?-->/g, '')
}
