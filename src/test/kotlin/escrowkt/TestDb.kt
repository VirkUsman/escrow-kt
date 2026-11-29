package escrowkt

import org.testcontainers.containers.PostgreSQLContainer

/** One Postgres container for the whole test JVM, migrated once and emptied between tests. */
object TestDb {
    private val container = PostgreSQLContainer("postgres:16-alpine").apply { start() }

    val db: Db by lazy {
        val db = Db.connect(container.jdbcUrl, container.username, container.password, maxPool = 30)
        Db.migrate(db.dataSource)
        db
    }

    fun reset() {
        db.dataSource.connection.use { c ->
            c.createStatement().use { st ->
                val tables = mutableListOf<String>()
                st.executeQuery(
                    "SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename NOT IN ('flyway_schema_history', 'milestone_transitions')",
                ).use { rs -> while (rs.next()) tables += rs.getString(1) }
                if (tables.isNotEmpty()) st.execute("TRUNCATE ${tables.joinToString(", ")} CASCADE")
            }
        }
    }

    init {
        Runtime.getRuntime().addShutdownHook(Thread { container.stop() })
    }
}
