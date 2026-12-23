# Lorecue server API, version 1

The app talks to two servers, Audiobookshelf for the library, the audio and the progress, and the Lorecue server for the
text and the book knowledge. Everything below is the Lorecue server. JSON, UTF-8, gzip when the client accepts it.

## Sign-in

Every call except `/ping` carries `Authorization: Bearer <Audiobookshelf access token>`. The server asks Audiobookshelf (`GET /api/me`)
whether the token is valid and caches a yes for ten minutes. It has no accounts of its own. Users only see books
that Audiobookshelf lets them see. The setup page and the write calls of the knowledge API need an Audiobookshelf
admin or the server's own import token, which is described below.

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
| `GET /ping` | `{"service":"lorecue","version":"0.1.0","api":1}`, no sign-in |
| `GET /v1/books` | `{"books":[Book],"features":{"ask":true}}` |
| `GET /v1/books/{key}/text` | Text |
| `GET /v1/books/{key}/images/{n}` | image file |
| `GET /v1/books/{key}/knowledge` | Knowledge, 404 if there is none |
| `POST /v1/books/{key}/ask` | body `{"question","sentence" or "time","version","history":[{"question","answer"}]}` → `{"answer","chapter"}` |
| `GET /v1/backup` / `POST /v1/backup` | bookmarks, reading positions and chats of this user, `{"device","data"}`, one version a day, 14 days |

A book is `{"key","itemId","ebookItemId","title","author","timed":bool,"version","knowledgeVersion","sentences","size","images","imageBytes"}`.
`itemId` is the Audiobookshelf item, for books with and without audio. `timed` says that sentences carry audio times.
`knowledgeVersion` is empty without knowledge. `version` changes whenever sentence numbers could have changed, and also
when the audio times arrive. Knowledge survives the second case. If audiobook and e-book are separate items in
Audiobookshelf, they appear here as one book with the id of the audiobook. `ebookItemId` is the other item then and empty otherwise. A user
must be allowed to see both.

In the answer to `ask`, `chapter` is the title of the chapter the reader is in. A part of the history may carry the
`sentence` at which it was asked. The server drops parts that were asked further on in the book. Saving a backup answers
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
- This is the spoiler rule. A chapter entry only contains what is known at the end of that chapter. The app shows an entry
  only when the reader has passed `until`. `ask` sends the AI provider nothing behind the reader's position.
- `kind` of a term is one of `place`, `group`, `object`, `event`, `concept`.
- If a character lists the name of another one in `aliases`, the two are one person from that chapter on. `state` then moves
  earlier relations to the remaining name and leaves out the one between the two.
- `portrait`, a term and a relation replace the earlier entry of the same name; `summary` and `events` do not repeat
  earlier chapters.
- `appears: false` means the character is only mentioned.

## Making knowledge

| Call | What |
| --- | --- |
| `GET /v1/books/{key}/chapters` | `{"version","chapters":[{"index","title","from","until","characters":<text length>,"done":bool,"skip":bool}]}`; `skip` suggests front and back matter |
| `GET /v1/books/{key}/chapters/{index}` | `{"index","title","version","text"}` |
| `GET /v1/books/{key}/state?before={index}` | `{"before","characters","terms","relations","summaries"}`, everything known before that chapter |
| `PUT /v1/books/{key}/chapters/{index}/knowledge` | one chapter entry without `from` and `until`. `version`, `model` and `language` may be added |
| `GET /v1/jobs`, `POST /v1/jobs` `{"key","budget"}`, `DELETE /v1/jobs/{id}` | reading a book with the configured API key: estimate, progress, cost so far, stop |
| `GET /v1/jobs/estimate?key=…` | `{"inputTokens","outputTokens","usd","model","note"}` |

These need an admin's token or `Authorization: Bearer <import token>`. The import token is made by the server at first
start, shown on the setup page, and meant for the skill for coding agents. It sees all books, but it cannot ask questions or read backups.

The server refuses an entry with a name that has not come up in the text yet, a copied passage of 25 words or more, a
relation to an unknown character, an unknown field or a text that is too long. It uses its own chapter titles.

| Field | Longest |
| --- | --- |
| `summary` | 4,000 characters |
| `events` | 1,500 |
| `portrait` | 1,200 |
| `text` of a term | 800 |
| `text` of a relation | 500 |
| `role` | 200 |
| names | 120 |

Models without a known price have `"usd": null` in the estimate. A job for them takes `budgetTokens` instead of `budget`.
Knowledge made through a custom address is marked `"madeWith": "openai"`.
