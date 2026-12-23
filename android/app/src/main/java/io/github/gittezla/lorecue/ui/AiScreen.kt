package io.github.gittezla.lorecue.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.AiChoice
import io.github.gittezla.lorecue.core.AiModel
import io.github.gittezla.lorecue.core.AiModels
import io.github.gittezla.lorecue.core.AiProvider
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.data.ReadJson
import io.github.gittezla.lorecue.net.Address

/** Which AI the server uses for summaries and questions. Only an admin gets here. [book] is the book the prices of the models are for. */
internal class AiScreen(host: Shell, private val book: String = "") : Screen(host) {
    override val showsMini = false

    private var choice: AiChoice? = null
    private var problem = ""
    private val page = Page(ctx)

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.ai_title), { host.onBack() }))
        add(page, MATCH, 0, weight = 1f)
    }

    override fun onShow() {
        render()
        change { lorecue.lore.ai() }
    }

    /** Asks the server for something that ends with the new state. */
    private fun change(done: () -> Unit = {}, call: () -> String) = host.background({
        runCatching { ReadJson.ai(call()) }.also { if (it.isSuccess) lorecue.read.refreshList() }
    }) { result ->
        problem = ""
        result.onSuccess {
            choice = it
            done()
        }.onFailure { problem = if ((it as? ApiException)?.code == 404) s(R.string.ai_old_server) else ctx.said(it) }
        if (host.isCurrent(this)) render()
    }

    private fun render() {
        val now = choice
        page.content.removeAllViews()
        page.content.apply {
            add(ctx.text(s(R.string.ai_intro), Type.LABEL, R.color.ink_muted), top = 4)
            if (problem.isNotEmpty()) add(ctx.text(problem, Type.LABEL, R.color.danger).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }, top = 12)
            if (now == null) {
                if (problem.isEmpty()) add(ctx.text(s(R.string.loading), Type.LABEL, R.color.ink_muted), top = 16)
            } else {
                add(ctx.text(s(R.string.ai_provider), Type.LABEL_MEDIUM, R.color.ink_muted), top = 20, bottom = 8)
                add(ctx.rows(*now.providers.map { p ->
                    val used = p.id == now.provider
                    val state = if (used) R.string.ai_used else if (p.ready) R.string.ai_ready else if (p.id == CUSTOM) R.string.ai_no_address else R.string.ai_no_key
                    ctx.item(p.name, value = s(state), color = if (used) R.color.accent else R.color.ink) { choose(p, used) }
                }.toTypedArray()))
                now.current?.let { p ->
                    add(ctx.text(s(R.string.ai_models), Type.LABEL_MEDIUM, R.color.ink_muted), top = 24, bottom = 8)
                    add(ctx.rows(
                        ctx.item(s(R.string.ai_model_read), p.model.ifEmpty { s(R.string.ai_no_model) }, value = s(R.string.change)) {
                            host.open(ModelScreen(host, p, book, p.model, asking = false) { lorecue.lore.chooseAi(p.id, model = it) })
                        },
                        ctx.item(s(R.string.ai_model_ask), p.askModel.ifEmpty { s(R.string.ai_no_model) }, value = s(R.string.change)) {
                            host.open(ModelScreen(host, p, "", p.askModel, asking = true) { lorecue.lore.chooseAi(p.id, askModel = it) })
                        },
                    ))
                    if (p.id != CUSTOM) add(ctx.button(s(R.string.ai_new_key, p.name), Kind.TEXT) { enterKey(p) }, WRAP, top = 8)
                }
            }
            add(ctx.text(s(R.string.ai_agent), Type.LABEL_MEDIUM, R.color.ink_muted), top = 24, bottom = 8)
            add(ctx.text(s(R.string.ai_agent_text), Type.LABEL))
            add(ctx.button(s(R.string.summaries_setup), Kind.OUTLINED) { openSetup() }, WRAP, top = 14)
        }
    }

    private fun choose(p: AiProvider, used: Boolean) {
        when {
            p.id == CUSTOM && !p.ready -> openSetup()
            !p.ready -> enterKey(p)
            !used -> change({ host.toast(s(R.string.ai_switched, p.name)) }) { lorecue.lore.chooseAi(p.id) }
        }
    }

    private fun openSetup() {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, "${lorecue.prefs.loreUrl.trimEnd('/')}/setup#ai".toUri()))
        } catch (_: ActivityNotFoundException) {
            host.toast(R.string.no_browser)
        }
    }

    private fun enterKey(p: AiProvider) {
        val field = ctx.field(s(R.string.ai_key), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(p.name)
            .setView(Page(ctx, bottom = 4).apply {
                content.add(ctx.text(s(R.string.ai_key_text), Type.LABEL), top = 12, start = 4, end = 4)
                content.add(field, top = 12, start = 4, end = 4)
                if (!Address.encrypted(lorecue.prefs.loreUrl)) content.add(ctx.text(s(R.string.not_encrypted), Type.SMALL, R.color.ink_muted), top = 12, start = 4, end = 4)
            })
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save, null)
            .show()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val key = field.editText?.text?.toString().orEmpty().trim()
            if (key.isEmpty()) {
                field.error = s(R.string.ai_key_missing)
                return@setOnClickListener
            }
            field.error = null
            save.isEnabled = false
            host.background({ runCatching { ReadJson.ai(lorecue.lore.saveAiKey(p.id, key)) }.also { if (it.isSuccess) lorecue.read.refreshList() } }) { result ->
                result.onSuccess {
                    choice = it
                    problem = ""
                    if (dialog.isShowing) dialog.dismiss()
                    host.toast(s(R.string.ai_switched, p.name))
                    if (host.isCurrent(this)) render()
                }.onFailure {
                    save.isEnabled = true
                    field.error = ctx.said(it)
                }
            }
        }
    }

    private companion object {
        const val CUSTOM = "custom"
    }
}

/** The models of a provider, with a guess what a book would cost. [take] tells the server which one was chosen. */
internal class ModelScreen(
    host: Shell, private val provider: AiProvider, private val book: String, private val current: String, private val asking: Boolean, private val take: (String) -> String,
) : Screen(host) {
    override val showsMini = false

    private var found: AiModels? = null
    private var problem = ""
    private val search = ctx.field(s(R.string.ai_search), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    private val note = ctx.text(type = Type.SMALL, color = R.color.ink_muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val list = ctx.column()

    override val view: View = ctx.column {
        add(ctx.topBar(s(if (asking) R.string.ai_model_ask else R.string.ai_model_read), { host.onBack() }))
        add(Page(ctx).apply {
            content.add(search, top = 4)
            content.add(note, top = 10, bottom = 4)
            content.add(list)
        }, MATCH, 0, weight = 1f)
    }

    init {
        search.editText?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = render()
        })
    }

    override fun onShow() {
        render()
        host.background({ runCatching { ReadJson.models(lorecue.lore.aiModels(provider.id, book)) } }) { result ->
            result.onSuccess { found = it }.onFailure { problem = ctx.said(it) }
            if (host.isCurrent(this)) render()
        }
    }

    private fun render() {
        val now = found
        note.setTextColor(ctx.getColor(if (problem.isEmpty()) R.color.ink_muted else R.color.danger))
        note.text = when {
            problem.isNotEmpty() -> problem + " " + s(R.string.ai_type_model)
            now == null -> s(R.string.loading)
            asking -> s(R.string.ai_ask_cost)
            else -> s(if (now.novel) R.string.ai_cost_novel else R.string.ai_cost_book)
        }
        val query = search.editText?.text?.toString().orEmpty().trim()
        fun rank(m: AiModel) = if (m.id == current) 0 else if (m.id == now?.suggested) 1 else 2
        val rows = now?.models.orEmpty().filter { it.id.contains(query, ignoreCase = true) }.sortedBy(::rank)
        list.removeAllViews()
        for (m in rows.take(MOST)) {
            val about = if (m.id == current) s(R.string.ai_used) else if (m.id == now?.suggested) s(R.string.ai_suggested) else ""
            list.add(ctx.item(m.id, about, value = if (asking) "" else price(m.usd), color = if (m.id == current) R.color.accent else R.color.ink) { choose(m.id) })
        }
        if (query.isNotEmpty() && rows.none { it.id == query }) list.add(ctx.item(s(R.string.ai_use_name, query)) { choose(query) })
    }

    private fun price(usd: Double?) = if (usd == null) s(R.string.ai_no_price) else if (usd < 0.01) s(R.string.ai_tiny_price) else s(R.string.summaries_about, dollars(usd))

    private fun choose(model: String) = host.background({ runCatching { take(model) } }) { result ->
        result.onSuccess { host.onBackFrom(this) }.onFailure {
            problem = ctx.said(it)
            if (host.isCurrent(this)) render()
        }
    }

    private companion object {
        const val MOST = 200
    }
}
