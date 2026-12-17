# The News

A home screen widget that shows the day's AI news and what each story means for everyday life.

## How it works

1. **Update news** (`.github/workflows/news.yml`) runs about 6am, noon and 6pm Eastern.
   It pulls AI stories from a few news feeds, ranks them by how much they touch everyday
   life, and has a small Gemma 4 model (run through Ollama on the GitHub runner) write a
   plain "what this means for you" line for each one. The result goes into `data/news.json`.
2. **Build APK** (`.github/workflows/build.yml`) builds the Android app whenever the app code
   changes, and publishes it as a release you can download from your phone.
3. The **app and widget** download `data/news.json` every 30 minutes and show the top stories.
   Tap a story to open it, or tap the refresh arrow for a fresh copy.

## Private repo

While this repo is private, the widget needs a read-only token to see `news.json`:
GitHub → Settings → Developer settings → Fine-grained tokens → Generate. Give it access to
**only The-News**, with **Contents: Read-only**. Paste it into the app under "GitHub access".

If the repo is made public, no token is needed, and Actions minutes are unlimited.

## Tweaks

- Stories and blurbs: `pipeline/build_news.py` (feeds list, keyword weights, the prompt)
- Model: `GEMMA_MODEL` in `news.yml` (`gemma4:e4b-it-qat` writes better blurbs but is slower)
- Schedule: the `cron` line in `news.yml`
