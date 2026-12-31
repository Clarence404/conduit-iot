<script setup lang="ts">
/**
 * 产品列表页：服务端分页（useTable，默认每页 10 条）；支持新建、编辑、删除产品，行内按钮可直接进入产品详情的各个标签页，
 * 「设备（在线/总数）」点击进入产品详情的设备标签。首次加载显示骨架屏；没有产品时引导新建，加载失败时改为「加载失败，点击重试」。新建时可选解码器，编辑时不能改。「接入协议」（V1.1-D）用卡片选择，不保持连接的协议才显示离线时长。「节点类型」（V0.4-D）为直连设备 / 网关单选，产品下已有设备后只读并提示；列表以标签显示类型。只读身份（usePermission().canWrite 为 false）看不到新建、编辑、删除。
 */

import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { productApi } from '@/api/products'
import { codecApi } from '@/api/codecs'
import { problemMessage } from '@/api/errors'
import type { AccessProtocol, CodecView, NodeType, ProductView, SaveProductRequest } from '@/api/types'
import { formatCount, formatDateTime } from '@/utils/format'
import { codecDisplayName, codecLabel } from '@/utils/thingModel'
import { nodeTypeLabel } from '@/utils/gateway'
import { isCollected, isConnectionless, protocolLabel } from '@/utils/protocol'
import { PAGE_SIZES } from '@/utils/pagination'
import { t, useLocaleRef } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { tabQuery, type ProductTab } from '@/utils/productTabs'
import { useTable } from '@/composables/useTable'
import { usePermission } from '@/composables/usePermission'
import PageHeader from '@/components/PageHeader.vue'
import ProtocolPicker from '@/components/product/ProtocolPicker.vue'

/** 英文文字更长：部分列宽与表单标签宽在英文界面下加宽（中文布局不变） */
const locale = useLocaleRef()

const router = useRouter()
const { can } = usePermission()
const canWrite = computed(() => can('product.manage', true))

const codecs = ref<CodecView[]>([])
const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<ProductView>(
  (p, s) => productApi.list(p, s),
)

const dialogVisible = ref(false)
const editingKey = ref<string | null>(null)
const saving = ref(false)
const removing = ref(false)
/** 编辑的产品已有设备：节点类型只读 */
const nodeTypeLocked = ref(false)
const form = reactive({ name: '', description: '', codec: 'standard-json', nodeType: 'DIRECT' as NodeType, protocol: 'MQTT' as AccessProtocol, httpOfflineMinutes: 10 })

/** 加载解码器列表，用于新建表单的下拉和列表里的显示名称。 */
async function loadCodecs() {
  try {
    codecs.value = await codecApi.list()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 进入产品详情页并定位到指定标签（默认「基本信息」；默认标签不写入 ?tab=）。 */
function openDetail(row: ProductView, tab: ProductTab = 'basic') {
  void router.push({ name: 'product-detail', params: { productKey: row.productKey }, query: tabQuery({}, tab) })
}

/** 打开新建对话框，表单重置为默认值（解码器默认 standard-json）。 */
function openCreate() {
  editingKey.value = null
  form.name = ''
  form.description = ''
  form.codec = 'standard-json'
  form.nodeType = 'DIRECT'
  form.protocol = 'MQTT'
  form.httpOfflineMinutes = 10
  nodeTypeLocked.value = false
  dialogVisible.value = true
}

/** 打开编辑对话框并回填该产品；编辑时请求里不带 codec，保持不变。 */
function openEdit(row: ProductView) {
  editingKey.value = row.productKey
  form.name = row.name
  form.description = row.description ?? ''
  form.codec = row.codec
  form.nodeType = row.nodeType ?? 'DIRECT'
  form.protocol = row.protocol ?? 'MQTT'
  form.httpOfflineMinutes = row.httpOfflineMinutes ?? 10
  nodeTypeLocked.value = row.deviceCount > 0
  dialogVisible.value = true
}

/** 保存新建或编辑（由 editingKey 区分）。名称必填；保存中忽略重复点击；成功后关闭对话框并刷新列表。 */
async function save() {
  if (saving.value) return
  if (!form.name.trim()) {
    ElMessage.warning(t('product.list.nameRequired'))
    return
  }
  saving.value = true
  const req: SaveProductRequest = {
    name: form.name.trim(),
    description: form.description.trim() || null,
    protocol: form.nodeType === 'GATEWAY' ? 'MQTT' : form.protocol,
    httpOfflineMinutes: form.httpOfflineMinutes ?? 10,
  }
  try {
    if (editingKey.value) {
      // 已有设备的产品不传节点类型（服务端会以 409 NODE_TYPE_LOCKED 拒绝改变）
      await productApi.update(editingKey.value, nodeTypeLocked.value ? req : { ...req, nodeType: form.nodeType })
    } else {
      await productApi.create({ ...req, codec: form.codec, nodeType: form.nodeType })
    }
    dialogVisible.value = false
    ElMessage.success(t('common.saved'))
    await load()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    saving.value = false
  }
}

/** 删除产品：先确认再请求；成功后重新加载（删掉当前页最后一条时 useTable 自动退到上一页）。 */
async function remove(row: ProductView) {
  if (removing.value) return
  try {
    await confirmAction(t('product.list.deleteConfirm', { name: row.name }), t('product.list.deleteTitle'), { type: 'warning' })
  } catch {
    return
  }
  removing.value = true
  try {
    await productApi.remove(row.productKey)
    ElMessage.success(t('common.deleted'))
    await load()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    removing.value = false
  }
}

onMounted(() => {
  void load()
  void loadCodecs()
})
</script>

<template>
  <div>
    <PageHeader :title="$t('product.list.title')" :subtitle="$t('product.list.subtitle')">
      <template v-if="canWrite" #actions>
        <el-button type="primary" :icon="Plus" @click="openCreate">{{ $t('product.list.create') }}</el-button>
      </template>
    </PageHeader>

    <div class="cd-panel">
      <el-skeleton v-if="!loaded" :rows="5" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items">
          <el-table-column :label="$t('common.name')" min-width="200">
            <template #default="{ row }">
              <router-link :to="{ name: 'product-detail', params: { productKey: row.productKey } }">{{ row.name }}</router-link>
              <div v-if="row.description" class="cd-muted">{{ row.description }}</div>
            </template>
          </el-table-column>
          <el-table-column prop="productKey" :label="$t('product.list.productKey')" width="190" />
          <el-table-column :label="$t('product.list.nodeType')" :width="locale === 'en' ? 140 : 100">
            <template #default="{ row }">
              <el-tag data-test="node-type" :type="row.nodeType === 'GATEWAY' ? 'warning' : 'info'" size="small" disable-transitions>{{ nodeTypeLabel(row.nodeType) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="$t('product.protocol.label')" :width="locale === 'en' ? 140 : 100">
            <template #default="{ row }"><span data-test="protocol">{{ protocolLabel(row.protocol) }}</span></template>
          </el-table-column>
          <el-table-column :label="$t('product.list.codec')" width="120">
            <template #default="{ row }">{{ codecLabel(codecs, row.codec) }}</template>
          </el-table-column>
          <el-table-column prop="propertyCount" :label="$t('product.list.propertyCount')" :width="locale === 'en' ? 110 : 90" />
          <el-table-column :label="$t('product.list.deviceCount')" :width="locale === 'en' ? 190 : 150">
            <template #default="{ row }">
              <router-link
                class="device-count"
                :to="{ name: 'product-detail', params: { productKey: row.productKey }, query: tabQuery({}, 'devices') }"
              >{{ formatCount(row.onlineCount) }} / {{ row.deviceCount }}</router-link>
            </template>
          </el-table-column>
          <el-table-column :label="$t('common.createdAt')" width="180">
            <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column :label="$t('common.actions')" :width="locale === 'en' ? 290 : 230" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" @click="openDetail(row)">{{ $t('product.list.detail') }}</el-button>
              <el-button link type="primary" @click="openDetail(row, 'model')">{{ $t('product.list.thingModel') }}</el-button>
              <el-button v-if="canWrite" link type="primary" @click="openEdit(row)">{{ $t('common.edit') }}</el-button>
              <el-button v-if="canWrite" link type="danger" @click="remove(row)">{{ $t('common.delete') }}</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" :description="$t('common.loadFailed')">
              <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
            </el-empty>
            <el-empty v-else :description="canWrite ? $t('product.list.emptyWritable') : $t('product.list.empty')">
              <el-button v-if="canWrite" type="primary" @click="openCreate">{{ $t('product.list.create') }}</el-button>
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
    </div>

    <el-dialog
      v-model="dialogVisible"
      :title="editingKey ? $t('product.list.edit') : $t('product.list.create')"
      width="min(640px, 92vw)"
      :close-on-click-modal="false"
    >
      <el-form :label-width="locale === 'en' ? '130px' : '110px'" @submit.prevent="save">
        <el-form-item :label="$t('common.name')" required>
          <el-input v-model="form.name" maxlength="128" />
        </el-form-item>
        <el-form-item :label="$t('common.description')">
          <el-input v-model="form.description" type="textarea" maxlength="512" />
        </el-form-item>
        <el-form-item :label="$t('product.list.nodeType')">
          <el-radio-group v-model="form.nodeType" data-test="node-type-radio" :disabled="nodeTypeLocked">
            <el-radio value="DIRECT">{{ $t('product.enums.nodeType.DIRECT') }}</el-radio>
            <el-radio value="GATEWAY">{{ $t('product.enums.nodeType.GATEWAY') }}</el-radio>
          </el-radio-group>
          <div v-if="nodeTypeLocked" class="cd-muted hint">{{ $t('product.list.nodeTypeLocked') }}</div>
          <div v-else class="cd-muted hint">{{ $t('product.list.nodeTypeHint') }}</div>
        </el-form-item>
        <el-form-item :label="$t('product.protocol.label')">
          <ProtocolPicker v-model="form.protocol" :gateway="form.nodeType === 'GATEWAY'" />
          <div v-if="form.nodeType !== 'GATEWAY' && isCollected(form.protocol)" class="cd-muted hint">{{ $t('product.protocol.collectedHint') }}</div>
        </el-form-item>
        <el-form-item v-if="form.nodeType !== 'GATEWAY' && isConnectionless(form.protocol)" :label="$t('product.list.httpOffline')">
          <el-input-number v-model="form.httpOfflineMinutes" data-test="http-offline" :min="1" :max="1440" :precision="0" />
          <span class="cd-muted unit">{{ $t('product.list.minutes') }}</span>
          <div class="cd-muted hint">{{ $t('product.list.httpOfflineHint') }}</div>
        </el-form-item>
        <el-form-item v-if="!editingKey" :label="$t('product.list.codec')">
          <el-select v-model="form.codec">
            <el-option v-for="c in codecs" :key="c.name" :label="codecDisplayName(c.name, c.displayName)" :value="c.name" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ $t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="save">{{ $t('common.save') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.unit {
  margin-left: var(--cd-space-2);
}
.hint {
  flex-basis: 100%;
  line-height: 1.4;
  margin-top: var(--cd-space-1);
}
</style>
