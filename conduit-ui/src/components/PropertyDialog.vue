<script setup lang="ts">
/**
 * 物模型属性的新增/编辑对话框。
 * property 为 null 时新增，否则编辑（此时标识与数据类型不可改）。v-model 控制显隐，每次打开都重置表单；
 * 保存成功后关闭并触发 saved 事件，由父组件刷新列表。来源选「计算得出」时填公式并可试算（FormulaField），类型固定为浮点数。单位、范围、小数位与枚举项由 ConstraintFields 编辑（与服务参数共用）。
 */

import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { thingModelApi } from '@/api/thingModel'
import { problemMessage } from '@/api/errors'
import type { PropertyRequest, PropertyView } from '@/api/types'
import ConstraintFields from './ConstraintFields.vue'
import FormulaField from './FormulaField.vue'
import {
  dataTypeOptions,
  intEnumHint,
  emptyForm,
  fieldVisibility,
  formFromProperty,
  toPropertyRequest,
  type PropertyForm,
} from '@/utils/thingModel'
import { t } from '@/i18n'

const props = withDefaults(
  defineProps<{
    productKey: string
    property: PropertyView | null
    /** 产品现有的属性，供公式选用 */
    properties?: PropertyView[]
  }>(),
  { properties: () => [] },
)
const visible = defineModel<boolean>({ required: true })
const emit = defineEmits<{ saved: [] }>()

const form = ref<PropertyForm>(emptyForm())
const saving = ref(false)
const editing = computed(() => props.property !== null)
const visibility = computed(() => fieldVisibility(form.value.dataType))

/** 每次打开对话框时重置表单：编辑用当前属性回填，新增用空表单，避免残留上一次的输入。 */
watch(visible, (open) => {
  if (open) {
    form.value = props.property ? formFromProperty(props.property) : emptyForm()
  }
})

/** 切换来源：计算字段只能是浮点数、不可写 */
function onSourceChange() {
  if (form.value.computed) {
    form.value.dataType = 'DOUBLE'
    form.value.writable = false
  }
}

/**
 * 校验并保存：先把表单转成请求体（格式错误只做提示、不发请求），再按新增/编辑调用接口。
 * 保存中忽略重复点击；接口失败时提示服务端给出的原因并保持对话框打开。
 */
async function save() {
  if (saving.value) return
  let request: PropertyRequest
  try {
    request = toPropertyRequest(form.value)
  } catch (e) {
    ElMessage.warning((e as Error).message)
    return
  }
  saving.value = true
  try {
    if (props.property) {
      await thingModelApi.update(props.productKey, props.property.identifier, request)
    } else {
      await thingModelApi.create(props.productKey, request)
    }
    visible.value = false
    ElMessage.success(t('common.saved'))
    emit('saved')
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" :title="editing ? $t('product.property.edit') : $t('product.property.add')" width="560px" :close-on-click-modal="false">
    <el-form label-width="96px" @submit.prevent="save">
      <el-form-item :label="$t('product.property.identifier')" required>
        <el-input v-model="form.identifier" :disabled="editing" maxlength="64" :placeholder="$t('product.property.identifierPlaceholder')" />
      </el-form-item>
      <el-form-item :label="$t('common.name')" required>
        <el-input v-model="form.name" maxlength="64" />
      </el-form-item>
      <el-form-item :label="$t('product.formula.source')">
        <el-radio-group v-model="form.computed" :disabled="editing" data-test="source" @change="onSourceChange">
          <el-radio :value="false">{{ $t('product.formula.reported') }}</el-radio>
          <el-radio :value="true">{{ $t('product.formula.computed') }}</el-radio>
        </el-radio-group>
      </el-form-item>
      <FormulaField
        v-if="form.computed"
        v-model="form.expression"
        :product-key="productKey"
        :identifier="form.identifier"
        :properties="properties"
        :decimals="form.decimals"
        :editing="editing"
      />
      <el-form-item v-else :label="$t('product.property.dataType')" required>
        <el-select v-model="form.dataType" :disabled="editing">
          <el-option v-for="o in dataTypeOptions()" :key="o.value" :label="o.label" :value="o.value" />
        </el-select>
      </el-form-item>
      <el-alert
        v-if="!editing && visibility.intHint"
        :title="intEnumHint()"
        type="warning"
        :closable="false"
        show-icon
        class="hint"
      />
      <ConstraintFields v-model="form" />
      <el-form-item v-if="!form.computed" :label="$t('product.property.writable')">
        <el-switch v-model="form.writable" data-test="writable-switch" />
        <span class="cd-muted writable-hint">{{ $t('product.property.writableHint') }}</span>
      </el-form-item>
      <el-form-item :label="$t('product.property.note')">
        <el-input v-model="form.description" type="textarea" maxlength="256" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="visible = false">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="saving" @click="save">{{ $t('common.save') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint {
  margin-bottom: 18px;
}
.writable-hint {
  margin-left: var(--cd-space-3);
  font-size: 12px;
}
</style>
