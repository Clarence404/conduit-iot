<script setup lang="ts">
/**
 * 配置导入导出页（V0.7-C，菜单「系统管理 → 配置导入导出」，需要租户级 config.transfer）。上半部分选内容导出成一个 JSON 文件；
 * 下半部分选文件后自动预览，改选项或切换语言会重新预览，看清楚再导入。结果与预览不同（409）时自动重新预览，不会悄悄导入别的内容。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Download, FolderOpened } from '@element-plus/icons-vue'
import PageHeader from '@/components/PageHeader.vue'
import {
  CONFIG_ACTIONS,
  CONFIG_SECTIONS,
  configTransferApi,
  type ConfigAction,
  type ConfigItem,
  type ConfigSection,
  type ImportMode,
  type ImportResult,
} from '@/api/configTransfer'
import { problemCode, problemMessage } from '@/api/errors'
import { productApi } from '@/api/products'
import type { ProductView } from '@/api/types'
import { useExport } from '@/composables/useExport'
import { currentLocale, t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { formatDateTime } from '@/utils/format'

const MAX_FILE_BYTES = 10 * 1024 * 1024
const TAG: Record<ConfigAction, 'success' | 'warning' | 'danger' | 'info' | 'primary'> = {
  PROBLEM: 'danger',
  CREATE: 'success',
  UPDATE: 'primary',
  SKIP: 'warning',
  UNCHANGED: 'info',
}

// ---------------------------------------------------------------- 导出
const sections = ref<ConfigSection[]>([...CONFIG_SECTIONS])
const products = ref<ProductView[]>([])
const productKeys = ref<string[]>([])
const { exporting, run } = useExport()
const productsApply = computed(() => sections.value.includes('PRODUCTS') || sections.value.includes('ALARM_RULES'))

onMounted(async () => {
  try {
    // 每页最多 100 个，取全
    for (let n = 1; ; n++) {
      const r = await productApi.list(n, 100)
      products.value.push(...r.items)
      if (!r.items.length || products.value.length >= r.total) break
    }
  } catch {
    // 只影响按产品筛选：取不到时仍可导出全部
  }
})

function exportFile(): void {
  void run(() => configTransferApi.export(sections.value, productsApply.value ? productKeys.value : []))
}

// ---------------------------------------------------------------- 导入
const picker = ref<HTMLInputElement | null>(null)
const fileName = ref('')
const content = ref<unknown>(null)
const mode = ref<ImportMode>('KEEP')
const enableRules = ref(false)
const result = ref<ImportResult | null>(null)
/** 服务端返回的报错 */
const serverError = ref('')
/** 本地就能看出的文件问题，存词条键以便随语言切换 */
const fileError = ref<'tooLarge' | 'notJson' | ''>('')
const error = computed(() => (fileError.value ? t(`configTransfer.${fileError.value}`) : serverError.value))
const loading = ref(false)
const applying = ref(false)
const filter = ref<ConfigAction | ''>('')
const page = ref(1)
const size = ref(10)
/** 选文件的次序：读得慢的旧文件不能盖掉后选的 */
let picked = 0
/** 预览每次占用服务端一个名额，同时只发一个；进行中又有变化时记下，做完再来一次，旧结果丢弃 */
let previewing = false
let again = false

const effective = computed(() => (result.value ? result.value.counts.CREATE + result.value.counts.UPDATE : 0))
/** 有问题的排最前，其余按处理结果分组，组内保持文件里的先后 */
const rows = computed<ConfigItem[]>(() => {
  const items = result.value?.items ?? []
  if (filter.value) return items.filter((i) => i.action === filter.value)
  return CONFIG_ACTIONS.flatMap((a) => items.filter((i) => i.action === a))
})
const visibleRows = computed(() => rows.value.slice((page.value - 1) * size.value, page.value * size.value))
watch([filter, result, size], () => (page.value = 1))

async function pick(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  // 清空后再选同一个文件也会触发 change
  input.value = ''
  if (!file) return
  const current = ++picked
  fileName.value = file.name
  content.value = null
  result.value = null
  serverError.value = ''
  fileError.value = ''
  loading.value = false
  if (file.size > MAX_FILE_BYTES) {
    fileError.value = 'tooLarge'
    return
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(await file.text())
  } catch {
    if (current === picked) fileError.value = 'notJson'
    return
  }
  if (current !== picked) return
  content.value = parsed
  await preview()
}

async function preview(): Promise<void> {
  if (content.value === null) return
  loading.value = true
  if (previewing) {
    again = true
    return
  }
  previewing = true
  serverError.value = ''
  let next: ImportResult | null = null
  let failure = ''
  try {
    next = await configTransferApi.preview({ file: content.value, mode: mode.value, enableRules: enableRules.value })
  } catch (e) {
    failure = problemMessage(e)
  }
  previewing = false
  if (again) {
    again = false
    // 期间换了文件而新文件还没读完时，由读完后的预览接手
    if (content.value !== null) return preview()
    loading.value = false
    return
  }
  loading.value = false
  if (content.value === null) return
  result.value = next
  serverError.value = failure
  filter.value = ''
}

// 说明文字由服务端按语言给出，切换语言也要重新取；已导入的结果不再预览，否则会显示成「不变」
watch([mode, enableRules, currentLocale], ([m, e], [oldMode, oldEnable]) => {
  if (applying.value) return
  if (!result.value?.applied || m !== oldMode || e !== oldEnable) void preview()
})

async function apply(): Promise<void> {
  const r = result.value
  if (!r) return
  try {
    await confirmAction(
      t(mode.value === 'OVERWRITE' ? 'configTransfer.confirmOverwrite' : 'configTransfer.confirmKeep', {
        create: r.counts.CREATE,
        update: r.counts.UPDATE,
      }),
      t('configTransfer.title'),
      { type: 'warning' },
    )
  } catch {
    return
  }
  applying.value = true
  try {
    result.value = await configTransferApi.apply({ file: content.value, mode: mode.value, enableRules: enableRules.value }, r.digest)
    ElMessage.success(t('configTransfer.done', { n: effective.value }))
  } catch (e) {
    ElMessage.error(problemMessage(e))
    if (problemCode(e) === 'CONFIG_PREVIEW_STALE') await preview()
  } finally {
    applying.value = false
  }
}
</script>

<template>
  <div>
    <PageHeader :title="$t('configTransfer.title')" :subtitle="$t('configTransfer.subtitle')" />

    <el-card shadow="never" class="block">
      <template #header>{{ $t('configTransfer.export') }}</template>
      <el-checkbox-group v-model="sections" data-test="config-sections">
        <el-checkbox v-for="s in CONFIG_SECTIONS" :key="s" :value="s">{{ $t(`configTransfer.section.${s}`) }}</el-checkbox>
      </el-checkbox-group>
      <div class="line">
        <el-select
          v-model="productKeys"
          multiple
          collapse-tags
          collapse-tags-tooltip
          clearable
          filterable
          :disabled="!productsApply"
          :placeholder="$t('configTransfer.allProducts')"
          class="products"
          data-test="config-products"
        >
          <el-option v-for="p in products" :key="p.productKey" :value="p.productKey" :label="p.name" />
        </el-select>
        <el-button type="primary" :icon="Download" :loading="exporting" :disabled="!sections.length" data-test="config-export" @click="exportFile">
          {{ $t('configTransfer.exportFile') }}
        </el-button>
      </div>
      <p class="cd-muted small">{{ $t('configTransfer.exportHint') }}</p>
    </el-card>

    <el-card shadow="never" class="block">
      <template #header>{{ $t('configTransfer.import') }}</template>
      <div class="line">
        <input ref="picker" type="file" accept=".json,application/json" hidden data-test="config-file" @change="pick" />
        <el-button :icon="FolderOpened" :disabled="applying" @click="picker?.click()">{{ $t('configTransfer.choose') }}</el-button>
        <span v-if="fileName" class="file">{{ fileName }}</span>
        <span v-if="result?.sourceTenant" class="cd-muted small">
          {{ $t('configTransfer.from', { tenant: result.sourceTenant, time: result.exportedAt ? formatDateTime(result.exportedAt) : '—' }) }}
        </span>
      </div>
      <div class="options">
        <span>{{ $t('configTransfer.existing') }}</span>
        <el-radio-group v-model="mode" :disabled="applying" data-test="config-mode">
          <el-radio value="KEEP">{{ $t('configTransfer.keep') }}</el-radio>
          <el-radio value="OVERWRITE">{{ $t('configTransfer.overwrite') }}</el-radio>
        </el-radio-group>
        <el-checkbox v-model="enableRules" :disabled="applying" data-test="config-enable-rules">{{ $t('configTransfer.enableRules') }}</el-checkbox>
      </div>
      <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon data-test="config-error" />

      <div v-if="content !== null && !error" v-loading="loading" class="preview">
        <template v-if="result">
          <el-alert v-if="result.applied" :title="$t('configTransfer.applied', { n: effective })" type="success" :closable="false" show-icon />
          <div class="line">
            <el-radio-group v-model="filter" size="small" data-test="config-filter">
              <el-radio-button value="">{{ $t('common.all') }} {{ result.items.length }}</el-radio-button>
              <el-radio-button v-for="a in CONFIG_ACTIONS.filter((x) => result!.counts[x])" :key="a" :value="a">
                {{ $t(`configTransfer.action.${a}`) }} {{ result.counts[a] }}
              </el-radio-button>
            </el-radio-group>
            <span class="grow" />
            <el-button v-if="!result.applied" type="primary" :loading="applying" :disabled="!effective || loading" data-test="config-apply" @click="apply">
              {{ effective ? $t('configTransfer.apply', { n: effective }) : $t('configTransfer.nothing') }}
            </el-button>
          </div>
          <el-table :data="visibleRows">
            <el-table-column :label="$t('configTransfer.type')" width="130">
              <template #default="{ row }">{{ $t(`configTransfer.typeName.${(row as ConfigItem).type}`) }}</template>
            </el-table-column>
            <el-table-column :label="$t('common.name')" min-width="180">
              <template #default="{ row }">
                {{ row.name ?? '—' }}
                <span v-if="row.key" class="cd-muted small key">{{ row.key }}</span>
              </template>
            </el-table-column>
            <el-table-column :label="$t('configTransfer.result')" width="120">
              <template #default="{ row }">
                <el-tag :type="TAG[row.action as ConfigAction]" size="small" disable-transitions>{{ $t(`configTransfer.action.${row.action as ConfigAction}`) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column :label="$t('configTransfer.detail')" min-width="300">
              <template #default="{ row }">
                <div v-for="(p, i) in (row as ConfigItem).problems" :key="`p${i}`" class="problem">
                  <template v-if="p.field">{{ p.field }}: </template>{{ p.message }}
                </div>
                <div v-for="(n, i) in (row as ConfigItem).notes" :key="`n${i}`" class="cd-muted">{{ n }}</div>
              </template>
            </el-table-column>
          </el-table>
          <el-pagination
            v-if="rows.length > 10"
            v-model:current-page="page"
            v-model:page-size="size"
            :total="rows.length"
            :page-sizes="[10, 20, 50, 100]"
            layout="total, sizes, prev, pager, next"
            class="pager"
          />
        </template>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.block {
  margin-bottom: var(--cd-space-3);
}
.line,
.options {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-3);
  margin: var(--cd-space-2) 0;
}
.products {
  width: 320px;
}
.small {
  font-size: 12px;
}
.key {
  margin-left: 4px;
}
.grow {
  flex: 1;
}
.preview {
  min-height: 80px;
}
.problem {
  color: var(--el-color-danger);
}
.pager {
  margin-top: var(--cd-space-3);
  justify-content: flex-end;
}
</style>
