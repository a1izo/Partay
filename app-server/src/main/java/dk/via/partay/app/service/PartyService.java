package dk.via.partay.app.service;

import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.ConflictException;
import dk.via.partay.app.error.ForbiddenException;
import dk.via.partay.app.error.NotFoundException;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.GuestView;
import dk.via.partay.app.model.PartyRules;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.ws.QueueLiveNotifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/** Party and guest rules. */
@Service
public class PartyService {

    static final int MAX_JOIN_CODE_ATTEMPTS = 5;
    private static final Pattern NICKNAME = Pattern.compile("^[\\p{L}\\p{N} _-]{1,30}$");

    private final DataClient data;
    private final JoinCodeGenerator codes;
    private final QueueLiveNotifier liveUpdates;

    public PartyService(DataClient data, JoinCodeGenerator codes) {
        this(data, codes, QueueLiveNotifier.NOOP);
    }

    @Autowired
    public PartyService(DataClient data, JoinCodeGenerator codes, QueueLiveNotifier liveUpdates) {
        this.data = data;
        this.codes = codes;
        this.liveUpdates = liveUpdates;
    }

    public record Member(PartyView party, GuestView guest) {
    }

    /** A party with the default rules and no linked Spotify host (demo page, scripts, mock mode). */
    public DataClient.CreatedParty createParty(String rawName, String rawHostNickname) {
        return createParty(rawName, rawHostNickname, PartyRules.defaults(), null);
    }

    /**
     * @param hostSpotifyUserId the Spotify user of the logged-in host, taken from the host session, or null when
     *                          the party is created without a Spotify login
     */
    public DataClient.CreatedParty createParty(String rawName, String rawHostNickname, PartyRules rawRules,
                                               String hostSpotifyUserId) {
        String name = trim(rawName);
        if (name.isEmpty() || name.length() > 100) {
            throw new BadRequestException("Party name must be 1 to 100 characters");
        }
        String hostNickname = validNickname(rawHostNickname);
        PartyRules rules = validRules(rawRules);
        String spotifyUserId = hostSpotifyUserId == null || hostSpotifyUserId.isBlank() ? null : hostSpotifyUserId.trim();
        for (int attempt = 1; ; attempt++) {
            try {
                DataClient.CreatedParty created = data.createParty(codes.next(), name, hostNickname, rules, spotifyUserId);
                liveUpdates.rememberParty(created.party().id(), created.party().joinCode());
                return created;
            } catch (ConflictException e) {
                // The only unique key a new party can hit is the join code: try another one.
                if (attempt == MAX_JOIN_CODE_ATTEMPTS) {
                    throw new ConflictException("Could not find a free join code, try again");
                }
            }
        }
    }

    public PartyView getParty(String joinCode) {
        String code = normalizeJoinCode(joinCode);
        try {
            PartyView party = data.getPartyByJoinCode(code);
            liveUpdates.rememberParty(party.id(), party.joinCode());
            return party;
        } catch (NotFoundException e) {
            throw new NotFoundException("No party with join code " + code);
        }
    }

    public Member join(String joinCode, String rawNickname) {
        return join(joinCode, rawNickname, false);
    }

    /** @param anonymous US9: other guests see "Anonymous guest" on this guest's songs */
    public Member join(String joinCode, String rawNickname, boolean anonymous) {
        String nickname = validNickname(rawNickname);
        PartyView party = getParty(joinCode);
        requireRunning(party);
        try {
            return new Member(party, anonymous ? data.createGuest(party.id(), nickname, true)
                    : data.createGuest(party.id(), nickname));
        } catch (ConflictException e) {
            throw new ConflictException("Nickname '" + nickname + "' is already taken in party " + party.joinCode());
        }
    }

    /** A guest acts only inside their own party. */
    public Member requireMember(String joinCode, String guestIdHeader) {
        PartyView party = getParty(joinCode);
        String guestId = guestIdHeader == null ? "" : guestIdHeader.trim();
        if (!isUuid(guestId)) {
            throw new ForbiddenException("Guest is not part of this party");
        }
        GuestView guest;
        try {
            guest = data.getGuest(guestId.toLowerCase(Locale.ROOT));
        } catch (NotFoundException e) {
            throw new ForbiddenException("Guest is not part of this party");
        }
        if (guest.partyId() != party.id()) {
            throw new ForbiddenException("Guest is not part of this party");
        }
        requireRunning(party);
        return new Member(party, guest);
    }

    /**
     * US12: after the host ends the party nobody joins, adds or votes. The queue can still be read.
     *
     * @throws ConflictException the party has ended
     */
    public static void requireRunning(PartyView party) {
        if (party.ended()) {
            throw new ConflictException(PARTY_ENDED);
        }
    }

    /** The answer a guest gets when the party has ended. */
    public static final String PARTY_ENDED = "This party has ended";

    static String normalizeJoinCode(String joinCode) {
        return trim(joinCode).toUpperCase(Locale.ROOT);
    }

    static boolean isUuid(String value) {
        if (value == null || value.length() != 36) {
            return false;
        }
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String validNickname(String raw) {
        String nickname = trim(raw);
        if (!NICKNAME.matcher(nickname).matches()) {
            throw new BadRequestException("Nickname must be 1 to 30 characters: letters, digits, space, _ or -");
        }
        return nickname;
    }

    static PartyRules validRules(PartyRules raw) {
        PartyRules rules = raw == null ? PartyRules.defaults() : raw;
        String theme = trim(rules.theme());
        if (theme.length() > PartyRules.MAX_THEME_LENGTH) {
            throw new BadRequestException("Theme must be at most " + PartyRules.MAX_THEME_LENGTH + " characters");
        }
        if (rules.songLimitPerGuest() < 1 || rules.songLimitPerGuest() > PartyRules.MAX_SONG_LIMIT) {
            throw new BadRequestException("Songs per guest must be 1 to " + PartyRules.MAX_SONG_LIMIT);
        }
        return new PartyRules(theme.isEmpty() ? null : theme, rules.explicitFilter(), rules.songLimitPerGuest(),
                rules.queueLocked());
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
