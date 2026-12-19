/**
 * 片库播放域：容器预判与 `.strm` 直链判定。
 *
 * 从 `views/PlayView.vue` 原样搬出（行为未改）：只把外部依赖改成显式
 * `deps` 注入。这两个判据决定「首次渲染时把哪个地址交给 <video>」——
 * 判错的后果都是错误页盖住转码进度（见各自的注释）。
 *
 * 依赖方向：本模块只吃 `api/library.ts`；容器预判（`cantPlayContainerDirectly` /
 * `unsupportedContainer`）属于转码域，经 deps 注入，不反向 import `transcode.ts`。
 */
import { computed } from 'vue'
import type { ComputedRef } from 'vue'
import { isStrmFile } from '@/api/library'

/** 片库播放域的外部依赖：播放页的片库坐标 + 转码域的容器预判 */
export interface LibraryPlayDeps {
  isLibraryPlay: ComputedRef<boolean>
  libraryLib: ComputedRef<string>
  libraryFile: ComputedRef<string>
  cantPlayContainerDirectly: () => boolean
  unsupportedContainer: (url: string) => boolean
}

export function useLibraryPlay(deps: LibraryPlayDeps) {
  const { isLibraryPlay, libraryLib, libraryFile, cantPlayContainerDirectly, unsupportedContainer } = deps

/**
 * 这一集是 `.strm` 直链（#6）。
 *
 * <p>存在的意义不只是判断：`.strm` 还没解析出目标地址之前，
 * **不能把任何地址交给播放器**（直链文件本身不是媒体，播它必然 404，
 * 错误页还会把后面的正常流程盖掉）。
 */
const libraryIsStrm = computed(
  () => isLibraryPlay.value && !!libraryFile.value && isStrmFile(libraryFile.value),
)
/**
 * 这个片库文件当前内核根本解不了（MKV/AVI…）：**从一开始**就别把直连地址交给
 * `<video>`。
 *
 * <p>2026-11-17 实测：只在 tryLibraryTranscode 里把 libraryNoDirect 置真还是晚了一步——
 * 组件首次渲染时 src 已经是直连地址，`<video>` 挂上 3 秒就报错，错误页盖住整页，
 * 转码就算正常也永远看不到画面（用户看到的就是"播几秒就卡/直接失败"）。
 */
const libraryNeedsTranscode = computed(
  () =>
    isLibraryPlay.value &&
    cantPlayContainerDirectly() &&
    !!libraryLib.value &&
    !!libraryFile.value &&
    unsupportedContainer(libraryFile.value),
)

  return { libraryIsStrm, libraryNeedsTranscode }
}
