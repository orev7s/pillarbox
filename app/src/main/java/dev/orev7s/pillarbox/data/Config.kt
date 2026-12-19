package dev.orev7s.pillarbox.data

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

data class Config(val enabled: Boolean, val apps: Map<String, String>) {

    fun toJson(): String {
        val root = JSONObject()
        root.put("enabled", enabled)
        val entries = JSONObject()
        apps.toSortedMap().forEach { (pkg, ratio) -> entries.put(pkg, ratio) }
        root.put("apps", entries)
        return root.toString()
    }

    companion object {
        val EMPTY = Config(false, emptyMap())

        internal const val MAX_BYTES = 64 * 1024
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)*")

        fun validRule(pkg: String, ratio: String): Boolean =
            pkg.length in 1..255 && PACKAGE.matches(pkg) && Ratios.valid(ratio)

        fun parse(raw: String): Config = parseOrNull(raw) ?: EMPTY

        /** Missing files are initialized separately; a broken existing file must not look empty. */
        fun parseOrNull(raw: String): Config? {
            if (raw.length > MAX_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return null
            return try {
                val input = JSONTokener(raw)
                val root = input.nextValue() as? JSONObject ?: return null
                if (input.nextClean() != '\u0000') return null
                val enabled = root.opt("enabled") as? Boolean ?: return null
                val entries = root.opt("apps") as? JSONObject ?: return null
                val apps = linkedMapOf<String, String>()
                val keys = entries.keys()
                while (keys.hasNext()) {
                    val pkg = keys.next()
                    val ratio = entries.opt(pkg) as? String ?: continue
                    if (validRule(pkg, ratio)) apps[pkg] = ratio
                }
                Config(enabled, apps)
            } catch (_: JSONException) {
                null
            }
        }
    }
}

object Ratios {
    const val DEFAULT = "4:3"

    data class Option(val value: String, val title: String, val note: String)

    val ALL = listOf(
        Option("4:3", "4:3", "iPad framing, widest vertical FOV"),
        Option("16:10", "16:10", "Mild crop, keeps menus compact"),
        Option("16:9", "16:9", "Phone-style widescreen"),
        Option("5:4", "5:4", "Tall, old tablet framing"),
        Option("3:2", "3:2", "Matches a 3:2 panel exactly"),
        Option("1:1", "1:1", "Square viewport")
    )

    fun title(value: String): String = ALL.firstOrNull { it.value == value }?.title ?: value

    private val RATIO = Regex("[1-9][0-9]?:[1-9][0-9]?")

    fun valid(value: String): Boolean = RATIO.matches(value)

    fun aspect(value: String): Float {
        if (!valid(value)) return 4f / 3f
        return value.substringBefore(':').toInt().toFloat() / value.substringAfter(':').toInt()
    }
}
