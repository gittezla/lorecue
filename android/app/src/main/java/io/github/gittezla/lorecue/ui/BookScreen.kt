package io.github.gittezla.lorecue.ui

import android.os.SystemClock
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupMenu
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.BookTimeline
import io.github.gittezla.lorecue.core.Chapter
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.ReadAlong
import io.github.gittezla.lorecue.core.ReadEntry
import io.github.gittezla.lorecue.core.Summaries
import io.github.gittezla.lorecue.core.SummaryAccess
import io.github.gittezla.lorecue.core.TimeText
import io.github.gittezla.lorecue.download.Downloads

/** A book: listen, read or both, then the download, the book knowledge and the chapters. */
internal class BookScreen(host: Shell, private val itemId: String) : Screen(host) {
    override val route = "book $itemId"

    private var book: Book? = lorecue.db.book(itemId)

    /** Tracks and chapters are missing and could not be fetched. */
    private var loadFailed = false
    private var fetching = false
    private var recap = false

    /** Shown while the server still works on reading along. Asked again now and then as long as the page is visible. */
    private val notice = FollowNotice(ctx)
    private val summaryNotice = SummaryNotice(ctx)
    private var askedAt = 0L

    /** What the page showed last: whether the book plays, and in which chapter. */
    private var shownPlaying = false
    private var shownChapter: Chapter? = null
    private var stateLine = ProgressLine(ctx)
    private var stateText = ctx.text()

    private val moreButton = ctx.iconButton(R.drawable.ic_more, s(R.string.more)) { openMenu() }
    private val page = Page(ctx)
    private val body = ctx.column()

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.book_details), { host.onBack() }, moreButton))
        page.content.add(body)
        add(page, MATCH, 0, weight = 1f)
    }

    private val entry get() = lorecue.read.entryForItem(itemId)

    override fun onShow() {
        recap = entry?.let { lorecue.recapDue(it) } == true
        render()
        askedAt = 0
        askServer()
        val b = book ?: return
        if (b.hasAudio && !b.hasDetail && !fetching) {
            fetching = true
            host.background({ runCatching { lorecue.refreshBook(itemId) }.getOrNull() }) {
                fetching = false
                loadFailed = it == null
                if (it != null) book = it
                render()
            }
        }
    }

    override fun onDataChanged() {
        book = lorecue.db.book(itemId) ?: book
        render()
    }

    override fun onTick() {
        followPlayback()
        if (entry?.followsLater == true || entry?.summaries?.active == true) askServer()
    }

    private fun playing() = host.player.service?.let { it.book?.id == itemId && it.wantsToPlay } == true

    /** While the book plays, its state moves along. The page is only built again when more than the time changes. */
    private fun followPlayback() {
        val b = book ?: return
        val time = host.player.service?.takeIf { it.book?.id == itemId }?.position()
        if (playing() != shownPlaying || (shownPlaying && time != null && BookTimeline.chapterAt(b.chapters, time) != shownChapter)) return render()
        if (!shownPlaying || time == null || b.duration <= 0) return
        stateLine.fraction = (time / b.duration).toFloat()
        stateText.text = playingText(b, time)
    }

    private fun playingText(b: Book, time: Double): String =
        listOfNotNull(BookTimeline.chapterAt(b.chapters, time)?.title, s(R.string.time_of, TimeText.clock(time), TimeText.clock(b.duration))).joinToString(SEPARATOR)

    /** Asks the server how far reading along and the summaries are. Once the text has its times it comes to the phone at once. */
    private fun askServer() {
        val before = entry ?: return
        val now = SystemClock.elapsedRealtime()
        val settled = (book?.hasAudio != true || before.timed) && (before.summaries == null || before.summaries.state == Summaries.State.COMPLETE)
        if (settled || (askedAt > 0 && now - askedAt < FollowNotice.ASK_MS)) return
        askedAt = now
        host.background({
            lorecue.read.refreshList().also { if (!before.timed && entry?.timed == true) lorecue.read.prefetch(before.key) }
        }) { reached ->
            val after = entry
            // Only the numbers change most of the time. Building the page again would swallow a tap
            if (after?.timed != before.timed || after.readAlong?.state != before.readAlong?.state ||
                after.summaries?.state != before.summaries?.state || after.knowledge.isEmpty() != before.knowledge.isEmpty()
            ) render()
            notice.show(after?.readAlong, reached)
            summaryNotice.show(after?.summaries, reached)
            if (after?.timed == true && before.followsLater && host.isCurrent(this)) host.toast(R.string.follow_ready)
        }
    }

    private fun render() {
        val b = book ?: return
        val text = entry
        moreButton.visibility = if (b.hasAudio || (text != null && lorecue.read.cached(text.key))) View.VISIBLE else View.GONE
        val progress = lorecue.db.progress(itemId)
        val shelf = ShelfBook.of(b, progress, text, text?.let { lorecue.read.position(it.key) })
        val time = host.player.service?.takeIf { it.book?.id == itemId }?.position() ?: progress?.time ?: 0.0
        shownPlaying = playing()
        shownChapter = BookTimeline.chapterAt(b.chapters, time)
        body.removeAllViews()
        body.apply {
            header(b)
            if (shownPlaying || shelf.started || shelf.finished) add(state(b, shelf, time), top = 20)
            actions(b, shelf)
            if (recap && text != null) add(ctx.recapRow({ host.open(RecapScreen(host, text.key, b.title, StoredReach(lorecue, text.key, text.itemId.ifEmpty { itemId }))) }) {
                lorecue.read.closeRecap(text.key)
                recap = false
                render()
            }, top = 16)
            if (b.hasAudio) download(b)
            if (text != null) knowledge(b, text.key, text.itemId.ifEmpty { itemId })
            chapters(b, time)
        }
    }

    private fun LinearLayout.header(b: Book) {
        val cover = CoverView(ctx)
        cover.show(lorecue, b)
        val tight = ctx.tight
        val words = ctx.column {
            add(ctx.text(b.title, Type.BOOK_TITLE))
            add(ctx.text(b.author, Type.BODY), top = 6)
            val facts = listOfNotNull(
                b.series.ifBlank { null },
                b.narrator.ifBlank { null }?.let { s(R.string.read_by, it) },
                if (b.hasAudio) TimeText.span(b.duration) else s(R.string.ebook),
            )
            for (fact in facts) add(ctx.text(fact, Type.SMALL, R.color.ink_muted), top = 3)
        }
        if (tight) {
            add(cover, ctx.dp(128), ctx.dp(128), top = 4)
            add(words, top = 16)
        } else add(ctx.row {
            gravity = Gravity.TOP
            add(cover, ctx.dp(128), ctx.dp(128))
            add(words, 0, WRAP, weight = 1f, start = 16)
        }, top = 4)
    }

    private fun state(b: Book, shelf: ShelfBook, time: Double): View = ctx.column {
        val said = if (shownPlaying) playingText(b, time) else if (shelf.finished) s(R.string.finished) else Shelf.where(ctx, lorecue, shelf)
        stateLine = add(ProgressLine(ctx).apply { fraction = if (shownPlaying && b.duration > 0) (time / b.duration).toFloat() else shelf.fraction })
        stateText = add(ctx.text(said, Type.SMALL, R.color.ink_muted), top = 6)
    }

    /** Only what is possible with this book is on offer. */
    private fun LinearLayout.actions(b: Book, shelf: ShelfBook) {
        val text = entry
        val restart = shelf.finished
        if (shownPlaying) {
            add(ctx.button(s(R.string.pause), Kind.FILLED, R.drawable.ic_pause) { host.player.pause() }, top = 20)
        } else if (b.hasAudio) {
            val label = if (restart) R.string.listen_again else if (shelf.started && !shelf.readingOnly) R.string.listen_on else R.string.listen
            add(ctx.button(s(label), if (shelf.readingOnly) Kind.OUTLINED else Kind.FILLED, R.drawable.ic_headphones) {
                if (restart) restartAudio(false) else host.listen(itemId)
            }.apply { isEnabled = b.hasDetail || !loadFailed }, top = 20)
            if (loadFailed && !b.hasDetail) add(ctx.text(s(R.string.play_first_time), Type.SMALL, R.color.ink_muted), top = 6)
        }
        if (text != null) {
            val read = ctx.button(s(if (shelf.resumeText && shelf.started) R.string.read_on else R.string.read), if (!shelf.resumeText) Kind.OUTLINED else Kind.FILLED, R.drawable.ic_book) { host.read(itemId) }
            if (b.hasAudio && (text.timed || text.followsLater)) {
                val both = ctx.button(s(R.string.listen_and_read), Kind.OUTLINED, R.drawable.ic_follow) {
                    when {
                        entry?.timed != true -> host.explainFollow(itemId)
                        restart -> restartAudio(true)
                        else -> host.listenAndRead(itemId)
                    }
                }
                if (ctx.tight || shelf.readingOnly) {
                    add(read, top = 8)
                    add(both, top = 8)
                } else add(ctx.row {
                    add(read, 0, WRAP, weight = 1f)
                    add(both, 0, WRAP, weight = 1.6f, start = 8)
                }, top = 8)
                if (!text.timed) followLater(text)
            } else {
                add(read, top = if (b.hasAudio) 8 else 20)
                val why = when (text.readAlong?.state) {
                    ReadAlong.State.FAILED -> R.string.follow_failed
                    ReadAlong.State.OFF -> R.string.follow_off
                    else -> R.string.text_without_times
                }
                if (b.hasAudio) add(ctx.text(s(why), Type.SMALL, R.color.ink_muted), top = 6)
            }
        } else if (!b.hasAudio || b.ebook) {
            add(ctx.text(s(if (lorecue.hasLore) R.string.text_missing else R.string.text_needs_server), Type.LABEL, R.color.ink_muted), top = 16)
            if (!lorecue.hasLore) add(ctx.button(s(R.string.lore_server_set_up), Kind.OUTLINED) { host.open(LoreServerScreen(host)) }, WRAP, top = 8)
        }
    }

    private fun restartAudio(follow: Boolean) {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.restart_title)
            .setMessage(R.string.reset_warning)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.restart_audio) { _, _ ->
                val current = entry
                host.player.playBook(itemId, 0.0, Note.RESTARTED)
                if (follow && current?.timed == true) {
                    host.open(ReaderScreen(host, current.key, itemId, follow = true, startAt = 0.0))
                } else host.open(PlayerScreen(host, itemId))
            }.show()
    }

    /** Reading along takes a while to prepare. A tap says why. */
    private fun LinearLayout.followLater(text: ReadEntry) {
        notice.show(text.readAlong)
        (notice.view.parent as? ViewGroup)?.removeView(notice.view)
        add(ctx.column {
            background = ctx.panel()
            foreground = ctx.ripple()
            clipToOutline = true
            pad(16, 14)
            add(ctx.text(s(R.string.follow_preparing), Type.LABEL_MEDIUM))
            add(notice.view, top = 4)
            setOnClickListener { host.explainFollow(itemId) }
        }, top = 12)
    }

    private fun LinearLayout.download(b: Book) {
        val info = lorecue.downloads.info(b)
        fun size(bytes: Long) = Formatter.formatShortFileSize(ctx, bytes)
        val (title, second) = when (info.state) {
            Downloads.State.DONE -> s(R.string.download_done) to size(info.done)
            Downloads.State.RUNNING -> s(R.string.download_running) to s(R.string.download_progress, info.percent)
            Downloads.State.PARTIAL -> s(R.string.download_continue) to s(R.string.download_progress, info.percent)
            Downloads.State.NONE -> s(R.string.download) to if (info.total > 0) s(R.string.download_hint_size, size(info.total)) else s(R.string.download_hint)
        }
        line(top = 20)
        add(ctx.item(title, lorecue.downloads.problem(b.id) ?: second, if (info.state == Downloads.State.DONE) R.drawable.ic_check else R.drawable.ic_download) {
            when (info.state) {
                Downloads.State.DONE, Downloads.State.RUNNING -> removeDownload(b, info.state == Downloads.State.RUNNING)
                else -> lorecue.downloads.start(b)
            }
        })
    }

    private fun removeDownload(b: Book, running: Boolean) {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(if (running) R.string.download_cancel_title else R.string.download_remove_title)
            .setMessage(R.string.download_remove_text)
            .setNegativeButton(R.string.keep, null)
            .setPositiveButton(R.string.remove) { _, _ -> lorecue.downloads.delete(b.id) }
            .show()
    }

    private fun LinearLayout.knowledge(b: Book, key: String, heardIn: String) {
        val known = lorecue.read.hasLore(key)
        val ask = lorecue.prefs.canAsk
        line()
        add(ctx.heading(s(R.string.about_this_book)), top = 20)
        val summaries = lorecue.read.entry(key)?.summaries
        val access = lorecue.prefs.summaryAccess
        val all = lorecue.read.showsAll(key)
        val note = when {
            known -> if (all) R.string.spoiler_note_all else R.string.spoiler_note
            // What to do about it stands below
            summaries?.active == true || access != SummaryAccess.NONE -> if (ask) R.string.ask_already else null
            ask -> R.string.no_knowledge_ask
            else -> R.string.no_knowledge
        }
        if (note != null) add(ctx.text(s(note), Type.SMALL, R.color.ink_muted), top = 2, bottom = 4)
        if (summaries?.active == true) summariesComing(summaries)
        else if (!known && access != SummaryAccess.NONE) makeSummaries(key, summaries)
        val reach = StoredReach(lorecue, key, heardIn)
        if (known) {
            add(ctx.item(s(R.string.story_so_far), icon = R.drawable.ic_story) { host.open(LoreScreen(host, key, b.title, reach, LoreScreen.STORY)) })
            add(ctx.item(s(R.string.characters), icon = R.drawable.ic_person) { host.open(LoreScreen(host, key, b.title, reach, LoreScreen.PEOPLE)) })
            add(ctx.item(s(R.string.places_and_terms), icon = R.drawable.ic_place) { host.open(LoreScreen(host, key, b.title, reach, LoreScreen.TOPICS)) })
        }
        if (ask) add(ctx.item(s(R.string.ask), icon = R.drawable.ic_question) { host.open(AskScreen(host, key, b.title, reach)) })
        if (known && access != SummaryAccess.NONE && summaries?.active == false && summaries.state != Summaries.State.COMPLETE) makeSummaries(key, summaries)
        add(ctx.item(s(R.string.where_was_i), icon = R.drawable.ic_recap) { host.open(RecapScreen(host, key, b.title, reach)) })
        if (known) add(ctx.item(s(if (all) R.string.only_known else R.string.show_all_title), s(if (all) R.string.only_known_text else R.string.show_all_hint), if (all) R.drawable.ic_check else R.drawable.ic_eye) {
            host.switchShowAll(key) { if (host.isCurrent(this@BookScreen)) render() }
        })
    }

    /** Has the book read by the AI of the server, or goes on where that stopped. */
    private fun LinearLayout.makeSummaries(key: String, now: Summaries?) {
        val begun = (now?.done ?: 0) > 0
        val second = when (now?.state) {
            Summaries.State.BUDGET -> ctx.resources.getQuantityString(R.plurals.summaries_budget, now.chapters, now.done, now.chapters)
            Summaries.State.FAILED -> now.message.ifBlank { s(R.string.summaries_failed) }
            else -> if (now != null && begun) ctx.resources.getQuantityString(R.plurals.summaries_done, now.chapters, now.done, now.chapters) else s(R.string.summaries_make_text)
        }
        add(ctx.item(s(if (begun) R.string.summaries_go_on else R.string.summaries_make), second, R.drawable.ic_story) {
            host.open(SummaryScreen(host, key, book?.title.orEmpty(), book?.author.orEmpty()))
        })
    }

    private fun LinearLayout.summariesComing(now: Summaries) {
        summaryNotice.show(now)
        (summaryNotice.view.parent as? ViewGroup)?.removeView(summaryNotice.view)
        add(ctx.column {
            background = ctx.panel()
            clipToOutline = true
            pad(16, 14)
            add(ctx.text(s(R.string.summaries_coming), Type.LABEL_MEDIUM))
            add(summaryNotice.view, top = 4)
            add(ctx.text(s(R.string.summaries_go_on_without_you), Type.SMALL, R.color.ink_muted), top = 8)
            if (now.job.isNotEmpty()) add(ctx.button(s(R.string.summaries_stop)) {
                host.stopSummaries(now.job) { if (host.isCurrent(this@BookScreen)) render() }
            }, width = ViewGroup.LayoutParams.WRAP_CONTENT, top = 12)
        }, top = 8, bottom = 8)
    }

    private fun LinearLayout.chapters(b: Book, time: Double) {
        if (b.chapters.isEmpty()) return
        line(top = 8)
        add(ctx.heading(s(R.string.chapters)), top = 20, bottom = 4)
        val now = BookTimeline.chapterAt(b.chapters, time)?.takeIf { time > 5 }
        for (c in b.chapters) {
            val here = c === now
            add(ctx.item(c.title, if (here) s(R.string.you_are_here) else "", value = TimeText.clock(c.end - c.start), color = if (here) R.color.accent else R.color.ink) {
                host.player.playBook(itemId, if (here) null else c.start, Note.CHAPTER)
                host.open(PlayerScreen(host, itemId))
            })
        }
    }

    private fun openMenu() {
        val b = book ?: return
        val menu = PopupMenu(ctx, moreButton, Gravity.END)
        val entries = ArrayList<Pair<Int, () -> Unit>>()
        if (b.hasAudio) {
            val finished = ShelfBook.of(b, lorecue.db.progress(itemId), null, null).finished
            entries += (if (finished) R.string.mark_unfinished else R.string.mark_finished) to { host.toggleFinished(b, finished) }
            entries += R.string.position_history to { host.open(HistoryScreen(host, itemId, b.title)) }
        }
        val key = entry?.key
        if (key != null && lorecue.read.cached(key)) entries += R.string.text_remove to {
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.text_remove)
                .setMessage(R.string.text_remove_warning)
                .setNegativeButton(R.string.keep, null)
                .setPositiveButton(R.string.remove) { _, _ ->
                    host.background({ lorecue.read.drop(key) }) {
                        host.toast(R.string.text_removed)
                        render()
                    }
                }.show()
        }
        entries.forEachIndexed { i, e -> menu.menu.add(0, i, i, e.first) }
        menu.setOnMenuItemClickListener {
            entries[it.itemId].second()
            true
        }
        menu.show()
    }
}
