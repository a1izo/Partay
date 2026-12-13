package dk.via.partay.data.grpc;

import dk.via.partay.data.cache.RedisVoteStore;
import dk.via.partay.grpc.*;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T3 against a real MySQL 8.4 (Testcontainers) through an in-process gRPC channel.
 * Skipped when Docker is not available.
 */
@SpringBootTest(properties = "grpc.server.port=0")
@Testcontainers(disabledWithoutDocker = true)
class PartayDataGrpcServiceIT {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @Autowired
    private PartayDataGrpcService service;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private RedisVoteStore redisVotes;

    private Server server;
    private ManagedChannel channel;
    private PartayDataServiceGrpc.PartayDataServiceBlockingStub stub;

    @BeforeEach
    void startInProcess() throws Exception {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        stub = PartayDataServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stopInProcess() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    private static String newCode() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();
    }

    private CreatePartyResponse createParty(String code) {
        return stub.createParty(CreatePartyRequest.newBuilder()
                .setJoinCode(code).setName("Friday pre-drinks").setHostNickname("Mikkel")
                .setHostSpotifyUserId("spotify-mikkel").build());
    }

    @Test
    void pingReportsDatabase() {
        assertTrue(stub.ping(PingRequest.newBuilder().setSender("test").build()).getDatabaseOk());
    }

    @Test
    void createPartyStoresPartyAndHost() {
        String code = newCode();
        CreatePartyResponse r = createParty(code);

        assertEquals(code, r.getParty().getJoinCode());
        assertEquals(GuestRole.HOST, r.getHost().getRole());
        assertEquals(r.getParty().getId(), r.getHost().getPartyId());
        assertEquals(r.getParty().getId(),
                stub.getPartyByJoinCode(GetPartyByJoinCodeRequest.newBuilder().setJoinCode(code).build()).getId());
        assertEquals("Mikkel", stub.getGuest(GetGuestRequest.newBuilder().setGuestId(r.getHost().getId()).build()).getNickname());
    }

    @Test
    void aPartyWithoutRulesOrSpotifyUserGetsTheDefaults() {
        String code = newCode();
        CreatePartyResponse r = stub.createParty(CreatePartyRequest.newBuilder()
                .setJoinCode(code).setName("No login").setHostNickname("Sofia").build());

        PartyRules rules = stub.getPartyByJoinCode(GetPartyByJoinCodeRequest.newBuilder().setJoinCode(code).build())
                .getRules();
        assertEquals("", rules.getTheme());
        assertFalse(rules.getExplicitFilter());
        assertEquals(3, rules.getSongLimitPerGuest());
        assertFalse(rules.getQueueLocked());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM host_spotify WHERE party_id = ?", Integer.class,
                r.getParty().getId()));
        assertFalse(r.getHost().getAnonymous());
        assertFalse(r.getHost().getBlocked());
    }

    @Test
    void rulesAndTheHostSpotifyUserAreStored() {
        String code = newCode();
        CreatePartyResponse r = stub.createParty(CreatePartyRequest.newBuilder()
                .setJoinCode(code).setName("Night out").setHostNickname("Jonas")
                .setHostSpotifyUserId("spotify-jonas")
                .setRules(PartyRules.newBuilder().setTheme("Night out").setExplicitFilter(true)
                        .setSongLimitPerGuest(5).build())
                .build());

        PartyRules rules = stub.getPartyByJoinCode(GetPartyByJoinCodeRequest.newBuilder().setJoinCode(code).build())
                .getRules();
        assertEquals("Night out", rules.getTheme());
        assertTrue(rules.getExplicitFilter());
        assertEquals(5, rules.getSongLimitPerGuest());
        assertEquals("spotify-jonas", jdbc.queryForObject(
                "SELECT spotify_user_id FROM host_spotify WHERE party_id = ?", String.class, r.getParty().getId()));
    }

    @Test
    void aSongLimitOutsideOneToTenIsInvalidArgument() {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> stub.createParty(
                CreatePartyRequest.newBuilder().setJoinCode(newCode()).setName("Too many").setHostNickname("Lars")
                        .setRules(PartyRules.newBuilder().setSongLimitPerGuest(11).build()).build()));
        assertEquals(Status.Code.INVALID_ARGUMENT, e.getStatus().getCode());
    }

    @Test
    void duplicateJoinCodeIsAlreadyExists() {
        String code = newCode();
        createParty(code);
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> createParty(code));
        assertEquals(Status.Code.ALREADY_EXISTS, e.getStatus().getCode());
    }

    @Test
    void unknownPartyIsNotFound() {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                () -> stub.getPartyByJoinCode(GetPartyByJoinCodeRequest.newBuilder().setJoinCode("ZZZZZZ").build()));
        assertEquals(Status.Code.NOT_FOUND, e.getStatus().getCode());
    }

    @Test
    void upsertVoteTwiceKeepsOneRowWithTheLatestValue() {
        CreatePartyResponse party = createParty(newCode());
        QueueItem item = addItem(party);
        String guestId = party.getHost().getId();

        stub.upsertVote(UpsertVoteRequest.newBuilder().setQueueItemId(item.getId()).setGuestId(guestId).setValue(1).build());
        Vote second = stub.upsertVote(UpsertVoteRequest.newBuilder()
                .setQueueItemId(item.getId()).setGuestId(guestId).setValue(-1).build());

        assertEquals(-1, second.getValue());
        assertEquals(1, countVotes(item.getId()));
        ListVotesResponse votes = stub.listVotes(ListVotesRequest.newBuilder().setPartyId(party.getParty().getId()).build());
        assertEquals(1, votes.getVotesCount());
        assertEquals(-1, votes.getVotes(0).getValue());
    }

    @Test
    void deleteVoteRemovesTheRow() {
        CreatePartyResponse party = createParty(newCode());
        QueueItem item = addItem(party);
        String guestId = party.getHost().getId();
        stub.upsertVote(UpsertVoteRequest.newBuilder().setQueueItemId(item.getId()).setGuestId(guestId).setValue(1).build());

        DeleteVoteRequest delete = DeleteVoteRequest.newBuilder().setQueueItemId(item.getId()).setGuestId(guestId).build();
        assertTrue(stub.deleteVote(delete).getDeleted());
        assertEquals(0, countVotes(item.getId()));
        assertFalse(stub.deleteVote(delete).getDeleted());
    }

    @Test
    void invalidVoteValueIsInvalidArgument() {
        CreatePartyResponse party = createParty(newCode());
        QueueItem item = addItem(party);
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> stub.upsertVote(
                UpsertVoteRequest.newBuilder().setQueueItemId(item.getId()).setGuestId(party.getHost().getId()).setValue(5).build()));
        assertEquals(Status.Code.INVALID_ARGUMENT, e.getStatus().getCode());
    }

    @Test
    void voteAndRemoveVoteInRedisKeepOneVotePerGuestPerSong() {
        CreatePartyResponse party = createParty(newCode());
        QueueItem item = addItem(party);
        String hostId = party.getHost().getId();
        String guestId = stub.createGuest(CreateGuestRequest.newBuilder()
                .setPartyId(party.getParty().getId()).setNickname("Sofia").setRole(GuestRole.GUEST).build()).getId();

        stub.upsertVote(UpsertVoteRequest.newBuilder().setQueueItemId(item.getId()).setGuestId(hostId).setValue(1).build());
        stub.upsertVote(UpsertVoteRequest.newBuilder().setQueueItemId(item.getId()).setGuestId(hostId).setValue(1).build());
        stub.upsertVote(UpsertVoteRequest.newBuilder().setQueueItemId(item.getId()).setGuestId(guestId).setValue(1).build());

        assertEquals(2, countVotes(item.getId()));
        assertEquals(2L, redisVotes.countVotes(item.getId()));
        assertTrue(redisVotes.hasVoted(item.getId(), hostId));
        assertTrue(redisVotes.hasVoted(item.getId(), guestId));
        assertEquals(2L, redisTemplate.opsForSet().size(RedisVoteStore.voteKey(item.getId())));

        assertTrue(stub.deleteVote(DeleteVoteRequest.newBuilder()
                .setQueueItemId(item.getId()).setGuestId(hostId).build()).getDeleted());

        assertEquals(1, countVotes(item.getId()));
        assertEquals(1L, redisVotes.countVotes(item.getId()));
        assertFalse(redisVotes.hasVoted(item.getId(), hostId));
        assertTrue(redisVotes.hasVoted(item.getId(), guestId));
    }

    @Test
    void updateQueueItemStatusStoresTheStatusAndRejectsAWrongPartyOrStatus() {
        CreatePartyResponse party = createParty(newCode());
        CreatePartyResponse otherParty = createParty(newCode());
        QueueItem item = addItem(party);
        long partyId = party.getParty().getId();
        assertEquals("QUEUED", item.getStatus());

        QueueItem removed = stub.updateQueueItemStatus(UpdateQueueItemStatusRequest.newBuilder()
                .setPartyId(partyId).setQueueItemId(item.getId()).setStatus("REMOVED").build());
        assertEquals("REMOVED", removed.getStatus());
        ListQueueItemsResponse listed = stub.listQueueItems(ListQueueItemsRequest.newBuilder().setPartyId(partyId).build());
        assertEquals(1, listed.getItemsCount());
        assertEquals("REMOVED", listed.getItems(0).getStatus());

        StatusRuntimeException wrongParty = assertThrows(StatusRuntimeException.class,
                () -> stub.updateQueueItemStatus(UpdateQueueItemStatusRequest.newBuilder()
                        .setPartyId(otherParty.getParty().getId()).setQueueItemId(item.getId()).setStatus("QUEUED").build()));
        assertEquals(Status.Code.NOT_FOUND, wrongParty.getStatus().getCode());

        StatusRuntimeException badStatus = assertThrows(StatusRuntimeException.class,
                () -> stub.updateQueueItemStatus(UpdateQueueItemStatusRequest.newBuilder()
                        .setPartyId(partyId).setQueueItemId(item.getId()).setStatus("DONE").build()));
        assertEquals(Status.Code.INVALID_ARGUMENT, badStatus.getStatus().getCode());
        assertEquals("REMOVED", stub.listQueueItems(ListQueueItemsRequest.newBuilder().setPartyId(partyId).build())
                .getItems(0).getStatus());
    }

    // ---- S2-20 and US9: the guest fields -------------------------------------------------------------

    @Test
    void aGuestIsNotAnonymousOrBlockedByDefault() {
        CreatePartyResponse party = createParty(newCode());
        Guest guest = stub.createGuest(CreateGuestRequest.newBuilder()
                .setPartyId(party.getParty().getId()).setNickname("Sam").setRole(GuestRole.GUEST).build());

        assertFalse(guest.getAnonymous());
        assertFalse(guest.getBlocked());
        assertFalse(party.getHost().getAnonymous());
        assertTrue(guest.getJoinedAtMs() > 0);
    }

    @Test
    void anAnonymousGuestIsStoredAndTheirSongsCarryTheFlag() {
        CreatePartyResponse party = createParty(newCode());
        long partyId = party.getParty().getId();
        Guest kim = stub.createGuest(CreateGuestRequest.newBuilder()
                .setPartyId(partyId).setNickname("Kim").setRole(GuestRole.GUEST).setAnonymous(true).build());

        assertTrue(kim.getAnonymous());
        assertTrue(stub.getGuest(GetGuestRequest.newBuilder().setGuestId(kim.getId()).build()).getAnonymous());
        assertEquals(Boolean.TRUE, jdbc.queryForObject("SELECT anonymous FROM guest WHERE id = ?", Boolean.class, kim.getId()));

        QueueItem item = stub.addQueueItem(AddQueueItemRequest.newBuilder()
                .setPartyId(partyId).setSpotifyTrackId("0VjIjW4GlUZAMYd2vXMi3c")
                .setTitle("Levitating").setArtist("Dua Lipa").setAlbum("Future Nostalgia").setDurationMs(203064)
                .setAddedByGuestId(kim.getId()).build());
        assertEquals("Kim", item.getAddedByNickname()); // T3 keeps the name: T2 decides who sees it
        assertTrue(item.getAddedByAnonymous());
        assertTrue(stub.listQueueItems(ListQueueItemsRequest.newBuilder().setPartyId(partyId).build())
                .getItems(0).getAddedByAnonymous());
        assertFalse(addItem(party).getAddedByAnonymous());
    }

    @Test
    void theHostCannotBeAnonymous() {
        CreatePartyResponse party = createParty(newCode());
        Guest host = stub.createGuest(CreateGuestRequest.newBuilder()
                .setPartyId(party.getParty().getId()).setNickname("Second host").setRole(GuestRole.HOST)
                .setAnonymous(true).build());

        assertFalse(host.getAnonymous());
    }

    @Test
    void aNewQueueItemHasStatusQueuedAndKeepsItsSongData() {
        CreatePartyResponse party = createParty(newCode());
        QueueItem item = addItem(party);

        assertEquals("QUEUED", item.getStatus());
        assertEquals("0VjIjW4GlUZAMYd2vXMi3b", item.getSpotifyTrackId());
        assertEquals("After Hours", item.getAlbum());
        assertEquals(200040, item.getDurationMs());
        assertEquals(party.getHost().getId(), item.getAddedByGuestId());
        assertTrue(item.getAddedAtMs() > 0);
    }

    // ---- US12: end the party ---------------------------------------------------------------------------

    @Test
    void aPartyRunsUntilItIsEndedAndKeepsTheFirstEndTime() {
        String code = newCode();
        CreatePartyResponse created = createParty(code);
        assertEquals(0, created.getParty().getEndedAtMs());

        Party ended = stub.endParty(EndPartyRequest.newBuilder().setPartyId(created.getParty().getId()).build());
        assertTrue(ended.getEndedAtMs() > 0);
        assertEquals(ended.getEndedAtMs(),
                stub.getPartyByJoinCode(GetPartyByJoinCodeRequest.newBuilder().setJoinCode(code).build()).getEndedAtMs());

        Party again = stub.endParty(EndPartyRequest.newBuilder().setPartyId(created.getParty().getId()).build());
        assertEquals(ended.getEndedAtMs(), again.getEndedAtMs());
    }

    @Test
    void endingAnUnknownPartyIsNotFound() {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                () -> stub.endParty(EndPartyRequest.newBuilder().setPartyId(-1).build()));
        assertEquals(Status.Code.NOT_FOUND, e.getStatus().getCode());
    }

    private QueueItem addItem(CreatePartyResponse party) {
        QueueItem item = stub.addQueueItem(AddQueueItemRequest.newBuilder()
                .setPartyId(party.getParty().getId()).setSpotifyTrackId("0VjIjW4GlUZAMYd2vXMi3b")
                .setTitle("Blinding Lights").setArtist("The Weeknd").setAlbum("After Hours").setDurationMs(200040)
                .setAddedByGuestId(party.getHost().getId()).build());
        assertEquals("Mikkel", item.getAddedByNickname());
        return item;
    }

    private int countVotes(long itemId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM vote WHERE queue_item_id = ?", Integer.class, itemId);
        return n == null ? 0 : n;
    }
}
