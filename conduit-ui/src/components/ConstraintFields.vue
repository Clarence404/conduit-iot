<script setup lang="ts">
/**
 * 类型约束字段（属性对话框与服务参数共用）：单位，数值型的最小值 / 最大值，可选的小数位数，枚举型的枚举项。
 * 按 form.dataType 显示或隐藏（规则见 utils/thingModel 的 fieldVisibility），隐藏字段在提交时一律为 null。
 * 直接编辑 v-model 传入的表单对象；decimals 为 false 时不显示小数位数（INT 参数不需要）。
 */
import { computed } from 'vue'
import { fieldVisibility, type ConstraintForm } from '@/utils/thingModel'

const props = withDefaults(defineProps<{ decimals?: boolean }>(), { decimals: true })
const form = defineModel<ConstraintForm>({ required: true })
const visibility = computed(() => fieldVisibility(form.value.dataType))

function addEnumItem() {
  form.value.enumItems.push({ value: '', label: '' })
}

function removeEnumItem(index: number) {
  form.value.enumItems.splice(index, 1)
}
</script>

<template>
  <el-form-item :label="$t('product.constraint.unit')">
    <el-input v-model="form.unit" maxlength="16" />
  </el-form-item>
  <template v-if="visibility.range">
    <el-form-item :label="$t('product.constraint.min')">
      <el-input v-model="form.minValue" :placeholder="$t('product.constraint.unlimited')" />
    </el-form-item>
    <el-form-item :label="$t('product.constraint.max')">
      <el-input v-model="form.maxValue" :placeholder="$t('product.constraint.unlimited')" />
    </el-form-item>
  </template>
  <el-form-item v-if="visibility.decimals && props.decimals" :label="$t('product.constraint.decimals')">
    <el-input v-model="form.decimals" :placeholder="$t('product.constraint.decimalsPlaceholder')" />
  </el-form-item>
  <el-form-item v-if="visibility.enumItems" :label="$t('product.constraint.enumItems')" required>
    <div class="enum-items">
      <div v-for="(item, index) in form.enumItems" :key="index" class="enum-row">
        <el-input v-model="item.value" :placeholder="$t('product.constraint.enumValue')" class="enum-value" />
        <el-input v-model="item.label" :placeholder="$t('product.constraint.enumName')" />
        <el-button link type="danger" @click="removeEnumItem(index)">{{ $t('common.delete') }}</el-button>
      </div>
      <el-button link type="primary" @click="addEnumItem">{{ $t('product.constraint.addEnumItem') }}</el-button>
    </div>
  </el-form-item>
</template>

<style scoped>
.enum-items {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-2);
  width: 100%;
}
.enum-row {
  display: flex;
  gap: var(--cd-space-2);
  align-items: center;
}
.enum-value {
  width: 120px;
  flex: none;
}
</style>
