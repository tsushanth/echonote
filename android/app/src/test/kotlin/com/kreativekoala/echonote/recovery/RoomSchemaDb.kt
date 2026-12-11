package com.kreativekoala.echonote.recovery

import org.json.JSONObject
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * A real SQLite database (sqlite-jdbc, in memory) built from the JSON that Room exports for a database version, so the
 * migration and the DAO's SQL are exercised against the exact tables Room creates, without a device.
 */
object RoomSchemaDb {
    private const val DB = "com.kreativekoala.echonote.data.local.EchoNoteDatabase"

    fun schemaFile(version: Int) = File("schemas/$DB/$version.json")

    fun open(version: Int): Connection {
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        val db = JSONObject(schemaFile(version).readText()).getJSONObject("database")
        val entities = db.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            val table = e.getString("tableName")
            conn.createStatement().use { it.execute(e.getString("createSql").replace("\${TABLE_NAME}", table)) }
            val idx = e.optJSONArray("indices")
            if (idx != null) for (j in 0 until idx.length()) {
                conn.createStatement().use { it.execute(idx.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table)) }
            }
        }
        return conn
    }

    data class Col(val name: String, val type: String, val notNull: Boolean, val pk: Int, val default: String?)

    fun columns(conn: Connection, table: String): List<Col> = conn.createStatement().use { st ->
        st.executeQuery("PRAGMA table_info(`$table`)").use { rs ->
            buildList { while (rs.next()) add(Col(rs.getString("name"), rs.getString("type"), rs.getInt("notnull") == 1, rs.getInt("pk"), rs.getString("dflt_value"))) }
        }
    }

    /** Inserts one row, filling every other NOT NULL column that has no default with an empty value. */
    fun insertRecording(conn: Connection, values: Map<String, Any?>) {
        val cols = columns(conn, "recordings")
        val all = LinkedHashMap<String, Any?>(values)
        for (c in cols) if (c.name !in all && c.notNull && c.default == null) all[c.name] = if (c.type.uppercase().contains("INT")) 0 else ""
        val names = all.keys.joinToString(",") { "`$it`" }
        conn.prepareStatement("INSERT INTO recordings ($names) VALUES (${all.keys.joinToString(",") { "?" }})").use { ps ->
            all.values.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.executeUpdate()
        }
    }
}
