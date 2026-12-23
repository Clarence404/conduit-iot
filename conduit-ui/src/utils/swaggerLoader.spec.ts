/** loadSwaggerUI 单元测试：动态加载 swagger-ui 的打包产物与样式，返回构造函数（兼容 CommonJS 默认导出） */
import { describe, expect, it, vi } from 'vitest'
import { loadSwaggerUI } from './swaggerLoader'

const bundle = vi.hoisted(() => vi.fn())
vi.mock('swagger-ui-dist/swagger-ui-es-bundle.js', () => ({ default: bundle }))
vi.mock('swagger-ui-dist/swagger-ui.css', () => ({}))

describe('loadSwaggerUI', () => {
  it('returns the SwaggerUI constructor from the dynamically imported bundle', async () => {
    await expect(loadSwaggerUI()).resolves.toBe(bundle)
  })
})
