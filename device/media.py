"""YouTube search and TV live lookup with yt-dlp.

Playback itself is done by mpv, which calls yt-dlp to open YouTube links.
yt-dlp must be kept up to date (setup.sh installs a daily update), because YouTube changes often.
Note: playing YouTube outside YouTube's own apps is against YouTube's terms of service.
For personal family use the risk is low, but it can break without warning.
"""

import json
import subprocess


def log(*a):
    print("[media]", *a, flush=True)


def _ytdlp(args, timeout=40):
    r = subprocess.run(["yt-dlp", "--no-warnings", *args], capture_output=True, text=True, timeout=timeout)
    return [json.loads(l) for l in r.stdout.splitlines() if l.startswith("{")]


def youtube_search(query, n=8):
    """Return [{'title', 'url', 'duration'}] for a search, skipping very short clips."""
    try:
        items = _ytdlp(["--flat-playlist", "-j", f"ytsearch{n}:{query}"])
    except Exception as e:
        log("search failed:", e)
        return []
    out = []
    for it in items:
        vid = it.get("id")
        if not vid:
            continue
        dur = it.get("duration") or 0
        if 0 < dur < 60:            # skip shorts
            continue
        out.append({"title": it.get("title", ""), "url": f"https://www.youtube.com/watch?v={vid}",
                    "duration": dur, "live": it.get("live_status") == "is_live"})
    log(f"search '{query}': {len(out)} results")
    return out


def find_live(name):
    """Find a running live stream for a TV channel name. Returns a watch URL or None."""
    try:
        items = _ytdlp(["--flat-playlist", "-j", f"ytsearch10:{name} live"])
    except Exception as e:
        log("live search failed:", e)
        return None
    items = [it for it in items if it.get("id")]
    live = [it for it in items if it.get("live_status") == "is_live"]
    if not live:   # flat results do not always carry live_status; fall back to the title
        live = [it for it in items if any(w in (it.get("title") or "").lower() for w in ("live", "லைவ்", "நேரலை"))]
    return f"https://www.youtube.com/watch?v={live[0]['id']}" if live else None
