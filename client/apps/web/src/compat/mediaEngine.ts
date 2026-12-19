/**
 * 媒体内核能力：MSE（MediaSource Extensions）能不能定位（seek）。
 *
 * ## 历史坑（2026-12-18）
 *
 * webkit2gtk-4.1 2.54.3 + gstreamer 1.28.9 上，MSE 一写 currentTime 就
 * sourceclose + MEDIA_ERR_DECODE。当时以为内核 MSE 坏了，播放器全面禁止定位。
 *
 * ## 真正的根因（2026-12-19 实测）
 *
 * 是 gst-libav 的 avdec_h264（rank 256）在 seek 后解不动，不是 MSE 本身：
 * 把 openh264dec（rank 64）提到它之前，seek 立刻恢复（本机两套 rank 配置均通过）。
 * 桌面壳启动时已通过 GST_PLUGIN_FEATURE_RANK 换了解码器（见 lib.rs 的
 * prefer_openh264_decoder()），所以这里默认允许定位。
 *
 * ## 判据
 *
 * ★ SHELL_MSE_SEEK_BROKEN 是**回滚开关**：哪天内核/解码器回归，改回 true
 * 一处即可让所有调用点重新降级，不要散着改。
 */

import { isDesktopShell } from './shell'

/** 桌面壳的 MSE 定位已被解码器排序修好；回归时改回 true 一键降级。 */
const SHELL_MSE_SEEK_BROKEN = false

/** 当前内核能否对 MSE 流做定位（seek）。 */
export function mseSeekSupported(): boolean {
  return !(SHELL_MSE_SEEK_BROKEN && isDesktopShell())
}
