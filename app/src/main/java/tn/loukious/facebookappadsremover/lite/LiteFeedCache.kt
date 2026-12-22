package tn.loukious.facebookappadsremover.lite

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Hooker
import tn.loukious.facebookappadsremover.core.L

/**
 * Keeps hidden stories out of Lite's local feed cache.
 *
 * Lite stores feed stories in a `feed_units` table and shows them at startup
 * and offline. New rows of a hidden category are not stored, and rows stored
 * earlier are left out when Lite picks the best ones to show. Lookups of one
 * story by key are not touched. Platform methods and SQL text only, so there
 * is nothing here to rediscover per release.
 */
internal object LiteFeedCache {
    private const val TAG = "FBAR.LiteCache"
    private const val TABLE = "feed_units"
    private const val CATEGORY = "story_category"
    private const val GAP = "min_gap_index"
    private const val WHERE = " WHERE "
    private const val ORDER_BY = " ORDER BY "

    private var installed = false

    @Synchronized
    fun install(module: XposedInterface) {
        if (installed) return
        installed = true
        val methods = SQLiteDatabase::class.java.declaredMethods
        // query() and rawQuery() both end up in the longest of these.
        val read = methods.filter { it.name == "rawQueryWithFactory" }.maxByOrNull { it.parameterCount }
        val write = methods.firstOrNull { it.name == "insertWithOnConflict" }
        if (read != null) module.hook(read).intercept(Read)
        if (write != null) module.hook(write).intercept(Write)
        L.i(TAG, "feed cache filter installed (read=${read != null}, write=${write != null})")
    }

    private object Read : Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val sql = chain.args.getOrNull(1) as? String ?: return chain.proceed()
            if (TABLE !in sql) return chain.proceed()
            val filtered = runCatching { filterQuery(sql, LiteFeedRules.current(guard = true)) }
                .getOrNull() ?: return chain.proceed()
            return chain.proceed(chain.args.toTypedArray().also { it[1] = filtered })
        }
    }

    private object Write : Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val blocked = chain.args.getOrNull(0) == TABLE && runCatching {
                val values = chain.args.getOrNull(2) as? ContentValues
                values != null && isHidden(
                    values.getAsString(CATEGORY), values.getAsString(GAP),
                    LiteFeedRules.current(guard = true),
                )
            }.getOrDefault(false)
            if (!blocked) return chain.proceed()
            L.i(TAG, "kept a hidden story out of the feed cache")
            // SQLiteDatabase's own value for "no row was inserted".
            return -1L
        }
    }

    fun isHidden(category: String?, gap: String?, rules: LiteFeedRules): Boolean =
        category in rules.categories || category in rules.ids ||
            gap in rules.categories || gap in rules.ids

    /** [sql] without the hidden stories, or null when it is not a ranked feed query. */
    fun filterQuery(sql: String, rules: LiteFeedRules): String? {
        if (rules.categories.isEmpty() || !sql.startsWith("SELECT ") || " FROM $TABLE$WHERE" !in sql) return null
        val order = sql.lastIndexOf(ORDER_BY)
        val where = sql.indexOf(WHERE) + WHERE.length
        if (order < where) return null
        val hidden = (rules.categories + rules.ids).joinToString(",") { "'$it'" }
        val keep = listOf(CATEGORY, GAP).joinToString(" AND ") { "($it IS NULL OR $it NOT IN ($hidden))" }
        return sql.substring(0, where) + "(" + sql.substring(where, order) + ") AND " + keep +
            sql.substring(order)
    }
}
