<script setup lang="ts">
/**
 * 告警规则管理页（V0.5-B spec 9，菜单「告警 → 规则管理」）：筛选栏（产品 Key、规则类型）+ 规则表格；
 * 表格、启用开关、新建 / 编辑 / 删除对话框都在 ProductRulesPanel 里（与产品详情「规则」标签共用）。
 * 需要 alarm.read 才能进入；写操作按 rule.manage 显示，只读身份看不到开关与按钮。
 */
import { reactive, ref } from 'vue'
import type { AlarmRuleType } from '@/api/alarms'
import { RULE_TYPE_LABELS } from '@/utils/alarm'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import ProductRulesPanel from '@/components/product/ProductRulesPanel.vue'

const filters = reactive<{ productKey: string; type: AlarmRuleType | '' }>({ productKey: '', type: '' })
/** 已应用的条件：点「查询」才生效 */
const applied = ref<{ productKey: string; type: AlarmRuleType | '' }>({ productKey: '', type: '' })

function search() {
  applied.value = { productKey: filters.productKey.trim(), type: filters.type }
}

function reset() {
  filters.productKey = ''
  filters.type = ''
  search()
}
</script>

<template>
  <div>
    <PageHeader title="规则管理" subtitle="配置阈值持续、离线超时与按日累计三类告警规则；触发的告警在告警中心查看与确认。" />
    <div class="cd-panel">
      <FilterBar @search="search" @reset="reset">
        <el-form-item label="产品">
          <el-input v-model="filters.productKey" clearable placeholder="产品 Key" class="filter-input" />
        </el-form-item>
        <el-form-item label="规则类型">
          <el-select v-model="filters.type" clearable placeholder="全部" class="filter-select">
            <el-option v-for="(label, value) in RULE_TYPE_LABELS" :key="value" :label="label" :value="value" />
          </el-select>
        </el-form-item>
      </FilterBar>
      <ProductRulesPanel :product-key="applied.productKey || undefined" :type="applied.type" />
    </div>
  </div>
</template>

<style scoped>
.filter-input {
  width: 160px;
}
.filter-select {
  width: 130px;
}
</style>
