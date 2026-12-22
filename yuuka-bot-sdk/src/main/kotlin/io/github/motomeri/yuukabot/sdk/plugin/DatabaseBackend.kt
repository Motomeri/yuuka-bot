package io.github.motomeri.yuukabot.sdk.plugin

import javax.sql.DataSource

/**
 * 宿主内部使用的数据库后端 SPI.
 *
 * 业务插件应注入 api 模块的 `DatabaseService`, 不应直接使用本接口. 首期未实现数据库插件,
 * 本契约只固定未来的桥接边界.
 */
interface DatabaseBackend {
    /** 返回插件专属 schema 名. */
    fun schemaName(pluginId: String): String

    /** 返回插件可用的数据源. */
    fun dataSource(pluginId: String): DataSource

    /**
     * 在插件类加载器中执行迁移.
     *
     * @param pluginId 插件 ID.
     * @param classLoader 插件类加载器.
     * @param location 迁移资源位置.
     */
    fun migrate(pluginId: String, classLoader: ClassLoader, location: String)

    /**
     * 在插件 schema 下执行事务.
     *
     * @param pluginId 插件 ID.
     * @param block 使用 JDBC 连接执行的代码.
     */
    fun <T> transaction(pluginId: String, block: (java.sql.Connection) -> T): T
}
