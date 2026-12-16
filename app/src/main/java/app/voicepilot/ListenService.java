package app.voicepilot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import java.util.function.Consumer;

/**
 * Always on until stopped: hears everything (Ears), decides what is meant for it (Attention), and hands
 * requests to Claude (Agent). Shows a permanent notification with a Stop button, and keeps the screen on.
 */
public class ListenService extends Service implements Ears.Listener {
    static volatile boolean running;

    private static final String CHANNEL = "listening";
    private static final String ACTION_STOP = "app.voicepilot.STOP";
    private static final int NOTIFICATION_ID = 1;
    private static final int HEARD_MS = 3000;
    private static final int NO_WORDS_MS = 4000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock screenOn;
    private Ears ears;
    private Attention attention;
    static volatile ListenService current; // for TestDoor

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Crash.install(this);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Listening", NotificationManager.IMPORTANCE_LOW));
        startForeground(NOTIFICATION_ID, notification("Listening…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        if (running) return START_STICKY;
        running = true;

        // Deprecated, but still the only way for a background service to keep the screen on.
        screenOn = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "voicepilot:screen");
        screenOn.acquire();
        attention = new Attention(this);
        current = this;
        Mouth.start(this);
        OtherMic.watch(this);
        pilot(PilotService::showOverlay);
        new Thread(this::startEars).start();
        return START_STICKY;
    }

    /** Background thread: get the models (download once, ~210 MB), then listen. */
    private void startEars() {
        Language lang = Language.current(this);
        try {
            SpeechModels models = SpeechModels.get(getFilesDir(),
                    p -> pilot(s -> s.show("Downloading the free speech model (one time, ~210 MB)… " + p + "%")));
            if (!running) return;
            ears = new Ears(this, models, lang.whisper, this);
            ears.start();
            say(lang.ready);
        } catch (Exception e) {
            say("Could not get the speech model. Check your internet and start again. (" + e.getMessage() + ")");
        }
    }

    // Instant feedback: green while someone speaks, back to blue after (unless Claude is busy).
    @Override
    public void onSpeaking(boolean speaking) {
        voiced = speaking;
        if (Mouth.busy()) return; // that's Pilot's own voice (unless it gets interrupted: see Mouth.listen)
        if (!speaking) { PilotService p = PilotService.instance; if (p != null) p.setLevel(0); }
        if (!Agent.isRunning()) pilot(p -> p.setState(speaking ? Overlay.State.LISTENING : Overlay.State.IDLE));
        if (speaking) Agent.warmUp(this); // open the connection to Claude while you are still talking
        // Instant proof it hears you. Skipped while media plays, or every lyric would flash it.
        if (mediaPlaying()) return;
        if (speaking) pilot(p -> p.show("Listening…"));
        else pilot(p -> p.say("…", NO_WORDS_MS)); // writing it down; disappears if it was only noise
    }

    private boolean mediaPlaying() { return getSystemService(android.media.AudioManager.class).isMusicActive(); }

    private volatile boolean voiced; // only animate the glow for speech, not room noise

    @Override
    public void onLevel(float level) {
        Mouth.listen(level, voiced);
        if (voiced || level == 0) { PilotService p = PilotService.instance; if (p != null) p.setLevel(voiced ? level : 0); }
    }

    @Override
    public void onPartial(String text) {
        attention.hearPartial(text);
        if (Mouth.busy()) { Mouth.heardWhileTalking(text); return; }
        if (!mediaPlaying()) pilot(p -> p.show("“" + text + "…”"));
    }

    private void notify(String text) {
        main.post(() -> { if (running) getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(text)); });
    }

    @Override
    public void onSentence(String text) {
        if (gone) return; // ears of an old, stopped listener can still deliver a sentence
        // "Stop" / "shut up" always get through, whatever Pilot is doing.
        if (Attention.urgent(text)) { attention.hear(text); return; }
        if (Mouth.busy()) {
            // Echo of Pilot's own words: drop it. Anything else is you talking over it: stop and listen.
            if (Mouth.isEcho(text)) { Trace.log("ignored own voice: " + text); return; }
            Mouth.hush();
            Trace.log("you spoke while I talked: listening to you");
        }
        if (Mouth.recentEcho(text)) { Trace.log("ignored my own voice (after I stopped): " + text); return; }
        // Another app using the mic is only logged for now: on some phones Pilot's own recogniser looks like one.
        if (OtherMic.busy()) Trace.log("another app had the mic (not ignoring): " + text);
        if (Mouth.resumeIfJustListening(this, text)) return; // "mm-hm": it carries on
        if (!mediaPlaying() || Agent.isWaitingForAnswer()) pilot(p -> p.say("“" + text + "”", HEARD_MS));
        attention.hear(text);
    }

    private void pilot(Consumer<PilotService> action) {
        main.post(() -> { if (PilotService.instance != null) action.accept(PilotService.instance); });
    }

    private void say(String text) {
        main.post(() -> {
            if (PilotService.instance != null) PilotService.instance.say(text);
            if (running) getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(text));
        });
    }

    private Notification notification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, ListenService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Voice Pilot")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
    }

    private volatile boolean gone;

    @Override
    public void onDestroy() {
        gone = true;
        running = false;
        main.removeCallbacksAndMessages(null);
        Agent.stop();
        if (ears != null) ears.stop();
        current = null;
        if (attention != null) attention.shutdown();
        Mouth.stop();
        if (screenOn != null) screenOn.release();
        if (PilotService.instance != null) { PilotService.instance.stopAutoScroll(); PilotService.instance.hideOverlay(); }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
