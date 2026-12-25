package io.github.gittezla.lorecue.core

/**
 * Ids from the server become part of file names and addresses. Anything else than letters, digits, hyphens and
 * underscores could lead out of the folder of the app and is refused.
 */
object Ids {
    private val ID = Regex("[0-9A-Za-z_-]{1,80}")
    private val EXT = Regex("\\.[0-9A-Za-z]{1,10}")

    fun ok(id: String): Boolean = ID.matches(id)

    fun checked(id: String): String = id.also { require(ok(it)) { "The server sent an id that cannot be used" } }

    /** The file extension with its dot, ".bin" if it is not a usual one. */
    fun ext(ext: String): String = if (EXT.matches(ext)) ext else ".bin"
}
