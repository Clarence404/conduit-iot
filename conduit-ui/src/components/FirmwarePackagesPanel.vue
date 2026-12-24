<script setup lang="ts">
/**
 * 产品详情「固件」标签（V0.4-C spec 7，?tab=firmware）：本产品的固件包列表与上传、删除。
 * - 列表：useTable 服务端分页（每页 10 条，按上传时间倒序），列为版本、文件名、大小、SHA-256 前 12 位（可复制全文）、签名有无、上传人、上传时间。
 * - 写操作（canWrite 即 product.manage 时才渲染，只读身份隐藏而不是禁用）：「上传固件」打开 FirmwareUploadDialog，成功后重新加载；
 *   删除先确认，被进行中的升级引用时服务端返回 409 PACKAGE_IN_USE，显示提示。
 *   「操作」列固定在表格右侧：列多、窗口窄时不必横向滚动才能找到「删除」。
 * - 删除已结束升级引用的包照常进行，升级记录保留目标版本。
 */
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { DocumentCopy } from '@element-plus/icons-vue'
import { firmwareApi } from '@/api/ota'
import { problemCode, problemMessage } from '@/api/errors'
import type { FirmwarePackageView } from '@/api/types'
import { copyText } from '@/utils/clipboard'
import { formatDateTime } from '@/utils/format'
import { formatBytes, otaErrorText, shortSha } from '@/utils/ota'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import FirmwareUploadDialog from './FirmwareUploadDialog.vue'

const props = defineProps<{ productKey: string; canWrite: boolean }>()

const uploadVisible = ref(false)
const deleting = ref<number | null>(null)

const { items, total, page, size, loading, loaded, failed, load, search, onSizeChange, onPageChange } = useTable<FirmwarePackageView>((p, s) =>
  firmwareApi.list(props.productKey, p, s),
)
onMounted(() => void load())

/** 复制 SHA-256 全文 */
async function copySha(row: FirmwarePackageView) {
  if (await copyText(row.sha256)) ElMessage.success(t('firmware.packages.shaCopied'))
  else ElMessage.warning(t('common.copyFailed'))
}

/** 删除固件包：确认后删除并重新加载；被进行中的升级引用时提示原因 */
async function remove(row: FirmwarePackageView) {
  try {
    await confirmAction(
      t('firmware.packages.deleteConfirm', { version: row.version, fileName: row.fileName }),
      t('firmware.packages.deleteTitle'),
      { type: 'warning', confirmButtonText: t('common.delete') },
    )
  } catch {
    return
  }
  deleting.value = row.id
  try {
    await firmwareApi.remove(props.productKey, row.id)
    ElMessage.success(t('common.deleted'))
    await load()
  } catch (e) {
    ElMessage.error(otaErrorText(problemCode(e)) ?? problemMessage(e))
  } finally {
    deleting.value = null
  }
}

/** 上传成功：回到第一页看到新包 */
function onUploaded() {
  ElMessage.success(t('firmware.packages.uploaded'))
  void search()
}
</script>

<template>
  <div class="firmware">
    <div class="toolbar">
      <span class="cd-muted">{{ $t('firmware.packages.intro') }}</span>
      <el-button v-if="canWrite" type="primary" @click="uploadVisible = true">{{ $t('firmware.packages.upload') }}</el-button>
    </div>

    <el-skeleton v-if="!loaded" :rows="3" animated />
    <template v-else>
      <el-table v-loading="loading" data-test="package-table" :data="items" size="small">
        <el-table-column prop="version" :label="$t('firmware.packages.version')" min-width="110" />
        <el-table-column :label="$t('firmware.packages.fileName')" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.fileName }}</template>
        </el-table-column>
        <el-table-column :label="$t('firmware.packages.size')" width="110">
          <template #default="{ row }">{{ formatBytes(row.size) }}</template>
        </el-table-column>
        <el-table-column label="SHA-256" width="170">
          <template #default="{ row }">
            <span class="mono" :title="row.sha256">{{ shortSha(row.sha256) }}</span>
            <el-button link data-test="copy-sha" :aria-label="$t('firmware.packages.copySha')" @click="copySha(row)">
              <el-icon><DocumentCopy /></el-icon>
            </el-button>
          </template>
        </el-table-column>
        <el-table-column :label="$t('firmware.packages.signature')" width="150">
          <template #default="{ row }">{{ row.sign ? $t('firmware.packages.signed', { alg: row.signAlg ?? '—' }) : $t('firmware.packages.unsigned') }}</template>
        </el-table-column>
        <el-table-column :label="$t('firmware.packages.note')" min-width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ row.description ?? '—' }}</template>
        </el-table-column>
        <el-table-column :label="$t('firmware.packages.uploader')" min-width="110">
          <template #default="{ row }">{{ row.createdByName ?? '—' }}</template>
        </el-table-column>
        <el-table-column :label="$t('firmware.packages.uploadedAt')" width="170">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column v-if="canWrite" :label="$t('common.actions')" width="90" fixed="right">
          <template #default="{ row }">
            <el-button link type="danger" data-test="delete-package" :loading="deleting === row.id" @click="remove(row)">{{ $t('common.delete') }}</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="failed" :description="$t('common.loadFailed')" :image-size="64">
            <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
          </el-empty>
          <el-empty v-else :description="canWrite ? $t('firmware.packages.emptyWritable') : $t('firmware.packages.empty')" :image-size="64">
            <el-button v-if="canWrite" type="primary" @click="uploadVisible = true">{{ $t('firmware.packages.upload') }}</el-button>
          </el-empty>
        </template>
      </el-table>
      <el-pagination
        v-model:current-page="page"
        v-model:page-size="size"
        class="cd-pager"
        layout="total, sizes, prev, pager, next"
        :page-sizes="PAGE_SIZES"
        :total="total"
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </template>

    <FirmwareUploadDialog v-model="uploadVisible" :product-key="productKey" @uploaded="onUploaded" />
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-2);
  margin-bottom: var(--cd-space-3);
}
.mono {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
  margin-right: var(--cd-space-1);
}
</style>
