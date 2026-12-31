/** api/devices 测试：连接参数的请求路径。写错时网页入口会回一个 200 的页面，界面看不出错，只是端口不显示。 */
import { expect, it, vi } from 'vitest'
import { http } from './client'
import { getConnection } from './devices'

vi.mock('./client', () => ({ http: { get: vi.fn() } }))

it('asks the API for the connection parameters', async () => {
  vi.mocked(http.get).mockResolvedValue({ data: { port: 1883 } })
  await getConnection('dk 1')
  expect(http.get).toHaveBeenCalledWith('/api/v1/devices/dk%201/connection')
})
