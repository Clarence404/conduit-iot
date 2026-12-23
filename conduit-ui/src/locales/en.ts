/**
 * 英文词条：键路径与 zh-CN.ts 完全一致（类型 MessageSchema 约束），不得含中文；用词以 docs/i18n-glossary.md 为准。
 */
import type { MessageSchema } from './zh-CN'

const en: MessageSchema = {
  common: {
    confirm: 'OK',
    cancel: 'Cancel',
    save: 'Save',
    close: 'Close',
    retry: 'Retry',
    loading: 'Loading',
    noData: 'No data',
  },
  errors: {
    requestFailed: 'Request failed ({status})',
    network: 'Unable to reach the server',
    unknown: 'Unknown error',
    chunkLoad: 'Failed to load page resources; refresh the page and try again',
  },
  language: {
    menu: 'Language',
    saveFailed: 'Failed to save language preference',
    chineseOnlyNotice: 'This guide is currently available in Chinese only.',
  },
}

export default en
