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
MAX_ITEMS = int(os.environ.get("MAX_ITEMS", "8"))
CANDIDATES = int(os.environ.get("CANDIDATES", "12"))
MODEL_BUDGET_SECONDS = int(os.environ.get("MODEL_BUDGET_SECONDS", str(25 * 60)))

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
        kept = 0
        for entry in feed.entries[:40]:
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
        log(f"  {source}: {kept} stories")
    return stories


# ---------------------------------------------------------------- ranking

def words(title: str) -> set[str]:
    return {w for w in re.findall(r"[a-z0-9]+", title.lower()) if len(w) > 2}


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
    age_hours = (datetime.now(timezone.utc) - datetime.fromisoformat(story["published"])).total_seconds() / 3600
    score += max(0.0, 3.0 - age_hours / 8)  # fresher is better
    return score


def dedupe_and_rank(stories: list[dict]) -> list[dict]:
    for story in stories:
        story["score"] = everyday_score(story)
        story["_words"] = words(story["title"])
        story["also_covered"] = 0

    ranked = sorted(stories, key=lambda s: s["score"], reverse=True)
    unique: list[dict] = []
    for story in ranked:
        twin = None
        for kept in unique:
            union = story["_words"] | kept["_words"]
            if union and len(story["_words"] & kept["_words"]) / len(union) >= 0.5:
                twin = kept
                break
        if twin:
            twin["also_covered"] += 1
            if not twin["summary"] and story["summary"]:
                twin["summary"] = story["summary"]
        else:
            unique.append(story)

    # A story several outlets are covering is probably a big deal.
    for story in unique:
        story["score"] += min(story["also_covered"], 3) * 1.5
    unique.sort(key=lambda s: s["score"], reverse=True)
    return unique


# ---------------------------------------------------------------- Gemma

SYSTEM_PROMPT = (
    "You explain AI news to busy people who are not technical. "
    "For each story, say in plain words what it changes for an ordinary person: "
    "their phone, apps, job, money, privacy, safety, school, health, shopping or home. "
    "Be concrete and honest. If it doesn't change much for regular people yet, say so plainly. "
    "No hype, no jargon, no exclamation marks, and never add facts that aren't in the story."
)

RESPONSE_SCHEMA = {
    "type": "object",
    "properties": {
        "blurb": {"type": "string"},
        "tag": {"type": "string", "enum": TAGS},
        "impact": {"type": "integer", "minimum": 1, "maximum": 5},
    },
    "required": ["blurb", "tag", "impact"],
}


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


_think_supported = True


def ask_gemma(story: dict) -> dict | None:
    global _think_supported
    user_prompt = (
        f"Headline: {story['title']}\n"
        f"Source: {story['source']}\n"
        f"Summary: {story['summary'][:900] or '(no summary, use the headline)'}\n\n"
        "Reply in JSON with:\n"
        '- "blurb": one or two short sentences, at most 40 words, talking to the reader as "you", '
        "about what this means for their everyday life.\n"
        f'- "tag": one of {", ".join(TAGS)}.\n'
        '- "impact": 1 to 5, how much this changes everyday life for a typical person soon '
        "(5 = lots of people will notice it this month, 1 = mostly matters to companies or researchers)."
    )
    payload = {
        "model": MODEL,
        "stream": False,
        "format": RESPONSE_SCHEMA,
        "options": {"temperature": 0.3, "num_ctx": 2048, "num_predict": 220},
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": user_prompt},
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
            return ask_gemma(story)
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
        data = json.loads(match.group(0))
    except json.JSONDecodeError:
        log(f"  ! bad JSON in reply: {content[:120]}")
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

def main() -> int:
    log("Collecting stories")
    stories = collect_stories(max_age_hours=36)
    if len(stories) < MAX_ITEMS:
        log("Not much in the last 36 hours, widening to 4 days")
        stories = collect_stories(max_age_hours=96)
    if not stories:
        log("No stories at all (feeds down?). Leaving the old file alone.")
        return 0

    ranked = dedupe_and_rank(stories)[:CANDIDATES]
    log(f"{len(ranked)} candidates after dedupe")

    use_model = ollama_ready()
    started = time.monotonic()
    used_model = False
    for i, story in enumerate(ranked, 1):
        result = None
        if use_model and time.monotonic() - started < MODEL_BUDGET_SECONDS:
            t0 = time.monotonic()
            result = ask_gemma(story)
            log(f"  [{i}/{len(ranked)}] {time.monotonic() - t0:.0f}s  {story['title'][:70]}")
            used_model = used_model or result is not None
        story.update(result or fallback_blurb(story))

    # Impact from the model counts most, then the everyday score.
    ranked.sort(key=lambda s: (s["impact"] * 3 + s["score"]), reverse=True)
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

    out = {
        "updated": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "model": MODEL if used_model else "none",
        "items": items,
    }
    OUT_FILE.parent.mkdir(parents=True, exist_ok=True)
    OUT_FILE.write_text(json.dumps(out, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    log(f"Wrote {len(items)} stories to {OUT_FILE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
