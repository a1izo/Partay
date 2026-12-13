package dk.via.partay.app.grpc;

import com.fasterxml.jackson.core.type.TypeReference;
import dk.via.partay.app.cache.RedisCache;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.ConflictException;
import dk.via.partay.app.error.NotFoundException;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.model.GuestView;
import dk.via.partay.app.model.PartyRules;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.VoteView;
import dk.via.partay.app.trace.TraceRecorder;
import dk.via.partay.grpc.*;
import io.grpc.StatusRuntimeException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * T2's only way into T3. One method per RPC. Converts proto messages to T2 records and gRPC
 * status codes to T2 exceptions.
 */
@Component
public class DataClient {

    private final PartayDataServiceGrpc.PartayDataServiceBlockingStub stub;
    private final long deadlineMs;
    private final TraceRecorder traces;
    private final RedisCache cache;

    public DataClient(PartayDataServiceGrpc.PartayDataServiceBlockingStub stub,
                      @Value("${data-server.deadline-ms}") long deadlineMs, TraceRecorder traces, RedisCache cache) {
        this.stub = stub;
        this.deadlineMs = deadlineMs;
        this.traces = traces;
        this.cache = cache;
    }

    public record CreatedParty(PartyView party, GuestView host) {
    }

    public PingResponse ping() {
        return call(s -> s.ping(PingRequest.newBuilder().setSender("T2 app-server").build()));
    }

    /** @param hostSpotifyUserId null when the party is created without a Spotify login */
    public CreatedParty createParty(String joinCode, String name, String hostNickname, PartyRules rules,
                                    String hostSpotifyUserId) {
        CreatePartyRequest.Builder request = CreatePartyRequest.newBuilder()
                .setJoinCode(joinCode).setName(name).setHostNickname(hostNickname)
                .setRules(rulesProto(rules));
        if (hostSpotifyUserId != null) {
            request.setHostSpotifyUserId(hostSpotifyUserId);
        }
        CreatePartyResponse r = call(s -> s.createParty(request.build()));
        CreatedParty created = new CreatedParty(partyView(r.getParty()), guestView(r.getHost()));
        cache.put(partyKey(joinCode), created.party());
        cache.put(guestKey(created.host().id()), created.host());
        return created;
    }

    /** US12: ends the party. The cached party is replaced, so every App Server sees the end at once. */
    public PartyView endParty(long partyId) {
        PartyView party = partyView(call(s -> s.endParty(EndPartyRequest.newBuilder().setPartyId(partyId).build())));
        cache.put(partyKey(party.joinCode()), party);
        return party;
    }

    public PartyView getPartyByJoinCode(String joinCode) {
        PartyView cached = cache.get(partyKey(joinCode), PartyView.class);
        if (cached != null) {
            return cached;
        }
        PartyView party = partyView(call(s -> s.getPartyByJoinCode(GetPartyByJoinCodeRequest.newBuilder().setJoinCode(joinCode).build())));
        cache.put(partyKey(joinCode), party);
        return party;
    }

    public GuestView createGuest(long partyId, String nickname) {
        return createGuest(partyId, nickname, false);
    }

    /** @param anonymous US9: the guest hides their name from the other guests */
    public GuestView createGuest(long partyId, String nickname, boolean anonymous) {
        GuestView guest = guestView(call(s -> s.createGuest(CreateGuestRequest.newBuilder()
                .setPartyId(partyId).setNickname(nickname).setRole(GuestRole.GUEST).setAnonymous(anonymous).build())));
        cache.put(guestKey(guest.id()), guest);
        return guest;
    }

    public GuestView getGuest(String guestId) {
        GuestView cached = cache.get(guestKey(guestId), GuestView.class);
        if (cached != null) {
            return cached;
        }
        GuestView guest = guestView(call(s -> s.getGuest(GetGuestRequest.newBuilder().setGuestId(guestId).build())));
        cache.put(guestKey(guestId), guest);
        return guest;
    }

    public QueueItemView addQueueItem(long partyId, String trackId, String title, String artist, String album,
                                      int durationMs, String addedByGuestId) {
        QueueItemView item = itemView(call(s -> s.addQueueItem(AddQueueItemRequest.newBuilder()
                .setPartyId(partyId).setSpotifyTrackId(trackId).setTitle(title).setArtist(artist)
                .setAlbum(album).setDurationMs(durationMs).setAddedByGuestId(addedByGuestId).build())));
        cache.evict(queueKey(partyId));
        listQueueItems(partyId);
        return item;
    }

    public List<QueueItemView> listQueueItems(long partyId) {
        List<QueueItemView> cached = cache.get(queueKey(partyId), new TypeReference<>() {
        });
        if (cached != null) {
            return cached;
        }
        List<QueueItemView> items = call(s -> s.listQueueItems(ListQueueItemsRequest.newBuilder().setPartyId(partyId).build()))
                .getItemsList().stream().map(DataClient::itemView).toList();
        cache.put(queueKey(partyId), items);
        return items;
    }

    /** Sets the status of a queue item (QUEUED, PLAYING, PLAYED or REMOVED) and drops the cached queue. */
    public QueueItemView updateQueueItemStatus(long partyId, long queueItemId, String status) {
        QueueItemView item = itemView(call(s -> s.updateQueueItemStatus(UpdateQueueItemStatusRequest.newBuilder()
                .setPartyId(partyId).setQueueItemId(queueItemId).setStatus(status).build())));
        cache.evict(queueKey(partyId));
        return item;
    }

    public VoteView upsertVote(long queueItemId, String guestId, int value) {
        return voteView(call(s -> s.upsertVote(UpsertVoteRequest.newBuilder()
                .setQueueItemId(queueItemId).setGuestId(guestId).setValue(value).build())));
    }

    public boolean deleteVote(long queueItemId, String guestId) {
        return call(s -> s.deleteVote(DeleteVoteRequest.newBuilder()
                .setQueueItemId(queueItemId).setGuestId(guestId).build())).getDeleted();
    }

    public List<VoteView> listVotes(long partyId) {
        return call(s -> s.listVotes(ListVotesRequest.newBuilder().setPartyId(partyId).build()))
                .getVotesList().stream().map(DataClient::voteView).toList();
    }

    // --- helpers ---

    private static String partyKey(String joinCode) {
        return "party:" + joinCode;
    }

    private static String guestKey(String guestId) {
        return "guest:" + guestId;
    }

    private static String queueKey(long partyId) {
        return "queue:" + partyId;
    }

    private <T> T call(Function<PartayDataServiceGrpc.PartayDataServiceBlockingStub, T> rpc) {
        try {
            // Deadline per call, never on the shared stub.
            return rpc.apply(stub.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS));
        } catch (StatusRuntimeException e) {
            String detail = e.getStatus().getDescription() == null ? e.getStatus().getCode().name() : e.getStatus().getDescription();
            throw switch (e.getStatus().getCode()) {
                case NOT_FOUND -> new NotFoundException(detail);
                case ALREADY_EXISTS -> new ConflictException(detail);
                case INVALID_ARGUMENT -> new BadRequestException(detail);
                case UNAVAILABLE, DEADLINE_EXCEEDED -> new UpstreamException(503, "data-server unavailable");
                default -> new UpstreamException(502, "data-server error: " + detail);
            };
        }
    }

    private static PartyView partyView(Party p) {
        PartyRules rules = p.hasRules() ? rulesView(p.getRules()) : PartyRules.defaults();
        return new PartyView(p.getId(), p.getJoinCode(), p.getName(), Instant.ofEpochMilli(p.getCreatedAtMs()), rules,
                p.getEndedAtMs() == 0 ? null : Instant.ofEpochMilli(p.getEndedAtMs()));
    }

    private static PartyRules rulesView(dk.via.partay.grpc.PartyRules r) {
        return new PartyRules(r.getTheme().isEmpty() ? null : r.getTheme(), r.getExplicitFilter(),
                r.getSongLimitPerGuest(), r.getQueueLocked());
    }

    private static dk.via.partay.grpc.PartyRules rulesProto(PartyRules rules) {
        return dk.via.partay.grpc.PartyRules.newBuilder()
                .setTheme(rules.theme() == null ? "" : rules.theme())
                .setExplicitFilter(rules.explicitFilter())
                .setSongLimitPerGuest(rules.songLimitPerGuest())
                .setQueueLocked(rules.queueLocked())
                .build();
    }

    private GuestView guestView(Guest g) {
        traces.rememberGuest(g.getId(), g.getNickname());
        return new GuestView(g.getId(), g.getPartyId(), g.getNickname(), g.getRole().name(),
                Instant.ofEpochMilli(g.getJoinedAtMs()), g.getAnonymous());
    }

    private static QueueItemView itemView(QueueItem q) {
        return new QueueItemView(q.getId(), q.getPartyId(), q.getSpotifyTrackId(), q.getTitle(), q.getArtist(),
                q.getAlbum(), q.getDurationMs(), q.getAddedByGuestId(), q.getAddedByNickname(),
                Instant.ofEpochMilli(q.getAddedAtMs()), q.getStatus(), q.getAddedByAnonymous());
    }

    private static VoteView voteView(Vote v) {
        return new VoteView(v.getQueueItemId(), v.getGuestId(), v.getValue(), Instant.ofEpochMilli(v.getUpdatedAtMs()));
    }
}
