/**
 * 首页的一块数据：定时取数（页面隐藏时暂停），只认最后一次请求的结果。失败时保留上次的数据；
 * 一次都没成功过时 failed 为 true，由界面在这一块提示并可重试，不影响其他块。
 */
import { onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { createVisiblePoller } from '@/composables/usePolling'
import { createRequestSeq } from '@/utils/requestSeq'

export function useHomeBlock<T>(fetch: () => Promise<T>, intervalMs: number) {
  const data = shallowRef<T | null>(null)
  const failed = ref(false)
  const seq = createRequestSeq()

  async function load() {
    const id = seq.next()
    try {
      const res = await fetch()
      if (seq.isLatest(id)) {
        data.value = res
        failed.value = false
      }
    } catch {
      if (seq.isLatest(id)) failed.value = data.value === null
    }
  }

  const poller = createVisiblePoller(load, intervalMs)
  onMounted(() => poller.start())
  onBeforeUnmount(() => {
    poller.dispose()
    seq.next()
  })
  return { data, failed, load }
}
