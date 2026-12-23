/**
 * 按需加载 swagger-ui（V0.7-A 补充「接口文档」页）：动态 import 打包好的 ES 版本与其样式，构建后落在独立 chunk，不进主包。
 * 不经包入口 index.js：它还会引入 standalone preset 与依赖 Node `path` 的 absolute-path.js，页面用不到。
 * 单独成模块便于在页面测试中替换（模拟加载失败）。
 */

/** SwaggerUI 构造函数（只声明本项目用到的形状） */
export type SwaggerUIConstructor = (options: Record<string, unknown>) => unknown

/**
 * 加载 swagger-ui 与 swagger-ui.css。
 * @returns SwaggerUI 构造函数（兼容 CommonJS 产物的默认导出）
 * @throws 动态导入失败（网络中断、部署后旧 chunk 已不存在）时抛出原始错误，由页面显示固定中文文案
 */
export async function loadSwaggerUI(): Promise<SwaggerUIConstructor> {
  const [mod] = await Promise.all([
    import('swagger-ui-dist/swagger-ui-es-bundle.js'),
    import('swagger-ui-dist/swagger-ui.css'),
  ])
  const m = mod as { default?: SwaggerUIConstructor } & Partial<SwaggerUIConstructor>
  return (m.default ?? m) as SwaggerUIConstructor
}
