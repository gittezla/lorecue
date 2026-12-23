# Lorecue

Lorecue is an Android app for people who already run [Audiobookshelf](https://www.audiobookshelf.org). You can listen to
your audiobooks with it, read your e-books, or do both at once while the text follows the narration. And if you have
forgotten who somebody is, it can tell you, and it only shows what you have read or heard so far.

<p>
  <img src="docs/media/reading-along-light.png" width="24%" alt="Reading along, the sentence being spoken is marked in the text">
  <img src="docs/media/character-light.png" width="24%" alt="A character page with a short portrait, relations and what happened so far">
  <img src="docs/media/chapter-summary-dark.png" width="24%" alt="The summary of a chapter in the dark theme">
  <img src="docs/media/player-dark.png" width="24%" alt="The player in the dark theme">
</p>

You need your own Audiobookshelf server and your own books. Lorecue has no store, no account and no books of its own. The
app is free, comes as an APK from the [releases page](../../releases/latest), and is not in the Play Store.

## What you can do with it

| You want to | You need |
| --- | --- |
| Listen | The app and Audiobookshelf |
| Read | The app, Audiobookshelf, the Lorecue server and an EPUB. No audiobook needed |
| Listen and read along | The app, Audiobookshelf, the Lorecue server, and the audiobook and the EPUB of the same edition |
| See summaries and characters | The app, Audiobookshelf, the Lorecue server, an EPUB, and an AI that reads the book. That is either an API key or a coding agent such as Claude Code, Codex or GitHub Copilot |
| Ask questions about the book | The app, Audiobookshelf, the Lorecue server, an EPUB and an API key |

You can start with the first row and add the rest later. Without the Lorecue server the app is a normal audiobook player
with chapters, downloads, sleep timer, Android Auto and progress that syncs with Audiobookshelf.

In the reader you choose font, size, spacing, margins and page colour, and save a combination you like as a theme. The
settings of the app can download the texts of all books at once, so that you can read without a connection.

Your position is saved on the phone first and sent to Audiobookshelf when the server can be reached. What you heard
without a connection is not replaced by an older position from the server. If you also listened on another device in the
meantime, the app shows both positions and asks where you want to go on.

## Summaries and characters

This is the reason I built it. In a long series I sooner or later lose track of who is talking to whom.

For each chapter Lorecue keeps a summary, the characters, places and terms, and how people are related. The app
loads all of it and shows an entry only when you have finished its chapter. You can also ask a question. The AI then gets a
selection from the book up to your position, which is the notes on the finished chapters, what you read last, and passages
that fit the question. It gets nothing from the text after that.

<p>
  <img src="docs/media/book-light.png" width="24%" alt="The page of a book with the buttons to listen, to read, and to do both">
  <img src="docs/media/characters-light.png" width="24%" alt="The list of characters up to the chapter that was finished last">
  <img src="docs/media/ask-dark.png" width="24%" alt="A question about the book and its answer">
  <img src="docs/media/library-dark.png" width="24%" alt="The library in the dark theme">
</p>

Somebody has to read the book first, and that is an AI. There are two ways, and you can mix them.

### With an API key

Choose OpenAI, Anthropic (Claude) or OpenRouter and enter your key, in the settings of the app under AI provider as an admin, or on the setup
page of your Lorecue server. You can switch the provider and the model at any time, and the list of models shows roughly
what a book costs with each. Then open a book and press Create summaries and characters. You see an estimate and the amount
at which the server stops by itself. It has to estimate the tokens, so set a spending limit in your account at the provider
as well. Any service that speaks the format of
OpenAI should work too, so a model on your own hardware is possible.

### With a coding agent

If you already pay for a plan that includes a coding agent, for example Claude Code, Codex or GitHub Copilot, it can read
the book for you. Install [the skill](#the-skill-for-reading-books) from this repository and tell the agent which book you
want. The app and the setup page have the instructions ready to copy. What it costs depends on how you are signed in there. With a plan it counts towards the limits of the plan, with an API key
you pay for the tokens. The app and the server never see that account. Questions in the app still need an API key on the
Lorecue server.

### Before you start

The text of the book goes to the AI provider chapter by chapter, so only do this with books you may use that way. And the
AI makes mistakes. In the private app Lorecue comes from, a second pass over the finished chapters found about 0.7 mistakes
per chapter, most of them small. A thick novel cost about 3 dollars with a middle sized Claude model and about 6 dollars
with the large one.

## Setting it up

### The app

Download the APK from the [releases page](../../releases/latest) and open it on your phone. Android asks once whether your
browser may install apps. Lorecue needs Android 9 or newer. Enter the address of your Audiobookshelf server and sign in
with your usual account. That is all if you only want to listen.

If you do not have a Lorecue server, choose "Go to my library" after signing in. You can add the server in Settings later.
Tap a cover to choose how to start. Under "Continue", the book icon opens the text and the play button starts the audio.
When you have only read the text, you can pick up where you left off without starting the audiobook.

Open "Story so far" in the player for summaries of completed chapters. In the reader, tap the middle of the page to
show the controls. Open the story icon or use the menu on smaller screens. These options appear when the book has summaries.

### The server

The Lorecue server runs in Docker, best on the machine that already runs Audiobookshelf. It writes down what is said in
your audiobooks and finds the same sentences in the EPUB. This happens on your own hardware without any cloud service. A
small NAS is enough, but a book takes a few hours there.

There are two ways to install it.

You can let a coding agent do it. Claude Code, Codex, GitHub Copilot or a similar tool will do, in the terminal or as a
desktop app, as long as it can run commands on that machine. Open it there and paste this.

```
Read https://raw.githubusercontent.com/gittezla/lorecue/main/docs/setup-with-an-agent.md and set up Lorecue for me.
```

It checks what is there, asks you for two things, starts the containers and tests the result. Keys and passwords you enter
yourself on the setup page.

Or you do it yourself. [server/README.md](server/README.md) goes through it step by step. In short, you fill in the
address of Audiobookshelf and the folder with your books, run `docker compose up -d --build`, and open the setup page on
port 8674.

![The setup page lists your books and shows which ones can be read along and which have summaries](docs/media/setup-page-light.png)

The server speaks plain HTTP and is made for a home network you trust. Do not open its port to the internet. What to do if you
want to use it away from home is in [server/README.md](server/README.md#access-from-outside).

Then add the address of the Lorecue server in the settings of the app. It uses your Audiobookshelf account, and everybody
only sees the books Audiobookshelf shows them.

### The skill for reading books

It is an ordinary agent skill, a folder with instructions and a small Python script. You only need it if a coding agent
should make the summaries.

In Claude Code you install it as a plugin.

```
/plugin marketplace add gittezla/lorecue
/plugin install lorecue@lorecue
```

Codex and GitHub Copilot both look for skills in `~/.agents/skills`, so a copy there is enough. Look first whether there is
already another `read-book` in it, because the copy would overwrite it. This is for an agent that runs on your own computer,
and it may have to be restarted before it finds the skill.

```bash
git clone https://github.com/gittezla/lorecue.git
mkdir -p ~/.agents/skills
cp -r lorecue/plugin/skills/read-book ~/.agents/skills/
```

To see whether it works, ask the agent which books are on your Lorecue server.

With any other agent, clone the repository and tell it to follow `plugin/skills/read-book/SKILL.md`.

Then ask for a book, for example "read Dr. Jekyll and Mr. Hyde for Lorecue". The first time it shows you a command that
connects it to your server. Some agents run in a sandbox and ask before they reach your server or write to `~/.cache`. The
skill needs both. A novel uses a noticeable part of the limits of a plan. You can stop at any time and go on later,
finished chapters stay.

## How it works

```
 your phone                       your server at home

 Lorecue app  <──────────────>  Audiobookshelf      library, audio, progress
      │                               ▲
      │                               │ reads
      └──────────────────────>  Lorecue server      text, times, summaries
                                      ▲
                     ┌────────────────┴────────────────┐
              API key of an AI provider      a coding agent with your plan
                       (only for summaries and questions)
```

Speech recognition is never perfect, but it does not have to be. The server already has the correct text from the EPUB and
only needs to find out when each sentence is spoken. Your library is mounted read-only, and Lorecue changes nothing in it.

An AI that reads the book gets one chapter after the other and never a later one. Each entry carries the sentence at which
its chapter ends. The app compares that with your position and hides everything behind it. The server also refuses an entry
with a name that only comes up later in the book.

The calls between app and server are described in [docs/api.md](docs/api.md).

## What it cannot do

- Books with DRM do not work, neither audio nor EPUB.
- The EPUB has to be the same edition and language as the audiobook.
- There is no iPhone app.
- Podcasts, playlists and the administration of Audiobookshelf are not in the app. Use the official one for that.
- It cannot promise that you never see a spoiler. An AI may already know a famous book. It is told to use only the chapters
  so far, and the server checks names, but nothing checks what a sentence hints at.

## State of the project

This is version 0.6.0 and it is new. Lorecue comes from an app I made for myself and use with my own library. For this
version the design, the server and the setup were made anew, so expect rough edges.

App and server have automated tests. The calls to OpenAI, Anthropic and OpenRouter have only been tested against stand-ins
so far. The skill for reading books was made with Claude Code, and Codex has read a few chapters with it. GitHub Copilot has
not been tried yet. If
something does not work, please open an issue and say which phone, which server, which agent and which Audiobookshelf
version you use.

Most of the code was written with Claude Code.

## Privacy

Lorecue sends nothing to me. There is no tracking and no crash reporting. The app talks to the two servers you enter. The
Lorecue server downloads the speech model once and otherwise only talks to Audiobookshelf and, if you set one up, to your
AI provider.

## License

[MIT](LICENSE). The bundled fonts are under the SIL Open Font License. Lorecue is not part of Audiobookshelf and has no
connection to Anthropic, OpenAI or GitHub. The pictures show public domain books with covers made for this page.
