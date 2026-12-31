/** ConnectionDialog 组件测试：显示 clientId、username 与上报 topic，「关闭」更新 v-model */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import ConnectionDialog from './ConnectionDialog.vue'
import { setLocale } from '@/i18n'
import { settle } from '@/test/viewTestUtils'
import { getConnection } from '@/api/devices'

vi.mock('@/api/devices', () => ({ getConnection: vi.fn() }))

beforeEach(() => {
  vi.mocked(getConnection).mockResolvedValue({ host: null, port: 1883, tlsPort: null, coapPort: null, coapTlsPort: null })
})

describe('ConnectionDialog', () => {
  it('shows the MQTT parameters of the device and closes', async () => {
    const wrapper = mount(ConnectionDialog, {
      props: { modelValue: true, productKey: 'pk1', deviceKey: 'dk1' },
      global: { plugins: [ElementPlus] },
      attachTo: document.body,
    })
    await settle()

    const text = document.body.textContent ?? ''
    expect(text).toContain('conduit/pk1/dk1/up/property')
    expect(text).toContain('设备密钥（创建或重置时显示）')
    expect(text).not.toContain('device-data')

    // 只显示产品选的那一种。HTTP 上报与网页同一入口，示例里不出现真实密钥
    await wrapper.setProps({ protocol: 'HTTP' })
    const http = document.body.textContent ?? ''
    expect(http).not.toContain('conduit/pk1/dk1/up/property')
    expect(http).toContain(`POST ${window.location.origin}/api/v1/device-data`)
    expect(http).toContain('curl -u "dk1:<设备密钥>"')

    const close = Array.from(document.body.querySelectorAll('button')).find((b) => b.textContent?.trim() === '关闭')
    close!.click()
    expect(wrapper.emitted('update:modelValue')).toEqual([[false]])
    wrapper.unmount()
  })

  /** 地址与端口以服务端为准：打开加密后两个端口都标明，关掉明文口后不再显示它。 */
  it('shows the host and ports the server provides', async () => {
    const show = async () => {
      const wrapper = mount(ConnectionDialog, {
        props: { modelValue: true, productKey: 'pk1', deviceKey: 'dk1' },
        global: { plugins: [ElementPlus] },
        attachTo: document.body,
      })
      await settle()
      const text = document.body.textContent ?? ''
      wrapper.unmount()
      return text
    }
    vi.mocked(getConnection).mockResolvedValue({ host: 'mqtt.example', port: 1884, tlsPort: 8883, coapPort: null, coapTlsPort: null })
    const both = await show()
    expect(both).toContain('mqtt.example')
    expect(both).toContain('端口（加密 TLS）8883')
    expect(both).toContain('端口（不加密）1884')

    vi.mocked(getConnection).mockResolvedValue({ host: null, port: null, tlsPort: 8883, coapPort: null, coapTlsPort: null })
    expect(await show()).not.toContain('不加密')

    vi.mocked(getConnection).mockRejectedValue(new Error('down'))
    expect(await show()).toContain('端口1883')
  })

  /** 没打开时直说；打开后优先给加密地址，示例里没有真实密钥。 */
  it('shows how to report over CoAP, or that it is not enabled', async () => {
    const show = async (coapPort: number | null, coapTlsPort: number | null) => {
      vi.mocked(getConnection).mockResolvedValue({ host: null, port: 1883, tlsPort: null, coapPort, coapTlsPort })
      const wrapper = mount(ConnectionDialog, {
        props: { modelValue: true, productKey: 'pk1', deviceKey: 'dk1', protocol: 'COAP' },
        global: { plugins: [ElementPlus] },
        attachTo: document.body,
      })
      await settle()
      const text = document.body.textContent ?? ''
      wrapper.unmount()
      return text
    }
    expect(await show(null, null)).toContain('平台没有打开 CoAP')
    expect(await show(5683, null)).toContain('POST coap://localhost:5683/device-data?key=dk1&secret=<设备密钥>')
    expect(await show(5683, 5684)).toContain('POST coaps://localhost:5684/device-data')
  })

  it('renders the dialog in English', async () => {
    setLocale('en', { persist: false })
    const wrapper = mount(ConnectionDialog, {
      props: { modelValue: true, productKey: 'pk1', deviceKey: 'dk1' },
      global: { plugins: [ElementPlus] },
      attachTo: document.body,
    })
    await settle()

    const text = document.body.textContent ?? ''
    expect(document.body.querySelector('.el-dialog__title')!.textContent).toBe('Connection parameters (MQTT)')
    expect(text).toContain('Device secret (shown only on creation or reset)')
    expect(text).toContain('Publish topic')
    expect(Array.from(document.body.querySelectorAll('button')).map((b) => b.textContent?.trim())).toContain('Close')
    wrapper.unmount()
  })
})
