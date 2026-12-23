"use strict";
// The setup page. Everything from the server goes into the page as text, never as HTML.

const $ = id => document.getElementById(id);
const number = new Intl.NumberFormat("en");
const PAGE = 100;
const TABS = ["overview", "books", "ai", "connection"];
let state = null, tab = "", opened = "", shown = PAGE, timer = 0, estimate = null, asking = "";

function el(tag, props = {}, ...children) {
  const node = Object.assign(document.createElement(tag), props);
  node.append(...children.filter(c => c !== null && c !== undefined && c !== ""));
  return node;
}

async function call(method, path, body) {
  let response;
  try {
    response = await fetch("/setup/api/" + path, {
      method, headers: { "X-Lorecue": "setup", ...(body ? { "Content-Type": "application/json" } : {}) },
      body: body ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw new Error("The Lorecue server does not answer.");
  }
  const value = await response.json().catch(() => ({}));
  if (response.status === 401) showLogin();
  if (!response.ok) throw new Error(value.message || "The server answered with status " + response.status + ".");
  return value;
}

function notice(text) {
  $("notice").textContent = text || "";
  $("notice").hidden = !text;
}

// Runs an action of a button, shows its error and loads the new state
async function act(button, work, done) {
  if (button) button.disabled = true;
  const place = $("book").open ? $("book-error") : null;
  if (place) place.textContent = "";
  try {
    const result = await work();
    notice(typeof done === "string" ? done : "");
    await refresh();
    return result;
  } catch (error) {
    if (place) place.textContent = error.message; else notice(error.message);
  } finally {
    if (button) button.disabled = false;
  }
}

// Drawing again takes the keyboard focus away, so it only happens when something has changed
const last = {};
function changed(name, ...values) {
  const now = JSON.stringify(values), before = last[name];
  last[name] = now;
  return now !== before;
}

const hours = s => s < 5400 ? Math.max(1, Math.round(s / 60)) + " minutes" : Math.round(s / 3600) + " hours";
const money = v => "$" + v.toFixed(v < 10 ? 2 : 0);
const encrypted = () => location.protocol.startsWith("https") || ["localhost", "127.0.0.1", "[::1]"].includes(location.hostname);
const plural = (n, one, many) => number.format(n) + " " + (n === 1 ? one : many);

// -- sign-in

function showLogin() {
  clearTimeout(timer);
  $("book").close();
  $("app").hidden = true;
  $("login").hidden = false;
  $("login-plain").hidden = encrypted();
}

$("login-switch").onclick = () => {
  const key = $("with-key").hidden;
  $("with-key").hidden = !key;
  $("with-password").hidden = key;
  $("login-switch").textContent = key ? "Use name and password instead" : "Use an API key instead";
};

$("login-form").onsubmit = async event => {
  event.preventDefault();
  $("login-error").textContent = "";
  const body = $("with-key").hidden ? { username: $("login-name").value, password: $("login-password").value } : { key: $("login-key").value };
  try {
    await call("POST", "login", body);
    $("login-password").value = $("login-key").value = "";
    await begin();
  } catch (error) {
    $("login-error").textContent = error.message;
  }
};

$("logout").onclick = async () => {
  await call("POST", "logout", {}).catch(() => {});
  showLogin();
};

// -- frame

function open(name) {
  tab = name;
  for (const b of document.querySelectorAll("nav button")) {
    if (b.dataset.tab === name) b.setAttribute("aria-current", "page"); else b.removeAttribute("aria-current");
    $("tab-" + b.dataset.tab).hidden = b.dataset.tab !== name;
  }
  history.replaceState(null, "", "#" + name);
  notice("");
}
for (const b of document.querySelectorAll("nav button")) b.onclick = () => open(b.dataset.tab);

async function refresh() {
  clearTimeout(timer);
  state = await call("GET", "state");
  draw();
  timer = setTimeout(() => refresh().catch(error => { notice(error.message); timer = setTimeout(refresh, 15000); }), document.hidden ? 60000 : 5000);
}

async function begin() {
  await refresh();
  $("login").hidden = true;
  $("app").hidden = false;
  open(TABS.includes(location.hash.slice(1)) ? location.hash.slice(1) : "overview");
  fillForms();
}

// -- overview

const STORY = "An AI reads the book chapter by chapter. The app then shows summaries, characters and places, and never more than you have read or heard.";

// A provider with a key, so that the server can read books by itself
function canRead() {
  const p = state.settings.provider;
  return p === "custom" ? !!state.settings.customUrl : !!(p && state.keys[p + "_api_key"]);
}

function drawStory(known) {
  const jobs = state.jobs.filter(j => j.state === "waiting" || j.state === "running"), ready = state.books.filter(b => b.ready), can = canRead();
  if (!changed("story", known, jobs, ready.length, can)) return;
  $("story-line").textContent = STORY + (known ? " " + plural(known, "book has", "books have") + " them so far." : " No book has them yet.")
    + (can ? "" : " This is optional and needs an API key, or a coding agent with the Lorecue skill.");
  $("story-jobs").replaceChildren(...jobs.map(j => el("div", {}, el("p", {}, j.title, el("br"), el("span", { className: "muted", textContent: jobLine(j) })),
    el("progress", { max: j.chapters, value: j.done }))));
  const choose = el("button", { type: "button", className: can ? "primary" : "", textContent: "Choose a book", onclick: () => { $("show").value = "unknown"; shown = PAGE; drawBooks(); open("books"); } });
  $("story-buttons").replaceChildren(...[can ? "" : go("Set it up", "ai", true), ready.length ? choose : ""].filter(Boolean));
}

// kind is good, busy, bad or off. The colour of the dot only repeats what the text says
function dot(kind) {
  return el("span", { className: "dot " + kind });
}

function go(text, name, primary) {
  return el("button", { type: "button", textContent: text, className: primary ? "primary" : "link", onclick: () => open(name) });
}

function drawOverview() {
  const { scan, books, alone, transcriber: t, settings: s } = state, keyed = !!state.keys.audiobookshelf_api_key;
  const both = books.filter(b => b.audio).length, timed = books.filter(b => b.timed).length, known = books.filter(b => b.known > 0).length;
  drawStory(known);
  const audiobooks = both + alone.length, problems = books.filter(b => b.problem).length;
  if (!changed("overview", scan, keyed, both, timed, known, audiobooks, problems, t.alive, t.state, t.message, t.job && t.job.title, s.provider, s.askEnabled, state.keys)) return;

  const waiting = scan.running || !scan.at && !scan.error;
  const steps = [
    ["Connect Audiobookshelf", "Lorecue looks for your books with an API key.", keyed && !scan.error, () => go("Enter the key", "connection", true)],
    ["Put an EPUB next to an audiobook", "Both have to be in the same folder. Then open the book in Audiobookshelf, choose Edit and Re-Scan. Lorecue looks for new books every few minutes, or at once if you scan here.", both > 0,
      () => button("Scan now", () => call("POST", "scan", {}), "The scan has started.", true)],
    ["Transcribe a book", "This finds out when each sentence is spoken. It runs on this server and can take a few hours for a long book.", timed > 0, () => go("Choose a book", "books", true)],
  ];
  const next = steps.findIndex(x => !x[2]);
  $("start").hidden = next < 0;
  $("steps").replaceChildren(...steps.map(([title, text, done, action], i) => el("li", { className: done ? "done" : i === next ? "next" : "" },
    el("div", {}, el("strong", { textContent: title }), done ? el("span", { className: "hidden", textContent: ", done" }) : "",
      i === next ? el("p", { className: "muted", textContent: text }) : "", i === next ? el("p", {}, action()) : ""))));

  $("figures").replaceChildren(...[["Audiobooks", audiobooks], ["With an EPUB", both], ["Ready to read along", timed], ["With summaries", known]]
    .map(([name, value]) => el("div", { className: "card" }, el("dt", { textContent: name }), el("dd", { textContent: number.format(value) }))));

  $("own-address").textContent = location.origin;
  const name = state.providers[s.provider], hasKey = s.provider === "custom" || !!state.keys[s.provider + "_api_key"];
  const rows = [
    !keyed ? ["bad", "Audiobookshelf", "The API key is missing.", go("Enter the key", "connection")]
      : scan.error ? ["bad", "Audiobookshelf", scan.error, go("Connection", "connection")]
      : waiting && !scan.items ? ["busy", "Audiobookshelf", "The first scan is running."]
      : ["good", "Audiobookshelf", "Connected, " + plural(scan.items, "book", "books") + " found."],
    ...(scan.lost ? [["bad", "Book folder", plural(scan.lost, "book is", "books are") + " in Audiobookshelf, but the files are not in the folder that Lorecue can see. LIBRARY_DIR has to be the folder that Audiobookshelf uses."]] : []),
    t.alive ? [t.state === "failed" ? "bad" : t.state === "idle" ? "good" : "busy", "Transcriber", transcriberLine()]
      : ["bad", "Transcriber", "It is not running. Reading along with new books needs it."],
    ...(problems ? [["bad", "Books", plural(problems, "book has", "books have") + " a problem.", el("button", { type: "button", className: "link", textContent: "Show", onclick: () => { $("show").value = "problem"; drawBooks(); open("books"); } })]] : []),
    name && hasKey && s.askEnabled ? ["good", "Questions in the app", "Answered with " + name + "."] : ["off", "Questions in the app", "Off. They are optional and need an API key.", go("Set up", "ai")],
    encrypted() ? ["good", "This connection", location.protocol.startsWith("https") ? "Encrypted." : "It does not leave this computer."] : ["off", "This connection", "Not encrypted. That is fine in a home network you trust. The guide shows how to turn on HTTPS."],
  ];
  $("checks").replaceChildren(...rows.map(([kind, title, text, action]) => el("li", {}, dot(kind), el("div", {}, el("strong", { textContent: title }), el("p", { className: "muted", textContent: text })), action)));
}

// -- books

function cover(b) {
  const empty = () => el("span", { className: "cover", ariaHidden: "true", textContent: b.title.slice(0, 1).toUpperCase() });
  const image = el("img", { className: "cover", alt: "", loading: "lazy", src: "/setup/api/cover/" + encodeURIComponent(b.key || b.id) });
  image.onerror = () => image.replaceWith(empty());
  return image;
}

function transcriberLine() {
  const t = state.transcriber, job = t.job;
  if (!t.alive) return "The transcriber is not running.";
  const line = { working: "Transcribing " + (job ? job.title : ""), paused: "Transcription is paused.", idle: "Nothing is waiting for transcription.",
    starting: "The transcriber is starting.", resting: t.message + ", transcription rests for a moment.",
    downloading: t.message + ". This happens once.", failed: t.message }[t.state] || t.message;
  return t.state === "working" && job && job.secondsLeft ? line + ", about " + hours(job.secondsLeft) + " left" : line;
}

function readAlong(b) {
  if (!b.ready) return b.problem ? [dot("bad"), "Not possible"] : [dot("busy"), "Being prepared"];
  if (!b.audio) return [dot("off"), "Text only"];
  if (b.transcript === "ready") return b.timed ? [dot("good"), "Ready"] : b.problem ? [dot("bad"), "Not possible"] : [dot("busy"), "Being prepared"];
  if (b.transcript === "running") return [dot("busy"), "Transcribing, " + Math.floor(b.progress) + " %", el("progress", { max: 100, value: b.progress })];
  if (b.transcript === "waiting") return [dot("busy"), "Waiting" + (b.progress ? ", " + b.progress + " %" : "")];
  if (b.transcript === "failed") return [dot("bad"), "Failed"];
  return [dot("off"), "Not transcribed"];
}

function summaries(b) {
  if (!b.ready) return [];
  if (b.job === "running") return [dot("busy"), "Being made, " + b.known + " of " + b.chapters, el("progress", { max: b.chapters, value: b.known })];
  if (b.job === "waiting") return [dot("busy"), "Waiting"];
  if (b.known >= b.chapters && b.known) return [dot("good"), "Complete"];
  const text = b.known ? "Continue" : "Create";
  return [b.known ? b.known + " of " + b.chapters + " chapters " : "", el("button", { type: "button", className: "link", textContent: text, ariaLabel: text + " the summaries of " + b.title, onclick: () => openBook(b.key, true) })];
}

function wanted(b) {
  const text = $("search").value.trim().toLowerCase(), show = $("show").value;
  if (text && !(b.title + " " + b.author).toLowerCase().includes(text)) return false;
  return show === "all" || show === "timed" && b.timed || show === "open" && b.audio && b.ready && b.transcript !== "ready"
    || show === "known" && b.known > 0 || show === "unknown" && b.ready && b.known < b.chapters || show === "problem" && !!b.problem;
}

function drawBooks() {
  const t = state.transcriber, s = state.settings, job = t.job;
  $("transcriber-line").textContent = transcriberLine();
  $("transcriber-progress").hidden = !(t.alive && job);
  if (job) $("transcriber-progress").value = 100 * job.done / job.duration;
  $("pause").textContent = s.transcriptionPaused ? "Go on" : "Pause";
  $("transcribe-all").checked = s.transcribeAll;

  const found = state.books.filter(wanted);
  $("count").textContent = plural(found.length, "book", "books");
  if (changed("list", found.slice(0, shown))) $("book-list").replaceChildren(...found.slice(0, shown).map(b => el("tr", {},
    el("td", {}, el("div", { className: "with-cover" }, cover(b), el("div", {}, b.title, el("small", { textContent: b.author }), b.problem ? el("small", { className: "error", textContent: b.problem }) : ""))),
    el("td", {}, ...readAlong(b)), el("td", {}, ...summaries(b)),
    el("td", {}, el("button", { type: "button", className: "link", textContent: "Details", ariaLabel: "Details of " + b.title, onclick: () => openBook(b.key) })))));
  $("more").hidden = found.length <= shown;
  $("no-books").hidden = found.length > 0;
  $("book-list").parentNode.hidden = !found.length;
  $("no-books").textContent = state.books.length ? "No book fits." : state.scan.error || (state.scan.at ? "No book with an EPUB was found yet. The list below says how to add one." : "The first scan is running.");

  const box = $("alone-box");
  box.hidden = !state.alone.length;
  $("alone-title").textContent = plural(state.alone.length, "audiobook", "audiobooks") + " without an EPUB";
  if (changed("alone", box.open, state.alone, state.ebooks)) {
    $("alone-list").replaceChildren(...(box.open ? state.alone.slice(0, 500).map(aloneRow) : []));
  }
}

function aloneRow(a) {
  const byId = new Map(state.ebooks.map(e => [e.id, e])), name = e => e.title + (e.author ? ", " + e.author : "");
  const first = a.suggestions.map(id => byId.get(id)).filter(Boolean), rest = state.ebooks.filter(e => !a.suggestions.includes(e.id));
  const select = el("select", { ariaLabel: "E-book for " + a.title }, el("option", { value: "", textContent: first.length ? "Choose, there are suggestions" : "None" }));
  if (first.length) select.append(el("optgroup", { label: "Suggestions" }, ...first.map(e => el("option", { value: e.id, textContent: name(e) }))));
  select.append(el("optgroup", { label: "All e-books without audio" }, ...rest.map(e => el("option", { value: e.id, textContent: name(e) }))));
  select.onchange = () => select.value && act(select, () => call("POST", "pair", { key: a.id, ebook: select.value }), "The e-book is connected. The text will be ready in a moment.");
  return el("tr", {}, el("td", {}, el("div", { className: "with-cover" }, cover(a), el("div", {}, a.title, el("small", { textContent: a.author }), a.note ? el("small", { textContent: a.note }) : ""))), el("td", {}, state.ebooks.length ? select : el("span", { className: "muted", textContent: "No e-book to choose" })));
}

$("search").oninput = $("show").onchange = () => { shown = PAGE; drawBooks(); };
$("more").onclick = () => { shown += PAGE; drawBooks(); };
$("alone-box").ontoggle = drawBooks;
$("pause").onclick = e => act(e.target, () => call("POST", "settings", { transcriptionPaused: !state.settings.transcriptionPaused }));
$("transcribe-all").onchange = e => act(e.target, () => call("POST", "settings", { transcribeAll: e.target.checked }));

// -- one book

// story goes straight to the summaries and asks for the estimate
function openBook(key, story) {
  opened = key;
  estimate = null;
  delete last.book;
  $("book-error").textContent = "";
  $("budget").value = "";
  drawBook();
  $("book").showModal();
  if (!story) return;
  $("book-knowledge").scrollIntoView({ block: "center" });
  if (canRead()) askEstimate();
}

function button(text, work, done, primary) {
  return el("button", { type: "button", textContent: text, className: primary ? "primary" : "", onclick: e => act(e.target, work, done) });
}

function drawBook() {
  const b = state.books.find(x => x.key === opened);
  if (!b) { $("book").close(); return; }
  $("book-title").textContent = b.title;
  $("book-author").textContent = b.author;
  $("book-problem").textContent = b.problem;
  const job = state.jobs.find(j => j.key === b.key), active = job && (job.state === "running" || job.state === "waiting");
  if (!changed("book", b, job, estimate, asking, canRead())) return;
  const transcribe = (on, again) => () => call("POST", "transcribe", { key: b.key, on, again });
  const buttons = [];
  let line = "This book has no audio. The app shows it as an e-book.";
  if (b.audio) {
    line = { none: "The audiobook has to be transcribed first, so that Lorecue knows when each sentence is spoken.",
      waiting: "The book is waiting for the transcriber.", running: b.progress + " % of the audiobook are transcribed.",
      ready: b.timed ? "The text follows the narration." : b.problem ? "The transcript is complete." : "The transcript is complete, the text is being prepared.",
      failed: "The transcription did not work. It is tried again later." }[b.transcript];
    if (b.transcript === "none") buttons.push(button("Transcribe", transcribe(true), "", true));
    else if (b.transcript === "ready") buttons.push(button("Transcribe again", transcribe(true, true)));
    else buttons.push(button("Stop", transcribe(false)));
  }
  $("book-transcript").textContent = line;
  $("book-transcript-buttons").replaceChildren(...buttons);

  const missing = b.ready && b.known < b.chapters, can = canRead();
  $("book-knowledge").textContent = !b.ready ? "The text is not ready yet." : !b.known ? "This book has none yet. " + STORY
    : b.known >= b.chapters ? "All " + b.chapters + " chapters are done." : b.known + " of " + b.chapters + " chapters are done.";
  const more = [];
  if (active) more.push(button("Stop reading", () => call("POST", "stop", { id: job.id })));
  else if (missing && !can) more.push(el("button", { type: "button", className: "primary", textContent: "Enter an API key", onclick: () => { $("book").close(); open("ai"); } }));
  else if (can && !(estimate && estimate.key === b.key) && (missing || b.ready && b.leftOut)) {
    more.push(el("button", { type: "button", className: missing ? "primary" : "", textContent: missing ? b.known ? "Continue" : "Create summaries" : "Read the parts that were left out", onclick: () => askEstimate() }));
  }
  if (b.known && !active) more.push(el("button", { type: "button", textContent: "Remove the summaries", onclick: e => {
    if (confirm("Remove the summaries, characters and places of " + b.title + "? Making them again costs money or plan usage.")) act(e.target, () => call("POST", "forget", { key: b.key }));
  } }));
  $("book-knowledge-buttons").replaceChildren(...more);
  const asked = estimate && !active && estimate.key === b.key;
  $("book-budget").hidden = !asked;
  $("book-left-out").hidden = !asked || !estimate.leftOut.length;
  $("left-out-list").replaceChildren(...(asked ? estimate.leftOut.map(c => el("label", { className: "check" },
    el("input", { type: "checkbox", value: c.index }), " " + c.title + ", " + number.format(c.characters) + " characters, " + c.reason)) : []));
  $("book-estimate").textContent = active ? jobLine(job) : asked ? estimateLine()
    : asking === b.key ? "Working out what it would cost." : missing && !can ? "The other way is a coding agent with your own plan, such as Claude Code or Codex. The page AI has the token for it."
    : job && job.message && missing ? job.message : "";

  $("book-pair").hidden = !b.paired;
  if (b.paired) $("book-pair-line").textContent = "The text comes from another item in your library with the same title" + (b.manual ? ", chosen by you." : " and author.");
}

function rounded(tokens) {
  return number.format(Math.max(1, Math.round(tokens / 1000)) * 1000);
}

function estimateLine() {
  const cost = estimate.usd === null ? "" : "About " + money(estimate.usd) + ". ";
  return cost + "Roughly " + rounded(estimate.inputTokens) + " input and " + rounded(estimate.outputTokens) + " output tokens with " + estimate.model + ". " + estimate.note;
}

async function askEstimate() {
  const key = asking = opened;
  $("book-error").textContent = "";
  drawBook();
  try {
    const found = await call("GET", "estimate?key=" + encodeURIComponent(key));
    if (opened !== key) return;
    estimate = { ...found, key };
    const usd = estimate.usd !== null;
    $("budget-label").textContent = usd ? "Budget in US dollars" : "Budget in tokens";
    $("budget").step = usd ? "0.1" : "10000";
    $("budget").value = usd ? Math.max(0.5, estimate.usd * 1.5).toFixed(2) : Math.round((estimate.inputTokens + estimate.outputTokens) * 1.5);
  } catch (error) {
    if (opened === key) $("book-error").textContent = error.message;
  } finally {
    if (asking === key) asking = "";
    if (opened) drawBook();
  }
}

$("start-job").onclick = e => act(e.target, async () => {
  const value = Number($("budget").value);
  const include = [...document.querySelectorAll("#left-out-list input:checked")].map(x => Number(x.value));
  await call("POST", "job", { key: opened, include, ...(estimate.usd === null ? { budgetTokens: value } : { budget: value }) });
  estimate = null;
});
$("unpair").onclick = e => act(e.target, () => call("POST", "pair", { key: opened, ebook: "" }), "The e-book was disconnected. You can choose another one in the list of audiobooks without an EPUB.");
$("book-close").onclick = () => $("book").close();
$("book").onclose = () => { opened = ""; };

// -- AI

function jobLine(j) {
  const used = j.usage.input + j.usage.write + j.usage.read + j.usage.output;
  const cost = j.spent === null ? number.format(used) + " of " + number.format(j.budgetTokens) + " tokens" : money(j.spent) + " of " + money(j.budget);
  const name = { waiting: "Waiting", running: "Reading" + (j.current ? " " + j.current : ""), done: "Finished", stopped: "Stopped", budget: "Budget used up", failed: "Failed" }[j.state];
  return name + ", " + j.done + " of " + j.chapters + " chapters, " + cost + " used";
}

function drawAi() {
  const s = state.settings, provider = $("provider").value, name = { anthropic: "anthropic_api_key", openai: "openai_api_key", openrouter: "openrouter_api_key", custom: "custom_api_key" }[provider];
  const source = name ? state.keys[name] : "";
  $("ai-key").placeholder = source === "file" ? "Comes from the keys folder" : source === "page" ? "Saved, enter a new one to replace it" : provider === "custom" ? "Only if the address needs one" : "Not set";
  $("ai-key").disabled = $("save-ai-key").disabled = !provider || source === "file";
  for (const node of document.querySelectorAll(".custom-only")) node.hidden = provider !== "custom";
  $("ask-today").textContent = "Today " + (state.today.usd ? money(state.today.usd) + " and " : "") + number.format(state.today.tokens) + " tokens were used for questions."
    + (s.provider && s.provider !== "openrouter" && s.provider !== "custom" ? " Prices are from " + state.prices + "." : "");
  if (changed("jobs", state.jobs)) $("job-list").replaceChildren(...(state.jobs.length ? state.jobs.map(j => {
    const active = j.state === "waiting" || j.state === "running";
    return el("div", { className: "line" }, el("p", {}, j.title, el("br"), el("span", { className: "muted", textContent: jobLine(j) + (j.message ? ". " + j.message : "") })),
      active ? button("Stop", () => call("POST", "stop", { id: j.id })) : "");
  }) : [el("p", { className: "muted", textContent: "No book has been read yet. Choose one under Books to start." })]));
}

function modelFields() {
  const p = $("provider").value, chosen = state.settings.models[p] || {};
  $("model-read").value = chosen.read || state.suggested[p] || "";
  $("model-ask").value = chosen.ask || state.suggested[p] || "";
  $("models").replaceChildren();
}

function fillForms() {
  const s = state.settings;
  $("provider").replaceChildren(el("option", { value: "", textContent: "None" }), ...Object.entries(state.providers).map(([id, name]) => el("option", { value: id, textContent: name })));
  $("provider").value = s.provider;
  $("custom-url").value = s.customUrl;
  $("effort").value = s.effort;
  $("language").value = s.language;
  $("context").value = s.contextTokens;
  $("ask-enabled").checked = s.askEnabled;
  $("ask-usd").value = s.askDailyUsd;
  $("ask-tokens").value = s.askDailyTokens;
  modelFields();
  drawAi();
}

$("provider").onchange = () => { modelFields(); drawAi(); };

function aiSettings() {
  const p = $("provider").value;
  return { provider: p, customUrl: $("custom-url").value.trim(), effort: $("effort").value, language: $("language").value.trim().toLowerCase(), contextTokens: Number($("context").value),
    models: p ? { [p]: { read: $("model-read").value.trim(), ask: $("model-ask").value.trim() } } : {} };
}
$("save-ai").onclick = e => act(e.target, () => call("POST", "settings", aiSettings()), "Saved.");
$("save-ai-key").onclick = e => act(e.target, async () => {
  await call("POST", "settings", aiSettings());
  await call("POST", "key", { name: $("provider").value + "_api_key", value: $("ai-key").value });
  $("ai-key").value = "";
}, "The key is saved.");
$("load-models").onclick = e => act(e.target, async () => {
  const { models } = await call("GET", "models?provider=" + encodeURIComponent($("provider").value));
  $("models").replaceChildren(...models.map(m => el("option", { value: m })));
  return models;
}).then(models => models && notice(plural(models.length, "model", "models") + " found. Click into one of the model fields and type a part of the name."));
$("save-ask").onclick = e => act(e.target, () => call("POST", "settings", { askEnabled: $("ask-enabled").checked, askDailyUsd: Number($("ask-usd").value), askDailyTokens: Number($("ask-tokens").value) }), "Saved.");

$("show-token").onclick = async e => {
  if ($("token").type === "text") {
    $("token").type = "password";
    $("token").value = "";
    e.target.textContent = "Show";
    return;
  }
  await act(e.target, async () => { $("token").value = (await call("GET", "token")).token; $("token").type = "text"; e.target.textContent = "Hide"; });
};
$("new-token").onclick = e => {
  if (confirm("Make a new import token? The old one stops working at once.")) {
    act(e.target, async () => { $("token").value = (await call("POST", "token", {})).token; $("token").type = "text"; $("show-token").textContent = "Hide"; });
  }
};

// -- connection

function drawConnection() {
  const t = state.transcriber, scan = state.scan, source = state.keys.audiobookshelf_api_key;
  const facts = [["Audiobookshelf", state.audiobookshelf || "The address is not set. It belongs into AUDIOBOOKSHELF_URL."],
    ["Transcriber", t.alive ? { working: "Working", idle: "Ready", paused: "Paused", starting: "Starting" }[t.state] || t.message : "Not running"],
    ["Speech model", t.model || "Unknown"], ["Lorecue", "Version " + state.version]];
  $("facts").replaceChildren(...facts.flatMap(([k, v]) => [el("dt", { textContent: k }), el("dd", { textContent: v })]));
  $("abs-key").disabled = $("save-abs-key").disabled = source === "file";
  $("abs-key-state").textContent = source === "file" ? "The key comes from the keys folder." : source === "page" ? "A key is saved. Enter a new one to replace it." : "No key is saved yet.";
  $("scan-line").textContent = scan.running ? "A scan is running." : scan.error ? scan.error
    : scan.at ? "Last scan on " + new Date(scan.at).toLocaleString("en-GB", { dateStyle: "medium", timeStyle: "short" }) + ", " + plural(scan.items, "item", "items") + " found." : "No scan so far.";
  if (scan.building) $("scan-line").textContent += " Preparing " + scan.building + ".";
}
$("save-abs-key").onclick = e => act(e.target, async () => {
  await call("POST", "key", { name: "audiobookshelf_api_key", value: $("abs-key").value });
  $("abs-key").value = "";
}, "The key works and is saved. The first scan has started.");
$("scan").onclick = e => act(e.target, () => call("POST", "scan", {}), "The scan has started.");

function draw() {
  drawOverview();
  drawBooks();
  drawConnection();
  if (tab) drawAi();
  if (opened) drawBook();
}

document.addEventListener("visibilitychange", () => { if (!document.hidden && !$("app").hidden) refresh().catch(() => {}); });
begin().catch(showLogin);
