import { twice, NAME } from './lib.js'

export default {
  init() {},
  home() {
    // 两个命名导出都拿到值才算转换正确
    return { class: [], tag: twice(NAME) }
  },
  category() {
    return { list: [] }
  },
}
