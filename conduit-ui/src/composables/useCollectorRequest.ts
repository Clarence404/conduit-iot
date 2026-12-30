/**
 * 请现场的采集程序做一件事并等结果（V1.1-C，试连、浏览、试读共用）：先取编号，再每 0.7 秒问一次。
 * 组件卸载、cancel 或再次发起后，上一次的结果不再返回（resolve 为 null）。
 */
import { onBeforeUnmount, ref } from 'vue'
import { opcuaApi, type OpcUaResult } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'

const TIMEOUT_MS = 25_000
const INTERVAL_MS = 700

export function useCollectorRequest() {
  const busy = ref(false)
  /** 请求没能得到回复的原因（平台拒绝、采集程序没有回复） */
  const problem = ref('')
  let run = 0

  async function ask(gatewayKey: string, start: () => Promise<string>): Promise<OpcUaResult | null> {
    const mine = ++run
    busy.value = true
    problem.value = ''
    try {
      const id = await start()
      const end = Date.now() + TIMEOUT_MS
      while (mine === run) {
        const result = await opcuaApi.result(gatewayKey, id)
        if (mine !== run) return null
        if (result.done) return result
        if (Date.now() > end) {
          problem.value = t('collector.testRead.noReply')
          return null
        }
        await new Promise((resolve) => setTimeout(resolve, INTERVAL_MS))
      }
    } catch (e) {
      if (mine === run) problem.value = problemMessage(e)
    } finally {
      if (mine === run) busy.value = false
    }
    return null
  }

  function cancel() {
    run++
    busy.value = false
    problem.value = ''
  }
  onBeforeUnmount(cancel)

  return { busy, problem, ask, cancel }
}
