/**
 * 「我的待处理」计数（V0.6-B spec 3.7）：指派给当前用户且未关闭的告警数，供侧栏「告警中心」徽标使用。
 * 只在 enabled 为真（调用者有 alarm.read）时请求：立即一次，之后每 60 秒一次，页面隐藏时暂停、重新可见时立即补一次；
 * enabled 变为假时停止并把计数清零。请求失败保留上次的数字，下一轮再试。须在组件 setup 中调用，卸载时自动停止。
 * 两种情况立即刷新：本人指派 / 关闭 / 重新打开成功后调用 refreshMyAlarmCount()；身份（用户、租户、代入）变化时先清零再请求。
 * 每次请求带递增序号，只采用最后发出的请求的结果：立即刷新时仍在途的旧请求晚到也不会覆盖新数字。
 */
import { onBeforeUnmount, ref, watch, type Ref } from 'vue'
import { myAlarmCount } from '@/api/alarms'
import { createVisiblePoller } from './usePolling'

/** 刷新间隔：60 秒（比告警中心的 10 秒慢，徽标不需要实时） */
export const MY_ALARM_COUNT_INTERVAL_MS = 60_000

/** 当前挂载的计数实例的立即刷新函数 */
const refreshers = new Set<() => void>()

/** 让所有徽标立即重新取数（处理成功后调用）；没有权限或未挂载时什么都不做 */
export function refreshMyAlarmCount(): void {
  refreshers.forEach((refresh) => refresh())
}

/**
 * @param enabled 是否请求（通常为 canReadAlarm）
 * @param identity 身份键（如「用户名|租户|代入者」）；变化时清零并立即请求，旧身份的迟到响应丢弃
 */
export function useMyAlarmCount(enabled: Readonly<Ref<boolean>>, identity?: Readonly<Ref<string>>) {
  const count = ref(0)
  let active = false
  /** 请求代次：身份变化或停止后，之前发出的请求结果丢弃 */
  let generation = 0
  /** 请求序号：每次请求递增，只采用最后发出的请求的结果 */
  let seq = 0

  const poller = createVisiblePoller(async () => {
    const gen = generation
    const id = ++seq
    const n = await myAlarmCount()
    if (active && gen === generation && id === seq) count.value = n
  }, MY_ALARM_COUNT_INTERVAL_MS)

  /** 立即请求一次并重新开始计时（页面隐藏时只登记启动状态，可见后再请求） */
  const refresh = () => {
    if (active) poller.start()
  }
  refreshers.add(refresh)

  watch(
    enabled,
    (on) => {
      active = on
      generation++
      if (on) {
        poller.start()
      } else {
        poller.stop()
        count.value = 0
      }
    },
    { immediate: true },
  )
  if (identity) {
    watch(identity, () => {
      generation++
      count.value = 0
      refresh()
    })
  }
  onBeforeUnmount(() => {
    active = false
    refreshers.delete(refresh)
    poller.dispose()
  })

  return { count }
}
