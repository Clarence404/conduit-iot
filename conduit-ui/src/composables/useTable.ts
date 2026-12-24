/**
 * 分页表格的通用状态（服务端分页与前端分页都适用）：页码与每页条数（默认 10 条）、加载状态、首次加载标记、
 * 请求序号（只有最后发出的请求能写入结果）与越界页码修正（删除等让总数变少、当前页已不存在时退到最后一页并重新加载）。
 * 取代各页面手写的 page/size/loading/requestSeq/clampPage 代码。
 */
import { ref, watch, type Ref } from 'vue'
import { ElMessage } from 'element-plus'
import { problemMessage } from '@/api/errors'
import { useLocaleRef } from '@/i18n'
import type { PageView } from '@/api/types'
import { clampPage, DEFAULT_PAGE_SIZE } from '@/utils/pagination'
import { createRequestSeq } from '@/utils/requestSeq'

/** 取一页数据；page 从 1 开始 */
export type PageFetcher<T> = (page: number, size: number) => Promise<PageView<T>>

/** useTable 返回的状态与操作；页面解构后在模板中使用（解构出的 ref 才会在模板中自动解包） */
export interface TableState<T> {
  items: Ref<T[]>
  total: Ref<number>
  page: Ref<number>
  size: Ref<number>
  /** 正在加载：表格的 loading 遮罩 */
  loading: Ref<boolean>
  /** 首次加载已结束（成功或失败）；之前显示骨架屏 */
  loaded: Ref<boolean>
  /** 最近一次加载失败（下一次加载开始时清除）；页面据此把空表格显示为「加载失败，点击重试」而不是引导新建 */
  failed: Ref<boolean>
  /** 按当前页码与条数加载 */
  load(): Promise<void>
  /** 回到第 1 页加载（筛选条件变化时） */
  search(): Promise<void>
  /** 每页条数变化：回到第 1 页加载 */
  onSizeChange(): Promise<void>
  /** 页码变化：加载该页 */
  onPageChange(): Promise<void>
}

/** useTable 的可选项 */
export interface TableOptions {
  /** 加载失败时的提示文案；缺省为 problemMessage（后端 detail）。需要按错误码给中文文案的页面传入自己的映射（V0.7-A API 密钥） */
  errorMessage?: (error: unknown) => string
}

/**
 * 创建分页表格状态。不会自动加载，由页面在挂载或切换标签时调用 load()。
 * @param fetch 取一页数据的函数；抛错时提示接口错误并清空数据（页面据 failed 显示「加载失败」）
 * @param options 可选项，见 TableOptions
 */
export function useTable<T>(fetch: PageFetcher<T>, options: TableOptions = {}): TableState<T> {
  const errorMessage = options.errorMessage ?? problemMessage
  const items = ref([]) as Ref<T[]>
  const total = ref(0)
  const page = ref(1)
  const size = ref(DEFAULT_PAGE_SIZE)
  const loading = ref(false)
  const loaded = ref(false)
  const failed = ref(false)
  const seq = createRequestSeq()

  /**
   * 加载当前页。先发后到的旧响应（及其错误提示、loading 复位）被丢弃；
   * 当前页为空且超出最后一页时，退到最后一页再加载一次；加载失败时清空 items 与 total。
   */
  async function load(): Promise<void> {
    const id = seq.next()
    loading.value = true
    failed.value = false
    try {
      const res = await fetch(page.value, size.value)
      if (!seq.isLatest(id)) return
      const last = clampPage(page.value, res.total, size.value)
      if (res.items.length === 0 && last < page.value) {
        page.value = last
        await load()
        return
      }
      items.value = res.items
      total.value = res.total
    } catch (e) {
      if (seq.isLatest(id)) {
        // 清空上一次的数据：失败后表格显示「加载失败」，不能把旧筛选条件下的行留在新条件下
        items.value = []
        total.value = 0
        failed.value = true
        ElMessage.error(errorMessage(e))
      }
    } finally {
      if (seq.isLatest(id)) {
        loading.value = false
        loaded.value = true
      }
    }
  }

  /** 回到第 1 页加载 */
  function search(): Promise<void> {
    page.value = 1
    return load()
  }

  // 告警说明、操作人后缀等由服务端按语言给出：切换语言后重新取当前页（还没开始加载的不管；正在途中的旧语言响应由请求序号丢弃）
  watch(useLocaleRef(), () => {
    if (loaded.value || loading.value) void load()
  })

  return { items, total, page, size, loading, loaded, failed, load, search, onSizeChange: search, onPageChange: load }
}
