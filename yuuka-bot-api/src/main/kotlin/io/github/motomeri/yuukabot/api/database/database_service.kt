package io.github.motomeri.yuukabot.api.database

import javax.sql.DataSource

/**
 * 提供给业务插件的、绑定其所属插件身份的数据库服务契约.
 *
 * 首期不携带任何数据库驱动或实现; 未安装 database 插件时宿主不会注册此 Bean.
 */
interface DatabaseService {
    /** 返回当前插件的专属 schema 名. */
    fun schemaName(): String

    /** 返回当前插件可用的数据源. */
    fun dataSource(): DataSource

    /**
     * 执行该插件的额外迁移脚本.
     *
     * @param location 迁移资源位置.
     */
    fun migrate(location: String = "classpath:db/migration")

    /**
     * 在插件 schema 下执行事务.
     *
     * @param block 使用 JDBC 连接的业务代码; 抛异常时回滚.
     */
    fun <T> transaction(block: (java.sql.Connection) -> T): T
}

/**
 * 数据库迁移失败时抛出的契约异常.
 *
 * @param message 失败摘要.
 * @param cause 底层原因.
 */
class DatabaseMigrationException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)
