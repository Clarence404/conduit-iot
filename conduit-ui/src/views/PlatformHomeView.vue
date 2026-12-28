<script setup lang="ts">
/**
 * 平台首页（未代入的平台管理员）：平台现在正常吗、哪个租户要先处理。
 * 顶部指标卡（租户、在线设备、入库速度、今日上报、异常数据）；中间全平台近 24 小时上报量与系统状态；
 * 下方需要关注的租户与租户概况，点击进入租户管理并按该租户筛选。
 * 数据来自 GET /api/v1/platform/overview/status，每 30 秒刷新；读不到的项显示「—」或「未知」，不当作 0 或正常。
 */
import { computed } from 'vue'
import { useRouter, type RouteLocationRaw } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { Connection, OfficeBuilding, TrendCharts, Upload, Warning } from '@element-plus/icons-vue'
import { platformApi, type PlatformStatus } from '@/api/platform'
import { useHomeBlock } from '@/composables/useHomeBlock'
import { useLocaleRef } from '@/i18n'
import { formatNumber } from '@/utils/format'
import { compareText, HOUR_FORMAT, trendChart } from '@/utils/homeTrend'
import { onlineRate } from '@/utils/overview'
import PageHeader from '@/components/PageHeader.vue'
import HomeBlock from '@/components/HomeBlock.vue'
import WidgetChart from '@/components/dashboard/WidgetChart.vue'

const REFRESH_MS = 30_000
/** 处理延迟超过多少毫秒提示注意 */
const LAG_WARN_MS = 30_000

const { t } = useI18n()
const locale = useLocaleRef()
const router = useRouter()
const { data, failed, load } = useHomeBlock(platformApi.status, REFRESH_MS)

const totals = computed(() => data.value?.totals)
const rate = computed(() => (totals.value ? onlineRate(totals.value.online, totals.value.enabledDevices) : null))
const chart = computed(() => (void locale.value, trendChart(data.value?.uplink?.hours ?? [], HOUR_FORMAT, t('home.uplinkCount'))))

/** 系统状态各行；ok 为 null 表示读不到 */
const health = computed(() => {
  const h = data.value?.health
  if (!h) return []
  return [
    {
      key: 'rules', name: t('platformHome.rules'),
      sub: t('platformHome.rulesSub', { running: formatNumber(h.runningStreams), total: formatNumber(h.streams) }),
      ok: h.streams === null ? null : h.runningStreams === h.streams,
    },
    {
      key: 'lag', name: t('platformHome.lag'),
      sub: h.lagMs === null ? '—' : t('platformHome.lagSub', { seconds: formatNumber(h.lagMs / 1000, 1) }),
      ok: h.lagMs === null ? null : h.lagMs < LAG_WARN_MS,
    },
    {
      key: 'rollup', name: t('platformHome.rollup'),
      sub: h.rollupPending ? t('platformHome.rollupPending', h.rollupPending) : t('platformHome.rollupDone'),
      ok: h.rollupPending === 0,
    },
    {
      key: 'push', name: t('platformHome.push'),
      sub: h.failingPushes ? t('platformHome.pushFailing', h.failingPushes) : t('platformHome.pushOk'),
      ok: h.failingPushes === 0,
    },
  ]
})

function reasonText(a: PlatformStatus['attention'][number]): string {
  if (a.reason === 'CRITICAL_ALARMS') return t('platformHome.criticalAlarms', a.count)
  if (a.reason === 'DEVICES_OFFLINE') return t('platformHome.devicesOffline', { count: formatNumber(a.count) }, a.count)
  return t('platformHome.noDevices')
}

function go(to: RouteLocationRaw) {
  void router.push(to)
}
const openTenant = (code: string) => go({ name: 'tenants', query: { keyword: code } })
</script>

<template>
  <div class="home">
    <PageHeader :title="t('platformHome.title')" :subtitle="t('platformHome.subtitle')" />

    <div class="tiles">
      <div class="tile cd-panel clickable" data-test="tile-tenants" role="link" tabindex="0" @click="go({ name: 'tenants' })" @keydown.enter="go({ name: 'tenants' })">
        <div class="tile-head"><el-icon><OfficeBuilding /></el-icon>{{ t('platformHome.tenants') }}</div>
        <div class="tile-value">{{ formatNumber(totals?.tenants) }}</div>
        <div class="tile-sub">{{ totals ? t('platformHome.tenantsSub', { active: totals.activeTenants, disabled: totals.tenants - totals.activeTenants }) : '' }}</div>
      </div>
      <div class="tile cd-panel" data-test="tile-online">
        <div class="tile-head"><el-icon><Connection /></el-icon>{{ t('platformHome.online') }}</div>
        <div class="tile-value">{{ formatNumber(totals?.online) }}</div>
        <div class="tile-sub">{{ !totals ? '' : rate === null ? t('home.presenceUnavailable') : t('platformHome.onlineSub', { total: formatNumber(totals.enabledDevices), rate }) }}</div>
      </div>
      <div class="tile cd-panel" data-test="tile-ingest">
        <div class="tile-head"><el-icon><TrendCharts /></el-icon>{{ t('platformHome.ingest') }}</div>
        <div class="tile-value">{{ formatNumber(totals?.ingestTps, 1) }}</div>
        <div class="tile-sub">{{ totals ? t('platformHome.ingestSub', { peak: formatNumber(totals.peakTps) }) : '' }}</div>
      </div>
      <div class="tile cd-panel" data-test="tile-uplink">
        <div class="tile-head"><el-icon><Upload /></el-icon>{{ t('platformHome.uplinkToday') }}</div>
        <div class="tile-value">{{ formatNumber(data?.uplink?.today) }}</div>
        <div class="tile-sub">{{ data ? compareText(data.uplink) : '' }}</div>
      </div>
      <div class="tile cd-panel" data-test="tile-dead">
        <div class="tile-head"><el-icon><Warning /></el-icon>{{ t('platformHome.dead') }}</div>
        <div class="tile-value">{{ formatNumber(data?.deadLastHour) }}</div>
        <div class="tile-sub">{{ t('platformHome.deadSub') }}</div>
      </div>
    </div>

    <div class="grid wide-left">
      <HomeBlock :title="t('platformHome.uplink24h')" :loading="!data" :failed="failed" data-test="uplink" @retry="load">
        <div v-if="data?.uplink" class="chart"><WidgetChart :option="chart" /></div>
        <div v-else class="cd-muted">{{ t('home.unavailable') }}</div>
      </HomeBlock>
      <HomeBlock :title="t('platformHome.health')" :loading="!data" :failed="failed" data-test="health" @retry="load">
        <ul>
          <li v-for="h in health" :key="h.key" class="row plain" :data-test="`health-${h.key}`">
            <div class="row-main">
              <span class="row-title">{{ h.name }}</span>
              <span class="cd-muted row-sub">{{ h.sub }}</span>
            </div>
            <el-tag :type="h.ok === null ? 'info' : h.ok ? 'success' : 'warning'" effect="light">
              {{ h.ok === null ? t('platformHome.unknown') : h.ok ? t('platformHome.normal') : t('platformHome.warn') }}
            </el-tag>
          </li>
        </ul>
      </HomeBlock>
    </div>

    <div class="grid wide-right">
      <HomeBlock :title="t('platformHome.attention')" :loading="!data" :failed="failed" data-test="attention" @retry="load">
        <div v-if="!data?.attention.length" class="cd-muted">{{ t('platformHome.allGood') }}</div>
        <ul v-else>
          <li v-for="a in data.attention" :key="a.code" class="row" role="link" tabindex="0" @click="openTenant(a.code)" @keydown.enter="openTenant(a.code)">
            <span class="row-title">{{ a.name }}</span>
            <span class="row-side">{{ reasonText(a) }}</span>
          </li>
        </ul>
      </HomeBlock>
      <HomeBlock :title="t('platformHome.overview')" :link="{ name: 'tenants' }" :link-text="t('platformHome.manage')" :loading="!data" :failed="failed" data-test="tenants" @retry="load">
        <el-empty v-if="!data?.tenants.length" :description="t('platformHome.noTenants')" :image-size="64">
          <el-button type="primary" @click="go({ name: 'tenants' })">{{ t('platformHome.goCreate') }}</el-button>
        </el-empty>
        <table v-else>
          <thead>
            <tr>
              <th>{{ t('platformHome.colTenant') }}</th>
              <th>{{ t('platformHome.colOnline') }}</th>
              <th>{{ t('platformHome.colUplink') }}</th>
              <th>{{ t('platformHome.colAlarms') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in data.tenants" :key="r.code" tabindex="0" @click="openTenant(r.code)" @keydown.enter="openTenant(r.code)">
              <td>{{ r.name }} <el-tag v-if="!r.active" size="small" type="info">{{ t('platformHome.disabled') }}</el-tag></td>
              <td>{{ formatNumber(r.onlineCount) }} / {{ formatNumber(r.enabledCount) }}</td>
              <td>{{ formatNumber(r.uplinkToday) }}</td>
              <td :class="{ critical: r.criticalAlarms > 0 }">{{ formatNumber(r.activeAlarms) }}</td>
            </tr>
          </tbody>
        </table>
      </HomeBlock>
    </div>
  </div>
</template>

<style scoped src="../styles/home.css"></style>
<style scoped>
.wide-left {
  grid-template-columns: minmax(0, 3fr) minmax(0, 2fr);
}
.wide-right {
  grid-template-columns: minmax(0, 2fr) minmax(0, 3fr);
}
table {
  width: 100%;
  border-collapse: collapse;
}
th {
  color: var(--cd-text-muted);
  font-size: 12px;
  font-weight: 400;
}
th,
td {
  padding: var(--cd-space-2);
  text-align: right;
  font-variant-numeric: tabular-nums;
}
th:first-child,
td:first-child {
  text-align: left;
}
tbody tr {
  border-top: 1px solid var(--el-border-color-lighter);
  cursor: pointer;
}
tbody tr:hover,
tbody tr:focus-visible {
  background: var(--el-fill-color-light);
  outline: none;
}
@media (max-width: 900px) {
  .wide-left,
  .wide-right {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
