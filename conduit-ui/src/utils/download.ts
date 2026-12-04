/** 浏览器端文件下载工具：JSON 与文本（CSV 等），内容只在浏览器内生成，不经服务器。 */

/** 以文件形式下载 JSON（浏览器端） */
export function downloadJson(filename: string, data: unknown): void {
  saveBlob(filename, new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }))
}

/** 以文件形式下载文本（如带 BOM 的 CSV）；mime 缺省为 CSV */
export function downloadText(filename: string, text: string, mime = 'text/csv;charset=utf-8'): void {
  saveBlob(filename, new Blob([text], { type: mime }))
}

/** 用临时链接触发浏览器下载，随后释放对象 URL */
function saveBlob(filename: string, blob: Blob): void {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.click()
  URL.revokeObjectURL(url)
}
