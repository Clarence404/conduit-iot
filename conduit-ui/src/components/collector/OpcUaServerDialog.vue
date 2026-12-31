<script setup lang="ts">
/**
 * 添加或编辑 OPC UA 连接（V1.1-C）。「测试连接」经现场的采集程序真的连一次：
 * 第一次或证书变了时列出服务器的证书，用户点「信任」后自动再测一次；服务器不信任我们时列出采集程序的证书。
 * 密码不在这里填，只填现场配置文件里的账号名称。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { opcuaApi, type CertificateInfo, type CollectorView, type OpcUaResult, type ServerSpec, type ServerView } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import { useCollectorRequest } from '@/composables/useCollectorRequest'
import { t } from '@/i18n'
import { formatDateTime } from '@/utils/format'
import { DEFAULT_SERVER, groupFingerprint, opcuaHint, SECURITIES, SECURITY_LABELS } from '@/utils/opcua'

const props = defineProps<{ modelValue: boolean; gatewayKey: string; server: ServerView | null }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; saved: [view: CollectorView] }>()

const form = reactive<ServerSpec>({ ...DEFAULT_SERVER })
const login = ref<'anonymous' | 'password'>('anonymous')
const saving = ref(false)
const result = ref<OpcUaResult | null>(null)
const { busy, problem, ask, cancel } = useCollectorRequest()

watch(
  () => props.modelValue,
  (open) => {
    cancel()
    result.value = null
    if (!open) return
    const s = props.server
    Object.assign(form, DEFAULT_SERVER, s ? { name: s.name, url: s.url, security: s.security, account: s.account, fingerprint: s.fingerprint } : {})
    login.value = form.account ? 'password' : 'anonymous'
    // 证书变了的连接，打开就能看到新证书
    if (s?.error === 'SERVER_CERT_CHANGED' && s.serverCertificate) {
      result.value = {
        done: true, error: s.error, detail: null, serverName: null, serverCertificate: s.serverCertificate, collectorCertificate: null,
        nodes: [], more: false, points: [],
      }
    } else if (s?.error === 'SERVER_CERT_UNTRUSTED' || s?.error === 'SERVER_CERT_CHANGED') {
      // 用户点的是「查看证书」：马上连一次取回证书，不用再点「测试连接」
      void test()
    }
  },
  { immediate: true },
)
// 不加密时不能用密码登录
watch(
  () => form.security,
  (security) => {
    if (security === 'NONE') login.value = 'anonymous'
  },
)

const accountKey = computed(() => `COLLECTOR_OPCUA_${(form.account || 'PLC1').toUpperCase()}`)
/** 新连接，或刚信任了证书还没保存：测试成功后提醒还要保存 */
const unsaved = computed(() => !props.server || form.fingerprint !== props.server.fingerprint)
/** 等用户确认的服务器证书 */
const toConfirm = computed<CertificateInfo | null>(() =>
  result.value && ['SERVER_CERT_UNTRUSTED', 'SERVER_CERT_CHANGED'].includes(result.value.error ?? '') ? result.value.serverCertificate : null,
)

/** 当前填写的内容；缺必填项时提示并返回 null */
function filled(needName: boolean): ServerSpec | null {
  const spec: ServerSpec = {
    ...form,
    name: form.name.trim(),
    url: form.url.trim(),
    account: login.value === 'password' ? (form.account ?? '').trim() : null,
    fingerprint: form.security === 'NONE' ? null : form.fingerprint,
  }
  const missing = needName && !spec.name ? 'nameRequired' : !spec.url || spec.url === DEFAULT_SERVER.url ? 'urlRequired'
    : login.value === 'password' && !spec.account ? 'accountRequired' : null
  if (missing) {
    ElMessage.warning(t(`collector.opcua.server.${missing}`))
    return null
  }
  return spec
}

async function test() {
  const spec = filled(false)
  if (!spec) return
  result.value = null
  result.value = await ask(props.gatewayKey, () => opcuaApi.startTest(props.gatewayKey, spec))
}

function trust() {
  form.fingerprint = toConfirm.value!.fingerprint
  void test()
}

async function save() {
  const spec = filled(true)
  if (!spec || saving.value) return
  saving.value = true
  try {
    emit('saved', await opcuaApi.saveServer(props.gatewayKey, spec, props.server?.id))
    emit('update:modelValue', false)
    ElMessage.success(t('common.saved'))
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="server ? $t('collector.opcua.server.editTitle', { name: server.name }) : $t('collector.opcua.server.addTitle')"
    width="min(620px, 94vw)"
    :close-on-click-modal="false"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <el-form label-width="110px" @submit.prevent="save">
      <el-form-item :label="$t('collector.opcua.servers.name')" required>
        <el-input v-model="form.name" maxlength="64" :placeholder="$t('collector.opcua.server.namePlaceholder')" data-test="server-name" />
      </el-form-item>
      <el-form-item :label="$t('collector.opcua.servers.url')" required>
        <el-input v-model="form.url" maxlength="512" placeholder="opc.tcp://192.168.1.20:4840" data-test="server-url" />
      </el-form-item>
      <el-form-item :label="$t('collector.opcua.server.security')">
        <el-select v-model="form.security">
          <el-option v-for="s in SECURITIES" :key="s" :value="s" :label="SECURITY_LABELS[s]" />
        </el-select>
        <div v-if="form.security === 'NONE'" class="cd-muted hint">{{ $t('collector.opcua.server.plainHint') }}</div>
      </el-form-item>
      <el-form-item :label="$t('collector.opcua.server.login')">
        <el-radio-group v-model="login">
          <el-radio value="anonymous">{{ $t('collector.opcua.server.anonymous') }}</el-radio>
          <el-radio value="password" :disabled="form.security === 'NONE'">{{ $t('collector.opcua.server.password') }}</el-radio>
        </el-radio-group>
      </el-form-item>
      <el-form-item v-if="login === 'password'" :label="$t('collector.opcua.server.account')" required>
        <el-input v-model="form.account" maxlength="32" placeholder="plc1" data-test="server-account" />
        <div class="cd-muted hint">{{ $t('collector.opcua.server.accountHint', { user: `${accountKey}_USERNAME`, password: `${accountKey}_PASSWORD` }) }}</div>
      </el-form-item>
    </el-form>

    <div aria-live="polite" data-test="server-result">
      <p v-if="busy" class="cd-muted">{{ $t('collector.opcua.server.testing') }}</p>
      <el-alert v-else-if="problem" type="error" :title="problem" :closable="false" show-icon />
      <template v-else-if="result">
        <el-alert v-if="!result.error" type="success" :title="$t(unsaved ? 'collector.opcua.server.okUnsaved' : 'collector.opcua.server.ok', { name: result.serverName ?? form.url })" :closable="false" show-icon />
        <div v-else-if="toConfirm" class="certificate">
          <div class="row">
            <strong>{{ result.error === 'SERVER_CERT_CHANGED' ? $t('collector.opcua.server.changedCertificate') : $t('collector.opcua.server.confirmCertificate') }}</strong>
            <el-button size="small" type="primary" plain data-test="trust" @click="trust">{{ $t('collector.opcua.server.trust') }}</el-button>
          </div>
          <div>{{ toConfirm.subject }}</div>
          <div class="cd-muted">{{ $t('collector.opcua.server.validUntil', { date: formatDateTime(toConfirm.notAfter) }) }}</div>
          <div class="cd-muted">{{ $t('collector.opcua.server.fingerprint') }}</div>
          <code>{{ groupFingerprint(toConfirm.fingerprint) }}</code>
        </div>
        <template v-else>
          <el-alert type="error" :title="opcuaHint(result.error)" :closable="false" show-icon>
            <template v-if="result.error === 'SECURITY_UNSUPPORTED' && result.detail">{{ $t('collector.opcua.server.offered', { list: result.detail }) }}</template>
          </el-alert>
          <div v-if="result.error === 'NOT_TRUSTED_BY_SERVER' && result.collectorCertificate" class="certificate">
            <div>{{ $t('collector.opcua.server.trustUs') }}</div>
            <div>{{ result.collectorCertificate.subject }}</div>
            <code>{{ groupFingerprint(result.collectorCertificate.fingerprint) }}</code>
          </div>
        </template>
      </template>
    </div>

    <template #footer>
      <el-button class="left" :loading="busy" @click="test">{{ $t('collector.opcua.server.test') }}</el-button>
      <el-button @click="emit('update:modelValue', false)">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="saving" @click="save">{{ $t('common.save') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint {
  flex-basis: 100%;
  line-height: 1.4;
  margin-top: var(--cd-space-1);
}
.certificate {
  margin-top: var(--cd-space-2);
  padding: var(--cd-space-3);
  background: var(--el-fill-color-light);
  border-radius: var(--cd-radius-sm);
  line-height: 1.7;
  overflow-wrap: anywhere;
}
.row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-3);
}
.left {
  float: left;
}
</style>
