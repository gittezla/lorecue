"""Talks to AI providers over plain HTTPS. Anthropic has its own format, the others speak the chat completions of OpenAI.

Only API keys are used here. There is no sign-in with a subscription and there must never be one.
"""
import json
import re
import threading
import urllib.parse
from pathlib import Path

from . import net
from .store import read_json

NAMES = {"anthropic": "Anthropic", "openai": "OpenAI", "openrouter": "OpenRouter", "custom": "Custom address"}
URLS = {"anthropic": "https://api.anthropic.com", "openai": "https://api.openai.com/v1", "openrouter": "https://openrouter.ai/api/v1"}
KEY_OF = {"anthropic": "anthropic_api_key", "openai": "openai_api_key", "openrouter": "openrouter_api_key", "custom": "custom_api_key"}
SUGGESTED = {"anthropic": "claude-opus-5-6", "openai": "gpt-6.2-sol", "openrouter": "anthropic/claude-sonnet-5.6", "custom": ""}
# Lists of models also have some for pictures, speech and search, which cannot read a book
OTHER_USE = re.compile(r"embed|whisper|tts|dall-e|image|moderation|realtime|audio|transcribe|rerank|guard|lyria|banana|imagen|veo|sora|:batch$", re.I)
EFFORTS = ("", "low", "medium", "high")
ANTHROPIC_VERSION = "2026-10-21"
CHARS_PER_TOKEN = {"anthropic": 2.5}         # other tokenizers need fewer tokens for the same text
CHARS_PER_TOKEN_OTHER = 3.6


class ProviderError(Exception):
    """The message is meant for people and never contains the key or the request.

    usage is set if the answer broke off after it had started, because the tokens up to there are paid for all the same.
    unclear is set if the request was on its way and nobody knows whether it has to be paid for.
    """

    unclear = False

    def __init__(self, message, retry=False, wait=0):
        super().__init__(message)
        self.retry, self.wait, self.status, self.usage = retry, wait, 0, None


class Answer:
    """text, stop (end, length, refusal or other) and usage in tokens, usd only if the provider says what it cost."""

    def __init__(self, text, stop, usage, usd=None):
        self.text, self.stop, self.usage, self.usd = text, stop, usage, usd


def no_usage():
    return {"input": 0, "write": 0, "read": 0, "output": 0}


# ---------------------------------------------------------------- prices

class Prices:
    """prices.json of the data folder if it exists, otherwise the one that comes with this version."""

    def __init__(self, data):
        self.own, self.packed = Path(data) / "prices.json", Path(__file__).with_name("prices.json")
        self.live = {}                       # model of OpenRouter -> price, asked together with the list of models

    def table(self):
        own = read_json(self.own)
        return own if isinstance(own, dict) and isinstance(own.get("models"), dict) else json.loads(self.packed.read_text("utf-8"))

    def date(self):
        return str(self.table().get("date") or "")

    def of(self, provider, model):
        """The price of a model or None. A custom address never has a price, the same name may cost something else there."""
        if provider == "custom":
            return None
        if provider == "openrouter":
            return self.live.get(model)
        return self.table()["models"].get(model)

    def cost(self, provider, model, usage):
        price = self.of(provider, model)
        if not price:
            return None
        if price.get("above") and usage["input"] + usage["write"] + usage["read"] > price["above"]:
            price = price["long"]
        return sum(usage[k] * price.get(k, price["input"]) for k in ("input", "write", "read", "output")) / 1e6

    def most(self, provider, model, prompt, output):
        """The highest price for so many tokens, with nothing in the cache of the provider."""
        price = self.of(provider, model)
        if price.get("above") and prompt > price["above"]:
            price = price["long"]
        return (prompt * max(price.get("write", 0), price["input"]) + output * price["output"]) / 1e6


def most_tokens(*texts):
    """A cautious number of tokens for budgets. It is more than usual texts need, but it is still an estimate, because every
    model counts in its own way."""
    plain = sum(sum(map(str.isascii, t)) for t in texts)
    other = sum(len(t.encode("utf-8", "replace")) for t in texts) - plain
    return int(plain / 1.5 + other) + 50 * len(texts)


def tokens(provider, text_or_length):
    """A rough number of tokens."""
    length = text_or_length if isinstance(text_or_length, (int, float)) else len(text_or_length)
    return int(length / CHARS_PER_TOKEN.get(provider, CHARS_PER_TOKEN_OTHER)) + 1


# ---------------------------------------------------------------- requests

class Client:
    def __init__(self, settings, prices, urls=None):
        self.settings, self.prices = settings, prices
        self.urls = {**URLS, **(urls or {})}
        self.timeout = 300                   # seconds without a single byte

    def chosen(self, purpose):
        """(provider, model) for "read" or "ask". provider is empty if nothing is set up."""
        provider = self.settings.get("provider")
        if provider not in NAMES or not self.ready(provider):
            return "", ""
        return provider, (self.settings.get("models").get(provider) or {}).get(purpose) or SUGGESTED[provider]

    def ready(self, provider):
        if provider == "custom":             # a service in the own network may work without a key
            return bool(self.settings.get("customUrl"))
        return bool(self.settings.key(KEY_OF[provider]))

    def _base(self, provider):
        return (self.settings.get("customUrl") if provider == "custom" else self.urls[provider]).rstrip("/")

    def _headers(self, provider):
        key = self.settings.key(KEY_OF[provider])
        if not key:
            return {}
        if not key.isascii() or not key.isprintable():
            raise ProviderError(f"The API key for {NAMES[provider]} contains characters that cannot be right.")
        return {"x-api-key": key} if provider == "anthropic" else {"Authorization": "Bearer " + key}

    def models(self, provider):
        """Sorted names of the models this key can use. For OpenRouter this also learns the current prices."""
        if provider == "anthropic":
            url, headers = self._base(provider) + "/v1/models?limit=1000", {"anthropic-version": ANTHROPIC_VERSION}
        else:
            url, headers = self._base(provider) + "/models", {}
        try:
            r = net.get(url, {**headers, **self._headers(provider)}, timeout=30)
        except net.NetError as error:
            raise ProviderError(f"{NAMES[provider]} cannot be reached, {error}.") from None
        if r.status != 200:
            raise explain(provider, r.status, r.json(), r.headers)
        rows = (r.json() or {}).get("data") if isinstance(r.json(), dict) else None
        rows = [m for m in rows or [] if isinstance(m, dict) and isinstance(m.get("id"), str)]
        if provider == "openrouter":
            self.prices.live = {m["id"]: p for m in rows if (p := openrouter_price(m.get("pricing")))}
        return sorted(m["id"] for m in rows if not OTHER_USE.search(m["id"]))

    def refuses(self, provider, key):
        """True if the provider says that this key is not valid. If it cannot be asked just now, the key gets the benefit of the doubt."""
        if provider == "custom":             # not every service of this kind has a list of models or looks at the key there
            return False
        path = {"anthropic": "/v1/models", "openrouter": "/key"}.get(provider, "/models")
        headers = {"x-api-key": key, "anthropic-version": ANTHROPIC_VERSION} if provider == "anthropic" else {"Authorization": "Bearer " + key}
        try:
            return net.get(self._base(provider) + path, headers, timeout=30).status == 401
        except net.NetError:
            return False

    def learn_prices(self, provider, model):
        """Asks OpenRouter once for its prices, a failure only means that no price is shown."""
        if provider == "openrouter" and model not in self.prices.live:
            try:
                self.models(provider)
            except ProviderError:
                pass

    def ask(self, provider, model, system, messages, longest, schema=None, effort="", stop=None, session=""):
        """One answer. messages are {"role", "content": text}, longest is the limit for the output tokens including
        reasoning. A message may have "stable", a long text in front of its content that the next request repeats.
        stop is a threading.Event that ends the request, net.Cancelled is raised then."""
        build = self._anthropic if provider == "anthropic" else self._chat
        for attempt in range(4):
            try:
                return build(provider, model, system, messages, longest, schema, effort, stop, session)
            except ProviderError as error:
                # Tokens that were used have to be counted by the caller first, and a person does not wait for minutes
                if not error.retry or error.usage or error.unclear or attempt == 3 or not stop:
                    raise
                pause = min(120, max(error.wait, 5 * 3 ** attempt))
            if stop.wait(pause):
                raise net.Cancelled()

    def _stream(self, provider, url, headers, body, stop):
        """The data lines of a server-sent event stream as parsed JSON."""
        request = net.Request("POST", url, {**headers, **self._headers(provider), "Accept": "text/event-stream"}, body, self.timeout)
        finished = threading.Event()

        def watch():
            while not finished.wait(0.3):
                if stop.is_set():
                    request.cancel()
                    return
        if stop:
            threading.Thread(target=watch, daemon=True).start()
        try:
            lines = request.lines()
            first = next(lines)
            if first.status != 200:
                raise explain(provider, first.status, first.json(), first.headers)
            if "json" in (first.headers.get("Content-Type") or ""):      # a service that ignores "stream"
                yield json.loads("".join(lines))
                return
            for line in lines:
                if line.startswith("data:"):
                    data = line[5:].strip()
                    if data == "[DONE]":
                        return
                    if data:
                        yield json.loads(data)
        except net.NetError as error:
            broken = ProviderError(f"{NAMES[provider]} cannot be reached or broke off, {error}.", retry=True)
            broken.unclear = request.sent
            raise broken from None
        except ValueError:
            broken = ProviderError(f"{NAMES[provider]} sent something that cannot be read.", retry=True)
            broken.unclear = True
            raise broken from None
        except net.Cancelled as error:
            error.unclear = request.sent
            raise
        finally:
            finished.set()

    def _anthropic(self, provider, model, system, messages, longest, schema, effort, stop, session):
        body = {"model": model, "max_tokens": longest, "system": system, "stream": True, "messages": [
            {"role": m["role"], "content": [{"type": "text", "text": m["stable"], "cache_control": {"type": "ephemeral"}},
                                            {"type": "text", "text": m["content"]}]} if m.get("stable") else m for m in messages]}
        if not any(m.get("stable") for m in messages):
            body["cache_control"] = {"type": "ephemeral"}       # the mark moves along with the conversation
        output = {}
        if schema:
            output["format"] = {"type": "json_schema", "schema": schema}
        if effort:
            output["effort"] = effort
        if output:
            body["output_config"] = output
        text, kind, usage, reason = [], "", no_usage(), ""

        def count(u):
            for ours, theirs in (("input", "input_tokens"), ("write", "cache_creation_input_tokens"),
                                 ("read", "cache_read_input_tokens"), ("output", "output_tokens")):
                if isinstance(u.get(theirs), int):
                    usage[ours] = u[theirs]
        url, headers, received = self._base(provider) + "/v1/messages", {"anthropic-version": ANTHROPIC_VERSION}, 0
        try:
            for event in self._stream(provider, url, headers, body, stop):
                what, delta = event.get("type"), event.get("delta") or {}
                if what == "message_start":
                    count((event.get("message") or {}).get("usage") or {})
                elif what == "content_block_start":
                    kind = (event.get("content_block") or {}).get("type")
                elif what == "content_block_delta":
                    received += len(delta.get("text") or delta.get("thinking") or "")
                    if kind == "text":
                        text.append(delta.get("text") or "")
                elif what == "message_delta":
                    count(event.get("usage") or {})
                    reason = delta.get("stop_reason") or reason
                elif what == "error":
                    about = event.get("error") or {}
                    raise explain(provider, 529 if about.get("type") == "overloaded_error" else 500, event, {})
            if not reason:
                raise broken_off(provider)
        except (ProviderError, net.Cancelled) as error:
            if any(usage.values()):
                error.usage = {**usage, "output": max(usage["output"], tokens(provider, received))}
            raise
        stops = {"end_turn": "end", "stop_sequence": "end", "max_tokens": "length", "model_context_window_exceeded": "length",
                 "refusal": "refusal"}
        return Answer("".join(text), stops.get(reason, "other"), usage)

    def _chat(self, provider, model, system, messages, longest, schema, effort, stop, session, plain=False):
        messages = [{"role": m["role"], "content": m["stable"] + "\n\n" + m["content"]} if m.get("stable") else m for m in messages]
        body = {"model": model, "messages": [{"role": "system", "content": system}, *messages], "stream": True,
                "stream_options": {"include_usage": True}}
        body["max_completion_tokens" if provider == "openai" else "max_tokens"] = longest
        if schema and not plain:
            body["response_format"] = {"type": "json_schema", "json_schema": {"name": "answer", "strict": True, "schema": schema}}
        if provider == "openai":
            body["store"] = False
            if effort:
                body["reasoning_effort"] = effort
            if session:
                body["prompt_cache_key"] = session
        elif provider == "openrouter":
            if effort:
                body["reasoning"] = {"effort": effort, "exclude": True}
            if schema:
                body["provider"] = {"require_parameters": True}
            if model.startswith("anthropic/"):
                body["cache_control"] = {"type": "ephemeral"}
            if session:
                body["session_id"] = session
        text, reason, refusal, usage, usd, received = [], "", False, None, None, False
        guess = {**no_usage(), "input": tokens(provider, system + "".join(m["content"] for m in messages))}
        try:
            for event in self._stream(provider, self._base(provider) + "/chat/completions", {}, body, stop):
                choice, received = (event.get("choices") or [{}])[0] or {}, True
                problem = event.get("error") or choice.get("error")
                if problem:
                    code = problem.get("code") if isinstance(problem, dict) else None
                    raise explain(provider, code if isinstance(code, int) else 502, {"error": problem}, {})
                part = choice.get("delta") or choice.get("message") or {}
                text.append(part.get("content") or "")
                refusal = refusal or bool(part.get("refusal"))
                reason = choice.get("finish_reason") or reason
                if event.get("usage"):
                    usage, usd = chat_usage(event["usage"])
            if not reason:
                raise broken_off(provider)
        except (ProviderError, net.Cancelled) as error:
            if usage or received and "".join(text):
                error.usage = usage or {**guess, "output": tokens(provider, "".join(text))}
            # Small servers often do not know structured output. The instructions describe the format as well.
            if provider == "custom" and schema and not plain and getattr(error, "status", 0) in (400, 404, 422, 500, 501):
                return self._chat(provider, model, system, messages, longest, schema, effort, stop, session, plain=True)
            raise
        if usage is None:                    # not every small server counts
            usage = {**guess, "output": tokens(provider, "".join(text))}
        stop_kind = "refusal" if refusal or reason == "content_filter" else {"stop": "end", "length": "length"}.get(reason, "other")
        return Answer("".join(text), stop_kind, usage, usd)


def chat_usage(u):
    """Chat completions count cached tokens as a part of the prompt, here they are separate."""
    about = u.get("prompt_tokens_details") or {}
    read, write = about.get("cached_tokens") or 0, about.get("cache_write_tokens") or 0
    usage = {"input": max(0, (u.get("prompt_tokens") or 0) - read - write), "write": write, "read": read,
             "output": u.get("completion_tokens") or 0}
    cost = u.get("cost")
    return usage, float(cost) if isinstance(cost, (int, float)) and not isinstance(cost, bool) else None


def openrouter_price(p):
    """Their prices are strings in dollars for one token. Some models cost more once the prompt has a certain length."""
    def read(p):
        return {"input": float(p["prompt"]) * 1e6, "output": float(p["completion"]) * 1e6,
                "read": float(p.get("input_cache_read") or p["prompt"]) * 1e6,
                "write": float(p.get("input_cache_write") or p["prompt"]) * 1e6}
    try:
        price = read(p)
        if min(price.values()) < 0:
            return None
        steps = [(int(o["min_prompt_tokens"]), read({**p, **o})) for o in p.get("overrides") or () if o.get("min_prompt_tokens")]
        if steps:                                            # with several steps the highest price counts from the first one on
            price.update(above=min(n for n, _ in steps) - 1, long={k: max(s[k] for _, s in steps) for k in ("input", "output", "read", "write")})
    except (TypeError, KeyError, ValueError, AttributeError):
        return None
    return price


def broken_off(provider):
    error = ProviderError(f"{NAMES[provider]} broke off in the middle of the answer.", retry=True)
    error.unclear = True
    return error


def explain(provider, status, body, headers):
    """A ProviderError with a sentence people can act on. Text of the provider is only quoted for errors in the request."""
    name = NAMES[provider]
    about = body.get("error") if isinstance(body, dict) else None
    detail = str(about.get("message") or "") if isinstance(about, dict) else str(about or "")
    detail = " ".join(re.sub(r"(sk|key|lct)[-_][\w*.-]{6,}", "(key)", detail).split())[:300]
    try:
        wait = min(120, float(headers.get("Retry-After") or headers.get("retry-after") or 0))
    except ValueError:
        wait = 0
    if status == 401 or status == 403 and "key" in detail.lower():
        error = ProviderError(f"{name} does not accept the API key. Please check it on the setup page.")
    elif status == 402 or "credit balance" in detail.lower() or "insufficient_quota" in json.dumps(body or ""):
        error = ProviderError(f"The credit at {name} is used up or not enough for this request.")
    elif status in (408, 409, 429, 500, 502, 503, 504, 529):
        error = ProviderError(f"{name} is overloaded or has a problem at the moment (status {status}).", retry=True, wait=wait)
    elif 300 <= status < 400:
        error = ProviderError(f"{name} answers with a redirect. Please check the address.")
    elif status == 404:
        error = ProviderError(f"{name} does not know this model or address. {detail}".strip())
    else:
        error = ProviderError(f"{name} refused the request with status {status}. {detail}".strip())
    error.status = status
    return error


def parse_json(text):
    """The JSON object in an answer, also if a model wraps it in a code block. None if there is none."""
    text = text.strip()
    m = re.match(r"^```(?:json)?\s*(.*?)\s*```$", text, re.S)
    for candidate in (text, m.group(1) if m else "", text[text.find("{"):text.rfind("}") + 1]):
        try:
            value = json.loads(candidate)
            if isinstance(value, dict):
                return value
        except ValueError:
            continue
    return None


def valid_address(url):
    """Checks the custom address. Plain HTTP is allowed because the service may run in the own network."""
    try:
        parts = urllib.parse.urlsplit(url)
        return parts.scheme in ("http", "https") and bool(parts.hostname) and not parts.username and not parts.query \
            and not parts.fragment and (parts.port or 1) > 0
    except ValueError:
        return False
