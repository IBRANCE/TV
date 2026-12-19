import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  __resetActionsForTest,
  getAction,
  listActions,
  registerAction,
  runAction,
  unregisterAction,
} from '@/actions/registry'

describe('动作注册表（AI 的"手"）', () => {
  beforeEach(() => {
    __resetActionsForTest()
  })

  it('注册后可列出、可按 id 执行', async () => {
    const run = vi.fn(async () => ({ ok: true, detail: 'done' }))
    registerAction({
      id: 'play.switch_line',
      title: '换线',
      desc: 'test',
      scope: 'play',
      danger: 'none',
      run,
    })
    expect(listActions().map((a) => a.id)).toContain('play.switch_line')
    const out = await runAction('play.switch_line', { line: 'B' })
    expect(out.ok).toBe(true)
    expect(run).toHaveBeenCalledWith({ line: 'B' })
  })

  it('confirm 级不执行，返回 needsConfirm（写操作必须用户点确认）', async () => {
    const run = vi.fn(async () => ({ ok: true, detail: 'should not run' }))
    registerAction({
      id: 'sys.reset_health',
      title: '重置源健康',
      desc: 'test',
      scope: 'settings',
      danger: 'confirm',
      run,
    })
    const out = await runAction('sys.reset_health')
    expect(out.needsConfirm).toBe(true)
    expect(out.ok).toBe(false)
    expect(run).not.toHaveBeenCalled()
  })

  it('admin 级根本不可执行，也不出现在 listActions', async () => {
    registerAction({
      id: 'sys.wipe',
      title: '清空数据',
      desc: 'test',
      scope: 'settings',
      danger: 'admin',
      run: async () => ({ ok: true, detail: 'no' }),
    })
    expect(listActions().some((a) => a.id === 'sys.wipe')).toBe(false)
    const out = await runAction('sys.wipe')
    expect(out.ok).toBe(false)
  })

  it('有 verify 的动作会复测，并把证据带回来', async () => {
    registerAction({
      id: 'play.retry',
      title: '重试',
      desc: 'test',
      scope: 'play',
      danger: 'none',
      run: async () => ({ ok: true, detail: 'retried' }),
      verify: async () => ({ ok: false, evidence: 'readyState=0' }),
    })
    const out = await runAction('play.retry')
    expect(out.ok).toBe(true)
    expect(out.verified).toBe(false)
    expect(out.evidence).toContain('readyState=0')
  })

  it('未知 id 报错并列出可用动作', async () => {
    registerAction({
      id: 'play.retry',
      title: '重试',
      desc: 'test',
      scope: 'play',
      danger: 'none',
      run: async () => ({ ok: true, detail: 'x' }),
    })
    const out = await runAction('nope.nope')
    expect(out.ok).toBe(false)
    expect(out.detail).toContain('play.retry')
  })

  it('页面注销后动作消失（AI 离开该页就够不到）', () => {
    registerAction({
      id: 'play.retry',
      title: '重试',
      desc: 'test',
      scope: 'play',
      danger: 'none',
      run: async () => ({ ok: true, detail: 'x' }),
    })
    expect(getAction('play.retry')).toBeTruthy()
    unregisterAction('play.retry')
    expect(getAction('play.retry')).toBeUndefined()
  })
})
