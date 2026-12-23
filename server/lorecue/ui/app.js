"use strict";
// The setup page. Everything from the server goes into the page as text, never as HTML.

const $ = id => document.getElementById(id);
const number = new Intl.NumberFormat("en");
const PAGE = 100;
const TABS = ["overview", "books", "ai", "connection"];
let state = null, tab = "", opened = "", shown = PAGE, timer = 0, estimate = null, asking = "", refused = "";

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
  $("picker").close();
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
const canRead = () => !!state.settings.provider && usable(state.settings.provider);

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
  const name = state.providers[s.provider], hasKey = canRead();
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

// story goes straight to the summaries
function openBook(key, story) {
  opened = key;
  estimate = null;
  refused = "";
  delete last.book;
  $("book-error").textContent = "";
  $("agent-text").hidden = true;
  drawBook();
  $("book").showModal();
  if (story) $("book-knowledge").scrollIntoView({ block: "center" });
  const b = state.books.find(x => x.key === key);
  if (b && canRead() && b.ready && (b.known < b.chapters || b.leftOut)) askEstimate();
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
  if (!changed("book", b, job, estimate, asking, refused, state.settings, state.keys)) return;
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

  const missing = b.ready && b.known < b.chapters;
  $("book-knowledge").textContent = !b.ready ? "The text is not ready yet." : !b.known ? "This book has none yet. An AI reads it chapter by chapter, and then you get this."
    : b.known >= b.chapters ? "All " + b.chapters + " chapters are done." : b.known + " of " + b.chapters + " chapters are done.";
  const more = [];
  if (active) more.push(button("Stop", () => call("POST", "stop", { id: job.id })));
  if (b.known && !active) more.push(el("button", { type: "button", textContent: "Remove the summaries", onclick: e => {
    if (confirm("Remove the summaries, characters and places of " + b.title + "? Making them again costs money or plan usage.")) act(e.target, () => call("POST", "forget", { key: b.key }));
  } }));
  $("book-knowledge-buttons").replaceChildren(...more);
  $("book-estimate").textContent = active ? jobLine(job) + ". The Lorecue server goes on by itself. You can close this page and the app, finished chapters are saved." : job && job.message && missing ? job.message : "";
  $("book-offer").hidden = active || !(missing || b.ready && b.leftOut);
  drawOffer(b, missing);

  $("book-pair").hidden = !b.paired;
  if (b.paired) $("book-pair-line").textContent = "The text comes from another item in your library with the same title" + (b.manual ? ", chosen by you." : " and author.");
}

function rounded(tokens) {
  return number.format(Math.max(1, Math.round(tokens / 1000)) * 1000);
}

// The two ways to get summaries. The amount is only a guess, so the server stops by itself at a limit that is shown
function drawOffer(b, missing) {
  const can = canRead(), found = can && estimate && estimate.key === b.key ? estimate : null, provider = state.providers[state.settings.provider];
  $("offer-model").textContent = !can ? "The server reads the book by itself. For this it needs a key of OpenAI, Anthropic or OpenRouter."
    : provider + ", " + (found ? found.model : chosenModel("read"));
  $("offer-cost").textContent = found ? (found.usd === null ? "About " + rounded(found.inputTokens + found.outputTokens) + " tokens" : "About " + money(found.usd)) : asking === b.key ? "Working out the price" : refused;
  $("offer-cost").classList.toggle("error", !found && !!refused);
  $("offer-more").textContent = !found ? "" : (missing ? plural(found.chapters, "chapter is", "chapters are") + " left. " : "")
    + (found.usd === null ? "No price is known for this model. It stops by itself at " + rounded(found.limit) + " tokens." : "This is a rough guess. It stops by itself at " + money(found.limit) + ".");
  const left = found ? found.leftOut : [];
  $("book-left-out").hidden = !left.length;
  $("left-out-title").textContent = plural(left.length, "part is", "parts are") + " left out";
  $("left-out-list").replaceChildren(...left.map(c => el("label", { className: "check" },
    el("input", { type: "checkbox", value: c.index }), " " + c.title + ", " + number.format(c.characters) + " characters, " + c.reason)));
  $("offer-buttons").replaceChildren(...(!can ? [toAi("Enter an API key", true)] : [
    found ? el("button", { type: "button", className: "primary", textContent: !missing ? "Read the ticked parts" : b.known ? "Continue" : "Create summaries", onclick: startJob }) : "",
    el("button", { type: "button", textContent: "Change model", onclick: () => pick("read", b.key) }), toAi("Other provider")].filter(Boolean)));
}

function toAi(text, primary) {
  return el("button", { type: "button", className: primary ? "primary" : "", textContent: text, onclick: () => { $("book").close(); open("ai"); } });
}

async function askEstimate() {
  const key = asking = opened;
  estimate = null;
  refused = "";
  drawBook();
  try {
    const found = await call("GET", "estimate?key=" + encodeURIComponent(key));
    if (opened === key) estimate = { ...found, key };
  } catch (error) {
    if (opened === key) refused = error.message;
  } finally {
    if (asking === key) asking = "";
    if (opened) drawBook();
  }
}

function startJob(event) {
  const include = [...document.querySelectorAll("#left-out-list input:checked")].map(x => Number(x.value));
  if (!estimate.chapters && !include.length) {
    $("book-left-out").open = true;
    $("book-error").textContent = "Tick at least one of the parts that are left out.";
    return;
  }
  act(event.target, async () => {
    // Ticked parts make the book longer, so the limit grows with them
    const found = include.length ? await call("GET", "estimate?key=" + encodeURIComponent(opened) + "&include=" + include.join(",")) : estimate;
    await call("POST", "job", { key: opened, include, ...(found.usd === null ? { budgetTokens: found.limit } : { budget: found.limit }) });
    estimate = null;
  });
}

function agentText(b) {
  return "Read the book \"" + b.title + "\"" + (b.author ? " by " + b.author : "") + " for my Lorecue server at " + location.origin + ".\n\n"
    + "Use the read-book skill of Lorecue. If you do not have it yet, install it from the GitHub repository gittezla/lorecue, the README says how. "
    + "If the skill is not connected to my server yet, show me the setup command and I will run it in my own terminal. "
    + "It asks for the import token, which I find on " + location.origin + "/setup under AI. Do not ask for the token in the chat.";
}

$("copy-agent").onclick = async () => {
  const box = $("agent-text"), text = agentText(state.books.find(x => x.key === opened));
  box.value = text;
  box.hidden = false;
  box.select();
  // Without HTTPS a browser does not offer the clipboard to a page, the old way still works there
  const copied = navigator.clipboard ? await navigator.clipboard.writeText(text).then(() => true, () => false) : document.execCommand("copy");
  $("copy-agent").textContent = copied ? "Copied" : "Copy the text below";
  setTimeout(() => { $("copy-agent").textContent = "Copy the instructions"; }, 4000);
};
$("unpair").onclick = e => act(e.target, () => call("POST", "pair", { key: opened, ebook: "" }), "The e-book was disconnected. You can choose another one in the list of audiobooks without an EPUB.");
$("book-close").onclick = () => $("book").close();
$("book").onclose = () => { opened = ""; };

// -- AI

function jobLine(j) {
  const used = j.usage.input + j.usage.write + j.usage.read + j.usage.output;
  const cost = j.spent === null ? number.format(used) + " tokens" : money(j.spent);
  const name = { waiting: "Waiting", running: "Reading" + (j.current ? " " + j.current : ""), done: "Finished", stopped: "Stopped", budget: "Stopped at the limit", failed: "Failed" }[j.state];
  return name + ", " + j.done + " of " + j.chapters + " chapters, " + cost + " used";
}

const KEY = { anthropic: "anthropic_api_key", openai: "openai_api_key", openrouter: "openrouter_api_key", custom: "custom_api_key" };
const usable = p => p === "custom" ? !!state.settings.customUrl : !!state.keys[KEY[p]];
const chosenModel = purpose => (state.settings.models[state.settings.provider] || {})[purpose] || state.suggested[state.settings.provider] || "";

// The provider whose fields are open. Usually the one in use, or one that still needs its key
let looking = "";

function drawAi() {
  const s = state.settings, p = looking || s.provider, source = p ? state.keys[KEY[p]] : "";
  if (changed("providers", s, state.keys, p)) {
    $("providers").replaceChildren(...Object.entries(state.providers).map(([id, name]) => choice(name,
      id === s.provider && usable(id) ? "In use" : usable(id) ? "Ready" : id === "custom" ? "No address yet" : "No key yet", id === p, () => chooseProvider(id), true)));
    $("provider-box").hidden = !p;
    $("custom-row").hidden = p !== "custom";
    $("ai-key").placeholder = source === "file" ? "Comes from the keys folder" : source === "page" ? "Saved, enter a new one to replace it" : p === "custom" ? "Only if the address needs one" : "Paste your key";
    $("ai-key").disabled = $("save-ai-key").disabled = source === "file";
    $("save-ai-key").className = source ? "" : "primary";
    $("model-rows").hidden = p !== s.provider || !usable(p);
    $("model-read").textContent = chosenModel("read") || "None yet";
    $("model-ask").textContent = chosenModel("ask") || "None yet";
    $("no-provider").hidden = !s.provider;
  }
  $("ask-today").textContent = "Today " + (state.today.usd ? money(state.today.usd) + " and " : "") + number.format(state.today.tokens) + " tokens were used for questions."
    + (s.provider && s.provider !== "openrouter" && s.provider !== "custom" ? " Prices are from " + state.prices + "." : "");
  if (changed("jobs", state.jobs)) $("job-list").replaceChildren(...(state.jobs.length ? state.jobs.map(j => {
    const active = j.state === "waiting" || j.state === "running";
    return el("div", { className: "line" }, el("p", {}, j.title, el("br"), el("span", { className: "muted", textContent: jobLine(j) + (j.message ? ". " + j.message : "") })),
      active ? button("Stop", () => call("POST", "stop", { id: j.id })) : "");
  }) : [el("p", { className: "muted", textContent: "No book has been read yet. Choose one under Books to start." })]));
}

// A line that can be chosen, with a mark in front if it is the current one
function choice(name, value, current, onclick, radio) {
  const line = el("button", { type: "button", className: "choice", onclick },
    el("span", { className: "mark" }), el("span", { className: "name", textContent: name }), el("span", { className: "muted", textContent: value }));
  if (radio) line.setAttribute("role", "radio");
  line.setAttribute(radio ? "aria-checked" : "aria-pressed", String(current));
  return line;
}

function chooseProvider(p) {
  looking = p;
  $("ai-key").value = "";
  notice("");
  if (usable(p) && p !== state.settings.provider) return act(null, () => call("POST", "settings", { provider: p }), state.providers[p] + " is used from now on.");
  drawAi();
  if (!usable(p)) $(p === "custom" ? "custom-url" : "ai-key").focus();
}

function fillForms() {
  const s = state.settings;
  $("custom-url").value = s.customUrl;
  $("effort").value = s.effort;
  $("language").value = s.language;
  $("context").value = s.contextTokens;
  $("ask-enabled").checked = s.askEnabled;
  $("ask-usd").value = s.askDailyUsd;
  $("ask-tokens").value = s.askDailyTokens;
  drawAi();
}

$("save-custom").onclick = e => {
  const customUrl = $("custom-url").value.trim();
  act(e.target, () => call("POST", "settings", { customUrl, ...(customUrl ? { provider: "custom" } : {}) }), "The address is saved.");
};
$("no-provider").onclick = e => { looking = ""; act(e.target, () => call("POST", "settings", { provider: "" }), "No provider is used from now on. The saved keys stay."); };
$("save-ai").onclick = e => act(e.target, () => call("POST", "settings", { effort: $("effort").value, language: $("language").value.trim().toLowerCase(), contextTokens: Number($("context").value) }), "Saved.");
$("save-ai-key").onclick = e => {
  const p = looking || state.settings.provider;
  act(e.target, async () => {
    if (!$("ai-key").value.trim()) throw new Error("Paste the key first.");
    await call("POST", "key", { name: KEY[p], value: $("ai-key").value });
    $("ai-key").value = "";
    if (p !== "custom" || state.settings.customUrl) await call("POST", "settings", { provider: p });
  }, "The key is saved, and " + state.providers[p] + " is used from now on.");
};

// -- choosing a model

let picking = null;

// key is the book the prices should be for, without one they are for a usual novel
async function pick(purpose, key) {
  const provider = state.settings.provider, mine = picking = { purpose, key: key || "", rows: [], current: chosenModel(purpose) };
  $("picker-title").textContent = purpose === "read" ? "Model for summaries" : "Model for questions";
  $("picker-note").textContent = "Loading the models of " + state.providers[provider];
  $("picker-search").value = $("picker-error").textContent = "";
  drawPicker();
  $("picker").showModal();
  try {
    const found = await call("GET", "models?provider=" + encodeURIComponent(provider) + (key ? "&key=" + encodeURIComponent(key) : ""));
    if (picking !== mine) return;
    mine.rows = found.models;
    mine.suggested = found.suggested;
    $("picker-note").textContent = purpose === "ask" ? "A question costs very little with most models."
      : (found.novel ? "The amounts are a rough guess for a usual novel." : "The amounts are a rough guess for this book.") + " Larger models make fewer mistakes.";
  } catch (error) {
    if (picking !== mine) return;
    $("picker-note").textContent = "";
    $("picker-error").textContent = error.message + " You can also type the name of a model.";
  }
  drawPicker();
}

function drawPicker() {
  const text = $("picker-search").value.trim(), first = m => m.id === picking.current ? 0 : m.id === picking.suggested ? 1 : 2;
  const rows = picking.rows.filter(m => m.id.toLowerCase().includes(text.toLowerCase())).sort((a, b) => first(a) - first(b));
  const cost = m => picking.purpose === "ask" ? "" : m.usd === null ? "price unknown" : m.usd < 0.01 ? "under 1 cent" : "about " + money(m.usd);
  $("picker-list").replaceChildren(
    ...rows.slice(0, 200).map(m => choice(m.id, [m.id === picking.suggested ? "suggested" : "", cost(m)].filter(Boolean).join(", "), m.id === picking.current, () => takeModel(m.id))),
    text && !rows.some(m => m.id === text) ? choice("Use the name " + text, "", false, () => takeModel(text)) : "");
}

async function takeModel(name) {
  const p = state.settings.provider, book = picking.key;
  try {
    await call("POST", "settings", { models: { [p]: { ...state.settings.models[p], [picking.purpose]: name } } });
    $("picker").close();
    await refresh();
    if (book && opened === book) askEstimate();
  } catch (error) {
    $("picker-error").textContent = error.message;
  }
}

$("pick-read").onclick = () => pick("read");
$("pick-ask").onclick = () => pick("ask");
$("picker-search").oninput = drawPicker;
$("picker-close").onclick = () => $("picker").close();
$("picker").onclose = () => { picking = null; };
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
