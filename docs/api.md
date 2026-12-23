# Lorecue server API, version 1

The app talks to two servers, Audiobookshelf for the library, the audio and the progress, and the Lorecue server for the
text and the book knowledge. Everything below is the Lorecue server. JSON, UTF-8, gzip when the client accepts it.

## Sign-in

Every call except `/ping` carries `Authorization: Bearer <Audiobookshelf access token>`. The server asks Audiobookshelf (`GET /api/me`)
whether the token is valid and caches a yes for ten minutes. It has no accounts of its own. Users only see books
that Audiobookshelf lets them see. The setup page needs an Audiobookshelf admin. The calls for making knowledge need an
admin or the server's own import token, which is described below. Whether somebody is still an admin is asked again after a
minute, and always before something that costs money.

## Errors

An error is `{"error": "<code>", "message": "<English sentence for people>"}`.

| Code | Status | When |
| --- | --- | --- |
| `bad_request` | 400 | The request breaks a rule. For knowledge, `problems` lists each of them |
| `unauthorized` | 401 | The sign-in is not valid or has expired |
| `forbidden` | 403 | This needs an admin or the import token, or a user instead of the import token |
| `not_found` | 404 | The book does not exist, is hidden from this user or has no text yet |
| `stale` | 409 | The client holds an older version of the text |
| `budget_reached` | 429 | The daily budget for questions is used up |
| `provider_error` | 502 | The AI provider refused or failed |
| `no_ai_key` | 503 | No AI provider is set up, or questions are switched off |
| `busy` | 503 | Too much at once, or Audiobookshelf cannot be reached |

Trouble with the key of an AI provider is never a 401, because the app would take that for an expired sign-in.

## App calls

| Call | What |
| --- | --- |
| `GET /ping` | `{"service":"lorecue","version":"0.6.0","api":1}`, no sign-in |
| `GET /v1/books` | `{"books":[Book],"features":{"ask":true,"summaries":"start"}}` |
| `GET /v1/books/{key}/text` | Text |
| `GET /v1/books/{key}/images/{n}` | image file |
| `GET /v1/books/{key}/knowledge` | Knowledge, 404 if there is none |
| `POST /v1/books/{key}/ask` | body `{"question","until","version","history":[{"question","answer","until"}]}` → `{"answer","chapter"}` |
| `GET /v1/backup` / `POST /v1/backup` | bookmarks, reading positions and chats of this user, `{"device","data"}`, one version a day, 14 days |

A book is `{"key","itemId","ebookItemId","title","author","timed":bool,"version","knowledgeVersion","sentences","size","images","imageBytes","readAlong","summaries"}`.
`itemId` is the Audiobookshelf item, for books with and without audio. `timed` says that sentences carry audio times.
`knowledgeVersion` is empty without knowledge. `version` changes whenever sentence numbers could have changed, and also
when the audio times arrive. Knowledge survives the second case. If audiobook and e-book are separate items in
Audiobookshelf, they appear here as one book with the id of the audiobook. `ebookItemId` is the other item then and empty otherwise. A user
must be allowed to see both.

`readAlong` is null without audio and otherwise `{"state","percent","secondsLeft"}`. It tells the app why the text does not
follow the narration yet. `secondsLeft` is 0 if nobody knows.

| State | Meaning |
| --- | --- |
| `ready` | The sentences carry audio times |
| `running` | The audiobook is being transcribed |
| `waiting` | It is on the list, another book comes first |
| `paused`, `stopped` | An admin has paused the transcription, or the transcriber does not run |
| `building` | The transcript is complete, the text with the times comes in a moment |
| `failed` | It did not work. The setup page says why |
| `off` | Nobody has chosen this book for transcription |

`summaries` is `{"state","done","chapters","message","job"}`. `done` and `chapters` count the parts of the story and leave out
things such as a glossary. `message` says why a job ended, and `job` is the id for stopping it. Only an admin gets these two,
for everybody else they are empty.

| State | Meaning |
| --- | --- |
| `none` | There is nothing yet |
| `waiting` | Another book is read first |
| `running` | An AI provider is reading the book |
| `part` | Some chapters are done and nobody is working on the rest |
| `budget` | The budget did not reach to the end |
| `failed` | The last job ended with a problem |
| `complete` | Every chapter of the story is done |

`summaries` in `features` says what this user can do about it. `start` means that the calls under
[Making knowledge](#making-knowledge) that need an admin are open to them. `setup` is an admin of a server without an AI provider,
and empty is everybody else.

In `ask`, `until` is the number of sentences the reader knows. The first `until` sentences may go to the provider, and the
sentence with that number may not. At 0 nothing is known yet and the server refuses the question. At the number of all
sentences the book is finished. While a sentence is being spoken it does not count yet. Each part of the history carries
the `until` it was asked at, and the server drops parts that were asked further on in the book or do not say where. In the
answer, `chapter` is the title of the chapter of the last known sentence. Saving a backup answers
`{"saved": true}`, and reading one is a 404 as long as there is none.

A text is `{"format":1,"key","itemId","title","version","duration","chapters":[{"title","paragraph"}],"images":[{"w","h"}],
"paragraphs":[{"heading":bool,"sentences":[str],"times":[float],"styles":...,"image":n}]}`.
Sentences are numbered from 0 through the whole book. `times` holds the second at which the sentence starts in the
audiobook, -1 if it is not spoken; left out for books without audio. `styles` marks italic and bold runs as a list of
`[sentence index in paragraph, start, end, "i"|"b"|"bi"]`, characters counted in UTF-16 units; left out when empty.

## Knowledge

One JSON file per book, the same whether it was made with an API key or by a coding agent.

```json
{
  "format": 1,
  "key": "…", "textVersion": "…", "language": "en",
  "madeWith": "agent | anthropic | openai | openrouter", "model": "…", "createdAt": "2026-01-01T00:00:00Z",
  "chapters": [
    {
      "index": 3, "title": "Search for Mr. Hyde", "from": 120, "until": 310,
      "summary": "…",
      "characters": [
        {"name": "Mr. Utterson", "aliases": ["the lawyer"], "role": "lawyer, friend of Dr. Jekyll",
         "appears": true, "events": "what happens to or through this character in this chapter",
         "portrait": "who this is and how things stand for them at the end of this chapter"}
      ],
      "terms": [{"name": "Soho", "aliases": [], "kind": "place", "text": "…"}],
      "relations": [{"a": "Mr. Utterson", "kind": "friend of", "b": "Dr. Jekyll", "text": "…"}]
    }
  ]
}
```

- `from` is the first sentence of the chapter, `until` the first sentence after it. The server fills both from `index`.
- This is the spoiler rule. A chapter entry is written from the text up to the end of that chapter. The app gets all entries
  and shows one only when the reader knows `until` sentences. `ask` sends the AI provider nothing behind the reader's position.
- An entry belongs to the text of its chapter and to the chapters before it. If a new EPUB changes one of them, the entries
  from there on are left out of the answer until they are written again.
- `kind` of a term is one of `place`, `group`, `object`, `event`, `concept`.
- If a character lists the name of another one in `aliases`, the two are one person from that chapter on. `state` then moves
  earlier relations to the remaining name and leaves out the one between the two.
- `portrait`, a term and a relation replace the earlier entry of the same name; `summary` and `events` do not repeat
  earlier chapters.
- `appears: false` means the character is only mentioned.

## Making knowledge

| Call | What |
| --- | --- |
| `GET /v1/books/{key}/chapters` | `{"version","chapters":[{"index","title","from","until","characters":<text length>,"done":bool,"skip":bool,"reason"}]}`. `skip` suggests leaving a part out, and `reason` says why |
| `GET /v1/books/{key}/chapters/{index}` | `{"index","title","version","text"}` |
| `GET /v1/books/{key}/state?before={index}` | `{"before","characters","terms","relations","summaries"}`, everything known before that chapter |
| `PUT /v1/books/{key}/chapters/{index}/knowledge` | one chapter entry without `from` and `until`, and the `version` of the text it was written for. `model` and `language` may be added. If the text has changed since, the answer is `stale` |

These need an admin's token or `Authorization: Bearer <import token>`. The import token is made by the server at first
start, shown on the setup page, and meant for the skill for coding agents. It sees the texts of all books and can replace
their knowledge. It cannot ask questions, read backups or use any of the calls below.

The server refuses an entry with a copied passage of 25 words or more, a relation to an unknown character, an unknown field
or a text that is too long. It also refuses the name of a character, alias or term if a part of it is a name that only comes
up later in the book. Names that are nowhere in the book are not noticed, and neither are hints in the texts themselves. The
server uses its own chapter titles.

| Field | Longest |
| --- | --- |
| `summary` | 4,000 characters |
| `events` | 1,500 |
| `portrait` | 1,200 |
| `text` of a term | 800 |
| `text` of a relation | 500 |
| `role` | 200 |
| names | 120 |

Reading a book with the configured API key costs money, so these calls need an admin's token.

| Call | What |
| --- | --- |
| `GET /v1/jobs/estimate?key=…` | `{"chapters","inputTokens","outputTokens","usd","model","providerName","note","limit","leftOut":[{"index","title","characters","reason"}]}` |
| `POST /v1/jobs` | body `{"key","budget","include":[index]}`. `include` names parts from `leftOut` that should be read as well |
| `GET /v1/jobs` | progress and cost so far |
| `DELETE /v1/jobs/{id}` | stop |

`limit` in the estimate is a sensible value for `budget`, or for `budgetTokens` if no price is known. A budget rests on a cautious estimate of the tokens and is not a guarantee.

Models without a known price have `"usd": null` in the estimate. A job for them takes `budgetTokens` instead of `budget`.
Knowledge made through a custom address is marked `"madeWith": "openai"`.

An admin can also choose the AI. These calls never return a key.

| Call | What |
| --- | --- |
| `GET /v1/ai` | `{"provider","providers":[{"id","name","ready","model","askModel"}]}` |
| `PUT /v1/ai` | body `{"provider","model","askModel"}`, and only what is named changes. A provider without a key is refused |
| `PUT /v1/ai/key` | body `{"provider","key"}`. The key is kept if the provider accepts it, and the provider is used from then on. The key of a custom address can only be entered on the setup page |
| `GET /v1/ai/models?provider=…&key=…` | `{"models":[{"id","usd"}],"novel","suggested"}`. `usd` is a guess for the book `key`, or for a usual novel without it |
