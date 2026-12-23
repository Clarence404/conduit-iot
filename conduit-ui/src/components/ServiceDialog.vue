<script setup lang="ts">
/**
 * 物模型服务的新增 / 编辑对话框：标识、名称、超时（5～60 秒，默认 10）、描述，以及最多 16 个输入参数。
 * 每个参数有标识、名称、数据类型、是否必填，类型约束由 ConstraintFields 编辑（与属性共用；小数位只对浮点数显示）。
 * service 为 null 时新增，否则编辑（标识不可改，按原标识调用修改接口）。v-model 控制显隐，每次打开都重置表单；
 * 表单格式错误只提示不提交；保存成功后关闭并触发 saved 事件，由父组件刷新列表。
 */
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { serviceApi } from '@/api/services'
import { problemMessage } from '@/api/errors'
import type { ServiceRequest, ServiceView } from '@/api/types'
import {
  dataTypeOptions,
  MAX_SERVICE_PARAMS,
  SERVICE_TIMEOUT,
  emptyParamForm,
  emptyServiceForm,
  formFromService,
  toServiceRequest,
  type ServiceForm,
} from '@/utils/thingModel'
import { t } from '@/i18n'
import ConstraintFields from './ConstraintFields.vue'

const props = defineProps<{ productKey: string; service: ServiceView | null }>()
const visible = defineModel<boolean>({ required: true })
const emit = defineEmits<{ saved: [] }>()

const form = ref<ServiceForm>(emptyServiceForm())
const saving = ref(false)
const editing = computed(() => props.service !== null)
const full = computed(() => form.value.inputParams.length >= MAX_SERVICE_PARAMS)

/** 每次打开对话框时重置表单：编辑用当前服务回填，新增用空表单 */
watch(visible, (open) => {
  if (open) {
    form.value = props.service ? formFromService(props.service) : emptyServiceForm()
  }
})

/** 追加一个空参数；已满 16 个时不再追加 */
function addParam() {
  if (full.value) return
  form.value.inputParams.push(emptyParamForm())
}

function removeParam(index: number) {
  form.value.inputParams.splice(index, 1)
}

/**
 * 校验并保存：表单转请求体失败只提示、不发请求；保存中忽略重复点击；接口失败时提示服务端原因并保持对话框打开。
 */
async function save() {
  if (saving.value) return
  let request: ServiceRequest
  try {
    request = toServiceRequest(form.value)
  } catch (e) {
    ElMessage.warning((e as Error).message)
    return
  }
  saving.value = true
  try {
    if (props.service) {
      await serviceApi.update(props.productKey, props.service.identifier, request)
    } else {
      await serviceApi.create(props.productKey, request)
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
  <el-dialog v-model="visible" :title="editing ? $t('product.service.edit') : $t('product.service.add')" width="min(720px, 94vw)" :close-on-click-modal="false">
    <el-form label-width="96px" @submit.prevent="save">
      <el-form-item :label="$t('product.property.identifier')" required>
        <el-input v-model="form.identifier" :disabled="editing" maxlength="64" :placeholder="$t('product.service.identifierPlaceholder')" />
      </el-form-item>
      <el-form-item :label="$t('common.name')" required>
        <el-input v-model="form.name" maxlength="64" />
      </el-form-item>
      <el-form-item :label="$t('product.service.timeoutSeconds')" required>
        <el-input-number v-model="form.timeoutSeconds" :min="SERVICE_TIMEOUT.min" :max="SERVICE_TIMEOUT.max" :step="1" step-strictly />
        <span class="cd-muted field-hint">{{ $t('product.service.timeoutHint') }}</span>
      </el-form-item>
      <el-form-item :label="$t('common.description')">
        <el-input v-model="form.description" type="textarea" maxlength="256" />
      </el-form-item>

      <div class="params-head">
        <strong>{{ $t('product.service.inputParams') }}</strong>
        <span class="cd-muted">{{ form.inputParams.length }} / {{ MAX_SERVICE_PARAMS }}<template v-if="full">{{ $t('product.service.maxParams', { max: MAX_SERVICE_PARAMS }) }}</template></span>
        <el-button data-test="add-param" link type="primary" :disabled="full" @click="addParam">{{ $t('product.service.addParam') }}</el-button>
      </div>
      <div v-for="(param, index) in form.inputParams" :key="index" class="param">
        <div class="param-title">
          <span>{{ $t('product.service.paramTitle', { n: index + 1 }) }}</span>
          <el-button link type="danger" @click="removeParam(index)">{{ $t('common.delete') }}</el-button>
        </div>
        <el-form-item :label="$t('product.property.identifier')" required>
          <el-input v-model="param.identifier" maxlength="64" :placeholder="$t('product.service.paramIdentifierPlaceholder')" />
        </el-form-item>
        <el-form-item :label="$t('common.name')" required>
          <el-input v-model="param.name" maxlength="64" />
        </el-form-item>
        <el-form-item :label="$t('product.property.dataType')" required>
          <el-select v-model="param.dataType">
            <el-option v-for="o in dataTypeOptions()" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('product.service.required')">
          <el-switch v-model="param.required" />
        </el-form-item>
        <ConstraintFields v-model="form.inputParams[index]" :decimals="param.dataType === 'DOUBLE'" />
      </div>
      <p v-if="form.inputParams.length === 0" class="cd-muted no-params">{{ $t('product.service.noParams') }}</p>
    </el-form>
    <template #footer>
      <el-button @click="visible = false">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="saving" @click="save">{{ $t('common.save') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.field-hint {
  margin-left: var(--cd-space-3);
  font-size: 12px;
}
.params-head {
  display: flex;
  align-items: center;
  gap: var(--cd-space-3);
  margin: var(--cd-space-2) 0 var(--cd-space-3);
}
.params-head .el-button {
  margin-left: auto;
}
.param {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
  padding: var(--cd-space-3) var(--cd-space-3) 0;
  margin-bottom: var(--cd-space-3);
  background: var(--el-fill-color-blank);
}
.param-title {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: var(--cd-space-2);
  color: var(--el-text-color-regular);
}
.no-params {
  margin: 0;
}
.el-select {
  width: 100%;
}
</style>
