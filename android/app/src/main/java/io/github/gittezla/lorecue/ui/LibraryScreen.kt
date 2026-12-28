package io.github.gittezla.lorecue.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.TimeText
import io.github.gittezla.lorecue.sync.SyncReason
import io.github.gittezla.lorecue.sync.SyncRunner

/** The library: started books on top, then all of them as covers, with filter, sorting and search. */
internal class LibraryScreen(host: Shell) : Screen(host) {
    private sealed interface Row {
        data object Reset : Row
        data object ContinueTitle : Row
        class Continue(val item: ShelfBook, val where: String, val large: Boolean) : Row
        data object Tools : Row
        class Cell(val item: ShelfBook) : Row
        class Message(val text: String) : Row
    }

    private var books: List<ShelfBook> = emptyList()
    private var loading = false
    private var loaded = false
    private var searching = false

    private val title = ctx.text(s(R.string.library), Type.SCREEN_TITLE, lines = 1)
    private val titleRow = ctx.row {
        minimumHeight = ctx.dp(TOUCH)
        setPadding(ctx.dp(8), 0, ctx.dp(8), 0)
        add(title, WRAP)
    }
    private val more = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_down)
        setColorFilter(ctx.getColor(R.color.ink_muted))
        visibility = View.GONE
    }
    private val input = EditText(ctx).apply {
        hint = s(R.string.search_library)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine()
        background = null
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Type.BODY.sp)
        setTextColor(ctx.getColor(R.color.ink))
        setHintTextColor(ctx.getColor(R.color.ink_muted))
        minimumHeight = ctx.dp(TOUCH)
    }
    private val normalBar = ctx.row {
        setPadding(ctx.dp(EDGE - 8), ctx.dp(4), ctx.dp(8), ctx.dp(4))
        add(ctx.row { add(titleRow, WRAP) }, 0, WRAP, weight = 1f)
        if (ctx.tight) add(ctx.iconButton(R.drawable.ic_search, s(R.string.search)) { search(true) }, ctx.dp(TOUCH), ctx.dp(TOUCH))
        add(ctx.iconButton(R.drawable.ic_stats, s(R.string.statistics)) { host.open(StatsScreen(host)) }, ctx.dp(TOUCH), ctx.dp(TOUCH))
        add(ctx.iconButton(R.drawable.ic_settings, s(R.string.settings)) { host.open(SettingsScreen(host)) }, ctx.dp(TOUCH), ctx.dp(TOUCH))
    }
    private val searchPrompt = ctx.row {
        minimumHeight = ctx.dp(TOUCH)
        background = ctx.panel(corner = 24)
        foreground = ctx.ripple()
        isFocusable = true
        contentDescription = s(R.string.search)
        setOnClickListener { search(true) }
        add(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(ctx.getColor(R.color.ink_muted))
        }, ctx.dp(20), ctx.dp(20), start = 16)
        add(ctx.text(s(R.string.search_books), Type.LABEL, R.color.ink_muted), 0, WRAP, weight = 1f, start = 12, end = 12)
    }
    private val searchBar = ctx.row {
        setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(8), ctx.dp(4))
        add(ctx.iconButton(R.drawable.ic_back, s(R.string.back)) { search(false) }, ctx.dp(TOUCH), ctx.dp(TOUCH))
        add(input, 0, WRAP, weight = 1f, start = 4)
        add(ctx.iconButton(R.drawable.ic_close, s(R.string.clear)) { input.text.clear() }, ctx.dp(TOUCH), ctx.dp(TOUCH))
        visibility = View.GONE
    }

    /** Only visible while something is wrong with the sync. */
    private val trouble = ctx.text(type = Type.SMALL, color = R.color.ink_muted).apply {
        pad(EDGE, 8)
        visibility = View.GONE
        setOnClickListener {
            lorecue.sync.request(SyncReason.MANUAL)
            refresh(force = true)
        }
    }
    private val adapter = Adapter()
    private val grid = GridLayoutManager(ctx, 3).apply {
        spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (adapter.rows.getOrNull(position) is Row.Cell) 1 else spanCount
        }
    }
    private val list = RecyclerView(ctx).apply {
        layoutManager = grid
        adapter = this@LibraryScreen.adapter
        clipToPadding = false
        itemAnimator = null
        setPadding(ctx.dp(EDGE - 6), 0, ctx.dp(EDGE - 6), ctx.dp(24))
        addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) post { columns(right - left) }
        }
    }

    override val view: View = ctx.column {
        add(normalBar)
        if (!ctx.tight) add(searchPrompt, start = EDGE, end = EDGE, bottom = 8)
        add(searchBar)
        add(trouble)
        add(list, MATCH, 0, weight = 1f)
    }

    init {
        titleRow.addView(more, ctx.dp(24), ctx.dp(24))
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                render()
                if (searching) list.scrollToPosition(0)
            }
        })
    }

    private fun columns(width: Int) {
        val inner = width - 2 * ctx.dp(EDGE - 6)
        // Larger letters need wider cells
        val cell = ctx.dp((CELL * ctx.resources.configuration.fontScale.coerceIn(1f, 1.5f)).toInt())
        val count = (inner / cell).coerceIn(2, 8)
        if (count != grid.spanCount) {
            grid.spanCount = count
            render()
        }
    }

    override fun onShow() {
        showTitle()
        onStatusChanged()
        reload()
        refresh(force = false)
    }

    override fun onBack(): Boolean {
        if (!searching) return false
        search(false)
        return true
    }

    override fun onStatusChanged() {
        val state = lorecue.sync.status.state
        val wrong = state == SyncRunner.State.PARTIAL || state == SyncRunner.State.WAITING
        trouble.visibility = if (wrong) View.VISIBLE else View.GONE
        if (wrong) trouble.text = ctx.syncText(lorecue)
    }

    override fun onDataChanged() = reload()

    private fun showTitle() {
        val all = lorecue.libraries
        title.text = all.firstOrNull { it.id == lorecue.prefs.libraryId }?.name?.ifBlank { null } ?: s(R.string.library)
        val several = all.size > 1
        more.visibility = if (several) View.VISIBLE else View.GONE
        titleRow.background = if (several) ctx.ripple() else null
        titleRow.contentDescription = if (several) s(R.string.library_switch, title.text) else null
        if (several) titleRow.setOnClickListener { chooseLibrary() } else titleRow.setOnClickListener(null)
        titleRow.isClickable = several
        ViewCompat.setAccessibilityHeading(titleRow, true)
    }

    private fun chooseLibrary() {
        val all = lorecue.libraries
        val menu = PopupMenu(ctx, titleRow)
        all.forEachIndexed { i, l -> menu.menu.add(0, i, i, l.name) }
        menu.setOnMenuItemClickListener {
            lorecue.prefs.libraryId = all[it.itemId].id
            showTitle()
            reload()
            refresh(force = true)
            true
        }
        menu.show()
    }

    private fun search(on: Boolean) {
        searching = on
        searchPrompt.visibility = if (on) View.GONE else View.VISIBLE
        normalBar.visibility = if (on) View.GONE else View.VISIBLE
        searchBar.visibility = if (on) View.VISIBLE else View.GONE
        val keyboard = ctx.getSystemService(InputMethodManager::class.java)
        if (on) {
            input.requestFocus()
            keyboard.showSoftInput(input, 0)
        } else {
            keyboard.hideSoftInputFromWindow(input.windowToken, 0)
            input.text.clear()
        }
        render()
    }

    /** Fetches the list from the server if it is older than ten minutes or [force] is set. */
    private fun refresh(force: Boolean) {
        if (loading || !lorecue.api.loggedIn) return
        if (!force && System.currentTimeMillis() - lorecue.prefs.libraryLoadedAt < 10 * 60_000) return
        loading = true
        host.background({ runCatching { lorecue.refreshLibrary() } }) {
            loading = false
            showTitle()
            reload()
        }
    }

    /** Counts the runs. Only the latest one may show what it read, an older one can end after it. */
    private var reloads = 0

    private fun reload() {
        val run = ++reloads
        load { if (run == reloads) it() }
    }

    private fun load(show: (() -> Unit) -> Unit) = host.background({
        runCatching {
            val all = Shelf.load(lorecue)
            all to Shelf.started(all, lorecue.prefs.setAside).mapIndexed { i, b -> Row.Continue(b, Shelf.where(ctx, lorecue, b), i == 0) }
        }.onFailure { lorecue.log("The library could not be read, ${it.javaClass.simpleName}") }.getOrNull()
    }) { result ->
        if (result != null) show {
            loaded = true
            books = result.first
            started = result.second
            render()
        }
    }

    private var started: List<Row.Continue> = emptyList()

    @SuppressLint("NotifyDataSetChanged") // The list is built anew, there are no single changes to report
    private fun render() {
        val rows = ArrayList<Row>()
        val query = if (searching) input.text.toString().trim() else ""
        if (query.isNotEmpty()) {
            val hits = ShelfSort.of(lorecue.prefs.sort).sort(Shelf.search(books, query))
            hits.mapTo(rows) { Row.Cell(it) }
            if (hits.isEmpty()) rows += Row.Message(s(R.string.search_nothing))
        } else if (books.isEmpty()) {
            if (loaded) rows += Row.Message(s(if (loading) R.string.library_loading else R.string.library_empty))
        } else {
            if (started.isNotEmpty()) {
                rows += Row.ContinueTitle
                rows += started
            }
            rows += Row.Tools
            val shown = ShelfSort.of(lorecue.prefs.sort).sort(books.filter(ShelfFilter.of(lorecue.prefs.filter)::accepts))
            shown.mapTo(rows) { Row.Cell(it) }
            if (shown.isEmpty()) {
                rows += Row.Message(s(R.string.filter_nothing))
                rows += Row.Reset
            }
        }
        adapter.rows = rows
        adapter.notifyDataSetChanged()
    }

    private fun open(book: Book) = host.open(BookScreen(host, book.id))

    /** Long press on a book: mark it as finished, set it back to the start, or take it out of "Continue". */
    private fun bookMenu(anchor: View, item: ShelfBook, continued: Boolean = false): Boolean {
        if (!item.book.hasAudio && !continued) return false
        val menu = PopupMenu(ctx, anchor)
        if (continued) menu.menu.add(0, SET_ASIDE, 0, R.string.continue_remove)
        if (item.book.hasAudio) menu.menu.add(0, FINISH, 1, if (item.finished) R.string.mark_unfinished else R.string.mark_finished)
        menu.setOnMenuItemClickListener {
            if (it.itemId == SET_ASIDE) setAside(item) else host.toggleFinished(item.book, item.finished)
            true
        }
        menu.show()
        return true
    }

    /** Only the list on this phone changes. Positions, bookmarks and downloads stay, and the server is not told. */
    private fun setAside(item: ShelfBook) {
        // The clock of the server may be ahead of the one of the phone
        val kept = lorecue.prefs.setAside(item.book.id, maxOf(System.currentTimeMillis(), item.usedAt))
        host.toast(if (kept) R.string.continue_removed else R.string.continue_removed_for_now)
        reload()
    }

    // ---- Rows ----

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows: List<Row> = emptyList()

        override fun getItemCount() = rows.size

        override fun getItemViewType(position: Int) = when (val r = rows[position]) {
            is Row.ContinueTitle -> 0
            is Row.Continue -> if (r.large) 1 else 2
            is Row.Tools -> 3
            is Row.Cell -> 4
            is Row.Message -> 5
            is Row.Reset -> 6
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val holder = when (viewType) {
                0 -> object : RecyclerView.ViewHolder(ctx.heading(s(R.string.continue_title)).apply { pad(6, 8) }) {}
                1 -> ContinueHolder(ctx.row(), large = true)
                2 -> ContinueHolder(ctx.row(), large = false)
                3 -> ToolsHolder(ctx.column())
                4 -> CellHolder(ctx.column())
                6 -> object : RecyclerView.ViewHolder(ctx.button(s(R.string.show_all_books)) {
                    lorecue.prefs.filter = ShelfFilter.ALL.key
                    render()
                }) {}
                else -> object : RecyclerView.ViewHolder(ctx.text(color = R.color.ink_muted).apply { pad(6, 24) }) {}
            }
            holder.itemView.layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
            return holder
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val r = rows[position]) {
                is Row.Continue -> (holder as ContinueHolder).bind(r)
                is Row.Cell -> (holder as CellHolder).bind(r.item)
                is Row.Message -> (holder.itemView as TextView).text = r.text
                is Row.Tools -> (holder as ToolsHolder).bind()
                is Row.ContinueTitle, is Row.Reset -> Unit
            }
        }
    }

    /** A started book. The latest one is larger. */
    private inner class ContinueHolder(row: LinearLayout, large: Boolean) : RecyclerView.ViewHolder(row) {
        private val cover = CoverView(ctx, centred = true)
        private val title = ctx.text(type = if (large) Type.HEADING else Type.LABEL_MEDIUM, lines = if (ctx.tight) 3 else 2)
        private val author = ctx.text(type = Type.SMALL, color = R.color.ink_muted, lines = 1)
        private val info = ctx.text(type = Type.SMALL, color = R.color.ink_muted, lines = if (ctx.tight) 3 else if (large) 2 else 1)
        private val line = ProgressLine(ctx)
        private val play = ctx.iconButton(R.drawable.ic_play, s(R.string.play), color = if (large) R.color.on_accent else R.color.accent) {
            item?.let { b ->
                val id = b.book.id
                if (b.resumeText) host.read(id) else host.quickListen(id)
            }
        }
        private var item: ShelfBook? = null

        init {
            val size = ctx.dp(if (!large) 56 else if (ctx.tight) 72 else 96)
            row.pad(6, 8)
            row.background = ctx.ripple()
            row.add(cover, size, size)
            row.add(ctx.column {
                add(title)
                if (large) add(author, top = 2)
                add(info, top = if (large) 6 else 2)
                add(line, top = if (large) 8 else 6)
            }, 0, WRAP, weight = 1f, start = 16, end = 12)
            if (large) play.background = ctx.round(R.color.accent)
            row.add(play, ctx.dp(TOUCH), ctx.dp(TOUCH))
            row.setOnClickListener { item?.let { open(it.book) } }
            row.setOnLongClickListener { v -> item?.let { bookMenu(v, it, continued = true) } == true }
        }

        fun bind(r: Row.Continue) {
            item = r.item
            cover.show(lorecue, r.item.book)
            title.text = r.item.book.title
            author.text = r.item.book.author
            info.text = r.where
            line.fraction = r.item.fraction
            if (!r.item.resumeText) play.showsPlaying(host.player.service?.let { it.book?.id == r.item.book.id && it.wantsToPlay } == true)
            else {
                play.tag = null
                play.setImageResource(R.drawable.ic_book)
                play.contentDescription = s(R.string.read)
                TooltipCompat.setTooltipText(play, play.contentDescription)
            }
        }
    }

    private inner class ToolsHolder(box: LinearLayout) : RecyclerView.ViewHolder(box) {
        private val sort = ctx.button("", Kind.TEXT, R.drawable.ic_sort) { chooseSort() }
        private val heading = ctx.heading("")
        private val chips = ShelfFilter.entries.map { f ->
            f to ctx.chip(s(f.label)) {
                lorecue.prefs.filter = f.key
                render()
            }
        }

        init {
            box.add(ctx.row {
                add(heading, 0, WRAP, weight = 1f)
                add(sort, WRAP)
            }, start = 6, top = 12)
            box.add(HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                addView(ctx.row { for ((_, chip) in chips) add(chip, WRAP, ctx.dp(TOUCH), end = 8) })
            }, start = 6, bottom = 8)
        }

        fun bind() {
            val now = ShelfFilter.of(lorecue.prefs.filter)
            for ((f, chip) in chips) chip.choose(f == now)
            sort.text = s(ShelfSort.of(lorecue.prefs.sort).label)
            sort.contentDescription = s(R.string.sort_by, sort.text)
            heading.text = n(R.plurals.books, books.count(now::accepts))
        }

        private fun chooseSort() {
            val menu = PopupMenu(ctx, sort, Gravity.END)
            ShelfSort.entries.forEachIndexed { i, o -> menu.menu.add(0, i, i, o.label) }
            menu.setOnMenuItemClickListener {
                lorecue.prefs.sort = ShelfSort.entries[it.itemId].key
                render()
                true
            }
            menu.show()
        }
    }

    private inner class CellHolder(box: LinearLayout) : RecyclerView.ViewHolder(box) {
        private val cover = CoverView(ctx)
        private val line = ProgressLine(ctx)
        private val title = ctx.text(type = Type.LABEL, lines = 2)
        private val author = ctx.text(type = Type.SMALL, color = R.color.ink_muted, lines = 1)
        private val state = ctx.text(type = Type.SMALL, color = R.color.accent, lines = 1)
        private var item: ShelfBook? = null

        init {
            box.pad(6, 8)
            box.background = ctx.ripple()
            box.add(Square(ctx).apply { addView(cover, MATCH, MATCH) })
            box.add(line, top = 6)
            box.add(title, top = 6)
            box.add(author, top = 1)
            box.add(state, top = 1)
            box.setOnClickListener { item?.let { open(it.book) } }
            box.setOnLongClickListener { v -> item?.let { bookMenu(v, it) } == true }
        }

        fun bind(b: ShelfBook) {
            item = b
            cover.show(lorecue, b.book)
            title.text = b.book.title
            author.text = b.book.author
            // Keeps its space, so that the titles of a row stay level
            line.visibility = if (b.started) View.VISIBLE else View.INVISIBLE
            line.fraction = b.fraction
            state.visibility = if (b.finished) View.VISIBLE else View.GONE
            state.text = s(R.string.finished)
            itemView.contentDescription = listOfNotNull(
                b.book.title, b.book.author,
                if (b.finished) s(R.string.finished) else if (b.readingOnly) s(R.string.percent_read, (b.fraction * 100).toInt()) else if (b.started) s(R.string.percent_done, (b.fraction * 100).toInt()) else null,
            ).joinToString(", ")
        }
    }

    private companion object {
        /** Width of a cover with its margins in dp. */
        const val CELL = 112
        const val SET_ASIDE = 1
        const val FINISH = 2
    }
}

/** As high as it is wide. */
internal class Square(context: android.content.Context) : android.widget.FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(widthMeasureSpec, widthMeasureSpec)
}

/** Marks an audiobook as finished, or sets it back to the start. */
internal fun Shell.toggleFinished(book: Book, finished: Boolean) {
    val action = if (finished) R.string.mark_unfinished else R.string.mark_finished
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(book.title)
        .setMessage(if (finished) R.string.reset_warning else R.string.finish_warning)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(action) { _, _ -> applyFinished(book, finished) }
        .show()
}

private fun Shell.applyFinished(book: Book, finished: Boolean) {
    if (finished) {
        if (moveTo(book.id, 0.0, Note.RESTARTED)) toast(R.string.marked_unfinished)
    } else {
        // For Audiobookshelf finished means that the position is at the end. The old one stays in the history
        val from = lorecue.db.progress(book.id)?.time ?: 0.0
        if (moveTo(book.id, book.duration, Note.MARKED_FINISHED)) toast(if (from > 60) context.getString(R.string.marked_finished_from, TimeText.clock(from)) else context.getString(R.string.marked_finished))
    }
}

internal fun android.content.Context.round(color: Int): android.graphics.drawable.RippleDrawable {
    val circle = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(getColor(color))
    }
    return android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), circle, null)
}

/** One of several options in a row. The chosen one is filled. */
internal fun android.content.Context.chip(text: CharSequence, onClick: () -> Unit): TextView = text(text, Type.LABEL, lines = 1).apply {
    gravity = Gravity.CENTER
    minWidth = dp(TOUCH)
    setPadding(dp(14), 0, dp(14), 0)
    setOnClickListener { onClick() }
}

internal fun TextView.choose(chosen: Boolean) {
    isSelected = chosen
    val shape = GradientDrawable().apply {
        cornerRadius = context.dp(CORNER).toFloat()
        if (chosen) setColor(context.getColor(R.color.accent_soft)) else setStroke(context.dp(1), context.getColor(R.color.line))
    }
    // The visible part is smaller than the area that reacts
    background = android.graphics.drawable.RippleDrawable(
        ColorStateList.valueOf((context.getColor(R.color.ink) and 0xFFFFFF) or 0x1F000000),
        android.graphics.drawable.InsetDrawable(shape, 0, context.dp(7), 0, context.dp(7)), null,
    )
    setPadding(context.dp(14), 0, context.dp(14), 0)
    ViewCompat.setStateDescription(this, if (chosen) context.getString(R.string.chosen) else null)
}
