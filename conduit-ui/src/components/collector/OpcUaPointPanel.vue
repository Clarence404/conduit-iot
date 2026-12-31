<script setup lang="ts">
/**
 * OPC UA 点表（V1.1-C）：每个测点读服务器上的哪个节点。与 Modbus 点表同样的编辑方式：直接在表格里改，最后一起保存；
 * 另可浏览服务器选点。CSV 导入与浏览选点都只填进表格，确认后才保存。
 */
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus, Search } from '@element-plus/icons-vue'
import { opcuaApi, type NodeSpec } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import type { PropertyView } from '@/api/types'
import { t } from '@/i18n'
import { downloadText } from '@/utils/download'
import { nodesCsv, normalizeNode, opcuaCollectable, parseNodesCsv, PLACEHOLDER, scalable } from '@/utils/opcua'
import OpcUaBrowseDialog from './OpcUaBrowseDialog.vue'

const props = defineProps<{ productKey: string; properties: PropertyView[]; canWrite: boolean }>()
const emit = defineEmits<{ saved: [count: number] }>()

type Row = NodeSpec & { key: number }

const rows = ref<Row[]>([])
const saved = ref('[]')
const loaded = ref(false)
const failed = ref(false)
const saving = ref(false)
const browsing = ref(false)
const fileInput = ref<HTMLInputElement>()
let nextKey = 1

const options = computed(() => props.properties.filter(opcuaCollectable))
const names = computed(() => new Map(props.properties.map((p) => [p.identifier, p])))
const used = computed(() => new Set(rows.value.map((r) => r.property)))
const current = computed(() => rows.value.map(normalizeNode))
const dirty = computed(() => JSON.stringify(current.value) !== saved.value)

function show(points: NodeSpec[]) {
  rows.value = points.map((p) => ({ ...p, key: nextKey++ }))
}

async function load() {
  try {
    const points = await opcuaApi.points(props.productKey)
    show(points)
    saved.value = JSON.stringify(points.map(normalizeNode))
    failed.value = false
  } catch (e) {
    failed.value = true
    ElMessage.error(problemMessage(e))
  } finally {
    loaded.value = true
  }
}

function add() {
  const property = options.value.find((p) => !used.value.has(p.identifier))
  if (!property) {
    ElMessage.warning(t('collector.points.allUsed'))
    return
  }
  rows.value.push({ key: nextKey++, property: property.identifier, node: '', scale: null, offset: null })
}

function addPicked(points: NodeSpec[]) {
  points.forEach((p) => rows.value.push({ ...p, key: nextKey++ }))
  ElMessage.success(t('collector.opcua.browse.added', { count: points.length }, points.length))
}

async function save() {
  if (saving.value) return
  const empty = current.value.find((p) => !p.node)
  if (empty) {
    ElMessage.warning(t('collector.opcua.points.nodeRequired', { name: names.value.get(empty.property)?.name ?? empty.property }))
    return
  }
  saving.value = true
  try {
    const points = await opcuaApi.savePoints(props.productKey, current.value)
    show(points)
    saved.value = JSON.stringify(points.map(normalizeNode))
    emit('saved', points.length)
    ElMessage.success(t('collector.points.saved'))
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    saving.value = false
  }
}

async function importFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  try {
    const points = parseNodesCsv(await file.text())
    show(points)
    ElMessage.success(t('collector.points.imported', { count: points.length }, points.length))
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

function exportFile() {
  downloadText(`opcua-${props.productKey}.csv`, nodesCsv(current.value))
}

onMounted(load)
defineExpose({ rows, add, addPicked, save, dirty })
</script>

<template>
  <div>
    <div class="toolbar">
      <span class="cd-muted intro">{{ $t('collector.opcua.points.intro', { placeholder: PLACEHOLDER }) }}</span>
      <span class="buttons">
        <template v-if="canWrite">
          <input ref="fileInput" type="file" accept=".csv,text/csv" hidden data-test="nodes-file" @change="importFile" />
          <el-button @click="fileInput?.click()">{{ $t('collector.points.import') }}</el-button>
        </template>
        <el-button @click="exportFile">{{ $t('collector.points.export') }}</el-button>
        <template v-if="canWrite">
          <el-button :icon="Plus" @click="add">{{ $t('collector.points.add') }}</el-button>
          <el-button type="primary" :icon="Search" @click="browsing = true">{{ $t('collector.opcua.points.browse') }}</el-button>
        </template>
      </span>
    </div>

    <el-skeleton v-if="!loaded" :rows="3" animated />
    <template v-else>
      <el-table :data="rows" row-key="key" size="small" data-test="nodes-table">
        <el-table-column :label="$t('collector.points.property')" min-width="180">
          <template #default="{ row }">
            <el-select v-if="canWrite" v-model="row.property" filterable size="small">
              <el-option
                v-for="p in options"
                :key="p.identifier"
                :value="p.identifier"
                :label="`${p.name} (${p.identifier})`"
                :disabled="used.has(p.identifier) && p.identifier !== row.property"
              />
            </el-select>
            <template v-else>{{ names.get(row.property)?.name ?? row.property }} <span class="cd-muted">{{ row.property }}</span></template>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.opcua.points.node')" min-width="360">
          <template #default="{ row }">
            <el-input v-if="canWrite" v-model="row.node" size="small" maxlength="1024" :placeholder="$t('collector.opcua.points.nodePlaceholder')" />
            <code v-else class="node">{{ row.node }}</code>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.points.scale')" width="110">
          <template #default="{ row }">
            <template v-if="!scalable(names.get(row.property))">—</template>
            <el-input-number v-else-if="canWrite" v-model="row.scale" :controls="false" size="small" placeholder="1" class="fill" />
            <template v-else>{{ row.scale ?? 1 }}</template>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.points.offset')" width="110">
          <template #default="{ row }">
            <template v-if="!scalable(names.get(row.property))">—</template>
            <el-input-number v-else-if="canWrite" v-model="row.offset" :controls="false" size="small" placeholder="0" class="fill" />
            <template v-else>{{ row.offset ?? 0 }}</template>
          </template>
        </el-table-column>
        <el-table-column v-if="canWrite" :label="$t('common.actions')" width="80" fixed="right">
          <template #default="{ $index }">
            <el-button link type="danger" @click="rows.splice($index, 1)">{{ $t('common.delete') }}</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="failed" :description="$t('common.loadFailed')" :image-size="64">
            <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
          </el-empty>
          <el-empty v-else :description="$t('collector.opcua.points.empty')" :image-size="64">
            <el-button v-if="canWrite" type="primary" @click="browsing = true">{{ $t('collector.opcua.points.browse') }}</el-button>
          </el-empty>
        </template>
      </el-table>
      <div v-if="canWrite && dirty" class="save-bar" data-test="save-bar">
        <span class="cd-muted">{{ $t('collector.points.unsaved') }}</span>
        <span class="buttons">
          <el-button @click="load">{{ $t('collector.points.discard') }}</el-button>
          <el-button type="primary" :loading="saving" @click="save">{{ $t('common.save') }}</el-button>
        </span>
      </div>
    </template>
    <OpcUaBrowseDialog v-if="canWrite" v-model="browsing" :product-key="productKey" :properties="options" :used="used" @add="addPicked" />
  </div>
</template>

<style scoped>
.toolbar,
.save-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-3);
  margin-bottom: var(--cd-space-3);
}
.intro {
  flex: 1 1 320px;
}
.save-bar {
  position: sticky;
  bottom: 0;
  margin: var(--cd-space-3) 0 0;
  padding: var(--cd-space-3);
  background: var(--el-bg-color);
  border-top: 1px solid var(--el-border-color-light);
}
.buttons {
  display: flex;
  flex-wrap: wrap;
  gap: var(--cd-space-2);
}
.buttons :deep(.el-button + .el-button) {
  margin-left: 0;
}
.node {
  overflow-wrap: anywhere;
}
.fill {
  width: 100%;
}
</style>
