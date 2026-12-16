<div align="center">

# Voice Pilot

**Talk to your Android phone. It does the rest.**

Say what you want. A glowing cursor moves across your screen and does it: taps, types, scrolls, opens apps, sends messages, draws. You watch every step and can stop it with one word.

[**Download the APK**](../../releases/latest) · Android 12+ · Free and open source · Powered by Claude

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
<img src="docs/home-dark.png" width="260" alt="Home screen, dark"> &nbsp; <img src="docs/home-light.png" width="260" alt="Home screen, light">
</div>

## What it costs

The app is free. Claude is pay-as-you-go: you pay Anthropic for what you use, on your own key. Pilot keeps it low: simple commands (scroll, volume, open app) never call Claude at all, and most steps run on Claude's fastest, cheapest model.

## Privacy

- Your API key stays on your phone. It is only ever sent to Anthropic.
- Speech is turned into text on your phone by Android's own recogniser, or by Whisper running locally.
- When Pilot does a task, it sends the screen's text, and a screenshot only when it needs to see pixels, to Anthropic. Nothing goes anywhere else. There is no server, no account and no tracking.
- When another app is using the microphone, or you're dictating into another app, Pilot ignores what it hears.

## How it works

```
mic ─► voice detection ─► speech-to-text ─► "is this for me?" ─┬─► instant command (on the phone, ~0 ms)
                                                                └─► Claude ─► tap / type / scroll / draw ─► repeat until done
```

Pilot is an Android accessibility service. It reads the screen as text, asks Claude for the next step while Claude is still writing, and acts on each step as it arrives. Tasks it has done before are replayed from a local cache without asking Claude again.

## Build it yourself

Needs JDK 17 and the Android SDK (platform 35).

```sh
git clone https://github.com/ekundayo-ab/voice-pilot.git
cd voice-pilot
./gradlew assembleRelease   # → app/build/outputs/apk/release/app-release.apk
```

## Limits

- English and German.
- arm64 phones only (nearly every phone since 2017).
- Banking and some work apps block accessibility services; Pilot can't operate those.
- It's early. It will sometimes misread a screen or misjudge whether you're talking to it. Say "stop" and it stops.

## License

[AGPL-3.0](LICENSE). Use it, change it, share it. If you ship a modified version, share your changes too.
