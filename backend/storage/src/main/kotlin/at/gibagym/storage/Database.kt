package at.gibagym.storage

/** Minimal SQLite port, implemented by JDBC on desktop and SQLiteDatabase on Android. */
interface SqlDatabase : AutoCloseable {
    fun execute(sql: String, args: List<Any?> = emptyList())
    fun query(sql: String, args: List<Any?> = emptyList()): List<SqlRow>
    fun <T> transaction(block: () -> T): T
}
data class SqlRow(val values: Map<String, Any?>) {
    fun text(key: String): String = values.getValue(key) as String
    fun nullableText(key: String): String? = values[key] as String?
    fun long(key: String): Long = (values.getValue(key) as Number).toLong()
    fun bytes(key: String): ByteArray = values.getValue(key) as ByteArray
}
