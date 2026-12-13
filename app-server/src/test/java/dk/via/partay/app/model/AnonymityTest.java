package dk.via.partay.app.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AnonymityTest {

    private static final String SOFIA = "9a7e0000-0000-0000-0000-000000000001";
    private static final String SAM = "9a7e0000-0000-0000-0000-000000000002";

    @Test
    void aGuestWhoIsNotAnonymousShowsTheirNicknameToEveryone() {
        assertEquals("Sofia", Anonymity.nameFor("Sofia", false, SOFIA, SAM, false));
        assertEquals("Sofia", Anonymity.nameFor("Sofia", false, SOFIA, null, false));
    }

    @Test
    void otherGuestsAndViewersWithoutAHeaderSeeAnonymousGuest() {
        assertEquals(Anonymity.ANONYMOUS_NAME, Anonymity.nameFor("Sofia", true, SOFIA, SAM, false));
        assertEquals(Anonymity.ANONYMOUS_NAME, Anonymity.nameFor("Sofia", true, SOFIA, null, false));
    }

    @Test
    void theHostAndTheGuestThemselvesSeeTheNickname() {
        assertEquals("Sofia", Anonymity.nameFor("Sofia", true, SOFIA, null, true));
        assertEquals("Sofia", Anonymity.nameFor("Sofia", true, SOFIA, " " + SOFIA.toUpperCase() + " ", false));
    }

    @Test
    void aSongThatIsNotInTheQueueHasNoName() {
        assertNull(Anonymity.nameFor(null, true, null, SAM, false));
    }
}
