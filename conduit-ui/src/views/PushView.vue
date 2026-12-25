<script setup lang="ts">
/**
 * 数据推送页（V0.7-B，菜单「系统管理 → 数据推送」，需要租户级 push.manage）：标签「事件推送」（缺省）与「数据转发」（第二批），
 * 与 query tab 双向同步。页头的「新建」按当前标签新建，数量到上限时置灰。只挂载当前标签，切走后不再刷新。
 */
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Plus, Reading } from '@element-plus/icons-vue'
import PageHeader from '@/components/PageHeader.vue'
import DataForwardPanel from '@/components/push/DataForwardPanel.vue'
import EventPushPanel from '@/components/push/EventPushPanel.vue'

const route = useRoute()
const router = useRouter()
const panel = ref<{ open: (item: null) => void; full: boolean } | null>(null)

const tab = computed<'events' | 'data'>({
  get: () => (route.query.tab === 'data' ? 'data' : 'events'),
  set: (value) => {
    const query = { ...route.query }
    if (value === 'data') query.tab = 'data'
    else delete query.tab
    void router.replace({ query })
  },
})
</script>

<template>
  <div>
    <PageHeader :title="$t('push.title')" :subtitle="$t('push.subtitle')">
      <template #actions>
        <el-button :icon="Reading" data-test="push-guide" @click="router.push({ name: 'access', query: { tab: 'api' } })">{{ $t('push.guide') }}</el-button>
        <el-button type="primary" :icon="Plus" data-test="push-create" :disabled="!panel || panel.full" @click="panel?.open(null)">
          {{ tab === 'data' ? $t('forward.create') : $t('push.create') }}
        </el-button>
      </template>
    </PageHeader>
    <el-tabs v-model="tab">
      <el-tab-pane :label="$t('push.tabEvents')" name="events" />
      <el-tab-pane :label="$t('push.tabData')" name="data" />
    </el-tabs>
    <DataForwardPanel v-if="tab === 'data'" ref="panel" />
    <EventPushPanel v-else ref="panel" />
  </div>
</template>
