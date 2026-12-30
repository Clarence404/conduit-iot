<script setup lang="ts">
/**
 * 浏览选点（V1.1-C）：左边逐层展开服务器上的节点并勾选变量，右边对应到测点，可把设备名一次换成占位符。
 * 名称相同的自动对应。确认后只加进点表，由点表的「保存」提交。
 */
import { computed, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { ElTree } from 'element-plus'
import { opcuaApi, type BrowseNode, type NodeSpec, type ServerOption } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import type { PropertyView } from '@/api/types'
import { useCollectorRequest } from '@/composables/useCollectorRequest'
import { t } from '@/i18n'
import { matchProperty, opcuaHint, PLACEHOLDER, withPlaceholder } from '@/utils/opcua'

const props = defineProps<{ modelValue: boolean; productKey: string; properties: PropertyView[]; used: ReadonlySet<string> }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; add: [points: NodeSpec[]] }>()

/** 树上的一项；more 为「加载更多」，parent 是它所在的那一层 */
interface TreeItem extends BrowseNode {
  key: string
  more?: { parent: string | undefined; offset: number }
}
interface Pick {
  node: BrowseNode
  property: string | null
}

/** children 在我们的数据里是「有没有下一层」，树组件的下级列表另用一个名字，否则会当成列表去遍历 */
const TREE_PROPS = { label: 'name', children: 'items', isLeaf: (data: Record<string, unknown>) => !data.children }

const servers = ref<ServerOption[]>([])
const loaded = ref(false)
const serverId = ref<number>()
const picks = ref<Pick[]>([])
const deviceName = ref('')
const failure = ref('')
const tree = ref<InstanceType<typeof ElTree>>()
/** 换连接时整棵树重建 */
const treeKey = shallowRef(0)
const { problem, ask, cancel } = useCollectorRequest()
/** 采集程序一次只等一个结果，展开得快时排队 */
let queue: Promise<unknown> = Promise.resolve()

const server = computed(() => servers.value.find((s) => s.id === serverId.value))
const picked = computed(() => new Set(picks.value.map((p) => p.node.node)))
const taken = computed(() => new Set([...props.used, ...picks.value.flatMap((p) => (p.property ? [p.property] : []))]))
const ready = computed(() => picks.value.filter((p) => p.property))

function reset() {
  cancel()
  picks.value = []
  deviceName.value = ''
  failure.value = ''
  treeKey.value++
}

watch(
  () => props.modelValue,
  async (open) => {
    reset()
    if (!open) return
    loaded.value = false
    try {
      servers.value = await opcuaApi.serverOptions(props.productKey)
      serverId.value = servers.value.some((s) => s.id === serverId.value) ? serverId.value : servers.value[0]?.id
    } catch (e) {
      ElMessage.error(problemMessage(e))
    } finally {
      loaded.value = true
    }
  },
  { immediate: true },
)
watch(serverId, reset)

/** 取一层；失败时返回 null，原因显示在树上方 */
async function fetchLevel(parent: string | undefined, offset: number): Promise<TreeItem[] | null> {
  const s = server.value
  const generation = treeKey.value
  if (!s) return null
  const task = queue.then(() => (generation === treeKey.value ? ask(s.gatewayKey, () => opcuaApi.startBrowse(s.gatewayKey, s.id, parent, offset)) : null))
  queue = task
  const result = await task
  if (!result || generation !== treeKey.value) return null
  failure.value = result.error ? opcuaHint(result.error) : ''
  if (result.error) return null
  // 同一个节点可能出现在两个文件夹下，键要带上所在的层
  const items: TreeItem[] = result.nodes.map((n) => ({ ...n, key: `${parent ?? ''}>${n.node}` }))
  if (result.more) {
    const next = offset + result.nodes.length
    items.push({ key: `${parent ?? ''}>more${next}`, node: '', name: t('collector.opcua.browse.loadMore'), variable: false, children: false, more: { parent, offset: next } })
  }
  return items
}

async function load(node: { level: number; data: TreeItem; loaded?: boolean }, resolve: (items: TreeItem[]) => void, reject?: () => void) {
  const items = await fetchLevel(node.level === 0 ? undefined : node.data.node, 0)
  // 失败时不当作「没有下一层」，可以再点开重试
  if (items) resolve(items)
  else if (reject) reject()
  else resolve([])
}

async function loadMore(item: TreeItem) {
  const items = await fetchLevel(item.more!.parent, item.more!.offset)
  if (!items) return
  items.forEach((i) => tree.value?.insertBefore(i, item))
  tree.value?.remove(item)
}

function toggle(node: BrowseNode, checked: boolean) {
  picks.value = checked
    ? [...picks.value, { node, property: matchProperty(node, props.properties, taken.value) }]
    : picks.value.filter((p) => p.node.node !== node.node)
}

function add() {
  const seen = new Set<string>()
  for (const p of ready.value) {
    if (seen.has(p.property!)) {
      ElMessage.warning(t('collector.opcua.browse.duplicate', { name: props.properties.find((x) => x.identifier === p.property)?.name ?? p.property! }))
      return
    }
    seen.add(p.property!)
  }
  emit('add', ready.value.map((p) => ({ property: p.property!, node: withPlaceholder(p.node.node, deviceName.value.trim()) })))
  emit('update:modelValue', false)
}

defineExpose({ toggle, picks, deviceName, add, load })
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="$t('collector.opcua.browse.title')"
    width="min(1000px, 96vw)"
    :close-on-click-modal="false"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <el-empty v-if="loaded && !servers.length" :description="$t('collector.opcua.browse.noServers')" :image-size="64" />
    <template v-else-if="servers.length">
      <div class="head">
        <span>{{ $t('collector.opcua.browse.server') }}</span>
        <el-select v-model="serverId" class="server" data-test="browse-server">
          <el-option v-for="s in servers" :key="s.id" :value="s.id" :label="`${s.gatewayName} / ${s.name}`" />
        </el-select>
      </div>
      <el-alert v-if="problem || failure" type="error" :title="problem || failure" :closable="false" show-icon class="alert" data-test="browse-problem" />
      <div class="body">
        <div class="tree">
          <el-tree
            ref="tree"
            :key="treeKey"
            lazy
            node-key="key"
            :load="load"
            :props="TREE_PROPS"
            :empty-text="$t('collector.opcua.browse.empty')"
          >
            <template #default="{ data }">
              <el-button v-if="data.more" link type="primary" @click.stop="loadMore(data)">{{ data.name }}</el-button>
              <span v-else class="item">
                <el-checkbox v-if="data.variable" :model-value="picked.has(data.node)" @click.stop @change="(v: any) => toggle(data, Boolean(v))">{{ data.name }}</el-checkbox>
                <template v-else>{{ data.name }}</template>
                <span v-if="data.variable" class="cd-muted value">{{ data.type }} {{ data.raw }}</span>
              </span>
            </template>
          </el-tree>
        </div>
        <div class="picks">
          <p v-if="!picks.length" class="cd-muted">{{ $t('collector.opcua.browse.pick') }}</p>
          <template v-else>
            <div class="replace">
              {{ $t('collector.opcua.browse.replace') }}
              <el-input v-model="deviceName" size="small" class="name" placeholder="Pump01" data-test="browse-device-name" />
              {{ $t('collector.opcua.browse.with') }} <code>{{ PLACEHOLDER }}</code>
            </div>
            <p class="cd-muted small">{{ $t('collector.opcua.browse.replaceHint') }}</p>
            <el-table :data="picks" size="small" max-height="380">
              <el-table-column :label="$t('collector.opcua.browse.variable')" min-width="200">
                <template #default="{ row }">
                  {{ row.node.name }}
                  <div class="cd-muted node">{{ withPlaceholder(row.node.node, deviceName.trim()) }}</div>
                </template>
              </el-table-column>
              <el-table-column :label="$t('collector.opcua.browse.property')" min-width="170">
                <template #default="{ row }">
                  <el-select v-model="row.property" filterable clearable size="small" :placeholder="$t('collector.opcua.browse.skip')" @clear="row.property = null">
                    <el-option
                      v-for="p in properties"
                      :key="p.identifier"
                      :value="p.identifier"
                      :label="`${p.name} (${p.identifier})`"
                      :disabled="taken.has(p.identifier) && p.identifier !== row.property"
                    />
                  </el-select>
                </template>
              </el-table-column>
            </el-table>
          </template>
        </div>
      </div>
    </template>
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" :disabled="!ready.length" @click="add">{{ $t('collector.opcua.browse.add', { count: ready.length }) }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.head {
  display: flex;
  align-items: center;
  gap: var(--cd-space-3);
  margin-bottom: var(--cd-space-3);
}
.server {
  max-width: 360px;
}
.alert {
  margin-bottom: var(--cd-space-3);
}
.body {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.2fr);
  gap: var(--cd-space-4);
}
.tree {
  height: 460px;
  overflow: auto;
  padding-right: var(--cd-space-2);
  border-right: 1px solid var(--el-border-color-light);
}
.item {
  display: inline-flex;
  align-items: center;
  gap: var(--cd-space-2);
}
.value {
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.replace {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-2);
}
.name {
  width: 160px;
}
.small {
  margin: var(--cd-space-1) 0 var(--cd-space-3);
}
.node {
  overflow-wrap: anywhere;
}
@media (max-width: 760px) {
  .body {
    grid-template-columns: minmax(0, 1fr);
  }
  .tree {
    height: 300px;
    border-right: 0;
  }
}
</style>
