/**
 * swagger-ui-dist 的模块声明（包本身不带类型）：只声明「接口文档」页动态导入的 ES 打包产物，默认导出为 SwaggerUI 构造函数。
 */
declare module 'swagger-ui-dist/swagger-ui-es-bundle.js' {
  const SwaggerUI: (options: Record<string, unknown>) => unknown
  export default SwaggerUI
}
