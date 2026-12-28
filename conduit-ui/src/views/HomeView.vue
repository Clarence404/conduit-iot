<script setup lang="ts">
/**
 * 租户首页：回答「现在正常吗、和平时比怎么样、先处理哪一个」。
 * 顶部指标卡（在线、活跃告警、待我处理、今日上报、异常数据）；中间近 24 小时上报量与近 7 天新增告警；
 * 下方待处理告警、需要关注的设备、站点状态、按产品统计。
 * 三个接口分开取数（总览与状态每 30 秒，趋势每 5 分钟），一块失败不影响其他；没有权限的部分服务端返回 null，这里不显示。
 * 上报量与异常数据是全租户口径，只给能看全租户设备的人。
 */
import { computed } from 'vue'
import { useRouter, type RouteLocationRaw } from 'vue-router'
import { useI18n } from 'vue-i18n'
import type { EChartsCoreOption } from 'echarts/core'
import { Bell, Connection, Upload, User, Warning } from '@element-plus/icons-vue'
import { overviewApi, type AttentionDevice, type SiteStatus, type TrendPoint } from '@/api/overview'
import { usePermission } from '@/composables/usePermission'
import { useHomeBlock } from '@/composables/useHomeBlock'
import { intlLocale, useLocaleRef } from '@/i18n'
import { formatCount } from '@/utils/format'
import { canRead } from '@/utils/permissions'
import { useAuthStore } from '@/stores/auth'
import { deadText, onlineRate } from '@/utils/overview'
import { durationText } from '@/utils/duration'
import PageHeader from '@/components/PageHeader.vue'
import HomeBlock from '@/components/HomeBlock.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import AlarmSeverityTag from '@/components/alarm/AlarmSeverityTag.vue'
import WidgetChart from '@/components/dashboard/WidgetChart.vue'

const REFRESH_MS = 30_000
const TREND_MS = 300_000

const { t } = useI18n()
const locale = useLocaleRef()
const router = useRouter()
const { canWrite } = usePermission()
const auth = useAuthStore()
/** 兼容窗口（未启用细粒度授权）下只读用户也能看，因此用 canRead 而不是写操作用的 can */
const can = (permission: string) => canRead(auth.user, permission)
const overview = useHomeBlock(overviewApi.get, REFRESH_MS)
const status = useHomeBlock(overviewApi.status, REFRESH_MS)
const activity = useHomeBlock(overviewApi.activity, TREND_MS)

const data = overview.data
const alarms = computed(() => status.data.value?.alarms ?? null)
const uplink = computed(() => activity.data.value?.uplink ?? null)
const wholeTenant = computed(() => !auth.user?.authorizationEnforced || Boolean(auth.user.tenantPermissions?.includes('device.read')))
const canAlarm = computed(() => can('alarm.read'))

/** 在线率按启用的设备算：停用、退役的本来就不会在线 */
const rate = computed(() => (data.value ? onlineRate(data.value.onlineCount, data.value.enabledCount) : null))
const activeAlarms = computed(() => (alarms.value ? alarms.value.critical + alarms.value.major + alarms.value.minor : null))

/** 与昨天同时段相比；数据不全或昨天为 0 时不比较 */
const compare = computed(() => {
  const u = uplink.value
  if (!u || u.today === null) return t('home.collecting')
  if (u.todayDone === null || !u.yesterdaySameTime) return t('home.noCompare')
  const pct = Math.round((u.todayDone / u.yesterdaySameTime - 1) * 100)
  return t('home.compare', { pct: `${pct > 0 ? '+' : ''}${pct}%` })
})

function go(to: RouteLocationRaw) {
  void router.push(to)
}
const openDevice = (deviceKey: string) => go({ name: 'device-detail', params: { deviceKey } })
const openSite = (code: string) => go({ name: 'assets', query: { node: `SITE:${code}` } })

/** 需要关注的原因说明 */
function reasonText(d: AttentionDevice): string {
  if (d.reason === 'OFFLINE') return t('home.offlineFor', { duration: durationText(Date.now() - (d.since ?? Date.now())) })
  if (d.reason === 'FREQUENT_ALARMS') return t('home.alarmsToday', d.count ?? 0)
  return t('home.neverReported')
}

function siteText(s: SiteStatus): string {
  const online = t('home.onlineOf', { online: formatCount(s.onlineCount), total: s.deviceCount })
  return s.activeAlarms ? `${online} · ${t('home.activeAlarmsOf', { count: s.activeAlarms })}` : online
}

/** 两张趋势图共用的坐标与提示；没有统计的点留空，不画成 0 */
function chart(points: TrendPoint[], type: 'line' | 'bar', format: Intl.DateTimeFormatOptions, name: string): EChartsCoreOption {
  void locale.value
  const f = new Intl.DateTimeFormat(intlLocale(), format)
  return {
    grid: { left: 8, right: 12, top: 12, bottom: 4, containLabel: true },
    tooltip: { trigger: 'axis' },
    xAxis: { type: 'category', boundaryGap: type === 'bar', data: points.map((p) => f.format(p.at)), axisTick: { show: false } },
    yAxis: { type: 'value', minInterval: 1, splitNumber: 3 },
    series: [{
      type, name, data: points.map((p) => p.count), connectNulls: false,
      ...(type === 'line' ? { showSymbol: false, areaStyle: { opacity: 0.1 } } : { barMaxWidth: 28 }),
    }],
  }
}
const uplinkChart = computed(() =>
  chart(uplink.value?.hours ?? [], 'line', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }, t('home.uplinkCount')))
const alarmChart = computed(() =>
  chart(activity.data.value?.alarms ?? [], 'bar', { month: '2-digit', day: '2-digit', timeZone: 'Asia/Shanghai' }, t('home.newAlarms')))
</script>

<template>
  <div class="home">
    <PageHeader :title="t('home.title')" :subtitle="t('home.subtitle')" />

    <div class="tiles">
      <div class="tile cd-panel clickable" data-test="tile-online" role="link" tabindex="0" @click="go({ name: 'devices' })" @keydown.enter="go({ name: 'devices' })">
        <div class="tile-head"><el-icon><Connection /></el-icon>{{ t('home.online') }}</div>
        <div class="tile-value">{{ formatCount(data?.onlineCount) }}<small> / {{ formatCount(data?.enabledCount) }}</small></div>
        <div class="tile-sub">{{ !data ? '' : rate === null ? t('home.presenceUnavailable') : t('home.onlineRate', { rate }) }}</div>
      </div>
      <template v-if="canAlarm">
        <div class="tile cd-panel clickable" data-test="tile-alarms" role="link" tabindex="0" @click="go({ name: 'alarms' })" @keydown.enter="go({ name: 'alarms' })">
          <div class="tile-head"><el-icon><Bell /></el-icon>{{ t('home.activeAlarms') }}</div>
          <div class="tile-value">{{ formatCount(activeAlarms) }}</div>
          <div v-if="alarms" class="tile-sub">
            <span :class="{ critical: alarms.critical > 0 }">{{ t('home.critical', { count: alarms.critical }) }}</span>
            · {{ t('home.major', { count: alarms.major }) }} · {{ t('home.minor', { count: alarms.minor }) }}
          </div>
        </div>
        <div class="tile cd-panel clickable" data-test="tile-mine" role="link" tabindex="0" @click="go({ name: 'alarms', query: { assignee: 'me' } })" @keydown.enter="go({ name: 'alarms', query: { assignee: 'me' } })">
          <div class="tile-head"><el-icon><User /></el-icon>{{ t('home.mine') }}</div>
          <div class="tile-value">{{ formatCount(alarms?.mine) }}</div>
          <div class="tile-sub">{{ t('home.mineHint') }}</div>
        </div>
      </template>
      <template v-if="wholeTenant">
        <div class="tile cd-panel" data-test="tile-uplink">
          <div class="tile-head"><el-icon><Upload /></el-icon>{{ t('home.uplinkToday') }}</div>
          <div class="tile-value">{{ formatCount(uplink?.today) }}</div>
          <div class="tile-sub">{{ activity.data.value ? compare : '' }}</div>
        </div>
        <div class="tile cd-panel" data-test="tile-dead">
          <div class="tile-head"><el-icon><Warning /></el-icon>{{ t('home.dead') }}</div>
          <div class="tile-value">{{ formatCount(data?.deadLastHour?.total) }}</div>
          <div class="tile-sub">{{ data ? deadText(data.deadLastHour) : '' }}</div>
        </div>
      </template>
    </div>

    <div v-if="wholeTenant || canAlarm" class="grid charts">
      <HomeBlock v-if="wholeTenant" :title="t('home.uplink24h')" :loading="!activity.data.value" :failed="activity.failed.value" data-test="uplink" @retry="activity.load">
        <div v-if="uplink" class="chart"><WidgetChart :option="uplinkChart" /></div>
        <div v-else class="cd-muted">{{ t('home.unavailable') }}</div>
      </HomeBlock>
      <HomeBlock v-if="canAlarm" :title="t('home.alarms7d')" :loading="!activity.data.value" :failed="activity.failed.value" data-test="alarm-trend" @retry="activity.load">
        <div class="chart"><WidgetChart :option="alarmChart" /></div>
      </HomeBlock>
    </div>

    <div class="grid">
      <HomeBlock v-if="canAlarm" :title="t('home.openAlarms')" :link="{ name: 'alarms' }" :link-text="t('home.allAlarms')" :loading="!status.data.value" :failed="status.failed.value" data-test="open-alarms" @retry="status.load">
        <div v-if="!alarms?.top.length" class="cd-muted">{{ t('home.noAlarms') }}</div>
        <ul v-else>
          <li v-for="a in alarms.top" :key="a.id" class="row" role="link" tabindex="0" @click="go({ name: 'alarm-detail', params: { id: a.id } })" @keydown.enter="go({ name: 'alarm-detail', params: { id: a.id } })">
            <div class="row-main">
              <span class="row-title">{{ a.ruleName }}</span>
              <span class="cd-muted row-sub">{{ a.deviceName ?? a.deviceKey }} · <RelativeTime :value="a.openedAt" /></span>
            </div>
            <AlarmSeverityTag :severity="a.severity" />
          </li>
        </ul>
      </HomeBlock>

      <HomeBlock :title="t('home.attention')" :link="{ name: 'devices' }" :link-text="t('home.allDevices')" :loading="!status.data.value" :failed="status.failed.value" data-test="attention" @retry="status.load">
        <div v-if="!status.data.value?.attention" class="cd-muted">{{ t('home.presenceUnavailable') }}</div>
        <div v-else-if="!status.data.value.attention.length" class="cd-muted">{{ t('home.allGood') }}</div>
        <ul v-else>
          <li v-for="d in status.data.value.attention" :key="d.deviceKey" class="row" role="link" tabindex="0" @click="openDevice(d.deviceKey)" @keydown.enter="openDevice(d.deviceKey)">
            <div class="row-main">
              <span class="row-title">{{ d.name }}</span>
              <span class="cd-muted row-sub">{{ d.productName ?? '—' }}</span>
            </div>
            <span class="row-side">{{ reasonText(d) }}</span>
          </li>
        </ul>
      </HomeBlock>

      <HomeBlock v-if="can('site.read') && status.data.value?.sites !== null" :title="t('home.sites')" :link="can('asset.read') ? { name: 'assets' } : undefined" :link-text="t('home.allAssets')" :loading="!status.data.value" :failed="status.failed.value" data-test="sites" @retry="status.load">
        <div v-if="!status.data.value?.sites?.length" class="cd-muted">{{ t('home.noDevices') }}</div>
        <ul v-else>
          <li v-for="s in status.data.value.sites" :key="s.siteCode" class="row" :class="{ plain: !can('asset.read') }" @click="can('asset.read') && openSite(s.siteCode)">
            <div class="row-main">
              <span class="row-title">{{ s.name }}</span>
              <span class="cd-muted row-sub">{{ siteText(s) }}</span>
            </div>
            <el-progress v-if="s.onlineCount !== null" class="row-bar" :percentage="onlineRate(s.onlineCount, s.deviceCount) ?? 0" :show-text="false" :stroke-width="6" status="success" />
          </li>
        </ul>
      </HomeBlock>

      <HomeBlock :title="t('home.byProduct')" :link="{ name: 'products' }" :link-text="t('home.allProducts')" :loading="!data" :failed="overview.failed.value" class="by-product" @retry="overview.load">
        <el-empty v-if="!data?.products.length" :description="t('home.noProducts')" :image-size="64">
          <el-button v-if="canWrite" type="primary" @click="go({ name: 'products' })">{{ t('home.createProduct') }}</el-button>
        </el-empty>
        <ul v-else>
          <li v-for="p in data.products.slice(0, 6)" :key="p.productKey" class="row" role="link" tabindex="0" @click="go({ name: 'product-detail', params: { productKey: p.productKey } })" @keydown.enter="go({ name: 'product-detail', params: { productKey: p.productKey } })">
            <div class="row-main">
              <span class="row-title">{{ p.name }}</span>
              <span class="cd-muted row-sub">{{ t('home.onlineOf', { online: formatCount(p.onlineCount), total: p.deviceCount }) }}</span>
            </div>
            <el-progress v-if="p.onlineCount !== null" class="row-bar" :percentage="onlineRate(p.onlineCount, p.deviceCount) ?? 0" :show-text="false" :stroke-width="6" status="success" />
          </li>
        </ul>
      </HomeBlock>
    </div>
  </div>
</template>

<style scoped>
.tiles,
.grid {
  display: grid;
  gap: var(--cd-space-4);
  margin-bottom: var(--cd-space-4);
}
.tiles {
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
}
.grid {
  grid-template-columns: repeat(auto-fit, minmax(min(420px, 100%), 1fr));
}
.tile {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-1, 4px);
}
.clickable {
  cursor: pointer;
}
.clickable:hover,
.clickable:focus-visible {
  outline: 1px solid var(--el-color-primary);
}
.tile-head {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  color: var(--cd-text-muted);
  font-size: 13px;
}
.tile-value {
  color: var(--el-text-color-primary);
  font-size: 28px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.tile-value small {
  color: var(--cd-text-muted);
  font-size: 16px;
  font-weight: 400;
}
.tile-sub {
  min-height: 18px;
  color: var(--cd-text-muted);
  font-size: 12px;
}
.critical {
  color: var(--el-color-danger);
}
.chart {
  height: 200px;
}
ul {
  margin: 0;
  padding: 0;
  list-style: none;
}
.row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-3);
  padding: var(--cd-space-2);
  border-radius: var(--cd-radius-sm);
  cursor: pointer;
}
.row.plain {
  cursor: default;
}
.row:hover,
.row:focus-visible {
  background: var(--el-fill-color-light);
  outline: none;
}
.row-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.row-title {
  overflow: hidden;
  color: var(--el-text-color-primary);
  white-space: nowrap;
  text-overflow: ellipsis;
}
.row-sub {
  font-size: 12px;
}
.row-side {
  flex-shrink: 0;
  color: var(--el-text-color-regular);
  font-size: 13px;
}
.row-bar {
  flex: 0 0 120px;
}
</style>
