package io.github.gittezla.lorecue.net

/** Turns what somebody types into a server address the app can use. */
object Address {
    private val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://")
    private val host = Regex("""^(\[[0-9A-Fa-f:.]+]|[\p{L}\p{N}]([\p{L}\p{N}_.-]*[\p{L}\p{N}])?\.?)(:\d{1,5})?(/[^\s?#]*)?$""")

    /**
     * The addresses to try, best one first. Without a scheme that is https and then http; with one it is only that.
     * Empty if the text is not an address.
     */
    fun candidates(typed: String): List<String> {
        val text = typed.trim().trimEnd('/')
        val given = scheme.find(text)?.groupValues?.get(1)?.lowercase()
        if (given != null && given != "http" && given != "https") return emptyList()
        val rest = text.replaceFirst(scheme, "").substringBefore('?').substringBefore('#').trimEnd('/')
        if (!host.matches(rest)) return emptyList()
        val port = Regex(""":(\d{1,5})(/|$)""").find(rest.substringAfterLast(']'))?.groupValues?.get(1)?.toInt()
        if (port != null && port !in 1..65535) return emptyList()
        return (if (given != null) listOf(given) else listOf("https", "http")).map { "$it://$rest" }
    }

    fun encrypted(address: String): Boolean = address.startsWith("https://", ignoreCase = true)

    /** Is [found] on the host that was typed? A redirect can lead anywhere, and nobody should send a password there unasked. */
    fun sameHost(typed: String, found: String): Boolean = candidates(typed).any { name(it) == name(found) }

    private fun name(address: String) = address.replaceFirst(scheme, "").substringBefore('/').replace(Regex(""":\d+$"""), "").trimEnd('.').lowercase()

    /** Host and port for display, without the scheme. */
    fun short(address: String): String = address.replaceFirst(scheme, "").trimEnd('/')
}
