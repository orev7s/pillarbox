package dev.orev7s.pillarbox.data

/**
 * Reader for the daemon's two-field wire format. Android JSONObject accepts duplicate keys,
 * quoted booleans and other spellings the shell daemon cannot read. Never silently act on
 * a different set of rules than the daemon would, or normalize an unreadable file on save.
 */
internal class ConfigReader(private val text: String) {
    private var i = 0

    fun read(): Config? {
        if (!take("{")) return null
        var enabled: Boolean? = null
        var apps: Map<String, String>? = null
        do {
            val key = string() ?: return null
            if (!take(":")) return null
            when (key) {
                "enabled" -> {
                    if (enabled != null) return null
                    enabled = when {
                        take("true") -> true
                        take("false") -> false
                        else -> return null
                    }
                }
                "apps" -> {
                    if (apps != null) return null
                    apps = rules() ?: return null
                }
                else -> return null
            }
        } while (take(","))
        if (!take("}")) return null
        skipSpace()
        return if (i == text.length) Config(enabled ?: return null, apps ?: return null) else null
    }

    private fun rules(): Map<String, String>? {
        if (!take("{")) return null
        val result = linkedMapOf<String, String>()
        if (take("}")) return result
        do {
            val pkg = string() ?: return null
            if (!take(":")) return null
            val ratio = string() ?: return null
            if (!Config.validRule(pkg, ratio) || result.put(pkg, ratio) != null) return null
        } while (take(","))
        return if (take("}")) result else null
    }

    private fun string(): String? {
        if (!take("\"")) return null
        val end = text.indexOf('"', i)
        if (end < 0) return null
        return text.substring(i, end).also { i = end + 1 }
    }

    private fun take(token: String): Boolean {
        skipSpace()
        if (!text.startsWith(token, i)) return false
        i += token.length
        return true
    }

    private fun skipSpace() {
        while (i < text.length && text[i] in " \r\n\t") i++
    }
}
