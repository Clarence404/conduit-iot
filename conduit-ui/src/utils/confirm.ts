/**
 * 统一的确认框：包装 ElMessageBox.confirm，按当前界面语言补齐「确定 / 取消」按钮文字。
 * 为什么要包装：编程式消息框不在 App.vue 的 el-config-provider 之内，按钮文字不一定跟随界面语言（国际化 A Review Focus 4）；
 * 由这里在每次调用时取词条，切换语言后立即生效。全部确认框都应改用本函数，中文守护测试禁止直接调用 ElMessageBox.confirm。
 */
import { ElMessageBox, type ElMessageBoxOptions } from 'element-plus'
import { t } from '@/i18n'

/**
 * 弹出确认框。
 * @param message 正文
 * @param title 标题
 * @param options 其余 ElMessageBox 选项；其中的 confirmButtonText / cancelButtonText 优先于缺省的「确定 / 取消」
 * @returns 用户确认时 resolve；取消或关闭时 reject（与 ElMessageBox.confirm 相同，调用方照旧 catch）
 */
export async function confirmAction(message: string, title: string, options: ElMessageBoxOptions = {}): Promise<void> {
  await ElMessageBox.confirm(message, title, {
    confirmButtonText: t('common.confirm'),
    cancelButtonText: t('common.cancel'),
    ...options,
  })
}
