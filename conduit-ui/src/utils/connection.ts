/** 设备连接参数与测点数值的格式化。 */

/** 设备接入 MQTT 所需的连接参数，用于设备详情页展示。 */
export interface ConnectionInfo {
  host: string
  clientId: string
  username: string
  topic: string
  payloadExample: string
}

/**
 * 生成设备的 MQTT 连接参数与上报示例。
 * clientId 与 username 都是设备 Key，密码是设备密钥（不在此处出现）；
 * 上报 topic 为 conduit/{productKey}/{deviceKey}/up/property，payload 为 {ts, params}。
 * @param host MQTT 地址
 */
export function buildConnectionInfo(productKey: string, deviceKey: string, host: string): ConnectionInfo {
  return {
    host,
    clientId: deviceKey,
    username: deviceKey,
    topic: `conduit/${productKey}/${deviceKey}/up/property`,
    payloadExample: JSON.stringify({ ts: 1760400000000, params: { Ua: 220.1, Ia: 5.2 } }, null, 2),
  }
}

/**
 * HTTP 上报的 curl 示例（V1.1-A）：设备 Key 作用户名，密钥用占位文字（界面拿不到明文密钥）。
 * @param url 上报地址
 * @param secretText 密钥的占位文字（按当前语言）
 */
export function buildHttpExample(url: string, deviceKey: string, secretText: string): string {
  const body = JSON.stringify({ ts: 1760400000000, params: { Ua: 220.1, Ia: 5.2 } })
  return `curl -u "${deviceKey}:<${secretText}>" -H "Content-Type: application/json" \\\n  -d '${body}' \\\n  ${url}`
}

/**
 * CoAP 上报的地址与 coap-client（libcoap）示例（V1.1-D）。
 * @param server 协议与主机端口，如 coap://主机:5683
 */
export function buildCoapInfo(server: string, deviceKey: string, secretText: string): { url: string; example: string } {
  const url = `${server}/device-data?key=${deviceKey}&secret=<${secretText}>`
  const body = JSON.stringify({ ts: 1760400000000, params: { temp: 23.5, humidity: 61 } })
  return { url, example: `coap-client -m post -t application/json \\\n  -e '${body}' \\\n  "${url}"` }
}

/** 无物模型信息时的数值显示：整数原样，小数最多保留 3 位（去掉多余的 0），布尔与文本转字符串。 */
export function formatValue(value: number | string | boolean): string {
  if (typeof value === 'number') {
    return Number.isInteger(value) ? String(value) : String(Number(value.toFixed(3)))
  }
  return String(value)
}
