package app.voicepilot;

import android.content.Context;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.os.Handler;
import android.os.Looper;
import java.util.List;

/**
 * Knows, for free, when another app is using the microphone: dictating into Claude or WhatsApp, the
 * keyboard's voice typing, a call, a voice note. Then you are talking to that app, not to Pilot.
 * Android tells us the moment any recording starts or stops; no AI and no extra listening involved.
 */
final class OtherMic {
    private static final long GRACE_MS = 2500; // dictation often ends just before our sentence does
    static volatile int ownSession = -1;       // Pilot's own mic recording, which doesn't count
    private static volatile boolean recording;
    private static volatile long lastSeen;
    private static int lastCount = -1;

    static void watch(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        update(am.getActiveRecordingConfigurations());
        am.registerAudioRecordingCallback(new AudioManager.AudioRecordingCallback() {
            @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) { update(configs); }
        }, new Handler(Looper.getMainLooper()));
    }

    private static void update(List<AudioRecordingConfiguration> configs) {
        boolean other = false;
        for (AudioRecordingConfiguration c : configs) if (c.getClientAudioSessionId() != ownSession) other = true;
        if (configs.size() != lastCount) Trace.log("mic users: " + configs.size() + (other ? " (another app)" : " (just Pilot)"));
        lastCount = configs.size();
        if (other != recording) Trace.log(other ? "another app is listening: Pilot steps back" : "other app stopped listening");
        if (other || recording) lastSeen = System.currentTimeMillis();
        recording = other;
    }

    /** True while another app records, or did a moment ago. */
    static boolean busy() { return recording || System.currentTimeMillis() - lastSeen < GRACE_MS; }

    private OtherMic() {}
}
