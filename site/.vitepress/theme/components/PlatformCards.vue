<script setup lang="ts">
import { withBase } from 'vitepress'

const platforms = [
  {
    key: 'linux',
    kicker: 'LINUX · X86_64',
    title: '一个 deb，装完即壳',
    desc: 'Tauri 2 壳内置同一套 Vue 前端；安装包约 5 MB，后端与运行时都按需下载，不把几十 MB 的 jar 塞进安装包。',
    points: ['deb 覆盖升级，数据保留', '依赖系统 Java 21+', '数据在 ~/.local/share/com.tv.player'],
    code: 'sudo apt install ./TV_<版本>_amd64.deb',
    href: withBase('/guide/pc.html'),
    action: '安装与插件',
  },
  {
    key: 'plugins',
    kicker: 'PLUGINS · LOCAL SIDECARS',
    title: '壳与插件分离',
    desc: '宿主、drpy、Python、弹幕、ffmpeg、Guard 都是本机插件；端口自动协商，装错或缺依赖会在设置页给出可读原因。',
    points: ['apiserver 从 9979 起协商', '插件清单 packages.json', 'Guard 未装时加密源优雅降级'],
    code: '~/.local/share/com.tv.player/plugins',
    href: withBase('/ecosystem/plugins.html'),
    action: '插件说明',
  },
  {
    key: 'boundary',
    kicker: 'BOUNDARY · SOURCE PACK',
    title: '源包由你导入',
    desc: '安装包与公开 Release 都不含 spider jar、站点配置或第三方令牌。导入源包之前，搜索和播放本来就是空的。',
    points: ['CatVod / Fongmi jar（dex 自动转 class）', 'drpy .js / .py / 苹果 CMS', '源包文件不进 git'],
    code: 'config.all.json',
    href: withBase('/guide/source-pack.html'),
    action: '导入源包',
  },
]
</script>

<template>
  <div class="mw-platforms">
    <article v-for="p in platforms" :key="p.key" class="mw-platform" :class="`is-${p.key}`">
      <div class="mw-chrome" aria-hidden="true">
        <span class="mw-dots"><i></i><i></i><i></i></span>
        <em>{{ p.kicker }}</em>
      </div>

      <div class="mw-platform-body">
        <h3>{{ p.title }}</h3>
        <p>{{ p.desc }}</p>
        <ul>
          <li v-for="point in p.points" :key="point">{{ point }}</li>
        </ul>
        <code>{{ p.code }}</code>
        <a :href="p.href">{{ p.action }}<span aria-hidden="true">→</span></a>
      </div>
    </article>
  </div>
</template>

<style scoped>
.mw-platforms {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 18px;
}

.mw-platform {
  position: relative;
  display: flex;
  flex-direction: column;
  border: 1px solid var(--mw-line);
  border-radius: 16px;
  background: var(--mw-panel-flat);
  overflow: hidden;
  cursor: pointer;
  transition:
    border-color 0.3s ease,
    transform 0.3s ease,
    box-shadow 0.3s ease;
}

.mw-platform:hover {
  border-color: var(--mw-line-strong);
  transform: translateY(-3px);
  box-shadow: 0 20px 50px -24px rgba(242, 169, 59, 0.35);
}

.mw-platform::after {
  content: '';
  position: absolute;
  inset: 0;
  z-index: 0;
  border-radius: inherit;
  pointer-events: none;
  opacity: 0;
  transition: opacity 0.35s ease;
  background: radial-gradient(
    260px circle at var(--mx, 50%) var(--my, 0%),
    var(--mw-spot),
    transparent 60%
  );
}

.mw-platform:hover::after {
  opacity: 1;
}

.mw-platform > * {
  position: relative;
  z-index: 1;
}

.mw-chrome {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 11px 16px;
  border-bottom: 1px solid var(--mw-line);
  background: var(--mw-chrome-bg);
}

.mw-dots {
  display: inline-flex;
  gap: 5px;
}

.mw-dots i {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--mw-line);
}

.mw-platform:hover .mw-dots i:nth-child(1) {
  background: #ff6b6b;
}

.mw-platform:hover .mw-dots i:nth-child(2) {
  background: #ffd166;
}

.mw-platform:hover .mw-dots i:nth-child(3) {
  background: var(--mw-cyan);
}

.mw-chrome em {
  color: var(--mw-text-3);
  font-size: 10.5px;
  font-style: normal;
  font-weight: 700;
  letter-spacing: 0.12em;
}

.mw-platform-body {
  display: flex;
  flex-direction: column;
  flex: 1;
  padding: 22px;
}

.mw-platform h3 {
  margin: 0 0 8px;
  color: var(--mw-text);
  font-size: 17px;
  font-weight: 700;
}

.mw-platform p {
  margin: 0 0 16px;
  color: var(--mw-text-2);
  font-size: 13.5px;
  line-height: 1.7;
}

.mw-platform ul {
  margin: 0 0 18px;
  padding: 0;
  list-style: none;
}

.mw-platform li {
  position: relative;
  margin: 0 0 7px;
  padding-left: 16px;
  color: var(--mw-text-2);
  font-size: 12.8px;
  line-height: 1.6;
}

.mw-platform li::before {
  content: '';
  position: absolute;
  left: 2px;
  top: 8px;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--mw-cyan);
  opacity: 0.7;
}

.mw-platform code {
  display: block;
  margin-top: auto;
  padding: 10px 12px;
  border: 1px solid var(--mw-line);
  border-radius: 9px;
  background: var(--mw-code-bg);
  color: var(--mw-text);
  font-size: 12px;
  white-space: nowrap;
  overflow-x: auto;
}

.mw-platform a {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-top: 14px;
  color: var(--mw-cyan);
  font-size: 13px;
  font-weight: 650;
  text-decoration: none;
}

/* 整卡可点：按钮文字仍是链接本体，点击热区铺满卡片 */
.mw-platform a::after {
  content: '';
  position: absolute;
  inset: 0;
  z-index: 2;
  border-radius: inherit;
}

.mw-platform:focus-within {
  border-color: var(--mw-cyan);
  outline: 2px solid var(--mw-cyan);
  outline-offset: 2px;
}

.mw-platform a span {
  transition: transform 0.2s ease;
}

.mw-platform a:hover span {
  transform: translateX(3px);
}

@media (max-width: 1024px) {
  .mw-platforms {
    grid-template-columns: 1fr;
  }
}
</style>
