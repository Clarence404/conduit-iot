<script setup lang="ts">
/**
 * 设备批量导入对话框（V0.4-B spec 3）：选产品 → 下载模板 → 选择 CSV → 自动预览（合格数、行错误表格、前 20 行）→「导入 N 台」。
 * - 预览与提交都把文件原样交给服务端（POST /api/v1/device-imports），校验全部在服务端；有任一行错误时「导入」禁用，
 *   提交时服务端仍报 IMPORT_INVALID 则把行错误显示在同一张表里，整批不创建。
 * - 提交成功后显示结果并自动下载一次密钥 CSV（浏览器内生成，见 utils/keysCsv），另有「再次下载」；
 *   明文密钥只在这一次响应里出现，关闭对话框前确认「密钥只显示这一次，关闭后无法再查看」。
 * - 换产品或换文件都重新预览；只有最后一次预览的结果能写入页面。成功导入后发出 imported，由父组件刷新列表。
 */
import { computed, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { deviceImportApi } from '@/api/deviceImports'
import { importRowErrors, problemCode, problemMessage } from '@/api/errors'
import type { ImportPreview, ImportResult, ImportRowError, ProductView } from '@/api/types'
import { buildKeysCsv, importTemplateCsv, keysCsvFilename } from '@/utils/keysCsv'
import { downloadText } from '@/utils/download'
import { createRequestSeq } from '@/utils/requestSeq'

const props = defineProps<{ products: ProductView[]; defaultProductKey?: string }>()
const visible = defineModel<boolean>({ required: true })
const emit = defineEmits<{ imported: [count: number] }>()

/** 关闭前的提示：明文密钥不会再出现 */
const CLOSE_WARNING = '密钥只显示这一次，关闭后无法再查看。请确认已保存下载的密钥文件。'

const productKey = ref('')
const file = ref<File | null>(null)
const fileInput = ref<HTMLInputElement | null>(null)
const preview = ref<ImportPreview | null>(null)
const errors = ref<ImportRowError[]>([])
/** 请求级错误（未知列、文件过大、并发冲突等）的中文说明 */
const requestError = ref('')
const previewing = ref(false)
const submitting = ref(false)
const result = ref<ImportResult | null>(null)
const previewSeq = createRequestSeq()

const productName = computed(() => props.products.find((p) => p.productKey === productKey.value)?.name ?? productKey.value)
/** 可以提交：已预览、没有行错误与请求级错误、至少一行合格 */
const canSubmit = computed(
  () => preview.value !== null && errors.value.length === 0 && !requestError.value && preview.value.valid > 0 && !previewing.value,
)

/** 丢弃文件、预览与导入结果（含明文密钥） */
function clearState() {
  file.value = null
  preview.value = null
  errors.value = []
  requestError.value = ''
  result.value = null
  if (fileInput.value) fileInput.value.value = ''
}

/**
 * 打开时回到初始状态，产品默认取父组件给的产品或第一个产品；关闭动画结束（el-dialog 的 closed）时再清一次，
 * 明文密钥不在对话框关闭后继续留在组件状态里（不在关闭瞬间清，避免关闭动画中界面跳回导入表单）。
 */
watch(
  visible,
  (open) => {
    if (!open) return
    productKey.value = props.defaultProductKey || props.products[0]?.productKey || ''
    clearState()
  },
  { immediate: true },
)

/** 下载导入模板（表头 + 两行中文示例） */
function downloadTemplate() {
  downloadText('设备导入模板.csv', importTemplateCsv())
}

/** 选择文件后自动预览 */
async function onFileChange(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0] ?? null
  await runPreview()
}

/** 换产品：已选文件按新产品重新预览 */
function onProductChange() {
  void runPreview()
}

/** 预览所选文件：成功时显示合格数、行错误与前 20 行；请求级错误显示中文说明。迟到的旧结果被丢弃 */
async function runPreview() {
  preview.value = null
  errors.value = []
  requestError.value = ''
  if (!file.value || !productKey.value) return
  const id = previewSeq.next()
  previewing.value = true
  try {
    const res = await deviceImportApi.preview(productKey.value, file.value)
    if (!previewSeq.isLatest(id)) return
    preview.value = res
    errors.value = res.errors
  } catch (e) {
    if (!previewSeq.isLatest(id)) return
    requestError.value = problemMessage(e)
  } finally {
    if (previewSeq.isLatest(id)) previewing.value = false
  }
}

/** 下载本次导入的密钥文件 */
function downloadKeys() {
  if (result.value) downloadText(keysCsvFilename(productName.value), buildKeysCsv(result.value.devices))
}

/**
 * 整批导入：成功后显示结果并自动下载一次密钥文件；IMPORT_INVALID 把行错误放进错误表；
 * DEVICE_KEY_CONFLICT（并发占用）等请求级错误显示中文并要求重新预览。
 */
async function submit() {
  if (!canSubmit.value || submitting.value || !file.value) return
  submitting.value = true
  try {
    result.value = await deviceImportApi.commit(productKey.value, file.value)
    downloadKeys()
    emit('imported', result.value.created)
  } catch (e) {
    const rows = importRowErrors(e)
    if (rows.length > 0) {
      errors.value = rows
    } else {
      requestError.value = problemCode(e) === 'DEVICE_KEY_CONFLICT' ? `${problemMessage(e)}（请重新选择文件预览）` : problemMessage(e)
    }
  } finally {
    submitting.value = false
  }
}

/** 关闭：已经显示过密钥时先确认，用户取消则留在对话框 */
async function close() {
  if (result.value) {
    try {
      await ElMessageBox.confirm(CLOSE_WARNING, '关闭导入结果', { type: 'warning', confirmButtonText: '已保存，关闭', cancelButtonText: '返回' })
    } catch {
      return
    }
  }
  visible.value = false
}

/** el-dialog 的关闭拦截（右上角 ×、Esc）：走同一个确认 */
function beforeClose() {
  void close()
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="批量导入设备"
    width="min(760px, 94vw)"
    :close-on-click-modal="false"
    :before-close="beforeClose"
    @closed="clearState"
  >
    <template v-if="!result">
      <el-form label-width="80px" @submit.prevent>
        <el-form-item label="产品" required>
          <el-select v-model="productKey" class="product" @change="onProductChange">
            <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
          </el-select>
        </el-form-item>
        <el-form-item label="CSV 文件" required>
          <input ref="fileInput" type="file" accept=".csv,text/csv" @change="onFileChange" />
          <el-button link type="primary" data-test="download-template" class="template" @click="downloadTemplate">下载模板</el-button>
        </el-form-item>
      </el-form>
      <p class="cd-muted note">
        列：name（必填）、siteCode（空 = 默认站点）、assetCode、deviceKey（空 = 平台生成；4～32 位字母数字及 _ . -，不能以 conduit 开头）、gatewayKey（可选，填网关的设备 Key，导入后即绑定为该网关的子设备；网关须已存在）。最多 1000 行，文件不超过 1 MiB。
      </p>

      <div v-loading="previewing" class="preview">
        <el-alert v-if="requestError" data-test="import-error" type="error" show-icon :closable="false" :title="requestError" />
        <template v-else-if="preview">
          <p data-test="import-summary" class="summary">
            共 {{ preview.total }} 行，{{ preview.valid }} 行合格<span v-if="errors.length > 0" class="error">，{{ errors.length }} 处错误，修正后重新选择文件</span>
          </p>
        </template>
        <el-table v-if="errors.length > 0" data-test="import-errors" :data="errors" size="small" max-height="240" class="errors">
          <el-table-column prop="row" label="行号" width="80" />
          <el-table-column prop="column" label="列" width="120" />
          <el-table-column prop="message" label="说明" min-width="240" />
        </el-table>
        <el-table v-if="preview && preview.preview.length > 0" data-test="import-preview" :data="preview.preview" size="small" max-height="240">
          <el-table-column prop="row" label="行号" width="70" />
          <el-table-column prop="name" label="名称" min-width="180" />
          <el-table-column label="站点" width="130">
            <template #default="{ row }">{{ row.siteCode ?? '默认站点' }}</template>
          </el-table-column>
          <el-table-column label="资产" width="130">
            <template #default="{ row }">{{ row.assetCode ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="设备 Key" min-width="150">
            <template #default="{ row }">{{ row.deviceKey ?? '平台生成' }}</template>
          </el-table-column>
        </el-table>
        <p v-if="preview && preview.total > preview.preview.length" class="cd-muted">仅显示前 {{ preview.preview.length }} 行。</p>
        <p v-if="!file && !requestError" class="cd-muted">选择文件后自动校验预览，不会创建设备。</p>
      </div>
    </template>

    <div v-else data-test="import-result">
      <el-result icon="success" :title="`已导入 ${result.created} 台设备`" sub-title="密钥文件已自动下载。" />
      <el-alert type="warning" show-icon :closable="false" title="密钥只显示这一次，关闭后无法再查看，请立即保存密钥文件并妥善保管。" />
    </div>

    <template #footer>
      <template v-if="!result">
        <el-button @click="close">取消</el-button>
        <el-button data-test="import-submit" type="primary" :loading="submitting" :disabled="!canSubmit" @click="submit">
          导入 {{ preview?.valid ?? 0 }} 台
        </el-button>
      </template>
      <template v-else>
        <el-button data-test="download-again" @click="downloadKeys">再次下载</el-button>
        <el-button data-test="import-done" type="primary" @click="close">完成</el-button>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
.product {
  width: 280px;
}
.template {
  margin-left: var(--cd-space-3);
}
.note {
  margin: 0 0 var(--cd-space-3);
}
.preview {
  min-height: 48px;
}
.summary {
  margin: 0 0 var(--cd-space-2);
}
.error {
  color: var(--el-color-danger);
}
.errors {
  margin-bottom: var(--cd-space-3);
}
</style>
