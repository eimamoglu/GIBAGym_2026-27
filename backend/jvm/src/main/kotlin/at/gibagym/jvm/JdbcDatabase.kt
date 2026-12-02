package at.gibagym.jvm

import at.gibagym.storage.*
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import javax.crypto.SecretKey

class JdbcDatabase(path: Path) : SqlDatabase {
    private val connection: Connection
    init {
        val absolute = path.toAbsolutePath()
        Files.createDirectories(absolute.parent)
        Class.forName("org.sqlite.JDBC")
        connection = DriverManager.getConnection("jdbc:sqlite:$absolute")
    }
    override fun execute(sql: String, args: List<Any?>) {
        connection.prepareStatement(sql).use { s ->
            args.forEachIndexed { i, value -> s.setObject(i + 1, value) }
            s.execute()
        }
    }
    override fun query(sql: String, args: List<Any?>): List<SqlRow> {
        connection.prepareStatement(sql).use { s ->
            args.forEachIndexed { i, value -> s.setObject(i + 1, value) }
            s.executeQuery().use { rs ->
                val result = mutableListOf<SqlRow>()
                while (rs.next()) {
                    result += SqlRow((1..rs.metaData.columnCount).associate { index ->
                        rs.metaData.getColumnLabel(index) to rs.getObject(index)
                    })
                }
                return result
            }
        }
    }
    override fun <T> transaction(block: () -> T): T {
        check(connection.autoCommit) { "Nested transaction not supported" }
        connection.autoCommit = false
        try {
            val result = block()
            connection.commit()
            return result
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally { connection.autoCommit = true }
    }
    override fun close() = connection.close()
}

fun openRepository(path: Path, key: SecretKey): EncryptedTrainingRepository {
    val db = JdbcDatabase(path)
    return try { EncryptedTrainingRepository(db, RecordCipher(key)) }
    catch (e: Throwable) { db.close(); throw e }
}
