/**
 * useMyAlarmCount 测试（V0.6-B spec 3.7）：有权限且页面可见时立即请求并每 60 秒刷新；没有权限不请求；
 * 页面隐藏时暂停；权限失去后计数清零并停止；refreshMyAlarmCount 立即刷新；身份变化时清零并立即刷新；
 * 立即刷新时仍在途的旧请求晚到也不覆盖新结果。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref, type Ref } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { refreshMyAlarmCount, useMyAlarmCount } from './useMyAlarmCount'
import { myAlarmCount } from '@/api/alarms'

vi.mock('@/api/alarms', () => ({ myAlarmCount: vi.fn() }))

const mounted: VueWrapper[] = []

function host(enabled: Ref<boolean>, identity: Ref<string> = ref('admin|default|')) {
  let count: Ref<number> = ref(-1)
  const C = defineComponent({
    setup() {
      count = useMyAlarmCount(enabled, identity).count
      return () => h('div')
    },
  })
  const wrapper = mount(C)
  mounted.push(wrapper)
  return { wrapper, count: () => count.value }
}

function setHidden(hidden: boolean) {
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden })
  document.dispatchEvent(new Event('visibilitychange'))
}

describe('useMyAlarmCount', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.useFakeTimers()
    vi.mocked(myAlarmCount).mockResolvedValue(3)
    setHidden(false)
  })
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    vi.useRealTimers()
    setHidden(false)
  })

  it('polls every 60 seconds while visible', async () => {
    const { count, wrapper } = host(ref(true))
    await vi.advanceTimersByTimeAsync(0)
    expect(myAlarmCount).toHaveBeenCalledTimes(1)
    expect(count()).toBe(3)
    await vi.advanceTimersByTimeAsync(30_000)
    expect(myAlarmCount).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(30_100)
    expect(myAlarmCount).toHaveBeenCalledTimes(2)
    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(120_000)
    expect(myAlarmCount).toHaveBeenCalledTimes(2)
  })

  it('does not poll without alarm.read', async () => {
    const { count } = host(ref(false))
    await vi.advanceTimersByTimeAsync(120_000)
    expect(myAlarmCount).not.toHaveBeenCalled()
    expect(count()).toBe(0)
  })

  it('pauses while the page is hidden', async () => {
    host(ref(true))
    await vi.advanceTimersByTimeAsync(0)
    setHidden(true)
    await vi.advanceTimersByTimeAsync(180_000)
    expect(myAlarmCount).toHaveBeenCalledTimes(1)
    setHidden(false)
    await vi.advanceTimersByTimeAsync(0)
    expect(myAlarmCount).toHaveBeenCalledTimes(2)
  })

  it('stops and clears when the permission goes away', async () => {
    const enabled = ref(true)
    const { count } = host(enabled)
    await vi.advanceTimersByTimeAsync(0)
    expect(count()).toBe(3)
    enabled.value = false
    await vi.advanceTimersByTimeAsync(120_000)
    expect(count()).toBe(0)
    expect(myAlarmCount).toHaveBeenCalledTimes(1)
  })

  it('refreshes immediately on demand without waiting for the next tick', async () => {
    const { count } = host(ref(true))
    await vi.advanceTimersByTimeAsync(0)
    vi.mocked(myAlarmCount).mockResolvedValue(5)
    refreshMyAlarmCount()
    await vi.advanceTimersByTimeAsync(0)
    expect(myAlarmCount).toHaveBeenCalledTimes(2)
    expect(count()).toBe(5)
  })

  it('ignores refresh requests without the permission', async () => {
    host(ref(false))
    refreshMyAlarmCount()
    await vi.advanceTimersByTimeAsync(0)
    expect(myAlarmCount).not.toHaveBeenCalled()
  })

  it('clears and refreshes when the identity changes', async () => {
    const identity = ref('admin|default|')
    let resolve: (n: number) => void = () => {}
    const { count } = host(ref(true), identity)
    await vi.advanceTimersByTimeAsync(0)
    expect(count()).toBe(3)
    vi.mocked(myAlarmCount).mockImplementation(() => new Promise<number>((r) => (resolve = r)))
    identity.value = 'ops|default|'
    await vi.advanceTimersByTimeAsync(0)
    expect(count()).toBe(0)
    expect(myAlarmCount).toHaveBeenCalledTimes(2)
    resolve(1)
    await vi.advanceTimersByTimeAsync(0)
    expect(count()).toBe(1)
  })

  it('ignores a stale response that resolves after a newer refresh', async () => {
    let resolveOld: (n: number) => void = () => {}
    vi.mocked(myAlarmCount).mockImplementationOnce(() => new Promise<number>((r) => (resolveOld = r)))
    const { count } = host(ref(true))
    await vi.advanceTimersByTimeAsync(0)
    vi.mocked(myAlarmCount).mockResolvedValueOnce(5)
    refreshMyAlarmCount()
    await vi.advanceTimersByTimeAsync(0)
    expect(count()).toBe(5)
    resolveOld(9)
    await vi.advanceTimersByTimeAsync(0)
    expect(count()).toBe(5)
  })
})
