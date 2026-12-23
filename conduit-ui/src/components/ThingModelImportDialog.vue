<script setup lang="ts">
/**
 * 物模型导入对话框：选择 JSON 文件，按「合并」或「替换」方式整体导入到产品。
 * 文件在浏览器端只做 JSON 语法解析，内容校验由服务端完成；校验失败时在对话框内列出逐项错误，导入不生效。
 * 导入成功后关闭并触发 imported 事件，由父组件刷新。
 */

import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { thingModelApi } from '@/api/thingModel'
import { problemErrors, problemMessage, type ProblemFieldError } from '@/api/errors'
import type { ImportMode } from '@/api/types'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'

const props = defineProps<{ productKey: string }>()
const visible = defineModel<boolean>({ required: true })
const emit = defineEmits<{ imported: [] }>()

const mode = ref<ImportMode>('merge')
const parsed = ref<unknown>(null)
const errors = ref<ProblemFieldError[]>([])
const importing = ref(false)
const fileInput = ref<HTMLInputElement | null>(null)

/** 每次打开对话框时清空上一次的文件、方式和错误。 */
watch(visible, (open) => {
  if (open) {
    mode.value = 'merge'
    parsed.value = null
    errors.value = []
    if (fileInput.value) fileInput.value.value = ''
  }
})

/** 读取所选文件并解析为 JSON 暂存；不是合法 JSON 时提示并清空，保持「导入」按钮不可用。 */
async function onFileChange(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  errors.value = []
  parsed.value = null
  if (!file) return
  try {
    parsed.value = JSON.parse(await file.text())
  } catch {
    ElMessage.error(t('product.import.invalidJson'))
  }
}

/**
 * 提交导入。替换模式会删除文件中没有的属性，先二次确认；用户取消则不发请求。
 * 失败时把服务端返回的逐项错误显示在对话框中。
 */
async function confirmImport() {
  if (importing.value || parsed.value === null) return
  if (mode.value === 'replace') {
    try {
      await confirmAction(t('product.import.replaceConfirm'), t('product.import.title'), { type: 'warning' })
    } catch {
      return
    }
  }
  importing.value = true
  try {
    await thingModelApi.importModel(props.productKey, parsed.value, mode.value)
    visible.value = false
    ElMessage.success(t('product.import.success'))
    emit('imported')
  } catch (e) {
    errors.value = problemErrors(e)
    ElMessage.error(problemMessage(e))
  } finally {
    importing.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" :title="$t('product.import.title')" width="600px" :close-on-click-modal="false">
    <el-form label-width="80px">
      <el-form-item :label="$t('product.import.file')">
        <input ref="fileInput" type="file" accept=".json,application/json" @change="onFileChange" />
      </el-form-item>
      <el-form-item :label="$t('product.import.mode')">
        <el-radio-group v-model="mode">
          <el-radio value="merge">{{ $t('product.import.merge') }}</el-radio>
          <el-radio value="replace">{{ $t('product.import.replace') }}</el-radio>
        </el-radio-group>
      </el-form-item>
    </el-form>
    <el-alert v-if="errors.length" type="error" :closable="false" :title="$t('product.import.failedTitle')">
      <ul class="errors">
        <li v-for="(err, i) in errors" :key="i">{{ err.identifier ? $t('product.import.errorPrefix', { identifier: err.identifier }) : '' }}{{ err.message }}</li>
      </ul>
    </el-alert>
    <template #footer>
      <el-button @click="visible = false">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="importing" :disabled="parsed === null" @click="confirmImport">{{ $t('product.import.submit') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.errors {
  margin: 4px 0 0;
  padding-left: 18px;
}
</style>
