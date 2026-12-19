/**
 * 纯函数实现已下沉到 `@/utils/playError`：composables 不再反向依赖 components。
 * 这里保留兼容出口，供仓库内仍按旧路径导入的测试继续通过；新代码请直接用 utils 路径。
 */
export * from '@/utils/playError'
