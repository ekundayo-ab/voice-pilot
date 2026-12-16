package app.voicepilot;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class FeedHomeTest {
    private static final String ASK = "Pilot, open Reddit and read me anything about AI.";

    @Test public void searchLinksGoToTheFrontPage() {
        assertEquals("https://www.reddit.com/", Agent.feedHome(ASK, "https://www.reddit.com/search/?q=AI"));
        assertEquals("https://x.com/", Agent.feedHome(ASK, "https://x.com/search?q=AI&src=typed_query"));
        assertEquals("https://news.ycombinator.com/", Agent.feedHome(ASK, "https://news.ycombinator.com/?q=AI"));
    }

    @Test public void topicLosesTheScreenHeader() {
        assertEquals("AI", Agent.cleanTopic("AIScreen 540x1200 px. Elements: #1"));
        assertEquals("AI", Agent.cleanTopic("AI\nmore"));
        assertEquals("climate change", Agent.cleanTopic("climate change"));
    }

    @Test public void otherLinksStay() {
        assertEquals("https://www.reddit.com/", Agent.feedHome(ASK, "https://www.reddit.com/"));
        assertEquals("https://www.reddit.com/r/technology/", Agent.feedHome(ASK, "https://www.reddit.com/r/technology/"));
        assertEquals("https://www.reddit.com/search/?q=AI", Agent.feedHome("Search Reddit for AI and read me the posts", "https://www.reddit.com/search/?q=AI"));
        assertEquals("https://www.google.com/search?q=weather", Agent.feedHome("What's the weather?", "https://www.google.com/search?q=weather"));
    }
}
