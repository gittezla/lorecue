# Lorecue

<img src="docs/media/lorecue.gif" width="100%" alt="A tour of the app in 30 seconds. Listening, reading along, looking up a name, the story so far and a question about the book">

Lorecue is a free Android app for the books on your own [Audiobookshelf](https://www.audiobookshelf.org) server. You listen
to the audiobook, read the e-book, or do both while the text follows the voice.

And when a name comes up and you cannot remember who that was, you press and hold it. The app tells you who it is and what
has happened so far, and it stops exactly where you are in the book.

<p>
  <img src="docs/media/read-along.png" width="32%" alt="Reading along, the sentence being spoken is marked in the text">
  <img src="docs/media/look-up.png" width="32%" alt="A name was pressed in the text and can be looked up">
  <img src="docs/media/character.png" width="32%" alt="The page of a character with a short portrait, relations and what happened so far">
</p>

## What it does

### Listen and read

Play your audiobooks with chapters, downloads, sleep timer and Android Auto. Open the e-book of the same title, and the
sentence you hear is marked in the text. You can switch between listening and reading at any time.

<p>
  <img src="docs/media/listen.png" width="32%" alt="The player with cover, chapter and controls">
  <img src="docs/media/step-book.png" width="32%" alt="The page of a book with the buttons to listen, to read, and to do both">
  <img src="docs/media/library-dark.png" width="32%" alt="The library in the dark theme">
</p>

Your position is saved on the phone first and sent to Audiobookshelf when the server can be reached. What you heard without
a connection is not replaced by an older position from the server. If you also listened on another device in the meantime,
the app shows both positions and asks where you want to go on.

### Look up who that was

This is the reason I built it. In a long series I sooner or later lose track of who is talking to whom. Lorecue keeps a
summary of every chapter, the characters, places and terms, and how people are related. You find all of it on the page of the
book, in the player, and right in the text when you hold a name.

<p>
  <img src="docs/media/story.png" width="32%" alt="The story so far with the summary of the last finished chapter">
  <img src="docs/media/characters.png" width="32%" alt="The list of characters up to the last finished chapter">
  <img src="docs/media/ask.png" width="32%" alt="A question about the book and its answer">
</p>

You can also ask a question about the book, for example how two people know each other.

### No spoilers, unless you want them

You only see what you have already read or heard. A chapter counts once you have finished it, and everything after that stays
hidden. The answers to your questions end where you are as well.

If you know the book already or simply want to look ahead, press Show all. The app warns you first. It applies to that one
book, and you can hide the rest again at any time.

<p>
  <img src="docs/media/show-all.png" width="32%" alt="The app asks before it shows the whole book">
  <img src="docs/media/chapter-dark.png" width="32%" alt="The summary of a chapter in the dark theme">
  <img src="docs/media/character-dark.png" width="32%" alt="A character in the dark theme">
</p>

## What you need

You need your own Audiobookshelf server and your own books without DRM. Lorecue has no store, no account and no books of its
own. Start with the first line and add the rest whenever you like.

| You want to | You need |
| --- | --- |
| Listen | The app and Audiobookshelf |
| Read | Also the Lorecue server and an EPUB |
| Listen and read along | Also the audiobook and the EPUB in the same edition |
| See summaries and characters | The Lorecue server, an EPUB, and an AI that reads the book once. That is an API key, or a coding agent such as Claude Code or Codex with the plan you already have |
| Ask questions | The Lorecue server, an EPUB and an API key |

## Let an AI agent do it

Open Claude Code, Codex, GitHub Copilot or a similar tool on the machine that runs Audiobookshelf and paste this.

```
Read https://raw.githubusercontent.com/gittezla/lorecue/main/docs/setup-with-an-agent.md and set up Lorecue for me.
```

It checks what is there, asks you for two things, starts the Lorecue server and tests it. Keys and passwords you enter yourself. The app you install on your phone, as in steps 1 and 2. If you prefer to do it by hand, follow the steps below.

## Step by step

Steps 1 and 2 are enough for listening.

### 1. Install the app

Open the [releases page](../../releases/latest) on your phone, download the APK and tap it. Android asks once whether your
browser may install apps. The app needs Android 9 or newer and is not in the Play Store.

### 2. Sign in

Enter the address of your Audiobookshelf server and sign in with your usual account. Then the app asks for a Lorecue server.
If you do not have one yet, press Go to my library and start listening.

<p>
  <img src="docs/media/step-sign-in.png" width="32%" alt="The first page of the app asks for the address of Audiobookshelf, a user name and a password">
  <img src="docs/media/step-lorecue-server.png" width="32%" alt="The second page asks for the Lorecue server and can be skipped">
</p>

### 3. Start the Lorecue server

This is a small program that runs in Docker, best on the machine that already runs Audiobookshelf. A small NAS is enough.

Follow [server/README.md](server/README.md). You fill in the address of Audiobookshelf and
the folder with your books, and start the server with one command.

### 4. Connect it with Audiobookshelf

In Audiobookshelf, open Settings, API Keys and create a key. Then open `http://<address of the machine>:8674/setup` in a
browser, sign in as an Audiobookshelf admin and enter the key under Connection.

### 5. Choose a book

The EPUB has to be in the same folder as the audiobook. If you have just put it there, open the book in Audiobookshelf and
choose Edit and Re-Scan. On the setup page, open Books, then Details next to the book, and press Transcribe. The server now
listens to the audiobook and finds out when each sentence is spoken. That takes a few hours on a small machine and only
happens once. You can already read the text in the meantime.

![The list of books on the setup page shows which ones are ready to read along and which have summaries](docs/media/step-setup-books.png)

### 6. Tell the app about the server

If you skipped it before, open Settings in the app, press Set up a Lorecue server and enter the same address without `/setup`, for
example `192.0.2.10:8674`. Now the page of your book has buttons for reading too.

### 7. Get summaries and characters

An AI has to read the book once. There are two ways, and you can mix them.

#### With an API key

Open AI provider in the settings of the app, choose OpenAI, Anthropic (Claude) or OpenRouter and paste your key. You need an
admin account of Audiobookshelf for that. Then open the book, press Create summaries and characters, look at the price and
press Create now. You can close the app after that, because your server does the work. Every finished chapter is saved and
appears in the app.

<p>
  <img src="docs/media/step-provider.png" width="32%" alt="The settings page where the AI provider and the models are chosen">
  <img src="docs/media/step-summaries.png" width="32%" alt="The page that shows what the summaries cost and where the server stops by itself">
</p>

#### With Claude Code, Codex or another coding agent

It reads the book with the plan you already pay for, so there are no API costs. Install
[the skill](#the-skill-for-reading-books) once. Then open the book in the app, press Create summaries and characters and send
the ready instructions to your computer. Questions in the app still need an API key.

### 8. Read

Open the book and press Listen and read. Hold a name to look it up. A tap in the middle of the page shows the controls, where
you also find the story so far.

## Good to know about the AI

The text of the book goes to the AI provider chapter by chapter, so only do this with books you may use that way.

The AI makes mistakes. In the private app Lorecue comes from, a second pass over the finished chapters found about 0.7 mistakes
per chapter, most of them small.

A thick novel cost about 3 dollars with a middle sized Claude model and about 6 dollars with the large one. The app shows an
estimate for each model before you start, and the server stops by itself at about twice that amount. It has to estimate the
tokens, so set a spending limit in your account at the provider as well.

Any service that speaks the format of OpenAI should work too, so a model on your own hardware is possible. You enter its
address on the setup page.

![The page for the AI provider on the setup page](docs/media/step-setup-ai.png)

## Away from home

The server speaks plain HTTP and is made for a home network you trust. Do not open its port to the internet. What to do if
you want to use it away from home is in [server/README.md](server/README.md#access-from-outside).

Everybody signs in with their own Audiobookshelf account and only sees the books Audiobookshelf shows them.

## The skill for reading books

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

The speech recognition runs on your own hardware without any cloud service. It is never perfect, but it does not have to be. The server already has the correct text from the EPUB and
only needs to find out when each sentence is spoken. Your library is mounted read-only, and Lorecue changes nothing in it.

An AI that reads the book gets one chapter after the other and never a later one. Each entry carries the sentence at which
its chapter ends. The app compares that with your position and hides everything behind it, unless you chose to see the whole book. The server also refuses an entry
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

This is version 0.7.3 and it is new. Lorecue comes from an app I made for myself and use with my own library. For this
version the design, the server and the setup were made anew, so expect rough edges.

App and server have automated tests. One real book has been read through OpenRouter so far. The direct calls to OpenAI and
Anthropic have only been tested against stand-ins. The skill for reading books was made with Claude Code, and Codex has read a
few chapters with it. GitHub Copilot has not been tried yet. If something does not work, please open an issue and say which
phone, which server, which agent and which Audiobookshelf version you use.

Most of the code was written with Claude Code.

## Privacy and security

Lorecue sends nothing to me. There is no tracking and no crash reporting. The app talks to the two servers you enter. The
Lorecue server downloads the speech model once and otherwise only talks to Audiobookshelf and, if you set one up, to your
AI provider.

## License

[MIT](LICENSE). The bundled fonts are under the SIL Open Font License. Lorecue is not part of Audiobookshelf and has no
connection to Anthropic, OpenAI or GitHub. The pictures show public domain books with covers made for this page.
