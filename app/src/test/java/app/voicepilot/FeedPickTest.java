package app.voicepilot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.Test;

public class FeedPickTest {
    @Test public void onlyNumberedLinesAreSpoken() {
        // What the picker really answered once: notes about skipped posts and a self-correction, all read aloud.
        String answer = "1: Epic's AI vision sent Take-Two's stock crashing.\n"
            + "Post 2 is about Bayern Munich, not AI.\n"
            + "Post 3 is a GTA 6 fan asking what else we don't know, not AI.\n"
            + "Wait, let me correct that to match the required format exactly.\n"
            + "4) \"Nvidia's CEO says every company will run AI agents.\"\n"
            + "2: This one is not about AI.\n"
            + "9: out of range";
        Map<Integer, String> p = Agent.picks(answer, 5);
        assertEquals(2, p.size());
        assertEquals("Epic's AI vision sent Take-Two's stock crashing.", p.get(1));
        assertEquals("Nvidia's CEO says every company will run AI agents.", p.get(4));
        assertTrue(Agent.picks("NONE", 3).isEmpty());
    }

    @Test public void aPostScrolledHalfOffIsStillTheSamePost() {
        String full = "r/gaming · 3h Epic's AI vision for game development sent Take-Two's stock crashing 2.4k 310 comments";
        String cut = "Epic's AI vision for game development sent Take-Two's stock crashing 2.4k";
        assertTrue(Agent.alreadyRead(List.of(full), cut));
        assertFalse(Agent.alreadyRead(List.of(full), "r/soccer · 1h Bayern Munich sign a new striker for the spring"));
    }
}
