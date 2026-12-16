/**
 * 浏览器端文件下载工具：JSON 与文本（CSV 等）在浏览器内生成；downloadBlob 保存服务端返回的 Blob（V0.6-B CSV 导出，
 * 经 axios 带令牌下载后在此落盘，不能用 window.open）。
 */

/** 以文件形式下载 JSON（浏览器端） */
export function downloadJson(filename: string, data: unknown): void {
  saveBlob(filename, new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }))
}

/** 以文件形式下载文本（如带 BOM 的 CSV）；mime 缺省为 CSV */
export function downloadText(filename: string, text: string, mime = 'text/csv;charset=utf-8'): void {
  saveBlob(filename, new Blob([text], { type: mime }))
}

/** 保存一个 Blob（如服务端导出的 CSV）为文件 */
export function downloadBlob(blob: Blob, filename: string): void {
  saveBlob(filename, blob)
}

/** 用临时链接触发浏览器下载；对象 URL 延后释放，避免个别浏览器在下载开始前就失效 */
function saveBlob(filename: string, blob: Blob): void {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.click()
  setTimeout(() => URL.revokeObjectURL(url), 0)
}
