import { h } from 'vue'
import DefaultTheme from 'vitepress/theme'
import type { Theme } from 'vitepress'
import './custom.css'
import VersionBadge from './components/VersionBadge.vue'
import HomePage from './components/HomePage.vue'
import ScrollProgress from './components/ScrollProgress.vue'
import CursorGlow from './components/CursorGlow.vue'
import WelcomeGate from './components/WelcomeGate.vue'
import NotFoundPage from './components/NotFoundPage.vue'
import ImageZoom from './components/ImageZoom.vue'
import BackToTop from './components/BackToTop.vue'
import CapabilityGrid from './components/CapabilityGrid.vue'
import DownloadsPanel from './components/DownloadsPanel.vue'
import DownloadTable from './components/DownloadTable.vue'
import NavVersion from './components/NavVersion.vue'
import NavGithub from './components/NavGithub.vue'
import SearchTips from './components/SearchTips.vue'
import ChangelogTools from './components/ChangelogTools.vue'
import TableScroll from './components/TableScroll.vue'

export default {
  extends: DefaultTheme,
  Layout: () =>
    h(DefaultTheme.Layout, null, {
      // 顶部 2px 滚动进度条 + 全站鼠标柔光
      'layout-top': () => [h(WelcomeGate), h(ScrollProgress), h(CursorGlow)],
      // 更新日志工具条要贴在正文上方，用 doc-before 插槽
      'doc-before': () => h(ChangelogTools),
      // 截图放大、回到顶部、搜索空态补入口等不占布局，挂底部即可
      'layout-bottom': () =>
        [
          h(ImageZoom),
          h(BackToTop),
          h(SearchTips),
          h(TableScroll),
        ],
      // 导航栏右侧：GitHub 星标胶囊 + 版本徽标（点版本直达对应 Release）
      'nav-bar-content-after': () => [h(NavGithub), h(NavVersion)],
      // 竖屏顶栏放不下胶囊：星标数放在抽屉底部（替代默认的 GitHub 社交图标）
      'nav-screen-content-after': () => h(NavGithub, { menu: true }),
      'not-found': () => h(NotFoundPage),
    }),
  enhanceApp({ app }) {
    app.component('VersionBadge', VersionBadge)
    app.component('HomePage', HomePage)
    app.component('CapabilityGrid', CapabilityGrid)
    app.component('DownloadsPanel', DownloadsPanel)
    app.component('DownloadTable', DownloadTable)
  },
} satisfies Theme
