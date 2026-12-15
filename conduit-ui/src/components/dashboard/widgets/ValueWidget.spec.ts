/**
 * ValueWidget 组件测试（V0.6-A spec 5.3、5.5）：阈值越过 warning / critical 分别着色（ABOVE / BELOW）、枚举显示文字、
 * 无样本显示「—」、设备查不到显示「无权查看或已删除」、取数失败显示「加载失败，重试」。
 */
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import ValueWidget from './ValueWidget.vue'
import type { ValueConfig } from '@/api/dashboards'
import type { LatestBatchDevice, LatestBatchValue } from '@/api/types'
import type { LatestEntry } from '@/composables/useDashboardData'

function dev(v: Partial<LatestBatchValue>): LatestBatchDevice {
  return {
    deviceKey: 'dk1',
    deviceName: '一号逆变器',
    online: true,
    values: [{ identifier: 'pac', name: '交流功率', value: 41.371, ts: 1_765_800_000_000, unit: 'kW', decimals: 2, type: 'DOUBLE', enumLabel: null, ...v }],
  }
}

function mountValue(latest: LatestEntry, config: Partial<ValueConfig> = {}) {
  return mount(ValueWidget, {
    props: { title: '功率', config: { deviceKey: 'dk1', property: 'pac', ...config }, latest },
    global: { plugins: [ElementPlus] },
  })
}

describe('ValueWidget', () => {
  it('shows the value with model decimals and unit, config overriding them', () => {
    expect(mountValue(dev({})).find('[data-test="value"]').text()).toBe('41.37')
    expect(mountValue(dev({})).text()).toContain('kW')
    const w = mountValue(dev({}), { unit: 'W', decimals: 0 })
    expect(w.find('[data-test="value"]').text()).toBe('41')
    expect(w.text()).toContain('W')
  })

  it('thresholdColorsAboveAndBelow', () => {
    const above = { direction: 'ABOVE' as const, warning: 40, critical: 50 }
    expect(mountValue(dev({ value: 39 }), { thresholds: above }).find('[data-test="value"]').attributes('data-level')).toBe('normal')
    expect(mountValue(dev({ value: 45 }), { thresholds: above }).find('[data-test="value"]').attributes('data-level')).toBe('warning')
    expect(mountValue(dev({ value: 55 }), { thresholds: above }).find('[data-test="value"]').attributes('data-level')).toBe('critical')

    const below = { direction: 'BELOW' as const, warning: 20, critical: 10 }
    expect(mountValue(dev({ value: 25 }), { thresholds: below }).find('[data-test="value"]').attributes('data-level')).toBe('normal')
    expect(mountValue(dev({ value: 15 }), { thresholds: below }).find('[data-test="value"]').attributes('data-level')).toBe('warning')
    expect(mountValue(dev({ value: 5 }), { thresholds: below }).find('[data-test="value"]').attributes('data-level')).toBe('critical')
  })

  it('enumLabelShownForEnum', () => {
    const w = mountValue(dev({ value: 2, type: 'ENUM', enumLabel: '运行中', unit: null, decimals: null }), { thresholds: { direction: 'ABOVE', warning: 1 } })
    expect(w.find('[data-test="value"]').text()).toBe('运行中')
    // 阈值只对数值属性启用
    expect(w.find('[data-test="value"]').attributes('data-level')).toBe('normal')
    expect(mountValue(dev({ value: true, type: 'BOOL', enumLabel: null, unit: null, decimals: null })).find('[data-test="value"]').text()).toBe('是')
  })

  it('dashWhenNoSample', () => {
    const w = mountValue(dev({ value: null, ts: null }), { thresholds: { direction: 'ABOVE', warning: -1 } })
    expect(w.find('[data-test="value"]').text()).toBe('—')
    expect(w.find('[data-test="value"]').attributes('data-level')).toBe('normal')
    expect(w.text()).not.toContain('0')
  })

  it('missingShowsNoAccess', () => {
    expect(mountValue('missing').text()).toContain('无权查看或已删除')
  })

  it('shows 加载失败，重试 on error and emits retry', async () => {
    const w = mountValue('error')
    expect(w.text()).toContain('加载失败，重试')
    await w.find('[data-test="widget-retry"]').trigger('click')
    expect(w.emitted('retry')).toHaveLength(1)
  })
})
