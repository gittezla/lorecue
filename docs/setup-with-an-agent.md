# Setting up Lorecue with a coding agent

This page is written for coding agents such as Claude Code, Codex or GitHub Copilot. Any agent that can run commands will
do. If you are a person, open yours on the machine that runs Docker and paste this sentence.

```
Read https://raw.githubusercontent.com/gittezla/lorecue/main/docs/setup-with-an-agent.md and set up Lorecue for me.
```

You will be asked a few questions, and you enter keys and passwords yourself. If you would rather do it by hand, follow
[server/README.md](../server/README.md) instead.

## For the agent

Lorecue is an Android app for people who already run Audiobookshelf. Its server is a small Docker project that adds
reading along and book knowledge. Your job is to get that server running, connected and checked, and to tell the user
what to do on the phone.

### Ground rules

- Keys, tokens and passwords never go through the chat. The user types them into the setup page or saves them in a file
  themselves. Do not open `data/keys.json` or anything in the folder `keys`, and do not print them.
- Only touch the Lorecue folder. Do not change Audiobookshelf, its files, the firewall or the router. The library is
  mounted read-only, keep it that way.
- Say what you are about to do before you start containers or install anything. If Docker is missing, tell the user how
  to install it for their system and wait.
- Do not open Lorecue to the internet. For use away from home suggest the VPN the user already has.
- If something fails twice, stop and show the message instead of trying variations.

### 1. Find out what is there

```bash
docker compose version
uname -m
free -m
docker ps --format '{{.Names}} {{.Image}} {{.Ports}}'
id
```

Docker Compose has to be 2.24 or newer and the machine amd64 or arm64. About 3 GB of memory should be free. If the user
is on a NAS with its own Docker interface, ask whether they want to use the shell or the interface.

Ask the user for two things.

- The address under which other devices reach Audiobookshelf, for example `http://audiobookshelf.lan:13378`. Not
  `localhost`.
- The folder on this machine that holds the audiobooks and e-books. If Audiobookshelf runs here in Docker, it is the left
  side of the volume with the books in its compose file.

### 2. Get the files and fill in the settings

```bash
git clone https://github.com/gittezla/lorecue.git
cd lorecue/server
```

Copy `env.example` to the settings file. Setup in [server/README.md](../server/README.md#setup) shows the command. You are
in the folder `server` already, so leave out the `cd` there. Fill in `AUDIOBOOKSHELF_URL`, `LIBRARY_DIR`, `PUID` and `PGID`. The user behind the two numbers has to be able to
read the library and to write into `data`. This file contains no keys, and none belong in it. If port 8674 is taken, set
`PORT` and use that number wherever this page says `<port>`. Otherwise `<port>` is 8674. All other settings are explained in
the same document. Leave them alone unless there is a reason.

Check that the two numbers in this output are `PUID` and `PGID`. If they are not, the containers cannot write.

```bash
ls -ldn data data/speech
```

### 3. Start it

```bash
docker compose up -d --build
docker compose ps
docker compose exec server lorecue check
```

Building takes a few minutes, and the speech model is downloaded once. The check prints one line for each part and ends
with exit code 0 if everything is fine. At this point it still reports that the Audiobookshelf key is missing.

### 4. Let the user connect Audiobookshelf

Tell the user first that the page uses plain HTTP, so it is meant for a home network they trust, and that the machine must
not be reachable from the internet on this port. If it is, stop here and point them to
[Access from outside](../server/README.md#access-from-outside).

Then ask them to do these three things and to tell you when they are done.

1. Create an API key in Audiobookshelf under Settings, API Keys, for a user who can see all libraries they want to use.
2. Open `http://<address of this machine>:<port>/setup` and sign in with an Audiobookshelf admin account.
3. Enter the key under Connection.

Then run the check again until it says that everything is fine. The table in
[server/README.md](../server/README.md#when-something-does-not-work) lists the usual reasons if it does not.

### 5. Prepare the first book

```bash
docker compose exec server lorecue books
```

Let the user choose a book that has both audio and an EPUB, ideally a short one.

```bash
docker compose exec server lorecue transcribe <key>
```

This runs in the background and can take hours on a small machine. The setup page shows the time left. The text can be
read in the app right away, and the narration is connected when the transcript is done. There is no need to wait for it.

### 6. Book knowledge, if the user wants it

Summaries and characters are optional. Ask which way they prefer.

The first way is a coding agent with the plan the user already has. That can be you. It needs the skill `read-book` from
this repository.

In Claude Code the user types these commands.

```
/plugin marketplace add gittezla/lorecue
/plugin install lorecue@lorecue
```

For Codex and GitHub Copilot, copy the skill to the folder where both look for it. Do this from the folder that holds the
clone, and ask first if there is already a `read-book` in it. The agent may have to be restarted before it finds the skill.

```bash
mkdir -p ~/.agents/skills
cp -r lorecue/plugin/skills/read-book ~/.agents/skills/
```

Any other agent can follow `plugin/skills/read-book/SKILL.md` directly.

Run the script with `--help` once to see that it is in the right place.

The skill has to be connected to the server once. The user runs this in their own terminal, because it asks for the import
token from the setup page. The path depends on where the skill is, and the skill prints the right one when it is not
connected yet.

```bash
python3 ~/.agents/skills/read-book/scripts/lorecue.py setup
```

If you run in a sandbox, the script needs access to the address of the server and to `~/.cache/lorecue`. Ask the user to
allow that instead of working around it.

From then on "read Dr. Jekyll and Mr. Hyde for Lorecue" is enough. A novel uses a noticeable share of the plan's limits,
so do not start one without being asked.

The second way is an API key of Anthropic, OpenAI or OpenRouter. The user enters it on the setup page under AI or in
the settings of the app, and presses Create next to a book. The page shows an estimate and the amount at which the server
stops by itself. This costs money, so never start it yourself. The limit rests on an estimate, so tell the user to set a
spending limit at the provider as well.

Questions in the app always need this second way, even if an agent has read the book.

### 7. The phone

The user downloads the APK from the [releases page](https://github.com/gittezla/lorecue/releases/latest), installs it,
signs in with their Audiobookshelf account and enters `http://<address of this machine>:<port>` as the Lorecue server.

### Before you finish

Run the check one last time. Then tell the user the address of the setup page, which book is being prepared, where the
folders `data` and `keys` are and that they belong in their backup. Mention anything you skipped or could not test.

## Updating later

```bash
cd lorecue
git pull
cd server
docker compose up -d --build
docker compose exec server lorecue check
```
