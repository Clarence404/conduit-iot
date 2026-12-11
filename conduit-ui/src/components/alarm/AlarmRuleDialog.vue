<script setup lang="ts">
/**
 * 告警规则新增 / 编辑对话框（V0.5-B spec 3、9）：名称、级别、产品、范围（全部设备 / 项目 / 站点）、规则类型与对应参数区、另填邮箱、说明。
 * rule 为 null 时新增，否则全量修改（类型与产品不可改）；productKey 给出时产品锁定（产品详情「规则」标签用）。
 * 参数区随类型切换并显示判断说明：阈值的属性下拉排除文本、BOOL / ENUM 的比较符只剩等于 / 不等于，按日累计只列数值属性，
 * 离线规则无属性。另填邮箱超过 10 个或格式错误在输入框下就地提示且不提交；其余校验错误与接口错误显示在对话框内。
 * 保存成功后关闭并发出 saved，由父组件刷新列表。每次打开都按当前规则重置表单。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { createAlarmRule, updateAlarmRule, type RuleView, type SaveRuleRequest } from '@/api/alarmRules'
import type { AlarmRuleType, AlarmSeverity } from '@/api/alarms'
import { productApi } from '@/api/products'
import { thingModelApi } from '@/api/thingModel'
import { projectApi, siteApi } from '@/api/organization'
import { problemMessage } from '@/api/errors'
import type { ProductView, ProjectView, PropertyView, SiteView } from '@/api/types'
import { RULE_TYPE_LABELS } from '@/utils/alarm'
import {
  DAILY_DIRECTION_LABELS,
  DAILY_METHOD_LABELS,
  RULE_TYPE_HINTS,
  allowedPropertyTypes,
  comparatorOptions,
  extraEmailsProblem,
  parseEmails,
} from '@/utils/alarmRules'
import { dataTypeLabel } from '@/utils/thingModel'

const visible = defineModel<boolean>({ required: true })
const props = defineProps<{ rule: RuleView | null; productKey?: string }>()
const emit = defineEmits<{ saved: [rule: RuleView] }>()

/** 表单状态；阈值取值用字符串承载（数字 / true / false / 枚举值），提交时按属性类型转换 */
function emptyForm() {
  return {
    name: '',
    type: 'THRESHOLD' as AlarmRuleType,
    severity: 'MAJOR' as AlarmSeverity,
    productKey: props.productKey ?? '',
    scope: 'ALL' as 'ALL' | 'PROJECT' | 'SITE',
    scopeCode: '',
    description: '',
    emails: '',
    threshold: { property: '', op: 'GT' as string, value: '', durationMinutes: 0, recoverMinutes: 0 },
    offline: { offlineMinutes: 5 },
    daily: { property: '', method: 'DEVICE_TOTAL' as string, direction: 'ABOVE' as string, limit: 0 },
  }
}
const form = reactive(emptyForm())
const error = ref('')
const saving = ref(false)
const products = ref<ProductView[]>([])
const projects = ref<ProjectView[]>([])
const sites = ref<SiteView[]>([])
const properties = ref<PropertyView[]>([])

const editing = computed(() => props.rule !== null)
/** 产品是否锁定：编辑时、或从产品详情进入时 */
const productLocked = computed(() => editing.value || Boolean(props.productKey))

/** 当前类型可选的属性（阈值排除文本，按日只列数值，离线为空） */
const propertyOptions = computed(() => {
  const allowed = allowedPropertyTypes(form.type)
  return properties.value.filter((p) => allowed.includes(p.dataType))
})
/** 当前类型正在编辑的属性标识 */
const selectedProperty = computed(() => (form.type === 'DAILY' ? form.daily.property : form.threshold.property))
const selectedType = computed(() => properties.value.find((p) => p.identifier === selectedProperty.value)?.dataType)
const selectedMeta = computed(() => properties.value.find((p) => p.identifier === form.threshold.property))
/** 阈值比较符可选项：BOOL / ENUM 只剩等于 / 不等于 */
const opOptions = computed(() => comparatorOptions(form.type === 'THRESHOLD' ? selectedType.value : undefined))
const typeHint = computed(() => RULE_TYPE_HINTS[form.type])
const emailError = computed(() => extraEmailsProblem(parseEmails(form.emails)))

// 每次打开按当前规则重置表单并加载下拉数据；关闭时清错误
watch(
  visible,
  (open) => {
    error.value = ''
    if (!open) return
    Object.assign(form, emptyForm())
    const r = props.rule
    if (r) {
      Object.assign(form, {
        name: r.name,
        type: r.type,
        severity: r.severity,
        productKey: r.productKey,
        description: r.description ?? '',
        emails: r.extraEmails.join('\n'),
      })
      if (r.scopeSiteCode) Object.assign(form, { scope: 'SITE', scopeCode: r.scopeSiteCode })
      else if (r.scopeProjectCode) Object.assign(form, { scope: 'PROJECT', scopeCode: r.scopeProjectCode })
      fillParams(r)
    }
    void loadLookups()
  },
  { immediate: true },
)

// 产品变化时重新取物模型，并清掉已选属性（属性只在所选产品内有意义）
watch(
  () => form.productKey,
  (key, old) => {
    if (old !== undefined && key !== old && !editing.value) {
      form.threshold.property = ''
      form.daily.property = ''
    }
    void loadProperties()
  },
)

// BOOL / ENUM 属性只允许等于 / 不等于：切换属性或加载物模型后若当前比较符不合法，重置为等于
watch(
  () => [selectedMeta.value?.dataType, form.threshold.op] as const,
  ([type, op]) => {
    if ((type === 'BOOL' || type === 'ENUM') && op !== 'EQ' && op !== 'NE') form.threshold.op = 'EQ'
  },
)

/** 把规则的参数回填到表单 */
function fillParams(r: RuleView) {
  const p = r.params as unknown as Record<string, unknown>
  if (r.type === 'THRESHOLD') {
    Object.assign(form.threshold, {
      property: p.property,
      op: p.op,
      value: String(p.value),
      durationMinutes: p.durationMinutes,
      recoverMinutes: p.recoverMinutes,
    })
  } else if (r.type === 'OFFLINE') {
    form.offline.offlineMinutes = p.offlineMinutes as number
  } else {
    Object.assign(form.daily, { property: p.property, method: p.method, direction: p.direction, limit: p.limit })
  }
}

/** 取产品、项目、站点下拉数据与所选产品的物模型；失败只提示，不阻塞表单 */
async function loadLookups() {
  try {
    const [proj, site] = await Promise.all([projectApi.list(), siteApi.list()])
    projects.value = proj
    sites.value = site
    if (!productLocked.value) products.value = (await productApi.list(1, 100)).items
  } catch (e) {
    error.value = problemMessage(e)
  }
  await loadProperties()
}

/** 物模型请求序号：产品快速切换时丢弃先发后到的旧响应 */
let propertySeq = 0

/** 取所选产品的物模型属性 */
async function loadProperties() {
  const seq = ++propertySeq
  if (!form.productKey) {
    properties.value = []
    return
  }
  try {
    const list = await thingModelApi.list(form.productKey)
    if (seq === propertySeq) properties.value = list
  } catch (e) {
    if (seq !== propertySeq) return
    properties.value = []
    error.value = problemMessage(e)
  }
}

/** 阈值取值转换：BOOL 为布尔，ENUM 为整数，其余为数字；转换失败返回错误文案 */
function thresholdValue(): number | boolean | string {
  const raw = form.threshold.value.trim()
  if (selectedMeta.value?.dataType === 'BOOL') {
    if (raw !== 'true' && raw !== 'false') return '请选择阈值（真 / 假）'
    return raw === 'true'
  }
  if (raw === '' || !Number.isFinite(Number(raw))) return '请输入数字阈值'
  if (selectedMeta.value?.dataType === 'ENUM' && !Number.isInteger(Number(raw))) return '请选择枚举值'
  return Number(raw)
}

/** 分钟数是否为 min～1440 的整数 */
function validMinutes(v: number, min: number): boolean {
  return Number.isInteger(v) && v >= min && v <= 1440
}

/** 校验并组装请求；有问题时返回错误文案 */
function build(): SaveRuleRequest | string {
  const name = form.name.trim()
  if (!name) return '请输入规则名称'
  if (name.length > 64) return '规则名称最多 64 个字符'
  if (!form.productKey) return '请选择产品'
  if (form.scope !== 'ALL' && !form.scopeCode) return form.scope === 'PROJECT' ? '请选择项目' : '请选择站点'
  if (form.description.trim().length > 256) return '说明最多 256 个字符'
  if (emailError.value) return emailError.value
  let params: SaveRuleRequest['params']
  if (form.type === 'THRESHOLD') {
    const t = form.threshold
    if (!t.property) return '请选择属性'
    if (!validMinutes(t.durationMinutes, 0) || !validMinutes(t.recoverMinutes, 0)) return '持续时间与恢复时间须是 0～1440 的整数分钟'
    const value = thresholdValue()
    if (typeof value === 'string') return value
    params = { property: t.property, op: t.op as never, value, durationMinutes: t.durationMinutes, recoverMinutes: t.recoverMinutes }
  } else if (form.type === 'OFFLINE') {
    if (!validMinutes(form.offline.offlineMinutes, 1)) return '离线时长须是 1～1440 的整数分钟'
    params = { offlineMinutes: form.offline.offlineMinutes }
  } else {
    const d = form.daily
    if (!d.property) return '请选择属性'
    if (typeof d.limit !== 'number' || !Number.isFinite(d.limit)) return '请输入限值'
    params = { property: d.property, method: d.method as never, direction: d.direction as never, limit: d.limit }
  }
  const req: SaveRuleRequest = {
    name,
    type: form.type,
    severity: form.severity,
    productKey: form.productKey,
    params,
    extraEmails: parseEmails(form.emails),
    description: form.description.trim() || null,
  }
  if (form.scope === 'PROJECT') req.projectCode = form.scopeCode
  if (form.scope === 'SITE') req.siteCode = form.scopeCode
  return req
}

/** 校验并保存（新增或修改）；保存中忽略重复点击 */
async function submit() {
  if (saving.value) return
  const req = build()
  if (typeof req === 'string') {
    error.value = req
    return
  }
  error.value = ''
  saving.value = true
  try {
    const saved = props.rule ? await updateAlarmRule(props.rule.id, req) : await createAlarmRule(req)
    ElMessage.success('已保存')
    visible.value = false
    emit('saved', saved)
  } catch (e) {
    error.value = problemMessage(e)
  } finally {
    saving.value = false
  }
}

defineExpose({ form, propertyOptions, opOptions, emailError, typeHint, submit })
</script>

<template>
  <el-dialog v-model="visible" :title="editing ? '编辑告警规则' : '新建告警规则'" width="min(640px, 94vw)" :close-on-click-modal="false" append-to-body>
    <el-alert v-if="error" class="error" type="error" :title="error" show-icon :closable="false" />
    <el-form label-width="104px" @submit.prevent="submit">
      <el-form-item label="规则名称" required>
        <el-input v-model="form.name" maxlength="64" placeholder="如：绕组温度过高" />
      </el-form-item>
      <el-form-item label="告警级别" required>
        <el-radio-group v-model="form.severity">
          <el-radio-button value="CRITICAL">紧急</el-radio-button>
          <el-radio-button value="MAJOR">重要</el-radio-button>
          <el-radio-button value="MINOR">次要</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="产品" required>
        <el-select v-model="form.productKey" :disabled="productLocked" filterable placeholder="选择产品" class="w-full">
          <el-option v-if="productLocked && form.productKey" :label="rule?.productName ?? form.productKey" :value="form.productKey" />
          <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
        </el-select>
      </el-form-item>
      <el-form-item label="适用范围">
        <el-radio-group v-model="form.scope" @change="form.scopeCode = ''">
          <el-radio value="ALL">产品全部设备</el-radio>
          <el-radio value="PROJECT">指定项目</el-radio>
          <el-radio value="SITE">指定站点</el-radio>
        </el-radio-group>
        <el-select v-if="form.scope === 'PROJECT'" v-model="form.scopeCode" placeholder="选择项目" class="w-full scope">
          <el-option v-for="p in projects" :key="p.code" :label="p.name" :value="p.code" />
        </el-select>
        <el-select v-if="form.scope === 'SITE'" v-model="form.scopeCode" placeholder="选择站点" class="w-full scope">
          <el-option v-for="s in sites" :key="s.code" :label="s.name" :value="s.code" />
        </el-select>
      </el-form-item>
      <el-form-item label="规则类型" required>
        <el-radio-group v-model="form.type" :disabled="editing">
          <el-radio-button v-for="(label, value) in RULE_TYPE_LABELS" :key="value" :value="value">{{ label }}</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-alert class="hint" type="info" :closable="false" show-icon :title="typeHint" />

      <template v-if="form.type === 'THRESHOLD'">
        <el-form-item label="属性" required>
          <el-select v-model="form.threshold.property" filterable placeholder="选择属性" class="w-full" @change="form.threshold.value = ''">
            <el-option v-for="p in propertyOptions" :key="p.identifier" :label="`${p.name}（${p.identifier}，${dataTypeLabel(p.dataType)}）`" :value="p.identifier" />
          </el-select>
        </el-form-item>
        <el-form-item label="条件" required>
          <el-select v-model="form.threshold.op" class="op">
            <el-option v-for="o in opOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
          <el-select v-if="selectedMeta?.dataType === 'BOOL'" v-model="form.threshold.value" placeholder="真 / 假" class="op">
            <el-option label="真（true）" value="true" />
            <el-option label="假（false）" value="false" />
          </el-select>
          <el-select v-else-if="selectedMeta?.dataType === 'ENUM'" v-model="form.threshold.value" placeholder="枚举值" class="op">
            <el-option v-for="e in selectedMeta.enumItems ?? []" :key="e.value" :label="`${e.label}（${e.value}）`" :value="String(e.value)" />
          </el-select>
          <el-input v-else v-model="form.threshold.value" placeholder="阈值" class="op" />
          <span v-if="selectedMeta?.unit" class="cd-muted unit">{{ selectedMeta.unit }}</span>
        </el-form-item>
        <el-form-item label="持续时间">
          <el-input-number v-model="form.threshold.durationMinutes" :min="0" :max="1440" :precision="0" />
          <span class="cd-muted unit">分钟（0 = 一满足即开）</span>
        </el-form-item>
        <el-form-item label="恢复持续">
          <el-input-number v-model="form.threshold.recoverMinutes" :min="0" :max="1440" :precision="0" />
          <span class="cd-muted unit">分钟（0 = 一恢复即关）</span>
        </el-form-item>
      </template>

      <template v-else-if="form.type === 'OFFLINE'">
        <el-form-item label="离线时长" required>
          <el-input-number v-model="form.offline.offlineMinutes" :min="1" :max="1440" :precision="0" />
          <span class="cd-muted unit">分钟</span>
        </el-form-item>
      </template>

      <template v-else>
        <el-form-item label="属性" required>
          <el-select v-model="form.daily.property" filterable placeholder="选择数值属性" class="w-full">
            <el-option v-for="p in propertyOptions" :key="p.identifier" :label="`${p.name}（${p.identifier}，${dataTypeLabel(p.dataType)}）`" :value="p.identifier" />
          </el-select>
        </el-form-item>
        <el-form-item label="累计方式" required>
          <el-radio-group v-model="form.daily.method">
            <el-radio v-for="(label, value) in DAILY_METHOD_LABELS" :key="value" :value="value">{{ label }}</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="判断" required>
          <el-select v-model="form.daily.direction" class="op">
            <el-option v-for="(label, value) in DAILY_DIRECTION_LABELS" :key="value" :label="label" :value="value" />
          </el-select>
          <el-input-number v-model="form.daily.limit" :controls="false" class="op" placeholder="限值" />
          <span v-if="properties.find((p) => p.identifier === form.daily.property)?.unit" class="cd-muted unit">{{ properties.find((p) => p.identifier === form.daily.property)?.unit }}</span>
        </el-form-item>
      </template>

      <el-form-item label="另填邮箱">
        <el-input v-model="form.emails" type="textarea" :rows="2" placeholder="每行或用逗号分隔一个，最多 10 个" />
        <div v-if="emailError" data-test="email-error" class="field-error">{{ emailError }}</div>
      </el-form-item>
      <el-form-item label="说明">
        <el-input v-model="form.description" type="textarea" :rows="2" maxlength="256" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="saving" @click="submit">保存</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.error {
  margin-bottom: var(--cd-space-3);
}
.hint {
  margin-bottom: var(--cd-space-3);
}
.field-error {
  width: 100%;
  margin-top: var(--cd-space-1);
  font-size: 12px;
  color: var(--el-color-danger);
}
.w-full {
  width: 100%;
}
.scope {
  margin-top: var(--cd-space-2);
}
.op {
  width: 150px;
  margin-right: var(--cd-space-2);
}
.unit {
  margin-left: var(--cd-space-2);
}
</style>
