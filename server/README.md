# Lorecue server

This is the server part of Lorecue. It runs next to your Audiobookshelf and gives the Android app three things.

- The text of your EPUBs, sentence by sentence.
- The second at which each sentence is spoken in the audiobook, so that the text can follow the narration. The server finds this out by transcribing the audiobook on your own hardware.
- Book knowledge, which means summaries, characters, places and relations for each chapter. It is optional and needs either an API key or a coding agent such as Claude Code, Codex or GitHub Copilot. The app gets all of it and only shows what you have already read or heard.

Your library is mounted read-only. Lorecue never changes a book and never writes anything into Audiobookshelf.

## What you need

You need a running Audiobookshelf server and a machine with Docker Compose 2.24 or newer, amd64 or arm64. About 3 GB of memory should be free while audiobooks are transcribed. The machine has to be able to read the folder with your books, usually because Audiobookshelf runs on the same one.

The books have to be free of DRM. An EPUB with DRM is recognised and left out with a message.

## Setup

Go to the folder `server` and create a file named `.env` from the example.

```bash
cd server
cp env.example .env
id
```

Open `.env` and fill in the first four lines. `AUDIOBOOKSHELF_URL` is the address under which other devices in your network reach Audiobookshelf. `localhost` does not work, because inside a container that is the container itself. `LIBRARY_DIR` is the folder on this machine in which your audiobooks and e-books are. `PUID` and `PGID` are the numbers that `id` shows for a user who may read this folder and write into `data`.

Before the first start, look at who owns the data folder. The two numbers in the output have to be `PUID` and `PGID`.

```bash
ls -ldn data data/speech
```

Now start it.

```bash
docker compose up -d --build
docker compose exec server lorecue check
```

The first start takes a few minutes. The transcriber downloads its speech model once, 148 MB for the default model, and says so in its log. The check will report that the Audiobookshelf key is still missing.

You are about to enter a password on a page that uses plain HTTP. Do that only in a network you trust, and read [Access from outside](#access-from-outside) first if the machine can be reached from anywhere else.

Create the key in Audiobookshelf under Settings, API Keys. It acts for a user, so choose one who can see all libraries you want to use. Then open `http://<address of this machine>:8674/setup`, with your own number if you have changed `PORT`, sign in with an Audiobookshelf admin account and enter the key under Connection. If you would rather not use the page, save the key as a file named `keys/audiobookshelf_api_key`.

Run the check again. When it says that everything is fine, choose a book on the setup page and press Transcribe, or do it on the command line.

```bash
docker compose exec server lorecue books
docker compose exec server lorecue transcribe <key from the list>
```

How long a book takes depends on the machine and the model. The setup page shows the remaining time once the first minutes are done. Until then the app already shows the book as plain text.

## Settings

These go into `.env`. Run `docker compose up -d` after a change.

| Name | Default | Meaning |
| --- | --- | --- |
| `AUDIOBOOKSHELF_URL` | none, required | Address of Audiobookshelf as seen from this machine. If it runs on the same one, `http://host.docker.internal:13378` works as well |
| `LIBRARY_DIR` | none, required | Folder with your audiobooks and e-books, mounted read-only |
| `LIBRARY_DIR_2` | same as `LIBRARY_DIR` | A second folder, for example if e-books are kept somewhere else |
| `PUID`, `PGID` | `1000` | User and group the containers run as |
| `DATA_DIR` | `./data` | Texts, transcripts, knowledge, settings, backups and the speech model. If you use another folder, create it and a folder `speech` inside it yourself, otherwise Docker does it as root |
| `KEYS_DIR` | `./keys` | Folder for key files, see below |
| `BIND_IP` | `0.0.0.0` | Address the service listens on. Use `127.0.0.1` behind a reverse proxy on the same machine |
| `PORT` | `8674` | Port of the service |
| `TZ` | `Etc/UTC` | Time zone for the log, the daily budget and the backups |
| `SCAN_MINUTES` | `15` | Time between two scans of the library |
| `WHISPER_MODEL` | `base` | Speech model. `tiny`, `base`, `small`, `medium` and `large-v3` are possible |
| `WHISPER_THREADS` | `2` | Threads for the transcription |
| `TRANSCRIBER_CPUS`, `TRANSCRIBER_MEMORY` | `2`, `2g` | Limits of the transcriber |
| `SERVER_CPUS`, `SERVER_MEMORY` | `1`, `1g` | Limits of the server |
| `PAUSE_AT_CELSIUS` | `85` | The transcription rests while the processor is hotter |
| `PAUSE_AT_LOAD` | `0` | It rests above this load average. `0` means one and a half times the number of processor cores |
| `KEEP_FREE_MB` | `700` | It rests while less memory than this is free |

`base` is enough for most books, because the transcript is only compared with the text you already have. Try `small` if many sentences have no time. It needs more memory and takes clearly longer. For `medium` and `large-v3` raise `TRANSCRIBER_MEMORY`, roughly to 3 GB and 5 GB. These two numbers are estimates and have not been measured. A new model is only used for books that are transcribed from then on.

Everything else is on the setup page. That includes the AI provider, the models, the budgets, the language of the summaries, and whether users may ask questions.

### Key files

Every key can be entered on the setup page. It is then stored in `data/keys.json`, readable only for the user the containers run as, and never shown again. The import token is the one exception, because you have to copy it somewhere.

The import token is for the skill of a coding agent. Whoever has it can read the texts of all books on this server and write or replace their summaries. It cannot start paid reading, ask questions, control the transcription, change settings or read keys and backups. If it got into the wrong hands, make a new one on the setup page, and the old one stops working at once. If it comes from a file, replace the file and restart the server.

You can also put a key into a file in the folder `keys`. A file always wins over the setup page. The files have no ending and contain nothing but the key.

| File | For |
| --- | --- |
| `audiobookshelf_api_key` | Scanning the library |
| `anthropic_api_key`, `openai_api_key`, `openrouter_api_key` | The AI providers |
| `custom_api_key` | Another service that speaks the format of OpenAI, if it needs a key |
| `import_token` | A token of your own choice for the skill of your coding agent |

## Audiobooks and e-books

If the EPUB is in the same Audiobookshelf item as the audiobook, there is nothing to do. When you add an EPUB to the folder of an existing audiobook, Audiobookshelf may not notice it by itself. Open the book there, choose Edit and then Re-Scan. If they are separate items, Lorecue connects them when title and author are the same and no other item fits as well. Everything less certain is left to you. The list is at the bottom of the books page, and a wrong pair can be separated in the details of the book. Users need access to both items to see a pair.

The EPUB has to be the same edition and language as the audiobook. An abridged audiobook works, the parts that are not read aloud simply have no time.

Lorecue has been written with languages in Latin script in mind. The language of an audiobook is detected from three places in the recording.

## Book knowledge

There are two ways to get it, and both write the same format.

**With an API key.** Choose Anthropic, OpenAI, OpenRouter or the address of a compatible service on the setup page or in the settings of the app. Then press Create next to a book, or Create summaries and characters on the page of the book in the app. Both show an estimate and the limit at which the server stops by itself, which is about twice the estimate. In the app only an admin of Audiobookshelf can do this. The estimate is rough, because nobody can know in advance how long a model thinks. A chapter is not started if the longest possible answer would no longer fit into the limit. What is left of the limit of a finished or stopped job is not carried over, and a new job goes on with the next open chapter.

This limit and the daily limit for questions rest on an estimate that is meant to be too high rather than too low. Before each request the server sets aside what it could cost at most, and corrects that when the provider reports the real use. If a request breaks off and nobody knows what it cost, the full amount counts. Still, only the provider knows the exact number of tokens and your exact price. Set a spending limit in your account there as well, because that is the only one that is certain.

Parts that do not look like a part of the story, such as a copyright page or a glossary, are left out. The details of the book list them with the reason, and you can tick those you want to have read.

**With a coding agent.** Claude Code, Codex, GitHub Copilot or a similar agent reads the book with your own plan and sends the result here. The skill for that is described in the [main README](../README.md#the-skill-for-reading-books). It needs the address of the server and the import token from the setup page. Lorecue itself has no sign-in for such plans.

A book is read strictly chapter by chapter, and a request never contains text from a later chapter. The server checks every entry. It refuses entries that are too long, that copy longer passages, or that use a name of which a part only comes up later in the book. It cannot check whether a summary is right, and it does not notice a hint that is written in other words or a name that is nowhere in the book. Models make mistakes, and a model may know a famous book already, so a spoiler is unlikely but possible.

If you replace an EPUB with another version, the entries stay up to the first chapter that has changed. Those behind it are hidden until they are written again, because they may take something for granted that now comes later.

Prices are in `lorecue/prices.json`, together with the date on which they were looked up. To correct them, copy the file to `data/prices.json` and change it there. For OpenRouter the current prices are asked for. If the price of a model is not known, you see tokens only and the budget is counted in tokens.

### What leaves your network

Without an AI provider, nothing. The only download is the speech model from Hugging Face.

With a provider, reading a book sends its text chapter by chapter to that provider. A question sends the question, the last questions and answers of that chat, and a selection from the text and the knowledge up to the position of the reader. That is the knowledge about the finished chapters, the text read last, and passages that fit the question. Names of users are never sent.

## Access from outside

The service speaks plain HTTP and listens on all addresses of the machine, which is meant for a home network you trust. Over HTTP anybody in that network could read along, including the sign-in. The app sends its Audiobookshelf token to the Lorecue server as well, so only enter the address of a server that you or somebody you trust runs.

Never open port 8674 to the internet. Use HTTPS, in one of these three ways. Audiobookshelf needs the same treatment, because the app sends the sign-in there as well.

**Tailscale.** This is the easiest way, and no port is opened. Turn on HTTPS certificates in the Tailscale admin console under DNS. Then run this on the machine with the server.

```bash
tailscale serve --bg --https=8443 http://127.0.0.1:8674
tailscale serve status
```

The second command shows the address for the app. It works on every device in your tailnet while Tailscale is connected. The name of the machine ends up in a public list of certificates, so choose one that says nothing about you.

**A reverse proxy you already have.** Pass a name of your choice on to port 8674 and send `X-Forwarded-Proto`. If the proxy runs on the same machine, set `BIND_IP` to `127.0.0.1`, so that nothing gets around it. Since passwords are entered on the setup page, leave `/setup` out of what the proxy passes on.

**A domain, but no proxy yet.** The file `docker-compose.https.yaml` adds Caddy, which gets a certificate and renews it by itself. The domain has to point to your machine, and ports 80 and 443 have to be reachable from the internet. Add these lines to `.env` and run `docker compose up -d` again.

```bash
COMPOSE_FILE=docker-compose.yaml:docker-compose.https.yaml
LORECUE_DOMAIN=lorecue.example.com
```

The app then uses `https://lorecue.example.com`. The setup page is left out there and stays on port 8674 in your own network. If 80 and 443 are taken on this machine, set `HTTP_PORT` and `HTTPS_PORT` and forward the public ports to them in your router.

Users sign in to the app with their Audiobookshelf account. Lorecue asks Audiobookshelf whether a sign-in is valid, remembers a yes for ten minutes, and shows each user only the books Audiobookshelf shows them. Whether somebody is still an admin is asked again before every change on the setup page and before everything that costs money.

## Updating

```bash
git pull
docker compose up -d --build
```

Texts are built again if the new version reads EPUBs differently. Transcripts and knowledge stay.

## Backing up

Three things belong into a backup. The folder `data`, the folder `keys` if you use key files, and your settings file next to `docker-compose.yaml`. If you have set `DATA_DIR` or `KEYS_DIR`, take those folders instead. Stop the containers, copy the folders and start them again.

```bash
docker compose stop
(umask 077 && tar --exclude=data/speech/models -czf lorecue-backup.tar.gz data keys)
docker compose start
```

The archive contains your keys and the chats of all users, so keep it in a safe place. `data/speech/models` can be left out, it is downloaded again. The transcripts are what takes longest to make again, and knowledge made with an API key has cost money.

To put a backup back, get the same version of Lorecue and its settings file, move the current folders `data` and `keys` out of the way, and unpack the archive in the folder `server`. The files have to belong to `PUID` and `PGID` again.

```bash
docker compose stop
tar -xzf lorecue-backup.tar.gz
ls -ldn data data/speech keys
docker compose up -d --force-recreate
docker compose exec server lorecue check
```

The folder `data/backups` holds the bookmarks, reading positions and chats which the app sends, one version for each day and 14 days for each user.

## When something does not work

Start with the check. It looks at each part and names the one that is missing. The exit code is 0 only if everything is fine.

```bash
docker compose exec server lorecue check
docker compose logs --tail 50
```

| What you see | What helps |
| --- | --- |
| The data folder cannot be written | Set `PUID` and `PGID` to the owner of the folder, or run `sudo chown -R 1000:1000 data` with your numbers |
| The book folder is empty | `LIBRARY_DIR` points to the wrong place, or the disk was not mounted when the containers started |
| Two different files fit equally well | The same file name with the same size is in both library folders, and Lorecue does not guess. Mount only the right folder or remove the copy |
| The files are not in the mounted folder | Audiobookshelf uses another folder than `LIBRARY_DIR`. The part of the path from the library folder downwards has to be the same on both sides. Links that lead out of the folder are not followed |
| Audiobookshelf cannot be reached | Use the address in your network and not `localhost`. If Audiobookshelf answers with a redirect, enter the final address |
| The text does not fit the audiobook | Another edition, another language, or a wrong pair. The text is served without times |
| Transcription rests all the time | The machine is hot, busy or short of memory. The setup page says which. Raise the limit if you know that it is fine |
| A book fails to transcribe | The log of the transcriber names the reason. Damaged files and files with DRM are tried again every six hours |
| A book is missing in the app | It needs an EPUB, and the user has to see it in Audiobookshelf. A new book appears after the next scan |
| The setup page does not let you in | It needs an admin of Audiobookshelf. After five wrong passwords you have to wait ten minutes. If you sign in with OpenID and have no password, use an API key of an admin |

## Security

Both containers run without root, without extra rights and with a read-only file system. There is no access to the Docker socket. The transcriber has no open port. It only sees the books and the folder `data/speech` with its queue, the transcripts and the speech model. Keys, settings, knowledge and backups are out of its reach.

The log contains titles of books and technical errors. It never contains keys, questions, answers or the names of users.

## Development

The server needs Python 3.13 and no packages. The tests need pytest, and for the transcriber also numpy and PyAV. They use stand-ins for Audiobookshelf and the AI providers, so they cost nothing and need no network.

```bash
python3 -m venv venv
venv/bin/pip install pytest numpy==2.5.5 av==19.0.2
venv/bin/python -m pytest tests
```

The calls are described in [docs/api.md](../docs/api.md). Two more exist for the command line, `GET /v1/status` and `PUT /v1/books/{key}/transcript`.
