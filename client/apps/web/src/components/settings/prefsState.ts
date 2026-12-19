import { ref } from 'vue'
import { getPrefs, setPref, type Prefs } from '@/stores/prefs'

/** 设置页父子组件共用的偏好镜像；单一写入口 setPref，状态不复制到多处（任务 #3）。 */
export const prefs = ref<Prefs>(getPrefs())

export function update<K extends keyof Prefs>(key: K, value: Prefs[K]) {
  prefs.value = setPref(key, value)
}