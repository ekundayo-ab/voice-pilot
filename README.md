<div align="center">

# Voice Pilot

### Your whole phone, by voice.

Say it. A glowing cursor flies across your screen and does it: taps, types, scrolls, sends, draws.<br>
You watch every move. Say "stop" and it stops.

[**⬇ Download for Android**](../../releases/latest) · free · open source · runs on your own Claude key

https://github.com/user-attachments/assets/1e0ebd64-c3fd-452a-aae5-3333198471df

<sub>Sound on. Six real takes on a test phone; a computer voice gives the commands. Waiting is sped up only where the badge says so.</sub>

</div>

## Just say it

| You say | Pilot |
|---|---|
| "Pilot, find the address in Anna's last message and take me there" | Reads her message, finds the address, starts directions |
| "Pilot, tell Sam I'm ten minutes late" | Finds Sam, types it, asks "Send it to Sam?", sends on "yes" |
| "Pilot, add dentist Thursday at 3 pm" | Puts it in your calendar with a reminder, then shows it there, in about 3 s |
| "Pilot, take me to the nearest pharmacy" | Starts turn-by-turn directions in one step |
| "Pilot, read me anything about AI" | Scrolls your feed by itself and reads out what matches, until "stop" |
| "Pilot, what's in this picture?" | Looks at your screen and tells you, out loud |
| "Pilot, turn on dark mode" | Finds the switch in Settings and flips it |
| "Pilot, remind me at 6 to call the doctor" | Sets the alarm, labelled |
| "Pilot, brightness 30" · "Pilot, go home" | Instant: done on the phone, no AI |
| "Pilot, draw a red sports car" | Draws it live over your screen |
| "Shut up" · "I'm not talking to you" | Goes quiet until you say its name |

Start with **"Pilot"** and it acts at once. "Stop" works any time.

<div align="center">
<img src="docs/do-message.png" width="190" alt="Pilot asking &quot;Send it to Sam?&quot; in the chat, the text already typed"> <img src="docs/do-calendar.png" width="190" alt="The calendar Pilot opened, with the new event Dentist on Thursday at 3 PM"> <img src="docs/do-directions.png" width="190" alt="Turn-by-turn directions to the nearest pharmacy, started by Pilot"> <img src="docs/do-feed.png" width="190" alt="Pilot reading an AI post aloud while scrolling Reddit">
</div>

## Why it feels different

- **You see everything.** Every tap happens in front of you, with a cursor and a one-line note. Nothing runs behind your back.
- **It's quick.** Simple commands run on the phone in milliseconds. Tasks it has done before replay from memory.
- **It's yours.** No account, no server, no tracking. Your phone, your key.

## Install in 3 minutes

1. **Download** the APK from [Releases](../../releases/latest) on your phone and open it. Allow your browser to install apps if asked.
2. **Turn it on.** Open Pilot and tap the bar at the bottom. Android opens Accessibility settings: switch on **Voice Pilot**.
   Greyed out? Go to Settings › Apps › Voice Pilot › ⋮ (top right) › **Allow restricted settings**, then try again.
3. **Add your key.** Create a Claude API key at [console.anthropic.com](https://console.anthropic.com/settings/keys). In Pilot, tap **Claude key** and paste it.
4. **Tap the bar and say "Pilot, open the camera".**

The first start downloads a free backup speech model (about 210 MB) once.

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
