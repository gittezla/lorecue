# Lorecue

Lorecue is an Android app for people who already run [Audiobookshelf](https://www.audiobookshelf.org). You can listen to
your audiobooks with it, read your e-books, or do both at once while the text follows the narration. And if you have
forgotten who somebody is, it tells you, without giving away anything that comes later in the book.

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
| Read | The same plus the Lorecue server and an EPUB |
| Listen and read along | The same plus the audiobook and the EPUB of the same edition |
| See summaries and characters, ask about the book | The same plus an AI, either with an API key or with Claude Code |

You can start with the first row and add the rest later. Without the Lorecue server the app is a normal audiobook player
with chapters, downloads, sleep timer, Android Auto and progress that syncs with Audiobookshelf.

## Summaries and characters

This is the reason I built it. In a long series I sooner or later lose track of who is talking to whom.

For each chapter Lorecue keeps a summary, the characters, places and terms, and how people are related. The app shows an
entry only when you have finished its chapter. You can also ask a question, and the AI gets the book up to your position
and nothing after it.

<p>
  <img src="docs/media/book-light.png" width="24%" alt="The page of a book with the buttons to listen, to read, and to do both">
  <img src="docs/media/characters-light.png" width="24%" alt="The list of characters up to the chapter that was finished last">
  <img src="docs/media/ask-dark.png" width="24%" alt="A question about the book and its answer">
  <img src="docs/media/library-dark.png" width="24%" alt="The library in the dark theme">
</p>

Somebody has to read the book first, and that is an AI. There are two ways, and you can mix them.

### With an API key

Enter a key of OpenAI, Anthropic (Claude) or OpenRouter on the setup page of your Lorecue server, choose a book and set a
budget. The server shows an estimate first and stops before the budget is exceeded. Any service that speaks the format of
OpenAI should work too, so a model on your own hardware is possible.

### With Claude Code

If you have a Claude plan, install the plugin from this repository in Claude Code and tell it which book to read. It then
uses your plan and no API key. The app and the server never see your Claude account. Questions in the app still need an
API key.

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

### The server

The Lorecue server runs in Docker, best on the machine that already runs Audiobookshelf. It writes down what is said in
your audiobooks and finds the same sentences in the EPUB. This happens on your own hardware without any cloud service. A
small NAS is enough, but a book takes a few hours there.

There are two ways to install it.

You can let Claude Code do it. Open Claude Code on that machine and paste this.

```
Read https://raw.githubusercontent.com/gittezla/lorecue/main/docs/setup-with-claude-code.md and set up Lorecue for me.
```

It checks what is there, asks you for two things, starts the containers and tests the result. Keys and passwords you enter
yourself on the setup page.

Or you do it yourself. [server/README.md](server/README.md) goes through it step by step. In short, you fill in the
address of Audiobookshelf and the folder with your books, run `docker compose up -d --build`, and open the setup page on
port 8674.

![The setup page lists your books and shows which ones can be read along and which have summaries](docs/media/setup-page-light.png)

Then add the address of the Lorecue server in the settings of the app. It uses your Audiobookshelf account, and everybody
only sees the books Audiobookshelf shows them.

### The Claude Code plugin

Type this in Claude Code.

```
/plugin marketplace add gittezla/lorecue
/plugin install lorecue@lorecue
```

Then ask for a book, for example "read Dr. Jekyll and Mr. Hyde for Lorecue". The first time it shows you a command that
connects it to your server. A novel uses a noticeable part of the limits of a Claude plan. You can stop at any time and go
on later, finished chapters stay.

## How it works

```
 your phone                       your server at home

 Lorecue app  <──────────────>  Audiobookshelf      library, audio, progress
      │                               ▲
      │                               │ reads
      └──────────────────────>  Lorecue server      text, times, summaries
                                      ▲
                     ┌────────────────┴────────────────┐
              API key of an AI provider       Claude Code with your plan
                       (only for summaries and questions)
```

Speech recognition is never perfect, but it does not have to be. The server already has the correct text from the EPUB and
only needs to find out when each sentence is spoken. Your library is mounted read-only, and Lorecue changes nothing in it.

An AI that reads the book gets one chapter after the other and never a later one. Each entry carries the sentence at which
its chapter ends. The app compares that with your position and hides everything behind it.

The calls between app and server are described in [docs/api.md](docs/api.md).

## What it cannot do

- Books with DRM do not work, neither audio nor EPUB.
- The EPUB has to be the same edition and language as the audiobook.
- There is no iPhone app.
- Podcasts, playlists and the administration of Audiobookshelf are not in the app. Use the official one for that.
- An AI may already know a famous book. It is told to use only the chapters so far, but a stray hint is possible.

## State of the project

This is version 0.1.0 and it is new. Lorecue comes from an app I made for myself and use with my own library. For this
version the design, the server and the setup were made anew, so expect rough edges.

App and server have automated tests. The calls to OpenAI, Anthropic and OpenRouter have only been tested against stand-ins
so far. If something does not work, please open an issue and say which phone, which server and which Audiobookshelf version
you use.

Most of the code was written with Claude Code.

## Privacy

Lorecue sends nothing to me. There is no tracking and no crash reporting. The app talks to the two servers you enter. The
Lorecue server downloads the speech model once and otherwise only talks to Audiobookshelf and, if you set one up, to your
AI provider.

## License

[MIT](LICENSE). The bundled fonts are under the SIL Open Font License. Lorecue is not part of Audiobookshelf and has no
connection to Anthropic or OpenAI. The pictures show public domain books with covers made for this page.
