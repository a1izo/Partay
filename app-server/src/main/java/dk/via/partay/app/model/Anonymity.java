package dk.via.partay.app.model;

/** US9: which name a viewer sees for the guest who added a song. */
public final class Anonymity {

    /** What other guests see instead of an anonymous guest's nickname. */
    public static final String ANONYMOUS_NAME = "Anonymous guest";

    private Anonymity() {
    }

    /**
     * The nickname, unless the adder is anonymous and the viewer is another guest. The host and the adder
     * always see the real nickname.
     *
     * @param viewerGuestId the guest who asks, or null
     * @param viewerIsHost  the request carries the session of this party's host
     */
    public static String nameFor(String nickname, boolean anonymous, String adderGuestId, String viewerGuestId,
                                 boolean viewerIsHost) {
        if (!anonymous || nickname == null || viewerIsHost) {
            return nickname;
        }
        if (viewerGuestId != null && adderGuestId != null && adderGuestId.equalsIgnoreCase(viewerGuestId.trim())) {
            return nickname;
        }
        return ANONYMOUS_NAME;
    }
}
