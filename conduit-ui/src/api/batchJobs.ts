/**
 * 批量任务 REST 调用（/api/v1/batch-jobs，V0.4-A3）：预览圈选、创建并开始、分页列表、详情、设备明细、暂停 / 继续 / 取消。
 * 读需要 batch.read，其余需要 batch.manage。错误码（ProblemDetail.code）：NO_TARGET_DEVICES、TOO_MANY_TARGETS（400）、
 * TOO_MANY_ACTIVE_JOBS、JOB_STATE_CONFLICT（409），以及单设备接口沿用的 PROPERTY_NOT_WRITABLE、SERVICE_NOT_FOUND 等。
 */

import { http } from './client'
import type {
  BatchItemState,
  BatchItemView,
  BatchJobState,
  BatchJobType,
  BatchJobView,
  BatchPreviewRequest,
  BatchPreviewView,
  CreateBatchJobRequest,
  PageView,
} from './types'

const base = '/api/v1/batch-jobs'

/** 列表筛选条件，均可选 */
export interface BatchJobFilter {
  state?: BatchJobState
  type?: BatchJobType
  productKey?: string
}

export const batchJobApi = {
  /** 圈选预览：匹配台数与前 20 台 */
  preview: (req: BatchPreviewRequest) => http.post<BatchPreviewView>(`${base}/preview`, req).then((r) => r.data),
  /** 创建并立即开始 */
  create: (req: CreateBatchJobRequest) => http.post<BatchJobView>(base, req).then((r) => r.data),
  /** 分页列表（创建时间倒序）；page 从 1 开始 */
  list: (page: number, size: number, filter: BatchJobFilter = {}) =>
    http.get<PageView<BatchJobView>>(base, { params: { page, size, ...filter } }).then((r) => r.data),
  get: (id: number) => http.get<BatchJobView>(`${base}/${id}`).then((r) => r.data),
  /** 设备明细，按执行顺序分页，可按状态筛选 */
  items: (id: number, page: number, size: number, state?: BatchItemState) =>
    http.get<PageView<BatchItemView>>(`${base}/${id}/items`, { params: { page, size, state } }).then((r) => r.data),
  pause: (id: number) => http.post<BatchJobView>(`${base}/${id}/pause`).then((r) => r.data),
  resume: (id: number) => http.post<BatchJobView>(`${base}/${id}/resume`).then((r) => r.data),
  cancel: (id: number) => http.post<BatchJobView>(`${base}/${id}/cancel`).then((r) => r.data),
}
