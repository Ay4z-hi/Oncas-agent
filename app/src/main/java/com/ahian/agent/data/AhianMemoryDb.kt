package com.ahian.agent.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** One remembered fact, for example "Browser -> Firefox". */
data class MemoryFact(
    val key: String,
    val value: String,
    val updatedAt: Long
)

/** One instant multi-step macro, for example "night mode" -> "flashlight off, volume down". */
data class Routine(
    val trigger: String,
    val actionsCsv: String,
    val updatedAt: Long
) {
    /** The single local actions inside this routine. */
    val actions: List<String>
        get() = actionsCsv.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
}

/**
 * Tiny on-device memory. Uses SQLiteOpenHelper only, so there is zero KSP and no
 * annotation processor in the build.
 */
class AhianMemoryDb(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE (
                $COL_KEY TEXT PRIMARY KEY NOT NULL,
                $COL_VALUE TEXT NOT NULL,
                $COL_UPDATED_AT INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $ROUTINE_TABLE (
                $COL_TRIGGER TEXT PRIMARY KEY NOT NULL,
                $COL_ACTIONS TEXT NOT NULL,
                $COL_UPDATED_AT INTEGER NOT NULL
            )
            """.trimIndent()
        )
        seedRoutines(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Only add what is missing. Saved facts survive an upgrade.
        onCreate(db)
    }

    /** Two editable examples, so a new user can try a routine at once. */
    private fun seedRoutines(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        DEFAULT_ROUTINES.forEach { (trigger, actions) ->
            val values = ContentValues().apply {
                put(COL_TRIGGER, trigger)
                put(COL_ACTIONS, actions)
                put(COL_UPDATED_AT, now)
            }
            db.insertWithOnConflict(ROUTINE_TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    // ------------------------------------------------------------------ facts

    /** Adds or replaces a fact. Returns false when the input is empty. */
    @Synchronized
    fun saveFact(factKey: String, factValue: String): Boolean {
        val key = factKey.trim()
        val value = factValue.trim()
        if (key.isEmpty() || value.isEmpty()) return false
        val values = ContentValues().apply {
            put(COL_KEY, key)
            put(COL_VALUE, value)
            put(COL_UPDATED_AT, System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        return true
    }

    /** Deletes a fact by exact key. Returns true when a row was removed. */
    @Synchronized
    fun deleteFact(factKey: String): Boolean =
        writableDatabase.delete(TABLE, "$COL_KEY = ?", arrayOf(factKey.trim())) > 0

    /** Deletes the first fact whose key or value contains the query. */
    @Synchronized
    fun forgetFactFuzzy(query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        val like = "%$q%"
        val match = writableDatabase.rawQuery(
            "SELECT $COL_KEY FROM $TABLE WHERE $COL_KEY LIKE ? OR $COL_VALUE LIKE ? LIMIT 1",
            arrayOf(like, like)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
        return match != null && deleteFact(match)
    }

    @Synchronized
    fun allFacts(): List<MemoryFact> {
        val facts = mutableListOf<MemoryFact>()
        writableDatabase.rawQuery(
            "SELECT $COL_KEY, $COL_VALUE, $COL_UPDATED_AT FROM $TABLE ORDER BY $COL_UPDATED_AT DESC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                facts.add(
                    MemoryFact(
                        key = cursor.getString(0),
                        value = cursor.getString(1),
                        updatedAt = cursor.getLong(2)
                    )
                )
            }
        }
        return facts
    }

    @Synchronized
    fun count(): Int {
        writableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { cursor: Cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    // ------------------------------------------------------------------ routines

    /** Adds or replaces a routine. Returns false when the trigger has no actions. */
    @Synchronized
    fun saveRoutine(trigger: String, actions: List<String>): Boolean {
        val phrase = trigger.trim().lowercase()
        val clean = actions.map { it.trim() }.filter { it.isNotEmpty() }
        if (phrase.isEmpty() || clean.isEmpty()) return false
        val values = ContentValues().apply {
            put(COL_TRIGGER, phrase)
            put(COL_ACTIONS, clean.joinToString(", "))
            put(COL_UPDATED_AT, System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict(
            ROUTINE_TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE
        )
        return true
    }

    @Synchronized
    fun deleteRoutine(trigger: String): Boolean =
        writableDatabase.delete(ROUTINE_TABLE, "$COL_TRIGGER = ?", arrayOf(trigger.trim())) > 0

    @Synchronized
    fun allRoutines(): List<Routine> {
        val routines = mutableListOf<Routine>()
        writableDatabase.rawQuery(
            "SELECT $COL_TRIGGER, $COL_ACTIONS, $COL_UPDATED_AT FROM $ROUTINE_TABLE " +
                "ORDER BY $COL_UPDATED_AT ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                routines.add(
                    Routine(
                        trigger = cursor.getString(0),
                        actionsCsv = cursor.getString(1),
                        updatedAt = cursor.getLong(2)
                    )
                )
            }
        }
        return routines
    }

    /** Exact trigger match, lower case. Returns null when the command is not a routine. */
    @Synchronized
    fun findRoutine(command: String): Routine? {
        val phrase = command.trim().lowercase().replace(Regex("\\s+"), " ")
        if (phrase.isEmpty()) return null
        return allRoutines().firstOrNull { it.trigger == phrase }
    }

    /** Text block that goes into the system prompt before every cloud call. */
    @Synchronized
    fun systemPromptBlock(): String {
        val facts = allFacts()
        val routines = allRoutines()
        val builder = StringBuilder()
        if (facts.isEmpty()) {
            builder.appendLine("Local memory: empty.")
        } else {
            val lines = facts.take(40).joinToString("\n") { "- ${it.key} = ${it.value}" }
            builder.appendLine(
                "Local memory facts (user habits, app aliases, nicknames, preferences):\n$lines"
            )
        }
        if (routines.isNotEmpty()) {
            builder.appendLine()
            builder.appendLine("Saved routines (already run locally, instant):")
            routines.forEach { builder.appendLine("- \"${it.trigger}\" = ${it.actionsCsv}") }
        }
        return builder.toString().trimEnd()
    }

    companion object {
        private const val DB_NAME = "ahian_memory.db"
        private const val DB_VERSION = 2
        private const val TABLE = "facts"
        private const val COL_KEY = "fact_key"
        private const val COL_VALUE = "fact_value"
        private const val COL_UPDATED_AT = "updated_at"
        private const val ROUTINE_TABLE = "routines"
        private const val COL_TRIGGER = "trigger_phrase"
        private const val COL_ACTIONS = "actions_csv"

        private val DEFAULT_ROUTINES = listOf(
            "night mode" to "flashlight off, volume down, go home",
            "reset screen" to "go home"
        )
    }
}
