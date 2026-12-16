package app.voicepilot;

import android.content.Context;

/** The language Voice Pilot listens for and answers in, picked in the app, independent of the phone's language. */
enum Language {
    ENGLISH("en", "English", "Listening. Just talk to me, or say \"Pilot\".", "Thinking…", "Planning the drawing…", "Stopped.",
            "Add your Claude API key in the Voice Pilot app first."),
    GERMAN("de", "Deutsch", "Ich höre zu. Sprich einfach mit mir, oder sag \"Pilot\".", "Ich denke…", "Ich plane die Zeichnung…", "Gestoppt.",
            "Trag zuerst deinen Claude-API-Schlüssel in der Voice-Pilot-App ein.");

    /** whisper: language code for the speech model. */
    final String whisper, label, ready, thinking, drawing, stopped, noKey;

    Language(String whisper, String label, String ready, String thinking, String drawing, String stopped, String noKey) {
        this.whisper = whisper; this.label = label; this.ready = ready;
        this.thinking = thinking; this.drawing = drawing; this.stopped = stopped; this.noKey = noKey;
    }

    private static final String PREFS = "settings", KEY = "language";

    static Language current(Context ctx) {
        return valueOf(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, ENGLISH.name()));
    }

    static void set(Context ctx, Language lang) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, lang.name()).apply();
    }
}
