/**
 * 中文词条（类型基准）：en.ts 必须与本文件键路径完全一致（locales.spec.ts 校验）。
 * 分组：common（通用按钮与状态）、errors（前端兜底错误文案）、language（语言菜单与提示）；各业务模块的分组由后续任务追加。
 * 插值用 {name}；文字中的 { } @ $ | 是 vue-i18n 的语法字符，字面量须写成 {'{'} 等形式。
 */
const zhCN = {
  common: {
    confirm: '确定',
    cancel: '取消',
    save: '保存',
    close: '关闭',
    retry: '重试',
    loading: '加载中',
    noData: '暂无数据',
  },
  errors: {
    requestFailed: '请求失败（{status}）',
    network: '无法连接服务器',
    unknown: '未知错误',
    chunkLoad: '页面资源加载失败，请刷新页面重试',
  },
  language: {
    menu: '语言',
    saveFailed: '语言偏好保存失败',
    chineseOnlyNotice: '本说明暂只有中文版',
  },
}

/** 词条结构：en.ts 以此为类型，缺键或多键都会编译失败 */
export type MessageSchema = typeof zhCN

export default zhCN
