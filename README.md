<div align="center">

# Voice Pilot

**Talk to your Android phone. It does the rest.**

Say what you want. A glowing cursor moves across your screen and does it: taps, types, scrolls, opens apps, sends messages, draws. You watch every step and can stop it with one word.

[**Download the APK**](../../releases/latest) · Android 12+ · Free and open source · Powered by Claude

https://github.com/user-attachments/assets/5e7cc162-9204-47e9-bd84-32006459f7b8

<sub>Real screen recording on a clean phone, no edits but the 8× part. What was said is shown as captions.</sub>

</div>

---

## Say things like

| You say | Pilot does |
|---|---|
| "Pilot, open WhatsApp and tell Sam I'm running late" | Opens the chat, types it, sends it |
| "Pilot, scroll" · "Pilot, keep scrolling" · "Stop" | Scrolls the page you're on, hands-free |
| "Pilot, brightness 30" · "Pilot, volume up" | Done instantly, no AI needed |
| "Pilot, set an alarm for 6:45" | Sets it in your clock app |
| "Pilot, draw a Porsche 911" | Draws it live over your screen |
| "Pilot, what's on my screen?" | Reads it and tells you |
| "Shut up" · "I'm not talking to you" | Goes quiet and waits for its name |

**Start with "Pilot".** It knows at once you mean it and acts straight away. Without the name it tries to work out whether you're talking to it, which is slower and sometimes wrong. "Stop" works any time, name or not.

## Install in 3 minutes

1. **Download** the APK from [Releases](../../releases/latest) on your phone and open it. Allow your browser to install apps if asked.
2. **Turn it on.** Open Pilot and tap the bar at the bottom. Android opens Accessibility settings: switch on **Voice Pilot**.
   Greyed out? Go to Settings › Apps › Voice Pilot › ⋮ (top right) › **Allow restricted settings**, then try again.
3. **Add your key.** Create a Claude API key at [console.anthropic.com](https://console.anthropic.com/settings/keys). In Pilot, tap **Claude key** and paste it.
4. **Tap the bar and say "Pilot, open the camera".**

The first start downloads a free backup speech model (about 210 MB) once.

<div align="center">
<img src="docs/act-scroll.png" width="200" alt="Pilot scrolling a Wikipedia article hands-free"> &nbsp; <img src="docs/act-draw.png" width="200" alt="Pilot drawing a sports car on the screen"> &nbsp; <img src="docs/home-light.png" width="200" alt="Home screen, light"> &nbsp; <img src="docs/home-dark.png" width="200" alt="Home screen, dark">
</div>

## What it costs

The app is free. Claude is pay-as-you-go: you pay Anthropic for what you use, on your own key. Pilot keeps it low: simple commands (scroll, volume, open app) never call Claude at all, and most steps run on Claude's fastest, cheapest model.

## Privacy

- Your API key stays on your phone. It is only ever sent to Anthropic.
- Speech is turned into text on your phone by Android's own recogniser, or by Whisper running locally.
- When Pilot does a task, it sends the screen's text, and a screenshot only when it needs to see pixels, to Anthropic. Nothing goes anywhere else. There is no server, no account and no tracking.
- When you're dictating into another app (a chat, a search box), Pilot sees the words land there and stays out of it.

## How it works

```
mic ─► voice detection ─► speech-to-text ─► "is this for me?" ─┬─► instant command (on the phone, ~0 ms)
                                                                └─► Claude ─► tap / type / scroll / draw ─► repeat until done
```

Pilot is an Android accessibility service. It reads the screen as text, asks Claude for the next step while Claude is still writing, and acts on each step as it arrives. Tasks it has done before are replayed from a local cache without asking Claude again.

## Develop

Needs JDK 17 or newer and the Android SDK (platform 35). Turn on wireless or USB debugging on your phone, then:

```sh
git clone https://github.com/ekundayo-ab/voice-pilot.git && cd voice-pilot
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

Drive it from your computer, without talking (only adb can send these):

```sh
door() { adb shell am broadcast -n app.voicepilot/.TestDoor "$@"; }
door -a log --ez on true                # copy Pilot's log to logcat
door -a start                           # same as tapping the bar
door -a hear --es text "'open gallery'" # as if you said it
adb logcat -s VoicePilot                # what it heard, decided and did, with timings
```

`make emu-sound` starts a clean test emulator with sound and Pilot set up (`STOP=1` shuts it down); paste your key in the app. On it, `door -a hear-audio --es file x.wav` plays a recorded sentence (16 kHz mono WAV in Pilot's files folder) as if spoken.

| File | Does |
|---|---|
| `Ears`, `GoogleSpeech` | Microphone, voice detection, speech-to-text |
| `Attention` | Is this for me? Stop, wake word, instant or Claude |
| `Instant` | Commands done on the phone with no AI |
| `Agent` | The Claude loop: tools, prompt, model choice |
| `PilotService`, `Overlay` | Reads the screen, taps and types, draws the cursor and bubble |
| `Mouth` | Spoken replies; stops when you talk over it |
| `MainActivity` | The home screen |

Found a bug? Open an issue with your phone model, what you said, and the log lines from that moment.

## Limits

- English and German.
- arm64 phones only (nearly every phone since 2017).
- Banking and some work apps block accessibility services; Pilot can't operate those.
- It's early. It will sometimes misread a screen or misjudge whether you're talking to it. Say "stop" and it stops.

## License

[AGPL-3.0](LICENSE). Use it, change it, share it. If you ship a modified version, share your changes too.
