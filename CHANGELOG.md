# Changelog

## 0.7.5

More of the same care as in 0.7.4, found while going through the app a second time.

- If the app is closed in the middle of taking over a new version of a text, your place, the spoiler limit and the answers to your questions still end up at the right sentences. The same goes for answers from a backup, and without a connection
- The app only says that a place or a bookmark is set once it is stored on the phone. A notice such as "Undo" stays until your answer is stored
- Bookmarks and answers you deleted do not come back after the connection broke during a backup, or after restoring one
- Nothing the app remembers about one account is carried over to the next. That includes notifications
- A short problem with the secure storage of the phone no longer costs you the sign-in, and the app says so if it lasts
- After a book was removed during playback, swiping the app away ends the player

## 0.7.4

This version is about keeping your data safe when something goes wrong.

- When the phone is full, the app says so. Your position stays in the player, and an answer to a question stays on the screen until it can be stored
- Signing out sends your positions and your backup first. If something could not be sent, the app says what would be lost before it deletes anything
- When another account signs in, the app asks before the data of the previous one is deleted. If you cancel, everything stays
- Two phones with the same account no longer replace each other's backup
- "Back up now" looks at the server and only says that everything is up to date if it really is
- If an address leads to another server, the app shows it to you before your password goes there
- Downloads continue more reliably, and the app says why one does not go on. "On this phone" lists only complete audiobooks
- After changing the Lorecue server, the app looks for a backup there before it sends its own
- One unreadable position no longer stops the sync of all other books
- The play button of a headset works more reliably when a book takes long to load

## 0.7.2

- The settings lead to the project page on GitHub, and the page that asks for a Lorecue server leads to the guide

## 0.7.1

- The estimate for summaries was much too low for some models, and the server then stopped before the book was finished. It now counts corrections, and it knows the models at OpenRouter that cost several times as much for long requests
- A conversation with such a model ends before the higher price begins
- Small mistakes in an answer are put right by the server and no longer paid for with another request
- When the limit is reached during a correction, the chapter is kept

## 0.7.0

- You can choose to see the whole book in the summaries, characters and places, not only what you have read or heard. The app warns first, it applies to that book only, and you can hide it again
- The app and the setup page say that the server makes the summaries by itself. You can close the app or restart the phone while it works, and every finished chapter is saved

## 0.6.0

- An admin can choose the AI provider and the models in the settings of the app and enter a key there. Switching takes one tap, and saved keys stay
- The list of models can be searched and shows roughly what a book costs with each
- The page for new summaries explains what you get and shows a price instead of asking for a budget. The server stops by itself at an amount you can see
- The same page has instructions for Claude Code, Codex and other coding agents, ready to copy or send. They read the book with your own plan, without API costs
- The AI page of the server is rebuilt in the same way
- The page of a book shows Pause and the running time while the book plays

## 0.5.0

- A book without summaries now says so, and an admin can have them made right there in the app. It shows what that would cost, asks for a budget and shows the progress
- The setup page offers the same on the overview and next to every book
- Press and hold a book under Continue to take it out of that list. Your position stays, and the book is back once you go on with it. This works for Android Auto too

## 0.4.0

- After signing in, you can go straight to your library. Search is visible above the books.
- An audiobook you have only read now appears under Continue. The book icon takes you back to the text.
- Open Story so far directly from the player or the reader. Small screens keep it in the reader menu.
- Lorecue asks before restarting a finished audiobook, changing its finished status or removing a downloaded text.

## 0.3.0

- While the server still prepares a book for reading along, the app says so. It shows how far that is and how long it takes, and offers to start when it is ready
- The transcriber no longer piles up threads during long books, and its health check no longer fails because of that

## 0.2.0

- Themes for the reader, ready-made ones and your own
- The texts of all books can be downloaded at once
- The controls hide while you read, and a tap in the middle of the page brings them back
- Clearer settings, characters, places and statistics in the app
- The setup page has an overview, first steps and covers
- HTTPS with Tailscale, your own proxy or the included Caddy file

## 0.1.0

First version.

- Android app for Audiobookshelf with listening, reading, and reading along
- Server with speech recognition on your own hardware, a setup page and a check command
- Summaries, characters, places and questions without spoilers, with an API key or with a coding agent
- A skill with which Claude Code, Codex or GitHub Copilot reads books, and a guide with which such an agent sets up the server
