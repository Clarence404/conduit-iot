<script setup lang="ts">
/**
 * 按数据类型生成的取值输入框（批量任务向导用，控件与设备详情「控制」「影子」标签一致）：
 * BOOL 单选、ENUM 下拉、INT / DOUBLE 数字框（带上下限、小数位与单位提示）、TEXT 输入框。
 * 只负责输入，不做必填与范围校验（由服务端校验）；清空时发出 undefined。
 */
import { computed } from 'vue'
import type { DataType, EnumItem } from '@/api/types'
import { formatRange } from '@/utils/thingModel'

/** 取值约束：属性与服务参数统一后的形状（属性的 minValue / maxValue 由调用方映射为 min / max） */
export interface FieldDef {
  dataType: DataType
  min: number | null
  max: number | null
  decimals: number | null
  enumItems: EnumItem[] | null
  unit: string | null
}

const props = defineProps<{ modelValue: unknown; def: FieldDef }>()
const emit = defineEmits<{ 'update:modelValue': [value: unknown] }>()

/** 数字框步长与精度：INT 步长 1、精度 0；DOUBLE 按小数位 n 取步长 10^-n；没有小数位时步长 0.1、不固定精度 */
const numberInput = computed(() => {
  const d = props.def
  if (d.dataType === 'INT') return { step: 1, precision: 0 }
  if (d.decimals === null || d.decimals === undefined) return { step: 0.1, precision: undefined }
  return { step: Number((10 ** -d.decimals).toFixed(d.decimals)), precision: d.decimals }
})

/** 范围与单位提示，如「0 ~ 100 %」 */
const hint = computed(() => {
  const d = props.def
  const range = d.min !== null || d.max !== null ? formatRange(d.min, d.max) : ''
  return [range, d.unit ?? ''].filter(Boolean).join(' ')
})
</script>

<template>
  <span class="param-field">
    <el-radio-group v-if="def.dataType === 'BOOL'" :model-value="modelValue as boolean | undefined" @update:model-value="(v: unknown) => emit('update:modelValue', v)">
      <el-radio :value="true">{{ $t('param.boolTrue') }}</el-radio>
      <el-radio :value="false">{{ $t('param.boolFalse') }}</el-radio>
    </el-radio-group>
    <el-select
      v-else-if="def.dataType === 'ENUM'"
      :model-value="modelValue as number | undefined"
      clearable
      :placeholder="$t('param.choose')"
      class="field-input"
      @update:model-value="(v: unknown) => emit('update:modelValue', v === '' ? undefined : v)"
    >
      <el-option v-for="item in def.enumItems ?? []" :key="item.value" :label="$t('history.named', { name: item.label, identifier: item.value })" :value="item.value" />
    </el-select>
    <template v-else-if="def.dataType === 'INT' || def.dataType === 'DOUBLE'">
      <el-input-number
        data-test="field-number"
        :model-value="modelValue as number | undefined"
        :min="def.min ?? undefined"
        :max="def.max ?? undefined"
        :precision="numberInput.precision"
        :step="numberInput.step"
        controls-position="right"
        class="field-input"
        @update:model-value="(v: number | undefined) => emit('update:modelValue', v)"
      />
      <span v-if="hint" class="cd-muted hint">{{ hint }}</span>
    </template>
    <el-input
      v-else
      data-test="field-text"
      :model-value="modelValue as string | undefined"
      class="field-input"
      @update:model-value="(v: string) => emit('update:modelValue', v)"
    />
  </span>
</template>

<style scoped>
.field-input {
  width: 220px;
}
.hint {
  margin-left: 8px;
}
</style>
