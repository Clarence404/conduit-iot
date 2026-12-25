<script setup lang="ts">
/**
 * 数据转发新建 / 编辑对话框（V0.7-B 第二批）：方式决定显示哪些字段（HTTP：地址与 Authorization；Kafka：服务器、主题、TLS、账号与认证方式；
 * MQTT：服务器、主题、TLS、账号），再选产品、测点与范围。方式创建后不可改。已保存的凭据不回显，编辑时可「保持不变 / 更换 / 清除」；
 * 换了目标时服务端要求重填。新建 HTTP 成功后把签名密钥交给父组件显示（只出现一次）。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { dataForwardApi, type DataForward, type DataForwardInput, type ForwardType, type KafkaMechanism } from '@/api/dataForwards'
import { problemMessage } from '@/api/errors'
import { productApi } from '@/api/products'
import type { OrgRef, ProductView, PropertyView } from '@/api/types'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'
import { t } from '@/i18n'
import { loadProductProperties } from '@/utils/deviceProperties'
import { isPushUrl, isServerList } from '@/utils/push'

const props = defineProps<{ modelValue: boolean; forward: DataForward | null }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; created: [secret: string | null]; saved: [] }>()

const TYPES: ForwardType[] = ['HTTP', 'KAFKA', 'MQTT']
const MECHANISMS: KafkaMechanism[] = ['PLAIN', 'SCRAM-SHA-256', 'SCRAM-SHA-512']

const form = reactive({
  name: '',
  type: 'HTTP' as ForwardType,
  url: '',
  servers: '',
  topic: '',
  tls: true,
  mechanism: 'SCRAM-SHA-512' as KafkaMechanism,
  username: '',
  /** Authorization（HTTP）或密码（Kafka、MQTT）的处理 */
  credentialMode: 'replace' as 'keep' | 'replace' | 'clear',
  credential: '',
  productKey: '',
  properties: [] as string[],
  scope: { type: 'TENANT' } as OrgRef | null,
})
const products = ref<ProductView[]>([])
const properties = ref<PropertyView[]>([])
const saving = ref(false)
const error = ref('')

const visible = computed({ get: () => props.modelValue, set: (v) => emit('update:modelValue', v) })
const hasStored = computed(() => (props.forward?.type === 'HTTP' ? props.forward.hasAuthorization : (props.forward?.hasPassword ?? false)))
/** 产品下拉：已选的产品不在前 100 个里时补上 */
const productOptions = computed(() => {
  const list = products.value.map((p) => ({ value: p.productKey, label: p.name }))
  const current = props.forward
  return current?.productKey && !list.some((o) => o.value === current.productKey)
    ? [{ value: current.productKey, label: current.productName ?? current.productKey }, ...list]
    : list
})
/** 测点下拉：物模型里已删除的已选测点仍列出，便于去掉 */
const propertyOptions = computed(() => {
  const list = properties.value.map((p) => ({ value: p.identifier, label: t('common.named', { name: p.name, identifier: p.identifier }) }))
  const known = new Set(list.map((o) => o.value))
  return [...list, ...form.properties.filter((p) => !known.has(p)).map((p) => ({ value: p, label: p }))]
})

watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    const f = props.forward
    error.value = ''
    Object.assign(form, {
      name: f?.name ?? '',
      type: f?.type ?? 'HTTP',
      url: f?.url ?? '',
      servers: f?.servers ?? '',
      topic: f?.topic ?? '',
      tls: f?.tls ?? true,
      mechanism: f?.mechanism ?? 'SCRAM-SHA-512',
      username: f?.username ?? '',
      credentialMode: hasStored.value ? 'keep' : 'replace',
      credential: '',
      productKey: f?.productKey ?? '',
      properties: [...(f?.properties ?? [])],
      scope: f && f.scope.type !== 'TENANT' ? { type: f.scope.type, code: f.scope.code ?? '' } : { type: 'TENANT' },
    })
    void loadProducts()
    void loadProperties()
  },
  { immediate: true },
)

async function loadProducts(): Promise<void> {
  try {
    products.value = (await productApi.list(1, 100)).items
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

async function loadProperties(): Promise<void> {
  const key = form.productKey
  properties.value = []
  if (!key) return
  try {
    const list = await loadProductProperties(key)
    if (form.productKey === key) properties.value = list
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

function onProduct(): void {
  form.properties = []
  void loadProperties()
}

/** 就地校验，返回第一条问题；其余由服务端判断 */
function problem(): string {
  const length = [...form.name.trim()].length
  if (length < 1 || length > 64) return t('push.dialog.nameInvalid')
  if (form.type === 'HTTP') {
    if (!isPushUrl(form.url.trim())) return t('push.dialog.urlInvalid')
    if (hasStored.value && form.credentialMode === 'replace' && !form.credential.trim()) return t('push.dialog.authorizationRequired')
  } else {
    if (!isServerList(form.servers, form.type === 'KAFKA' ? 10 : 1)) return t('forward.dialog.serversInvalid')
    if (!form.topic.trim()) return t('forward.dialog.topicRequired')
    if (form.username && hasStored.value && form.credentialMode === 'replace' && !form.credential) return t('forward.dialog.passwordRequired')
  }
  if (!form.scope) return t('push.dialog.scopeRequired')
  return ''
}

/** 凭据字段：undefined 保持原值，空串清除 */
function credential(): string | undefined {
  if (form.credentialMode === 'clear') return ''
  return form.credentialMode === 'replace' && form.credential ? form.credential : undefined
}

function input(): DataForwardInput {
  const s = form.scope
  const body: DataForwardInput = {
    name: form.name.trim(),
    type: form.type,
    scope: s?.type === 'PROJECT' ? { projectCode: s.code ?? '' } : s?.type === 'SITE' ? { siteCode: s.code ?? '' } : { type: 'TENANT' },
  }
  const secret = credential()
  if (form.type === 'HTTP') {
    body.url = form.url.trim()
    if (secret !== undefined) body.authorization = secret.trim()
  } else {
    body.servers = form.servers.trim()
    body.topic = form.topic.trim()
    body.tls = form.tls
    if (form.username) {
      body.username = form.username
      if (form.type === 'KAFKA') body.mechanism = form.mechanism
      if (secret !== undefined) body.password = secret
    } else if (hasStored.value) {
      body.password = ''
    }
  }
  if (form.productKey) {
    body.productKey = form.productKey
    body.properties = [...form.properties]
  }
  if (props.forward) body.expectedVersion = props.forward.version
  return body
}

async function save(): Promise<void> {
  error.value = problem()
  if (error.value) return
  saving.value = true
  try {
    if (props.forward) {
      await dataForwardApi.update(props.forward.id, input())
      ElMessage.success(t('common.saved'))
      emit('saved')
    } else {
      emit('created', (await dataForwardApi.create(input())).secret)
    }
    visible.value = false
  } catch (e) {
    error.value = problemMessage(e)
  } finally {
    saving.value = false
  }
}

defineExpose({ form })
</script>

<template>
  <el-dialog v-model="visible" :title="forward ? $t('forward.dialog.edit') : $t('forward.create')" width="640px" :close-on-click-modal="false" append-to-body>
    <el-form label-width="130px" @submit.prevent>
      <el-form-item :label="$t('common.name')" required>
        <el-input v-model="form.name" data-test="forward-name" maxlength="64" :placeholder="$t('forward.dialog.namePlaceholder')" />
      </el-form-item>
      <el-form-item :label="$t('forward.type')" required>
        <el-radio-group v-model="form.type" data-test="forward-type" :disabled="Boolean(forward)">
          <el-radio-button v-for="x in TYPES" :key="x" :value="x">{{ $t(`forward.typeName.${x}`) }}</el-radio-button>
        </el-radio-group>
        <div v-if="!forward" class="cd-muted hint">{{ $t('forward.dialog.typeHint') }}</div>
      </el-form-item>

      <el-form-item v-if="form.type === 'HTTP'" :label="$t('push.url')" required>
        <el-input v-model="form.url" data-test="forward-url" maxlength="1024" placeholder="https://" />
        <div class="cd-muted hint">{{ $t('push.dialog.urlHint') }}</div>
      </el-form-item>
      <template v-else>
        <el-form-item :label="$t('forward.dialog.servers')" required>
          <el-input v-model="form.servers" data-test="forward-servers" maxlength="1024" :placeholder="$t('forward.dialog.serversPlaceholder')" />
          <div class="cd-muted hint">{{ form.type === 'KAFKA' ? $t('forward.dialog.kafkaServersHint') : $t('forward.dialog.mqttServersHint') }}</div>
        </el-form-item>
        <el-form-item :label="$t('forward.dialog.topic')" required>
          <el-input v-model="form.topic" data-test="forward-topic" maxlength="256" />
          <div v-if="form.type === 'MQTT'" class="cd-muted hint">{{ $t('forward.dialog.mqttTopicHint', { device: '{deviceKey}', product: '{productKey}' }) }}</div>
        </el-form-item>
        <el-form-item :label="$t('forward.dialog.tls')"><el-switch v-model="form.tls" data-test="forward-tls" /></el-form-item>
        <el-form-item :label="$t('forward.dialog.username')">
          <el-input v-model="form.username" data-test="forward-username" maxlength="256" autocomplete="off" />
          <div class="cd-muted hint">{{ $t('forward.dialog.usernameHint') }}</div>
        </el-form-item>
        <el-form-item v-if="form.type === 'KAFKA' && form.username" :label="$t('forward.dialog.mechanism')" required>
          <el-select v-model="form.mechanism"><el-option v-for="m in MECHANISMS" :key="m" :value="m" :label="m" /></el-select>
        </el-form-item>
      </template>
      <el-form-item v-if="form.type === 'HTTP' || form.username" :label="form.type === 'HTTP' ? 'Authorization' : $t('forward.dialog.password')">
        <el-radio-group v-if="hasStored" v-model="form.credentialMode">
          <el-radio value="keep">{{ $t('push.dialog.authKeep') }}</el-radio>
          <el-radio value="replace">{{ $t('push.dialog.authReplace') }}</el-radio>
          <el-radio value="clear">{{ $t('push.dialog.authClear') }}</el-radio>
        </el-radio-group>
        <el-input
          v-if="form.credentialMode === 'replace'"
          v-model="form.credential"
          data-test="forward-credential"
          autocomplete="new-password"
          :type="form.type === 'HTTP' ? 'text' : 'password'"
          :maxlength="form.type === 'HTTP' ? 2048 : 256"
          :placeholder="form.type === 'HTTP' ? 'Bearer …' : ''"
        />
        <div class="cd-muted hint">{{ form.type === 'HTTP' ? $t('push.dialog.authHint') : $t('forward.dialog.passwordHint') }}</div>
      </el-form-item>

      <el-form-item :label="$t('forward.dialog.product')">
        <el-select v-model="form.productKey" data-test="forward-product" filterable :empty-values="[null, undefined]" @change="onProduct">
          <el-option value="" :label="$t('forward.allProducts')" />
          <el-option v-for="o in productOptions" :key="o.value" :value="o.value" :label="o.label" />
        </el-select>
      </el-form-item>
      <el-form-item v-if="form.productKey" :label="$t('forward.dialog.properties')">
        <el-select v-model="form.properties" data-test="forward-properties" multiple filterable :multiple-limit="100" :placeholder="$t('forward.allPoints')">
          <el-option v-for="o in propertyOptions" :key="o.value" :value="o.value" :label="o.label" />
        </el-select>
        <div class="cd-muted hint">{{ $t('forward.dialog.propertiesHint') }}</div>
      </el-form-item>
      <el-form-item :label="$t('push.scope')" required>
        <OrgTreeSelect v-model="form.scope" :levels="['PROJECT', 'SITE']" allow-tenant />
      </el-form-item>
      <el-alert v-if="error" data-test="forward-error" :title="error" type="error" :closable="false" show-icon />
    </el-form>
    <template #footer>
      <el-button @click="visible = false">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" data-test="forward-save" :loading="saving" @click="save">{{ $t('common.save') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint {
  width: 100%;
  font-size: 12px;
  line-height: 1.6;
}
</style>
