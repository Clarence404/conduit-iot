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
  <el-form-item label="单位">
    <el-input v-model="form.unit" maxlength="16" />
  </el-form-item>
  <template v-if="visibility.range">
    <el-form-item label="最小值">
      <el-input v-model="form.minValue" placeholder="不限" />
    </el-form-item>
    <el-form-item label="最大值">
      <el-input v-model="form.maxValue" placeholder="不限" />
    </el-form-item>
  </template>
  <el-form-item v-if="visibility.decimals && props.decimals" label="小数位数">
    <el-input v-model="form.decimals" placeholder="0～6，不填则不格式化" />
  </el-form-item>
  <el-form-item v-if="visibility.enumItems" label="枚举项" required>
    <div class="enum-items">
      <div v-for="(item, index) in form.enumItems" :key="index" class="enum-row">
        <el-input v-model="item.value" placeholder="值（整数）" class="enum-value" />
        <el-input v-model="item.label" placeholder="名称" />
        <el-button link type="danger" @click="removeEnumItem(index)">删除</el-button>
      </div>
      <el-button link type="primary" @click="addEnumItem">添加枚举项</el-button>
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
