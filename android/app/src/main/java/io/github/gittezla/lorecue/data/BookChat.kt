package io.github.gittezla.lorecue.data

import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import io.github.gittezla.lorecue.core.ChatTurn
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A question on its way. [until] is how much of the book was known when it was asked, as in [ChatTurn]. */
data class Asked(val question: String, val until: Int)

/** A question that got no answer. [message] is the server's own sentence, if it sent one. */
data class ChatFailure(val question: String, val until: Int, val kind: Kind, val message: String = "") {
    enum class Kind {
        SERVER, OFFLINE, SIGN_IN, UNREADABLE,

        /** The question counted sentences of an older version of the text. How it goes on, see [Renewal]. */
        RENEWED, REOPEN, LATER,
    }
}

/**
 * Questions about a book. The app sends the question, how much of the book is known and the last answers. The Lorecue
 * server picks what belongs to that part, and only that reaches the AI provider. The key for it lives on the server.
 *
 * This class keeps the whole conversation, also what was asked further on in the book. Whoever shows it compares
 * [ChatTurn.until] with the position of that moment.
 *
 * A question keeps running when the screen is left, and its answer is in the conversation afterwards. [send]
 * fetches the answer as JSON and blocks, [run] works in the background, [notify] reports on the main thread.
 */
class BookChat(
    private val store: ReadStore,
    private val send: (String, String) -> String,
    private val run: (() -> Unit) -> Unit,
    private val notify: (() -> Unit) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val waiting = ConcurrentHashMap<String, Asked>()
    private val failed = ConcurrentHashMap<String, ChatFailure>()

    /** Goes up with every sign-out. Answers to questions from before belong to nothing any more. */
    @Volatile
    private var round = 0

    /** Called on the main thread with the key of the book when its conversation changed. */
    val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun turns(key: String): List<ChatTurn> = parse(store.chat(key))

    /** The question whose answer the book is waiting for. */
    fun pending(key: String): Asked? = waiting[key]

    /** The last question that failed. */
    fun failure(key: String): ChatFailure? = failed[key]

    /**
     * Asks a question. [until] is the first sentence the reader or listener does not know yet, 0 at the beginning and
     * the number of sentences at the end. The answer stays in front of it. false if the question is empty or another
     * one is still running. Answers given further on in the book do not go along, otherwise they could come back
     * through the conversation.
     */
    fun ask(key: String, question: String, until: Int): Boolean {
        val q = question.trim().take(QUESTION_MAX)
        if (q.isEmpty() || waiting.putIfAbsent(key, Asked(q, until)) != null) return false
        failed.remove(key)
        val asked = round
        run {
            try {
                val o = JSONObject(send(key, request(q, until, turns(key).filter { it.until <= until }, store.version(key))))
                val turn = ChatTurn(q, o.getString("answer"), until, chapter(o), now())
                if (asked == round && store.entry(key) != null) store.setChat(key, format((turns(key) + turn).takeLast(KEPT)))
            } catch (e: Exception) {
                // Fetching the text again takes a while, somebody may have signed out by then
                val why = if (asked == round && e is ApiException && e.code == 409) renewed(q, until, store.renew(key)) else failure(q, until, e)
                if (asked == round) failed[key] = why
            }
            if (asked == round) waiting.remove(key)
            notify { listeners.forEach { it(key) } }
        }
        return true
    }

    fun clear(key: String) {
        failed.remove(key)
        store.setChat(key, "")
    }

    /** After signing out or changing the account: open questions and failures of the old account are void. */
    fun reset() {
        round++
        waiting.clear()
        failed.clear()
    }

    companion object {
        const val QUESTION_MAX = 1000

        /** So many answers are kept per book, and so many go along with the next question. */
        private const val KEPT = 60
        private const val SENT = 6

        internal fun request(question: String, until: Int, turns: List<ChatTurn>, version: String): String {
            val o = JSONObject().put("question", question).put("until", until)
            // The version the number belongs to. If the server has another one it answers with 409
            if (version.isNotEmpty()) o.put("version", version)
            val earlier = JSONArray()
            turns.takeLast(SENT).forEach { earlier.put(JSONObject().put("question", it.question).put("answer", it.answer).put("until", it.until)) }
            return o.put("history", earlier).toString()
        }

        /** The chapter the server names, as a title or a number. */
        private fun chapter(o: JSONObject): String = if (o.isNull("chapter")) "" else o.opt("chapter").let { it as? String ?: "" }

        internal fun renewed(question: String, until: Int, how: Renewal) = ChatFailure(
            question,
            until,
            when (how) {
                Renewal.READY -> ChatFailure.Kind.RENEWED
                Renewal.REOPEN -> ChatFailure.Kind.REOPEN
                Renewal.LATER -> ChatFailure.Kind.LATER
            },
        )

        internal fun failure(question: String, until: Int, e: Exception): ChatFailure = when (e) {
            is AuthException -> ChatFailure(question, until, ChatFailure.Kind.SIGN_IN)
            is ApiException -> ChatFailure(question, until, ChatFailure.Kind.SERVER, e.message.orEmpty())
            is IOException -> ChatFailure(question, until, ChatFailure.Kind.OFFLINE)
            else -> ChatFailure(question, until, ChatFailure.Kind.UNREADABLE)
        }

        internal fun format(turns: List<ChatTurn>): String = toJson(turns).toString()

        internal fun toJson(turns: List<ChatTurn>): JSONArray = JSONArray().apply {
            turns.forEach { put(JSONObject().put("question", it.question).put("answer", it.answer).put("until", it.until).put("chapter", it.chapter).put("at", it.at)) }
        }

        internal fun parse(body: String): List<ChatTurn> = fromJson(runCatching { JSONArray(body) }.getOrNull())

        /** An entry without question or answer is dropped, and one that does not say how much of the book it may contain. */
        internal fun fromJson(a: JSONArray?): List<ChatTurn> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }
            .filter { it.has("question") && it.has("answer") && it.optInt("until", -1) >= 0 }
            .map { ChatTurn(it.optString("question"), it.optString("answer"), it.getInt("until"), it.optString("chapter"), it.optLong("at")) }
    }
}
