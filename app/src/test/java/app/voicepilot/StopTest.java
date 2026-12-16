package app.voicepilot;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** "Stop" must always stop, however it is said: it is the user's brake. */
public class StopTest {
    @Test public void stopsHoweverItIsSaid() {
        for (String s : new String[] {"Okay, stop.", "Stop, stop, stop.", "stop scrolling", "Pilot stop", "pause",
                "Pause the video.", "and then he said we should go pause", "stop it now", "Stopp!", "hör auf",
                "wait stop", "ok pause", "cancel", "that's enough", "and the water keeps moving through the valley pores"})
            assertTrue(s, Attention.isStop(s));
    }

    @Test public void tasksAndLyricsAreNotStops() {
        for (String s : new String[] {"don't stop me now", "I can't stop", "stop the alarm", "pause the timer",
                "Pilot, stop the timer", "stop by the store", "open YouTube", "scroll faster", "is this good enough",
                "the bus stop is near"})
            assertFalse(s, Attention.isStop(s));
    }
}
