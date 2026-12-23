/**
 * 批量任务的暂停 / 继续 / 取消操作（列表与详情共用）：取消与继续先弹确认框，请求成功后提示并返回最新任务视图，
 * 失败时按错误码显示说明（JOB_STATE_CONFLICT 等，没有映射则显示服务端说明）并返回 null，调用方据此决定是否刷新。
 */
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { batchJobApi } from '@/api/batchJobs'
import { problemCode, problemMessage } from '@/api/errors'
import type { BatchJobView } from '@/api/types'
import { batchErrorText } from '@/utils/batchJob'
import { confirmAction } from '@/utils/confirm'
import { t } from '@/i18n'
import { canManageBatch } from '@/utils/permissions'
import { useAuthStore } from '@/stores/auth'

/** 错误提示：优先错误码的专属说明，其次服务端 detail */
export function batchErrorMessage(e: unknown): string {
  return batchErrorText(problemCode(e)) ?? problemMessage(e)
}

/** 提供三个操作与进行中标记（同一时刻只允许一个操作，避免重复点击） */
export function useBatchJobActions() {
  const auth = useAuthStore()
  const busy = ref(false)

  /**
   * 调用者能否控制该任务：细粒度授权下以任务行上的 batch.manage 为准（范围外的任务没有该权限），
   * 其余模式按用户级权限。只读身份得到 false，界面据此隐藏按钮。
   */
  function canControl(job: Pick<BatchJobView, 'permissions'>): boolean {
    if (job.permissions) return job.permissions.includes('batch.manage')
    return canManageBatch(auth.user)
  }

  /** 执行一个控制请求；成功返回新视图，失败提示并返回 null */
  async function run(call: () => Promise<BatchJobView>, success: string): Promise<BatchJobView | null> {
    if (busy.value) return null
    busy.value = true
    try {
      const next = await call()
      ElMessage.success(success)
      return next
    } catch (e) {
      ElMessage.error(batchErrorMessage(e))
      return null
    } finally {
      busy.value = false
    }
  }

  /** 暂停（仅 RUNNING）：不需要确认，随时可继续 */
  const pause = (job: BatchJobView) => run(() => batchJobApi.pause(job.id), t('batch.msg.paused'))

  /** 继续（仅 PAUSED）：确认后继续；阈值暂停后继续只看此后新结束的设备 */
  async function resume(job: BatchJobView): Promise<BatchJobView | null> {
    try {
      await confirmAction(t('batch.confirm.resumeText', { name: job.name }), t('batch.confirm.resumeTitle'), { type: 'warning' })
    } catch {
      return null
    }
    return run(() => batchJobApi.resume(job.id), t('batch.msg.resumed'))
  }

  /** 取消（RUNNING / PAUSED）：确认框写明已下发的设备不会撤回 */
  async function cancel(job: BatchJobView): Promise<BatchJobView | null> {
    try {
      // 取消确认框写明：未执行的设备被跳过、已下发的不撤回（spec 6.3）
      await confirmAction(t('batch.confirm.cancelText'), t('batch.confirm.cancelTitle', { name: job.name }), { type: 'warning' })
    } catch {
      return null
    }
    return run(() => batchJobApi.cancel(job.id), t('batch.msg.cancelled'))
  }

  return { busy, canControl, pause, resume, cancel }
}
