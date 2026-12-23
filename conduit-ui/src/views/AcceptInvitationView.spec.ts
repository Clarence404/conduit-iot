/** AcceptInvitationView 组件测试：展示邀请信息、两次密码不一致提示、英文界面文字。 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AcceptInvitationView from './AcceptInvitationView.vue'
import { invitationsApi } from '@/api/invitations'
import { setLocale } from '@/i18n'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'

vi.mock('@/api/invitations', () => ({ invitationsApi: { preview: vi.fn(), accept: vi.fn() } }))

const mounted: VueWrapper[] = []
async function mountView() {
  vi.mocked(invitationsApi.preview).mockResolvedValue({ username: 'ann', email: 'a@example.com', tenant_name: 'East' })
  const router = createTestRouter()
  await router.push('/home?token=t')
  await router.isReady()
  const wrapper = mount(AcceptInvitationView, { global: { plugins: [createTestPinia(), router, ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  await settle()
  return wrapper
}

async function fill(wrapper: VueWrapper, password: string, confirm: string) {
  const inputs = wrapper.findAll('input')
  await inputs[0].setValue(password)
  await inputs[1].setValue(confirm)
  await wrapper.find('button.el-button--primary').trigger('click')
  await settle()
}

describe('AcceptInvitationView', () => {
  afterEach(() => mounted.splice(0).forEach((w) => w.unmount()))

  it('shows the invitation and rejects mismatched passwords', async () => {
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('接受 Conduit IoT 邀请')
    expect(wrapper.text()).toContain('账号：ann（a@example.com）')
    await fill(wrapper, 'Abcd1234', 'Abcd1235')
    expect(wrapper.text()).toContain('两次密码不一致')
    expect(invitationsApi.accept).not.toHaveBeenCalled()
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('Accept Conduit IoT Invitation')
    expect(wrapper.text()).toContain('Account: ann (a@example.com)')
    await fill(wrapper, 'Abcd1234', 'Abcd1235')
    expect(wrapper.text()).toContain('The passwords do not match')
    expect(wrapper.text()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })
})
