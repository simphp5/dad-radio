"""Tamil speech for FM Box: record the mic, speech-to-text, text-to-speech.

Engines (set "speech" in config.json):
  "google_key": "<Google Cloud API key>"   -> official Google Cloud Speech-to-Text + Text-to-Speech
                                              (free tier covers a family's use; card needed on the account)
  no key                                   -> free unofficial Google endpoints (SpeechRecognition + gTTS);
                                              fine to start with, may stop working any day.
  last fallback for voice output           -> espeak-ng Tamil (robotic, but offline).
"""

import base64
import hashlib
import json
import os
import subprocess
import urllib.request

CACHE_DIR = os.path.join(os.environ.get("FMBOX_DATA", "/var/lib/fmbox"), "tts-cache")
REC_PATH = "/tmp/fmbox-rec.wav"


def log(*a):
    print("[speech]", *a, flush=True)


class Speech:
    def __init__(self, cfg):
        s = cfg.get("speech", {})
        self.key = s.get("google_key", "")
        self.voice = s.get("voice", "ta-IN-Wavenet-A")
        self.mic = s.get("mic_device", "default")
        self.rec = None
        os.makedirs(CACHE_DIR, exist_ok=True)

    # ----- recording (push-to-talk)
    def start_recording(self):
        self.stop_recording()
        self.rec = subprocess.Popen(["arecord", "-q", "-D", self.mic, "-f", "S16_LE", "-r", "16000",
                                     "-c", "1", "-d", "15", REC_PATH])

    def stop_recording(self):
        """Returns seconds recorded (0 if nothing)."""
        if not self.rec:
            return 0
        self.rec.terminate()
        try:
            self.rec.wait(3)
        except subprocess.TimeoutExpired:
            self.rec.kill()
        self.rec = None
        try:
            return max(0, (os.path.getsize(REC_PATH) - 44) / 32000)
        except OSError:
            return 0

    # ----- speech to text
    def recognize(self, path=REC_PATH):
        try:
            if self.key:
                return self._recognize_cloud(path)
            return self._recognize_free(path)
        except Exception as e:
            log("recognize failed:", e)
            return ""

    def _recognize_cloud(self, path):
        with open(path, "rb") as f:
            audio = base64.b64encode(f.read()[44:]).decode()      # strip WAV header -> raw LINEAR16
        body = {"config": {"encoding": "LINEAR16", "sampleRateHertz": 16000, "languageCode": "ta-IN",
                           "alternativeLanguageCodes": ["en-IN"], "enableAutomaticPunctuation": False},
                "audio": {"content": audio}}
        req = urllib.request.Request(
            f"https://speech.googleapis.com/v1p1beta1/speech:recognize?key={self.key}",
            data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=20) as r:
            res = json.loads(r.read())
        text = " ".join(x["alternatives"][0]["transcript"] for x in res.get("results", []))
        log("heard:", text)
        return text.strip()

    def _recognize_free(self, path):
        import speech_recognition as sr
        rec = sr.Recognizer()
        with sr.AudioFile(path) as src:
            audio = rec.record(src)
        try:
            text = rec.recognize_google(audio, language="ta-IN")
        except sr.UnknownValueError:
            text = ""
        log("heard:", text)
        return text.strip()

    # ----- text to speech (cached, so common phrases cost nothing and play instantly)
    def tts(self, text):
        """Return path of an audio file saying `text`, or None."""
        h = hashlib.sha1(f"{self.voice}|{text}".encode()).hexdigest()[:16]
        path = os.path.join(CACHE_DIR, h + ".mp3")
        if os.path.exists(path):
            return path
        for fn in (self._tts_cloud, self._tts_free, self._tts_espeak):
            try:
                out = fn(text, path)
                if out:
                    return out
            except Exception as e:
                log(fn.__name__, "failed:", e)
        return None

    def _tts_cloud(self, text, path):
        if not self.key:
            return None
        body = {"input": {"text": text},
                "voice": {"languageCode": "ta-IN", "name": self.voice},
                "audioConfig": {"audioEncoding": "MP3", "speakingRate": 0.95}}
        req = urllib.request.Request(
            f"https://texttospeech.googleapis.com/v1/text:synthesize?key={self.key}",
            data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=15) as r:
            audio = base64.b64decode(json.loads(r.read())["audioContent"])
        with open(path, "wb") as f:
            f.write(audio)
        return path

    def _tts_free(self, text, path):
        from gtts import gTTS
        gTTS(text, lang="ta").save(path)
        return path

    def _tts_espeak(self, text, path):
        wav = path.replace(".mp3", ".wav")
        subprocess.run(["espeak-ng", "-v", "ta", "-s", "140", "-w", wav, text],
                       check=True, timeout=10, capture_output=True)
        return wav
