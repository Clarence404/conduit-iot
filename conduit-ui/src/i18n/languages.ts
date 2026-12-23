/**
 * 语言选项：名称用各语言的自称（「中文」「English」），不随界面语言翻译；中文守护测试永久豁免本文件。
 */
import type { AppLocale } from './index'

/** 语言菜单与个人设置的选项，顺序即显示顺序 */
export const LANGUAGE_OPTIONS: ReadonlyArray<{ value: AppLocale; label: string }> = [
  { value: 'zh-CN', label: '中文' },
  { value: 'en', label: 'English' },
]
