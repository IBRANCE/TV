/**
 * 插件源（`packages.json`）的官方地址与「应用包」id 过滤表。
 *
 * <p>地址是 repo 级固定端点：发新版只换 Release 资产，地址不变。
 *
 * <p>`IBRANCE/TV` 是公开仓，`packages.json` 作为最新 Release 的资产发布，
 * 匿名访问即可拉到；客户端与文档站都用这一条地址。
 */
export const DEFAULT_PLUGIN_SOURCE =
  'https://github.com/IBRANCE/TV/releases/latest/download/packages.json'

/** 清单里属于「应用自身安装包」的条目（不是插件，不能被插件安装器处理）。 */
export const APP_PC_ID = 'meow-pc'
export const APP_TV_ID = 'meow-tv'
export const APP_PACKAGE_ID = 'app'
