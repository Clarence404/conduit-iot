/**
 * 「我的待处理」计数（V0.6-B spec 3.7）：指派给当前用户且未关闭的告警数，供侧栏「告警中心」徽标使用。
 * 只在 enabled 为真（调用者有 alarm.read）时请求：立即一次，之后每 60 秒一次，页面隐藏时暂停、重新可见时立即补一次；
 * enabled 变为假时停止并把计数清零。请求失败保留上次的数字，下一轮再试。须在组件 setup 中调用，卸载时自动停止。
 */
import { onBeforeUnmount, ref, watch, type Ref } from 'vue'
import { myAlarmCount } from '@/api/alarms'
import { createVisiblePoller } from './usePolling'

/** 刷新间隔：60 秒（比告警中心的 10 秒慢，徽标不需要实时） */
export const MY_ALARM_COUNT_INTERVAL_MS = 60_000

/** @param enabled 是否请求（通常为 canReadAlarm） */
export function useMyAlarmCount(enabled: Readonly<Ref<boolean>>) {
  const count = ref(0)
  let active = false

  const poller = createVisiblePoller(async () => {
    const n = await myAlarmCount()
    // 停止后迟到的响应不写入
    if (active) count.value = n
  }, MY_ALARM_COUNT_INTERVAL_MS)

  watch(
    enabled,
    (on) => {
      active = on
      if (on) {
        poller.start()
      } else {
        poller.stop()
        count.value = 0
      }
    },
    { immediate: true },
  )
  onBeforeUnmount(() => {
    active = false
    poller.dispose()
  })

  return { count }
}
