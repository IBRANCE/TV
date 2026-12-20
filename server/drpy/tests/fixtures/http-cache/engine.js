import { libTag } from './lib.js'

export default {
  init() {},
  home() {
    return { class: [], tag: libTag() }
  },
}
