"""Tamil words for FM Box: spoken messages, station names, and voice command parsing.

The voice command text comes from Google speech recognition (ta-IN), so it is Tamil script,
sometimes mixed with English words ("FM", "news"). Everything here is plain keyword matching,
so it is easy to add more words.
"""

import re
import time

# ---------------------------------------------------------------- spoken messages
SAY = {
    "hello": "வணக்கம். வானொலிக்கு அடுத்து, முந்தைய பொத்தான்கள். யூடியூப் அல்லது டிவிக்கு, அந்த பொத்தானை அழுத்திக்கொண்டே பேசுங்கள்.",
    "hold_to_speak": "யூடியூப் பொத்தானை அழுத்திக்கொண்டே, என்ன வேண்டும் என்று சொல்லுங்கள்.",
    "listening": "சொல்லுங்கள்",
    "searching": "தேடுகிறேன்",
    "not_heard": "சரியாக கேட்கவில்லை. மீண்டும் சொல்லுங்கள்.",
    "not_found": "கிடைக்கவில்லை. வேறு மாதிரி சொல்லுங்கள்.",
    "no_internet": "இணைய இணைப்பு இல்லை",
    "fm": "வானொலி",
    "tv": "தொலைக்காட்சி",
    "yt": "யூடியூப்",
    "off": "நிறுத்தப்பட்டது",
    "on": "இயங்குகிறது",
    "vol_up": "சத்தம் கூடியது",
    "vol_down": "சத்தம் குறைந்தது",
    "vol_max": "அதிகபட்ச சத்தம்",
    "mute": "ஒலி நிறுத்தம்",
    "unmute": "ஒலி மீண்டும்",
    "message_from_son": "உங்கள் மகனிடமிருந்து செய்தி",
    "wifi_setup": "இணையம் இல்லை. வைஃபை அமைப்பு முறை.",
}


def time_text():
    t = time.localtime()
    h = t.tm_hour % 12 or 12
    part = "காலை" if t.tm_hour < 12 else "மதியம்" if t.tm_hour < 16 else "மாலை" if t.tm_hour < 19 else "இரவு"
    return f"இப்போது {part} {h} மணி {t.tm_min} நிமிடம்"


# ---------------------------------------------------------------- FM station names
# City part of the station name -> Tamil words people say for it (first one is spoken)
CITY = {
    "tamil nadu": ["தமிழ்நாடு", "தமிழ் நாடு"],
    "chennai": ["சென்னை", "மெட்ராஸ்"],
    "coimbatore": ["கோயம்புத்தூர்", "கோவை"],
    "dharmapuri": ["தர்மபுரி"],
    "kodaikanal": ["கொடைக்கானல்"],
    "madurai": ["மதுரை"],
    "nagercoil": ["நாகர்கோவில்", "குமரி", "கன்னியாகுமரி"],
    "ooty": ["ஊட்டி", "உதகை"],
    "tiruchirappalli": ["திருச்சி", "திருச்சிராப்பள்ளி"],
    "tirunelveli": ["திருநெல்வேலி", "நெல்லை"],
    "tuticorin": ["தூத்துக்குடி"],
    "puducherry": ["புதுச்சேரி", "பாண்டிச்சேரி", "புதுவை"],
    "karaikal": ["காரைக்கால்"],
}
# Station type -> words
KIND = {
    "gold": ["கோல்ட்", "கோல்டு", "gold"],
    "rainbow": ["ரெயின்போ", "ரெயின்போ", "rainbow", "வானவில்"],
    "vb": ["விவித", "பாரதி", "vividh"],
    "fm": ["எஃப்எம்", "எஃப் எம்", "எப்எம்", "எப் எம்", "fm"],
}
FM_WORDS = ["வானொலி", "ரேடியோ", "radio", "ஆகாசவாணி", "ஆகாஷ்வாணி"] + KIND["fm"]


def station_tamil_name(name):
    """'Akashvani Madurai FM' -> 'மதுரை வானொலி எஃப் எம்' (spoken on station change)."""
    low = name.lower()
    city = next((v[0] for k, v in CITY.items() if k in low), "")
    if "gold" in low:
        kind = "எஃப் எம் கோல்ட்"
    elif "rainbow" in low:
        kind = "எஃப் எம் ரெயின்போ"
    elif low.startswith("vb "):
        kind = "விவித பாரதி"
    elif low.endswith(" fm"):
        kind = "வானொலி எஃப் எம்"
    else:
        kind = "வானொலி"
    return f"{city} {kind}".strip() if city else name


def match_station(text, stations):
    """Return index of the best FM station for the spoken text, or None."""
    t = text.lower()
    best, best_score = None, 0
    for i, s in enumerate(stations):
        low = s["name"].lower()
        score = 0
        for k, words in CITY.items():
            if k in low and any(w.lower() in t for w in words + [k]):
                score += 10
        for k, words in KIND.items():
            in_name = (k == "fm" and low.endswith(" fm")) or (k != "fm" and k in low) or (k == "vb" and low.startswith("vb "))
            said = any(w.lower() in t for w in words)
            if in_name and said:
                score += 9 if k in ("gold", "vb") else 3    # only one Gold / Vividh Bharati station
            elif in_name and not said:
                score -= 1          # prefer the plain station when type was not said
        if score > best_score:
            best, best_score = i, score
    return best if best_score >= 9 else None


# ---------------------------------------------------------------- TV channels
DEFAULT_TV = [
    # name, YouTube URL of the channel's live page, words people say
    {"name": "சன் நியூஸ்", "url": "https://www.youtube.com/@sunnewstamil/live", "words": ["சன்", "sun"]},
    {"name": "நியூஸ் 7 தமிழ்", "url": "https://www.youtube.com/@news7tamil/live", "words": ["நியூஸ் 7", "நியூஸ் செவன்", "news 7", "news7"]},
    {"name": "புதிய தலைமுறை", "url": "", "words": ["புதிய தலைமுறை", "தலைமுறை"]},
    {"name": "தந்தி டிவி", "url": "", "words": ["தந்தி", "thanthi"]},
    {"name": "டிடி தமிழ்", "url": "", "words": ["டிடி", "பொதிகை", "தூர்தர்ஷன்", "dd"]},
]
# Empty url = found by searching YouTube for "<name> live" at play time.
TV_WORDS = ["டிவி", "டீவி", "தொலைக்காட்சி", "tv", "செய்தி", "நியூஸ்", "news"]


def match_tv(text, channels):
    t = text.lower()
    for i, c in enumerate(channels):
        if any(w.lower() in t for w in c.get("words", [])) or c["name"].lower() in t:
            return i
    return None


# ---------------------------------------------------------------- commands
def has(t, words):
    return any(w in t for w in words)


def parse(text, fm_stations, tv_channels):
    """Turn spoken Tamil into an action.

    Returns one of:
      ("fm", index|None)   ("tv", index|None)   ("yt", query)
      ("cmd", "off"|"vol_up"|"vol_down"|"mute"|"time"|"what"|"next"|"prev")
    """
    t = re.sub(r"\s+", " ", text.lower()).strip()
    if not t:
        return None
    sound = has(t, ["சத்த", "சவுண்ட்", "வால்யூம்", "ஒலி", "volume", "sound"])
    if sound and has(t, ["கூட்டு", "அதிக", "ஏத்து", "ஏற்று", "பெருசு", "பெரிசு"]):
        return ("cmd", "vol_up")
    if sound and has(t, ["குறை", "கம்மி", "இறக்கு", "சின்ன"]):
        return ("cmd", "vol_down")
    if has(t, ["நேரம்", "மணி என்ன", "மணி எவ்வளவு", "டைம்", "time"]):
        return ("cmd", "time")
    if has(t, ["நிறுத்து", "நிறுத்திடு", "ஆஃப்", "ஆப் பண்ணு", "stop"]):
        return ("cmd", "off")
    if has(t, ["என்ன ஓடுது", "என்ன பாட்டு", "என்ன நிகழ்ச்சி", "எது ஓடுது"]):
        return ("cmd", "what")
    if has(t, ["அடுத்த", "next"]) and len(t) < 25:
        return ("cmd", "next")
    if has(t, ["முந்தைய", "பின்னால", "previous"]) and len(t) < 25:
        return ("cmd", "prev")

    if t.startswith(("யூடியூப்", "youtube")):
        q = re.sub(r"^(யூடியூப்|youtube)(ல|இல்|ில்)?\s*", "", t).strip()
        return ("yt", q) if q else ("yt", None)

    tv_i = match_tv(t, tv_channels)
    if tv_i is not None:
        return ("tv", tv_i)
    fm_i = match_station(t, fm_stations)
    if fm_i is not None:
        return ("fm", fm_i)
    if has(t, FM_WORDS) and len(t) < 20:
        return ("fm", None)          # "radio" alone: go back to FM
    if has(t, TV_WORDS) and len(t) < 20:
        return ("tv", None)

    q = re.sub(r"\s*(போட்டு விடு|போடுங்க|போடு|வையுங்க|கேக்கணும்|கேட்கணும்|வேணும்|வேண்டும்)\s*$", "", t).strip()
    return ("yt", q or t)            # anything else: search YouTube
