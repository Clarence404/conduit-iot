<script setup lang="ts">
/**
 * 设备退役确认对话框（V0.4-B spec 5、7）：退役不可逆，要求输入完整的 deviceKey 才能确认；
 * 确认后调用 POST /devices/{deviceKey}/retire，成功发出 retired（服务端返回的设备视图）并关闭，失败提示服务端原因。
 */
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { deviceApi } from '@/api/devices'
import { problemMessage } from '@/api/errors'
import type { DeviceView } from '@/api/types'

const props = defineProps<{ deviceKey: string; deviceName: string }>()
const visible = defineModel<boolean>({ required: true })
const emit = defineEmits<{ retired: [device: DeviceView] }>()

const typed = ref('')
const submitting = ref(false)
/** 输入与 deviceKey 完全一致才能确认（区分大小写，不去空白） */
const matches = computed(() => typed.value === props.deviceKey)

watch(
  visible,
  (open) => {
    if (open) typed.value = ''
  },
  { immediate: true },
)

/** 退役；进行中忽略重复点击 */
async function confirm() {
  if (!matches.value || submitting.value) return
  submitting.value = true
  try {
    const updated = await deviceApi.retire(props.deviceKey)
    ElMessage.success('设备已退役')
    emit('retired', updated)
    visible.value = false
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" title="退役设备" width="min(480px, 92vw)" :close-on-click-modal="false">
    <el-alert type="error" show-icon :closable="false" title="不可撤销；设备将无法接入，记录与历史数据保留。" />
    <p class="text">
      退役「{{ deviceName }}」会清除它的密钥、结束进行中的密钥轮换；已连接的会话断开后无法再连。退役后不能启用、重置密钥或下发，只能查看和删除。
    </p>
    <p class="text">请输入设备 Key <code>{{ deviceKey }}</code> 确认：</p>
    <div data-test="retire-input"><el-input v-model="typed" :placeholder="deviceKey" @keyup.enter="confirm" /></div>
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button data-test="retire-confirm" type="danger" :loading="submitting" :disabled="!matches" @click="confirm">退役</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.text {
  margin: var(--cd-space-3) 0 var(--cd-space-2);
  line-height: 1.6;
}
</style>
