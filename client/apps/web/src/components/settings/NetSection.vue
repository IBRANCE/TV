<script setup lang="ts">
import TileSelect from '@/components/common/TileSelect.vue'
import GitAccelPanel from '@/components/common/GitAccelPanel.vue'
import { dnsChoice, dnsBusy, dnsProbe, dnsOptions, proxyMasked, proxyBusy, proxyMsg, proxyMsgOk, proxyUrl, probeDns, saveProxy, testProxy } from './policyState'

</script>

<template>
      <div class="set-head">
        <slot name="title" />
        <span class="set-hint">DNS 解析 · GitHub 加速</span>
      </div>

      <!-- ── 代理（后端出站）── -->
      <div class="set-sub">
        <span class="font-medium text-ink-2">代理</span>
        <span>影响后端出站（搜索/解析/下载）、原生播放中转与插件下载</span>
      </div>
      <div class="flex flex-wrap items-center gap-2">
        <input
          v-model="proxyUrl" data-testid="settings-net-proxy-url"
          placeholder="http://127.0.0.1:7890 或 socks5://127.0.0.1:1080"
          class="min-w-[18rem] max-sm:min-w-[10rem] flex-1 rounded-md border border-line bg-field px-2.5 py-1.5 font-mono text-xs outline-none transition focus:border-accent"
          @change="saveProxy"
        />
        <button
          class="rounded-md bg-card px-3 py-1.5 text-xs transition hover:bg-card-hover disabled:opacity-40"
          :disabled="proxyBusy"
          @click="testProxy" data-testid="settings-net-proxy-test"
        >
          {{ proxyBusy ? '测试中…' : '测试' }}
        </button>
        <span v-if="proxyMsg" class="text-[11px]" :class="proxyMsgOk ? 'text-ok' : 'text-hot'">
          {{ proxyMsg }}
        </span>
      </div>
      <p class="mt-1.5 text-[11px] leading-relaxed text-ink-3">
        支持 HTTP 与 SOCKS5（可带 user:pass@）。局域网/本机地址永远直连；代理启用时安全 DNS 自动让位。
        <span v-if="proxyMasked.includes('***')">已保存密码；修改地址时请重新填写完整 URL（含密码）。</span>
      </p>


      <!-- ── 网络（DNS）── -->
      <div class="set-sub">
        <span class="font-medium text-ink-2">网络</span>
        <span>安全 DNS 用 DoH 取真实 IP，绕过本机 TUN 的 fake-ip</span>
      </div>
      <!-- 只有两项：用 max-w 收窄，别让它们被 4 列网格拉成两大块留白 -->
      <div class="set-grid set-grid-narrow">
        <TileSelect v-model="dnsChoice" label="安全DNS" :options="dnsOptions" />
        <button
          type="button"
          class="tile group"
          :class="{ 'pointer-events-none opacity-40': dnsBusy }"
          @click="probeDns" data-testid="settings-net-dns-probe"
        >
          <span class="truncate text-[15px] text-ink">DNS 测试</span>
          <span class="ml-auto flex shrink-0 items-center gap-1.5">
            <span v-if="dnsProbe" class="text-xs" :class="dnsProbe.ok ? 'text-ok' : 'text-warn'">
              {{ dnsProbe.ok ? '成功' : '失败' }}
            </span>
            <span
              v-else-if="dnsBusy"
              class="h-3 w-3 animate-spin rounded-full border-2 border-line-hover border-t-accent"
            />
          </span>
        </button>
      </div>
      <p
        v-if="dnsProbe"
        class="mt-2 rounded-md bg-field px-2.5 py-1.5 font-mono text-[11px]"
        :class="dnsProbe.ok ? 'text-ok' : 'text-warn'"
      >
        {{ dnsProbe.text }}
      </p>

      <!-- 全局 GitHub 加速：只改传输层；业务源仍在各自区块 -->
      <GitAccelPanel />


</template>
