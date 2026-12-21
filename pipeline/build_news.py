#!/usr/bin/env python3
"""Builds data/news.json for The News widget.

1. Pulls recent AI stories from a handful of RSS feeds.
2. Ranks them by how much they touch everyday life (phones, apps, jobs, money...).
3. Asks a small Gemma model, running locally through Ollama, for a plain
   "here's what this means for you" blurb for each one.
4. Writes the top stories to data/news.json, which the widget reads.

If Ollama isn't running, it still writes the file, using the article's own
first sentence as the blurb, so the widget never goes blank.
"""

from __future__ import annotations

import html
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

import feedparser

ROOT = Path(__file__).resolve().parent.parent
OUT_FILE = ROOT / "data" / "news.json"

MODEL = os.environ.get("GEMMA_MODEL", "gemma4:e2b-it-qat")
OLLAMA_URL = os.environ.get("OLLAMA_URL", "http://127.0.0.1:11434")
MAX_ITEMS = int(os.environ.get("MAX_ITEMS", "20"))  # the widget shows the top 8, the app list all
CANDIDATES = int(os.environ.get("CANDIDATES", "26"))
MODEL_BUDGET_SECONDS = int(os.environ.get("MODEL_BUDGET_SECONDS", str(25 * 60)))
# Minute and hours (UTC) of the scheduled runs, same as the cron line in news.yml
NEWS_SCHEDULE_UTC = os.environ.get("NEWS_SCHEDULE_UTC", "17 11,17,23")

USER_AGENT = "Mozilla/5.0 (compatible; TheNewsWidget/1.0; +https://github.com)"

# (source name, feed url, only keep stories that mention AI)
FEEDS = [
    ("TechCrunch", "https://techcrunch.com/category/artificial-intelligence/feed/", False),
    ("The Verge", "https://www.theverge.com/rss/ai-artificial-intelligence/index.xml", False),
    ("Ars Technica", "https://arstechnica.com/ai/feed/", False),
    ("MIT Technology Review", "https://www.technologyreview.com/topic/artificial-intelligence/feed", False),
    ("Wired", "https://www.wired.com/feed/tag/ai/latest/rss", False),
    ("VentureBeat", "https://venturebeat.com/category/ai/feed/", False),
    ("Engadget", "https://www.engadget.com/rss.xml", True),
    ("BBC", "https://feeds.bbci.co.uk/news/technology/rss.xml", True),
    ("ZDNET", "https://www.zdnet.com/topic/artificial-intelligence/rss.xml", False),
    ("The Decoder", "https://the-decoder.com/feed/", False),
    ("9to5Google", "https://9to5google.com/feed/", True),
    ("9to5Mac", "https://9to5mac.com/feed/", True),
    (
        "Google News",
        "https://news.google.com/rss/search?q=%22artificial%20intelligence%22%20OR%20%22AI%20feature%22"
        "%20OR%20ChatGPT%20OR%20Gemini%20when%3A1d&hl=en-US&gl=US&ceid=US%3Aen",
        False,
    ),
]

TAGS = [
    "Phones", "Apps", "Search", "Work", "Money", "Privacy", "Safety",
    "Health", "School", "Home", "Cars", "Creative", "Rules", "Research",
]

AI_WORDS = re.compile(
    r"\b(ai|a\.i\.|artificial intelligence|chatgpt|openai|gemini|claude|anthropic|copilot|"
    r"llm|chatbot|machine learning|deepfake|gemma|llama|mistral|grok|perplexity|agentic|agents?)\b",
    re.I,
)

# Words that suggest a story reaches ordinary people, with weights.
EVERYDAY = {
    r"\b(iphone|android|pixel|galaxy|phone|phones|smartphone)\b": 3,
    r"\b(chatgpt|gemini|siri|alexa|copilot|claude|meta ai|grok|perplexity)\b": 2,
    r"\b(app|apps|feature|features|update|rolls? out|rolling out|launch(es|ed)?|now available|available)\b": 2,
    r"\b(free|price|prices|pricing|subscription|cost|costs|plan)\b": 2,
    r"\b(search|google|chrome|gmail|youtube|whatsapp|instagram|tiktok|windows|browser)\b": 1,
    r"\b(privacy|data|scam|scams|fraud|deepfake|deepfakes|security|hack|hacked)\b": 2,
    r"\b(job|jobs|work|workers|hiring|layoffs?|employees)\b": 2,
    r"\b(school|students|teachers|kids|children|teens|parents)\b": 2,
    r"\b(health|doctor|doctors|medical|patients|hospital)\b": 2,
    r"\b(shopping|shop|retail|bank|banking|money|payments?)\b": 2,
    r"\b(car|cars|driving|tesla|waymo|robotaxi)\b": 1,
    r"\b(home|tv|smart home|glasses|watch|headphones|earbuds)\b": 1,
    r"\b(law|laws|ban|bans|banned|regulation|rules|court|lawsuit|copyright)\b": 1,
    r"\b(voice|photos|camera|translate|translation|video|music)\b": 1,
}

# Words that usually mean "matters to investors and engineers, not to you".
INSIDER = {
    r"\b(raises|raised|funding|series [a-f]|valuation|ipo|investors?|earnings|revenue|stock|shares)\b": -3,
    r"\b(benchmark|benchmarks|paper|arxiv|parameters|fine-tun\w*|inference|tokens?)\b": -2,
    r"\b(enterprise|b2b|saas|startup|startups|acquires|acquisition|partnership)\b": -1,
    r"\b(data cent(er|re)s?|gpus?|chips?|nvidia|semiconductor)\b": -1,
    r"\b(podcast|webinar|newsletter|sponsored|deal|deals|sale|discount|coupon|% off)\b": -3,
}


# Outlets (mostly reached through Google News) that keep sending SEO explainers, crypto
# spam or film reviews instead of news. Matched against the story's source name.
BLOCKED_SOURCES = {
    "digital boom", "bitcoin foundation", "flickering myth", "meteora web", "fello ai",
    "shattered.io", "moneylion", "coinpaper", "tradingview",
}

# Headlines that are never news: journal submission pages, movie reviews, tag pages...
JUNK_TITLE = re.compile(
    r"how to submit|call for papers|special issue|collection polic|author guidelines|aims and scope|"
    r"editorial board|genre keyword|horoscope|zodiac|"  # "Gemini" the star sign
    r"\b(zcash|bitcoin|ethereum|crypto|stablecoins?|solana|xrp|memecoins?)\b|"  # "Gemini" the exchange
    r"\b(4k|ultra hd|blu-?ray|dvd)\b.*\breview\b|"
    r"\ba\.i\. artificial intelligence\b|"  # the 2001 Spielberg film
    r"\b(webinar|sponsored|press kit)\b",
    re.I,
)


def is_junk(title: str, source: str) -> bool:
    return source.strip().lower() in BLOCKED_SOURCES or bool(JUNK_TITLE.search(title))


def log(msg: str) -> None:
    print(msg, flush=True)


# ---------------------------------------------------------------- feeds

def clean_text(raw: str) -> str:
    text = re.sub(r"<[^>]+>", " ", raw or "")
    text = html.unescape(text)
    text = re.sub(r"\s+", " ", text).strip()
    return text


def entry_time(entry) -> datetime | None:
    for key in ("published_parsed", "updated_parsed"):
        parsed = entry.get(key)
        if parsed:
            return datetime(*parsed[:6], tzinfo=timezone.utc)
    return None


def fetch_feed(url: str) -> bytes | None:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            return resp.read()
    except Exception as exc:  # noqa: BLE001 - one bad feed shouldn't stop the rest
        log(f"  ! {url[:70]}... failed: {exc}")
        return None


def collect_stories(max_age_hours: int) -> list[dict]:
    cutoff = datetime.now(timezone.utc) - timedelta(hours=max_age_hours)
    stories = []
    for source, url, ai_only in FEEDS:
        raw = fetch_feed(url)
        if not raw:
            continue
        feed = feedparser.parse(raw)
        kept = junk = 0
        # Google News returns a flood of near-identical headlines; keep a sample
        for entry in feed.entries[: 25 if source == "Google News" else 40]:
            title = clean_text(entry.get("title", ""))
            link = entry.get("link", "")
            if not title or not link:
                continue
            published = entry_time(entry)
            if published and published < cutoff:
                continue
            summary = clean_text(entry.get("summary", "") or entry.get("description", ""))
            story_source = source
            if source == "Google News":
                # Titles come as "Headline - Outlet"; keep the outlet as the source.
                outlet = (entry.get("source") or {}).get("title")
                if outlet:
                    story_source = outlet
                    title = re.sub(r"\s+-\s+" + re.escape(outlet) + r"$", "", title)
                summary = ""  # Google News summaries are just the headline again
            if ai_only and not AI_WORDS.search(f"{title} {summary}"):
                continue
            if is_junk(title, story_source):
                junk += 1
                continue
            stories.append(
                {
                    "title": title,
                    "source": story_source,
                    "url": link,
                    "published": (published or datetime.now(timezone.utc)).isoformat(timespec="seconds"),
                    "summary": summary[:1200],
                }
            )
            kept += 1
        log(f"  {source}: {kept} stories" + (f" ({junk} junk skipped)" if junk else ""))
    return stories


# ---------------------------------------------------------------- ranking

STOPWORDS = set(
    "the and for with from after over into about are was were been has have had its this that these "
    "those new says say said will can could may might not now just more most than how why what who "
    "when your you our their they them his her via amid its it's ai".split()
)
SYNONYMS = {
    "kids": "child", "kid": "child", "children": "child", "childrens": "child", "teens": "teen",
    "payout": "pay", "pays": "pay", "paying": "pay", "paid": "pay", "fine": "pay", "fined": "pay",
    "settles": "settle", "settlement": "settle", "settled": "settle", "settling": "settle",
    "agrees": "agree", "agreed": "agree",
    "launches": "launch", "launched": "launch", "unveils": "launch", "unveiled": "launch",
    "introduces": "launch", "introduced": "launch", "releases": "launch", "released": "launch",
    "debuts": "launch", "announces": "launch", "announced": "launch",
}


def words(title: str) -> set[str]:
    """Meaningful words of a headline, normalized so paraphrases line up."""
    text = title.lower().replace("’", "'")
    # "$1B", "$1 billion" and "1bn" all become "1billion"
    text = re.sub(r"\$?(\d+(?:\.\d+)?)\s*(?:b|bn|billion)\b", r" \1billion ", text)
    text = re.sub(r"\$?(\d+(?:\.\d+)?)\s*(?:m|mn|million)\b", r" \1million ", text)
    out = set()
    for w in re.findall(r"[a-z0-9.]+", text):
        w = w.strip(".")
        if w in STOPWORDS or len(w) < 3:
            continue
        w = SYNONYMS.get(w, w)
        if len(w) > 4 and w.endswith("s") and not w.endswith("ss"):
            w = w[:-1]
        out.add(w)
    return out


def overlap(a: set[str], b: set[str]) -> float:
    if not a or not b:
        return 0.0
    return len(a & b) / min(len(a), len(b))


def previous_urls() -> set[str]:
    """Stories in the last batch, so a story doesn't sit at the top run after run."""
    try:
        return {i["url"] for i in json.loads(OUT_FILE.read_text(encoding="utf-8")).get("items", [])}
    except Exception:  # noqa: BLE001 - first run or unreadable file
        return set()


PREVIOUS_URLS = previous_urls()


# ---------------------------------------------------------------- cache

# Gemma's answers from earlier runs, so stories that stick around between batches don't get
# rewritten every 2 hours. Bump CACHE_VERSION after changing a prompt, to start fresh.
CACHE_FILE = ROOT / "data" / "cache.json"
CACHE_VERSION = 1
CACHE_DAYS = 4


def load_cache() -> dict:
    empty = {"version": CACHE_VERSION, "model": MODEL, "blurbs": {}, "same": {}}
    try:
        cache = json.loads(CACHE_FILE.read_text(encoding="utf-8"))
    except Exception:  # noqa: BLE001 - first run or unreadable file
        return empty
    if cache.get("version") != CACHE_VERSION or cache.get("model") != MODEL:
        return empty  # new prompt or new model: old answers don't count
    cache.setdefault("blurbs", {})
    cache.setdefault("same", {})
    return cache


def save_cache(cache: dict) -> None:
    cutoff = (datetime.now(timezone.utc) - timedelta(days=CACHE_DAYS)).isoformat(timespec="seconds")
    for section in ("blurbs", "same"):
        cache[section] = {k: v for k, v in cache[section].items() if v.get("at", "") >= cutoff}
    CACHE_FILE.parent.mkdir(parents=True, exist_ok=True)
    CACHE_FILE.write_text(json.dumps(cache, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")


CACHE = load_cache()
_cache_hits = {"blurbs": 0, "same": 0}


def cache_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


# First-person reviews ("I let Gemini make my calls", "Here's what happened") are one writer's
# experience, not news. They still show, just below actual news.
FIRST_PERSON = re.compile(
    r"^(i|i've|i'm|we)\s|\b(here's what happened|here's how it|my (week|month|day) with)\b|"
    r"\bon my (phone|android|iphone|pixel|galaxy|mac|pc|laptop)\b|"
    r"\bi (let|tried|tested|asked|used|sent|spent|gave|made|switched|replaced|put|had|didn't|did)\b",
    re.I,
)
FIRST_PERSON_PENALTY = 4.0


def everyday_score(story: dict) -> float:
    text = f"{story['title']} {story['summary'][:400]}".lower()
    score = 0.0
    for pattern, weight in EVERYDAY.items():
        if re.search(pattern, text):
            score += weight
    for pattern, weight in INSIDER.items():
        if re.search(pattern, text):
            score += weight
    if not AI_WORDS.search(text):
        score -= 3
    if not story["summary"]:
        score -= 1  # the model has less to go on
    age_hours = (datetime.now(timezone.utc) - datetime.fromisoformat(story["published"])).total_seconds() / 3600
    # Fresher is better, and day-old stories now sink: +4 brand new, 0 at 16h, -2 at 24h
    score += 4.0 - age_hours / 4
    if FIRST_PERSON.search(story["title"].replace("’", "'")):
        score -= FIRST_PERSON_PENALTY
    if story["url"] in PREVIOUS_URLS:
        score -= 1.0  # nudge the lineup to rotate between runs
    return score


GROUP_WINDOW = 22  # how many top headlines Gemma sees at once when grouping repeats


def group_same_news(clusters: list[dict], use_model: bool) -> list[dict] | None:
    """Merges stories Gemma says are the same news. None if the model isn't available or fails."""
    if not use_model:
        return None
    top, rest = clusters[:GROUP_WINDOW], clusters[GROUP_WINDOW:]
    groups = ask_groups(top)
    if groups is None:
        return None

    absorbed: set[int] = set()
    for group in groups:
        idx = sorted({i - 1 for i in group if isinstance(i, int) and 1 <= i <= len(top)})
        if len(idx) < 2 or len(idx) > 6:  # a giant group means the model lumped topics together
            continue
        keep = next((i for i in idx if i not in absorbed), None)
        if keep is None:
            continue
        for j in idx:
            if j == keep or j in absorbed:
                continue
            # Safety net: the headlines must share at least one meaningful word
            if not any(a & b for a in top[keep]["_members"] for b in top[j]["_members"]):
                continue
            merge_into(top[keep], top[j])
            top[keep]["score"] += 1.5  # several outlets covering it = probably a big deal
            absorbed.add(j)
            log(f"  same news: {top[keep]['title'][:45]} | {top[j]['title'][:45]}")

    unique = [c for i, c in enumerate(top) if i not in absorbed]
    unique.sort(key=lambda s: s["score"], reverse=True)
    # Anything further down only joins if it isn't an obvious repeat
    for story in rest:
        twin = next((k for k in unique if similarity(story, k) >= 0.6), None)
        if twin:
            merge_into(twin, story)
        else:
            unique.append(story)
    return unique


def merge_into(kept: dict, other: dict) -> None:
    kept["also_covered"] += 1 + other["also_covered"]
    if not kept["summary"] and other["summary"]:
        kept["summary"] = other["summary"]
    kept["_members"].extend(other["_members"])


def similarity(story: dict, cluster: dict) -> float:
    """Best headline match between a story and any headline already in a cluster."""
    return max(overlap(a, b) for a in story["_members"] for b in cluster["_members"])


def dedupe_and_rank(stories: list[dict], use_model: bool) -> list[dict]:
    for story in stories:
        story["score"] = everyday_score(story)
        story["_members"] = [words(story["title"])]
        story["also_covered"] = 0

    # Pass 1: fold obvious repeats together (same story, nearly the same headline).
    clusters: list[dict] = []
    for story in sorted(stories, key=lambda s: s["score"], reverse=True):
        twin = next((c for c in clusters if similarity(story, c) >= 0.6), None)
        if twin:
            merge_into(twin, story)
        else:
            clusters.append(dict(story, _members=list(story["_members"])))

    # A story lots of outlets are covering is probably a big deal.
    for c in clusters:
        c["score"] += min(c["also_covered"], 4) * 1.5
    clusters.sort(key=lambda s: s["score"], reverse=True)

    # Pass 2: outlets word the same news very differently ("OpenAI adds live video chat" vs
    # "ChatGPT's voice mode can see now too"), so Gemma looks at the top headlines together
    # and groups the ones that report the same thing.
    grouped = group_same_news(clusters, use_model)
    pool = grouped if grouped is not None else clusters

    # Pass 3: the group call misses some, so check pairs one at a time too: any two stories
    # about the same company, or with overlapping headlines. Gemma decides each pair.
    unique: list[dict] = []
    for story in pool:
        if len(unique) >= CANDIDATES * 2:
            break
        company = main_company(story["title"])
        twin = None
        for kept in unique:
            score = similarity(story, kept)
            same_company = company is not None and company == main_company(kept["title"])
            if score >= 0.6:
                verdict = True
            elif score >= 0.3 or same_company:
                verdict = ask_same_event(kept, story) if use_model else None
                if verdict is None:
                    verdict = score >= 0.5
            else:
                continue
            if verdict:
                twin = kept
                break
        if twin:
            merge_into(twin, story)
            twin["score"] += 1.5
        else:
            unique.append(story)
    unique.sort(key=lambda s: s["score"], reverse=True)
    # Gemma writes blurbs for these, so spread them across companies too
    return with_variety(unique, CANDIDATES, max_per_company=5)


# ---------------------------------------------------------------- Gemma

SYSTEM_PROMPT = (
    "You explain AI news to busy people who are not technical. "
    "For each story, say in plain words what it changes for an ordinary person: "
    "their phone, apps, job, money, privacy, safety, school, health, shopping or home. "
    "Use only facts from the headline and summary. If the story doesn't say how regular people "
    "are affected, don't guess: say who it mainly matters to, or what to watch for. "
    "Lead with the practical takeaway. Skip filler like 'This means' or 'You might see changes'. "
    "No hype, no jargon, no exclamation marks.\n\n"
    "How to score impact:\n"
    "5 = millions of people will notice it within weeks (e.g. an AI feature arriving on most phones).\n"
    "4 = changes a common app, price, or right many people have (e.g. ChatGPT's free tier changes).\n"
    "3 = touches some people's daily life or a clear near-term change (e.g. a new scam trend, a school policy).\n"
    "2 = matters later, or to a narrow group (e.g. a law that starts next year, a niche gadget).\n"
    "1 = mostly matters to companies, investors, or researchers (e.g. funding, chips, enterprise tools)."
)

BLURB_SCHEMA = {
    "type": "object",
    "properties": {
        "blurb": {"type": "string"},
        "tag": {"type": "string", "enum": TAGS},
        "impact": {"type": "integer", "minimum": 1, "maximum": 5},
    },
    "required": ["blurb", "tag", "impact"],
}

SAME_EVENT_SCHEMA = {
    "type": "object",
    "properties": {"same": {"type": "boolean"}},
    "required": ["same"],
}

MAX_SAME_EVENT_CHECKS = 60  # cached answers count too, so repeat runs stay quick
_same_event_checks = 0
_think_supported = True


def ollama_ready() -> bool:
    try:
        with urllib.request.urlopen(f"{OLLAMA_URL}/api/version", timeout=5) as resp:
            log(f"Ollama {json.loads(resp.read()).get('version')} is up, using {MODEL}")
            return True
    except Exception:
        log("Ollama isn't reachable, using plain blurbs")
        return False


def post_json(path: str, payload: dict, timeout: int) -> dict:
    req = urllib.request.Request(
        f"{OLLAMA_URL}{path}",
        data=json.dumps(payload).encode(),
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read())


def chat_json(system: str, user: str, schema: dict, max_tokens: int) -> dict | None:
    """One Gemma call that must come back as JSON matching `schema`."""
    global _think_supported
    payload = {
        "model": MODEL,
        "stream": False,
        "format": schema,
        "options": {"temperature": 0.2, "num_ctx": 2048, "num_predict": max_tokens},
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": user},
        ],
    }
    if _think_supported:
        payload["think"] = False
    try:
        result = post_json("/api/chat", payload, timeout=240)
    except urllib.error.HTTPError as exc:
        body = exc.read().decode(errors="replace")
        if "think" in body.lower() and _think_supported:
            _think_supported = False
            return chat_json(system, user, schema, max_tokens)
        log(f"  ! model error {exc.code}: {body[:200]}")
        return None
    except Exception as exc:  # noqa: BLE001
        log(f"  ! model call failed: {exc}")
        return None

    content = (result.get("message") or {}).get("content", "")
    content = re.sub(r"<think>.*?</think>", "", content, flags=re.S).strip()
    match = re.search(r"\{.*\}", content, flags=re.S)
    if not match:
        log(f"  ! no JSON in reply: {content[:120]}")
        return None
    try:
        return json.loads(match.group(0))
    except json.JSONDecodeError:
        log(f"  ! bad JSON in reply: {content[:120]}")
        return None


def ask_same_event(a: dict, b: dict) -> bool | None:
    """Do two stories report the same specific news? None if the model can't say."""
    global _same_event_checks
    if _same_event_checks >= MAX_SAME_EVENT_CHECKS:
        return None
    _same_event_checks += 1  # cached answers count too, so dedupe reach stays the same, just faster
    key = " | ".join(sorted((a["url"], b["url"])))
    cached = CACHE["same"].get(key)
    if cached is not None:
        _cache_hits["same"] += 1
        return cached["same"]
    title_a, title_b = a["title"], b["title"]
    about_a = f" ({a['summary'][:160]})" if a["summary"] else ""
    about_b = f" ({b['summary'][:160]})" if b["summary"] else ""
    data = chat_json(
        "You compare news stories from different outlets.",
        f"Story A: {title_a}{about_a}\nStory B: {title_b}{about_b}\n\n"
        "Do A and B report the same specific news, even if worded differently? Sharing a company "
        "or topic is not enough; it has to be the same launch, feature, announcement, deal, case or "
        'incident. Reply in JSON: {"same": true} or {"same": false}',
        SAME_EVENT_SCHEMA,
        max_tokens=12,
    )
    if not data or not isinstance(data.get("same"), bool):
        return None
    log(f"  same event? {'yes' if data['same'] else 'no '}  {title_a[:45]} | {title_b[:45]}")
    CACHE["same"][key] = {"same": data["same"], "at": cache_now()}
    return data["same"]


GROUPS_SCHEMA = {
    "type": "object",
    "properties": {
        "groups": {"type": "array", "items": {"type": "array", "items": {"type": "integer"}}},
    },
    "required": ["groups"],
}


def ask_groups(stories: list[dict]) -> list[list[int]] | None:
    """One call: which of these numbered headlines report the same news?"""
    lines = []
    for n, story in enumerate(stories, 1):
        hint = f" ({story['summary'][:110]})" if story["summary"] else ""
        lines.append(f"{n}. {story['title']}{hint}")
    data = chat_json(
        "You group news headlines from different outlets.",
        "These headlines come from different news sites, so several may be reporting the same news "
        "in different words: the same product launch or new feature, deal, lawsuit, study or report.\n\n"
        + "\n".join(lines)
        + "\n\nGroup the numbers of headlines that report the same news. Only group them when it is "
        "really the same announcement or event, not just the same company or topic. Leave out "
        'headlines that are not repeated. Reply in JSON like {"groups": [[1, 4], [2, 7, 9]]}, '
        'or {"groups": []} if nothing repeats.',
        GROUPS_SCHEMA,
        max_tokens=200,
    )
    if not data or not isinstance(data.get("groups"), list):
        return None
    return [g for g in data["groups"] if isinstance(g, list)]


def ask_gemma(story: dict) -> dict | None:
    user_prompt = (
        f"Headline: {story['title']}\n"
        f"Source: {story['source']}\n"
        f"Summary: {story['summary'][:900] or '(none, only the headline is available)'}\n\n"
        "Reply in JSON with:\n"
        '- "blurb": one or two short sentences, at most 40 words, talking to the reader as "you".\n'
        f'- "tag": one of {", ".join(TAGS)}.\n'
        '- "impact": 1 to 5, using the scale above.'
    )
    data = chat_json(SYSTEM_PROMPT, user_prompt, BLURB_SCHEMA, max_tokens=200)
    if not data:
        return None
    blurb = tidy_blurb(str(data.get("blurb", "")))
    if len(blurb) < 20:
        return None
    tag = data.get("tag") if data.get("tag") in TAGS else guess_tag(story)
    try:
        impact = max(1, min(5, int(data.get("impact", 3))))
    except (TypeError, ValueError):
        impact = 3
    return {"blurb": blurb, "tag": tag, "impact": impact}


def tidy_blurb(text: str, limit: int = 260) -> str:
    text = re.sub(r"\s+", " ", text).strip().strip('"')
    if len(text) <= limit:
        return text
    cut = text[:limit]
    end = max(cut.rfind(". "), cut.rfind("? "))
    return cut[: end + 1] if end > 60 else cut.rsplit(" ", 1)[0] + "…"


def guess_tag(story: dict) -> str:
    text = f"{story['title']} {story['summary']}".lower()
    checks = [
        ("Phones", r"iphones?|android|pixel|galaxy|phones?|smartphones?"),
        ("School", r"schools?|students?|teachers?|kids|teens?|homework|classrooms?"),
        ("Safety", r"scams?|fraud|deepfakes?|security|hack(ed|ers?)?|safety"),
        ("Privacy", r"privacy|personal data|tracking|surveillance"),
        ("Rules", r"laws?|bans?|banned|regulat\w*|courts?|lawsuits?|copyright"),
        ("Work", r"jobs?|workers?|workplace|hiring|layoffs?|employees?"),
        ("Money", r"prices?|subscriptions?|money|banks?|banking|payments?"),
        ("Health", r"health|doctors?|medical|patients?|hospitals?"),
        ("Search", r"search|google|browsers?|chrome"),
        ("Cars", r"cars?|driving|robotaxis?|waymo|tesla"),
        ("Home", r"home|tvs?|glasses|watch(es)?|speakers?"),
        ("Creative", r"music|videos?|images?|art|photos?"),
        ("Research", r"research|study|scientists?|models?"),
    ]
    for tag, pattern in checks:
        if re.search(rf"\b({pattern})\b", text):
            return tag
    return "Apps"


def fallback_blurb(story: dict) -> dict:
    summary = story["summary"]
    first = re.split(r"(?<=[.!?])\s", summary, maxsplit=1)[0] if summary else ""
    impact = 3 if story["score"] >= 6 else 2
    return {"blurb": tidy_blurb(first), "tag": guess_tag(story), "impact": impact}


# ---------------------------------------------------------------- main

# Which company a headline is mainly about, so one busy company can't take over the widget.
# AI product names win over platform names: "Your Apple Watch just got ChatGPT" is OpenAI news.
COMPANIES = {
    #             (AI products / the AI company,                 platforms and the rest)
    "OpenAI": (r"\b(openai|chatgpt|sora|gpt-?\d[\w.]*)\b", None),
    "Google": (r"\b(gemini|deepmind|gemma|notebooklm)\b", r"\b(google|pixel|android|chrome|youtube)\b"),
    "Anthropic": (r"\b(anthropic|claude)\b", None),
    "Meta": (r"\b(meta ai|llama|muse)\b", r"\b(meta|instagram|whatsapp|facebook)\b"),
    "Apple": (r"\b(siri|apple intelligence)\b", r"\b(apple|iphone|ipad|macos|ios)\b"),
    "Microsoft": (r"\b(copilot)\b", r"\b(microsoft|windows|bing)\b"),
    "xAI": (r"\b(xai|grok)\b", None),
    "Amazon": (r"\b(alexa)\b", r"\b(amazon|aws)\b"),
}


def main_company(title: str) -> str | None:
    """The company whose AI is named first in the headline; else the first company named."""
    for tier in (0, 1):
        best, best_pos = None, len(title) + 1
        for name, patterns in COMPANIES.items():
            pattern = patterns[tier]
            m = re.search(pattern, title, re.I) if pattern else None
            if m and m.start() < best_pos:
                best, best_pos = name, m.start()
        if best:
            return best
    return None


MAX_PER_COMPANY = 4


def with_variety(ranked: list[dict], count: int, max_per_company: int = MAX_PER_COMPANY) -> list[dict]:
    """Best stories first, but no more than max_per_company about any one company (unless short)."""
    picked, overflow, per_company = [], [], {}
    for story in ranked:
        company = main_company(story["title"])
        if company and per_company.get(company, 0) >= max_per_company:
            overflow.append(story)
            continue
        per_company[company] = per_company.get(company, 0) + 1
        picked.append(story)
    return (picked + overflow)[:count]


def next_scheduled_run(now: datetime) -> datetime:
    """First scheduled start after `now`, from NEWS_SCHEDULE_UTC ("minute hour,hour,...")."""
    minute_text, hours_text = NEWS_SCHEDULE_UTC.split()
    minute = int(minute_text)
    hours = sorted(int(h) for h in hours_text.split(","))
    for days_ahead in range(2):
        day = (now + timedelta(days=days_ahead)).replace(second=0, microsecond=0)
        for hour in hours:
            slot = day.replace(hour=hour, minute=minute)
            if slot > now:
                return slot
    return now + timedelta(hours=6)  # unreachable with a valid schedule


def main() -> int:
    log("Collecting stories")
    stories = collect_stories(max_age_hours=30)
    if len(stories) < MAX_ITEMS:
        log("Not much in the last 36 hours, widening to 4 days")
        stories = collect_stories(max_age_hours=96)
    if not stories:
        log("No stories at all (feeds down?). Leaving the old file alone.")
        return 0

    use_model = ollama_ready()
    started = time.monotonic()
    ranked = dedupe_and_rank(stories, use_model)[:CANDIDATES]
    log(f"{len(ranked)} candidates after dedupe ({_same_event_checks} same-event checks)")

    used_model = False
    for i, story in enumerate(ranked, 1):
        result = None
        cached = CACHE["blurbs"].get(story["url"]) if use_model else None
        if cached:
            result = {k: cached[k] for k in ("blurb", "tag", "impact")}
            _cache_hits["blurbs"] += 1
            used_model = True
            log(f"  [{i}/{len(ranked)}] saved  {story['title'][:70]}")
        elif use_model and time.monotonic() - started < MODEL_BUDGET_SECONDS:
            t0 = time.monotonic()
            result = ask_gemma(story)
            log(f"  [{i}/{len(ranked)}] {time.monotonic() - t0:.0f}s  {story['title'][:70]}")
            if result:
                log(f"        {result['impact']} {result['tag']}: {result['blurb']}")
                CACHE["blurbs"][story["url"]] = dict(result, at=cache_now())
            used_model = used_model or result is not None
        story.update(result or fallback_blurb(story))

    # Impact from the model counts most, then the everyday score.
    ranked.sort(key=lambda s: (s["impact"] * 3 + s["score"]), reverse=True)
    # Impact 1 = "mostly matters to companies or researchers": only used to fill empty slots
    worth_it = [s for s in ranked if s["impact"] >= 2]
    filler = [s for s in ranked if s["impact"] < 2]
    ranked = with_variety(worth_it, MAX_ITEMS)
    if len(ranked) < MAX_ITEMS and filler:
        extra = with_variety(filler, MAX_ITEMS - len(ranked))
        log(f"Only {len(ranked)} stories above impact 1, adding {len(extra)} impact-1 stories")
        ranked += extra
    items = [
        {
            "title": s["title"],
            "blurb": s["blurb"],
            "tag": s["tag"],
            "impact": s["impact"],
            "source": s["source"],
            "url": s["url"],
            "published": s["published"],
        }
        for s in ranked[:MAX_ITEMS]
    ]

    now = datetime.now(timezone.utc)
    out = {
        "updated": now.isoformat(timespec="seconds"),
        # The next scheduled start. GitHub never runs early but can run late, so the app says "after".
        "next_update": next_scheduled_run(now).isoformat(timespec="seconds"),
        "model": MODEL if used_model else "none",
        "items": items,
    }
    OUT_FILE.parent.mkdir(parents=True, exist_ok=True)
    OUT_FILE.write_text(json.dumps(out, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    log(f"Wrote {len(items)} stories to {OUT_FILE}")
    if use_model:
        save_cache(CACHE)
        log(f"Reused {_cache_hits['blurbs']} blurbs and {_cache_hits['same']} same-story answers from earlier runs")
    return 0


if __name__ == "__main__":
    sys.exit(main())
