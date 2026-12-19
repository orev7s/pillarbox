package dev.orev7s.pillarbox.data

data class Config(val enabled: Boolean, val apps: Map<String, String>) {

    fun toJson(): String {
        // The validated grammar is all ASCII and contains no JSON escapes.
        val entries = apps.toSortedMap().map { (pkg, ratio) ->
            require(validRule(pkg, ratio)) { "Invalid display rule" }
            "\"$pkg\":\"$ratio\""
        }
        return "{\"enabled\":$enabled,\"apps\":{${entries.joinToString(",")}}}"
    }

    companion object {
        val EMPTY = Config(false, emptyMap())

        internal const val MAX_BYTES = 64 * 1024
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)*")

        fun validRule(pkg: String, ratio: String): Boolean =
            pkg.length in 1..255 && PACKAGE.matches(pkg) && Ratios.valid(ratio)

        // Mirror the daemon's foreground exclusions when adding, not when reading:
        // older configs may contain these entries and must remain editable.
        internal fun selectablePackage(pkg: String): Boolean =
            validRule(pkg, Ratios.DEFAULT) && !pkg.startsWith("com.android.launcher") &&
                pkg !in ignoredPackages

        private val ignoredPackages = setOf("com.android.systemui", "com.miui.home",
            "com.google.android.apps.nexuslauncher", "dev.orev7s.pillarbox")

        fun parse(raw: String): Config = parseOrNull(raw) ?: EMPTY

        /** Missing files are initialized separately; a broken existing file must not look empty. */
        fun parseOrNull(raw: String): Config? {
            // Only ASCII tokens are accepted, so each byte of a valid file is one character.
            return if (raw.length <= MAX_BYTES) ConfigReader(raw).read() else null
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
