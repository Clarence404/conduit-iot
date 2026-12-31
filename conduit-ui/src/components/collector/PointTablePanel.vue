<script setup lang="ts">
/**
 * Modbus 点表（V1.1-B）：每个测点从哪个寄存器读、怎么换算。
 * 直接在表格里改，最后一起保存（整份替换）；有没保存的修改时显示保存条。CSV 导入只填进表格，确认后才保存。
 * 只读身份看到的是文字而不是输入框。测点下拉只列能采集的（不含文本与计算字段）。
 */
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { collectorApi, type PointSpec } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import type { PropertyView } from '@/api/types'
import { t } from '@/i18n'
import { downloadText } from '@/utils/download'
import {
  AREA_LABELS, AREAS, BYTE_ORDERS, collectable, hasByteOrder, isBitArea, manualAddress, normalizePoint, parsePointsCsv,
  pointsCsv, TYPE_LABELS, TYPES,
} from '@/utils/modbus'

const props = defineProps<{ productKey: string; properties: PropertyView[]; canWrite: boolean }>()
const emit = defineEmits<{ saved: [count: number] }>()

/** 表格里的一行；key 只用来区分行 */
type Row = PointSpec & { key: number }

const rows = ref<Row[]>([])
const saved = ref('[]')
const loaded = ref(false)
const failed = ref(false)
const saving = ref(false)
const fileInput = ref<HTMLInputElement>()
let nextKey = 1

const options = computed(() => props.properties.filter(collectable))
const names = computed(() => new Map(props.properties.map((p) => [p.identifier, p])))
const used = computed(() => new Set(rows.value.map((r) => r.property)))
const current = computed(() => rows.value.map(normalizePoint))
const dirty = computed(() => JSON.stringify(current.value) !== saved.value)

function show(points: PointSpec[]) {
  rows.value = points.map((p) => ({ ...p, key: nextKey++ }))
}

/** 读取已保存的点表；放弃修改也走这里 */
async function load() {
  try {
    const points = await collectorApi.points(props.productKey)
    show(points)
    saved.value = JSON.stringify(points.map(normalizePoint))
    failed.value = false
  } catch (e) {
    failed.value = true
    ElMessage.error(problemMessage(e))
  } finally {
    loaded.value = true
  }
}

/** 添加一行：取第一个还没配的测点，地址接在上一行后面 */
function add() {
  const property = options.value.find((p) => !used.value.has(p.identifier))
  if (!property) {
    ElMessage.warning(t('collector.points.allUsed'))
    return
  }
  const last = rows.value.at(-1)
  const width = last && !isBitArea(last.area) ? (/64$/.test(last.dataType ?? '') ? 4 : /32$/.test(last.dataType ?? '') ? 2 : 1) : 1
  rows.value.push({
    key: nextKey++,
    property: property.identifier,
    area: last?.area ?? (property.dataType === 'BOOL' ? 'COIL' : 'HOLDING_REGISTER'),
    address: last ? last.address + width : 0,
    dataType: last?.dataType ?? (property.dataType === 'BOOL' ? 'BIT' : 'INT16'),
    byteOrder: last?.byteOrder ?? null,
    bit: null,
    scale: null,
    offset: null,
  })
}

async function save() {
  if (saving.value) return
  saving.value = true
  try {
    const points = await collectorApi.savePoints(props.productKey, current.value)
    show(points)
    saved.value = JSON.stringify(points.map(normalizePoint))
    emit('saved', points.length)
    ElMessage.success(t('collector.points.saved'))
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    saving.value = false
  }
}

/** 导入 CSV：替换表格内容，不直接保存 */
async function importFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  try {
    const points = parsePointsCsv(await file.text())
    show(points)
    ElMessage.success(t('collector.points.imported', { count: points.length }, points.length))
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

function exportFile() {
  downloadText(`modbus-${props.productKey}.csv`, pointsCsv(current.value))
}

const propertyText = (id: string) => names.value.get(id)?.name ?? id

onMounted(load)
defineExpose({ rows, add, save, dirty })
</script>

<template>
  <div>
    <div class="toolbar">
      <span class="cd-muted">{{ $t('collector.points.intro') }}</span>
      <span class="buttons">
        <template v-if="canWrite">
          <input ref="fileInput" type="file" accept=".csv,text/csv" hidden data-test="points-file" @change="importFile" />
          <el-button @click="fileInput?.click()">{{ $t('collector.points.import') }}</el-button>
        </template>
        <el-button @click="exportFile">{{ $t('collector.points.export') }}</el-button>
        <el-button v-if="canWrite" type="primary" :icon="Plus" @click="add">{{ $t('collector.points.add') }}</el-button>
      </span>
    </div>

    <el-skeleton v-if="!loaded" :rows="3" animated />
    <template v-else>
      <el-table :data="rows" row-key="key" size="small" data-test="points-table">
        <el-table-column :label="$t('collector.points.property')" min-width="170">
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
            <template v-else>{{ propertyText(row.property) }} <span class="cd-muted">{{ row.property }}</span></template>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.points.area')" width="150">
          <template #default="{ row }">
            <el-select v-if="canWrite" v-model="row.area" size="small">
              <el-option v-for="a in AREAS" :key="a" :value="a" :label="AREA_LABELS[a]" />
            </el-select>
            <template v-else>{{ AREA_LABELS[(row as Row).area] }}</template>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.points.address')" width="190">
          <template #default="{ row }">
            <el-input-number v-if="canWrite" v-model="row.address" :min="0" :max="65535" :precision="0" :controls="false" size="small" class="address" />
            <template v-else>{{ row.address }}</template>
            <span class="cd-muted manual">({{ manualAddress(row.area, row.address ?? 0) }})</span>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.points.type')" width="230">
          <template #default="{ row }">
            <template v-if="isBitArea(row.area)">—</template>
            <template v-else-if="canWrite">
              <el-select v-model="row.dataType" size="small" class="type">
                <el-option v-for="x in TYPES" :key="x" :value="x" :label="TYPE_LABELS[x]" />
              </el-select>
              <el-input-number
                v-if="row.dataType === 'BIT'"
                v-model="row.bit"
                :min="0"
                :max="15"
                :precision="0"
                :controls="false"
                size="small"
                class="bit"
                :placeholder="$t('collector.points.bit')"
              />
            </template>
            <template v-else>{{ TYPE_LABELS[(row as Row).dataType ?? 'INT16'] }}{{ row.dataType === 'BIT' ? ` #${row.bit}` : '' }}</template>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.points.byteOrder')" width="110">
          <template #default="{ row }">
            <template v-if="!hasByteOrder(row)">—</template>
            <el-select v-else-if="canWrite" :model-value="row.byteOrder ?? 'ABCD'" size="small" @update:model-value="(v: PointSpec['byteOrder']) => (row.byteOrder = v === 'ABCD' ? null : v)">
              <el-option v-for="o in BYTE_ORDERS" :key="o" :value="o" :label="o" />
            </el-select>
            <template v-else>{{ row.byteOrder ?? 'ABCD' }}</template>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.points.scale')" width="100">
          <template #default="{ row }">
            <template v-if="names.get(row.property)?.dataType === 'BOOL'">—</template>
            <el-input-number v-else-if="canWrite" v-model="row.scale" :controls="false" size="small" placeholder="1" class="fill" />
            <template v-else>{{ row.scale ?? 1 }}</template>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.points.offset')" width="100">
          <template #default="{ row }">
            <template v-if="names.get(row.property)?.dataType === 'BOOL'">—</template>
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
          <el-empty v-else :description="$t('collector.points.empty')" :image-size="64">
            <el-button v-if="canWrite" type="primary" @click="add">{{ $t('collector.points.add') }}</el-button>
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
.address {
  width: 90px;
}
.manual {
  margin-left: var(--cd-space-2);
}
.type {
  width: 130px;
}
.bit {
  width: 60px;
  margin-left: var(--cd-space-2);
}
.fill {
  width: 100%;
}
</style>
