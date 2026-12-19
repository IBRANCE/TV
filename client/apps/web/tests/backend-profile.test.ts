import { describe, expect, it } from 'vitest'
import { resolveBackendProvider } from '../src/api/backendProfile'

describe('resolveBackendProvider', () => {
  it('浏览器：同源 / 远端', () => {
    expect(resolveBackendProvider({ shell: 'web', base: '' })).toBe('same-origin')
    expect(resolveBackendProvider({ shell: 'web', base: 'http://192.168.1.5:30011' })).toBe('remote')
  })

  it('桌面：插件托管 / 手填远端 / 回环端口顺延', () => {
    expect(
      resolveBackendProvider({ shell: 'tauri', base: '', pluginBase: 'http://127.0.0.1:9980' }),
    ).toBe('desktop-plugin')
    expect(
      resolveBackendProvider({
        shell: 'tauri',
        base: 'http://192.168.1.5:30011',
        pluginBase: 'http://127.0.0.1:9980',
        manual: 'http://192.168.1.5:30011',
      }),
    ).toBe('remote')
    expect(
      resolveBackendProvider({
        shell: 'tauri',
        base: 'http://127.0.0.1:9980',
        pluginBase: 'http://127.0.0.1:9980',
        manual: 'http://127.0.0.1:9979',
      }),
    ).toBe('desktop-plugin')
  })
})
