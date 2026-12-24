/** InvitationManagementDialog 组件测试：列出邀请及状态、只有待接受的可撤销、英文界面文字。 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import InvitationManagementDialog from './InvitationManagementDialog.vue'
import { invitationsApi, type Invitation } from '@/api/invitations'
import { setLocale } from '@/i18n'

vi.mock('@/api/invitations', () => ({ invitationsApi: { list: vi.fn(), create: vi.fn(), revoke: vi.fn() } }))

const base: Invitation = {
  id: '1', email: 'a@example.com', username: 'ann', role: 'TENANT_VIEWER',
  created_at: '2026-01-01T00:00:00Z', expires_at: '2099-01-01T00:00:00Z', accepted_at: null, revoked_at: null,
}
const ROWS: Invitation[] = [
  base,
  { ...base, id: '2', username: 'bob', accepted_at: '2026-01-02T00:00:00Z' },
  { ...base, id: '3', username: 'cat', revoked_at: '2026-01-02T00:00:00Z' },
  { ...base, id: '4', username: 'dan', expires_at: '2026-01-02T00:00:00Z' },
]

const mounted: VueWrapper[] = []
async function mountDialog() {
  const wrapper = mount(InvitationManagementDialog, { props: { modelValue: false }, global: { plugins: [ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  await wrapper.setProps({ modelValue: true })
  await flushPromises()
  return wrapper
}
const revokeButtons = () => [...document.body.querySelectorAll('.el-table__body button')]

describe('InvitationManagementDialog', () => {
  beforeEach(() => vi.mocked(invitationsApi.list).mockResolvedValue(ROWS))
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    document.body.innerHTML = ''
  })

  it('shows states and offers revoke only for pending invitations', async () => {
    await mountDialog()
    const text = document.body.textContent ?? ''
    for (const s of ['邮件邀请', '待接受', '已接受', '已撤销', '已过期', '发送邀请']) expect(text).toContain(s)
    expect(revokeButtons().map((b) => b.textContent?.trim())).toEqual(['撤销'])
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    await mountDialog()
    const text = document.body.textContent ?? ''
    for (const s of ['Email invitations', 'Pending', 'Accepted', 'Revoked', 'Expired', 'Send invitation']) expect(text).toContain(s)
    expect(revokeButtons().map((b) => b.textContent?.trim())).toEqual(['Revoke'])
    expect(text).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })
})
