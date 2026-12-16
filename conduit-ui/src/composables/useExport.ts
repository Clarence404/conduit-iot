/**
 * 导出按钮的公共行为（V0.6-B spec 4.5）：导出期间 exporting 为真（按钮显示「导出中…」并禁用），进行中的再次点击忽略；
 * 成功后以服务端给出的文件名保存 Blob，响应带 X-Conduit-Partial: presence 时提示在线状态缺失；失败按错误码给中文提示。
 */
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { exportErrorMessage, tooLargeMessage, type ExportFile } from '@/api/exports'
import { downloadBlob } from '@/utils/download'

/** 在线状态读取失败、在线与最近上报两列为空时的提示（spec 4.2） */
export const PRESENCE_PARTIAL_MESSAGE = '在线状态暂不可用，相关列为空'

export function useExport() {
  const exporting = ref(false)

  /**
   * 执行一次导出。
   * @param task 发出导出请求
   * @returns 是否已保存文件；进行中被忽略、失败都返回 false
   */
  async function run(task: () => Promise<ExportFile>): Promise<boolean> {
    if (exporting.value) return false
    exporting.value = true
    try {
      const file = await task()
      downloadBlob(file.blob, file.filename)
      if (file.partial) ElMessage.warning(PRESENCE_PARTIAL_MESSAGE)
      return true
    } catch (e) {
      ElMessage.error(exportErrorMessage(e))
      return false
    } finally {
      exporting.value = false
    }
  }

  /**
   * 按列表 total 预判：超过上限直接提示、不发请求，否则执行导出。
   * @param total 当前已应用筛选的列表总数
   * @param limit 行数上限
   */
  function runWithin(total: number, limit: number, task: () => Promise<ExportFile>): Promise<boolean> {
    if (exporting.value) return Promise.resolve(false)
    if (total > limit) {
      ElMessage.warning(tooLargeMessage(total, limit))
      return Promise.resolve(false)
    }
    return run(task)
  }

  return { exporting, run, runWithin }
}
