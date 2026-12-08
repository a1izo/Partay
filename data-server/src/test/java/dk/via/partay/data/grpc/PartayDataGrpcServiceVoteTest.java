package dk.via.partay.data.grpc;

import dk.via.partay.data.cache.RedisVoteStore;
import dk.via.partay.data.entity.VoteEntity;
import dk.via.partay.data.entity.VoteId;
import dk.via.partay.data.repository.GuestRepository;
import dk.via.partay.data.repository.HostSpotifyRepository;
import dk.via.partay.data.repository.PartyRepository;
import dk.via.partay.data.repository.QueueItemRepository;
import dk.via.partay.data.repository.VoteRepository;
import dk.via.partay.grpc.DeleteVoteRequest;
import dk.via.partay.grpc.DeleteVoteResponse;
import dk.via.partay.grpc.UpsertVoteRequest;
import dk.via.partay.grpc.Vote;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PartayDataGrpcServiceVoteTest {

    private QueueItemRepository queueItems;
    private GuestRepository guests;
    private VoteRepository votes;
    private RedisVoteStore redisVotes;
    private PlatformTransactionManager txManager;
    private PartayDataGrpcService service;

    @BeforeEach
    void setUp() {
        PartyRepository parties = mock(PartyRepository.class);
        guests = mock(GuestRepository.class);
        queueItems = mock(QueueItemRepository.class);
        votes = mock(VoteRepository.class);
        HostSpotifyRepository hostSpotify = mock(HostSpotifyRepository.class);
        redisVotes = mock(RedisVoteStore.class);
        DataSource dataSource = mock(DataSource.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());

        service = new PartayDataGrpcService(
                parties, guests, queueItems, votes, hostSpotify, redisVotes, dataSource, txManager);
    }

    @Test
    @SuppressWarnings("unchecked")
    void upsertVoteWritesAndCommitsMySqlBeforeAddingToRedis() {
        long itemId = 10L;
        String guestId = "guest-1";
        when(queueItems.existsById(itemId)).thenReturn(true);
        when(guests.existsById(guestId)).thenReturn(true);

        VoteEntity saved = mock(VoteEntity.class);
        when(saved.getId()).thenReturn(new VoteId(itemId, guestId));
        when(saved.getValue()).thenReturn((short) 1);
        when(saved.getUpdatedAt()).thenReturn(Instant.parse("2026-12-08T12:00:00Z"));
        when(votes.findById(new VoteId(itemId, guestId))).thenReturn(Optional.of(saved));

        StreamObserver<Vote> observer = mock(StreamObserver.class);
        service.upsertVote(UpsertVoteRequest.newBuilder()
                .setQueueItemId(itemId).setGuestId(guestId).setValue(1).build(), observer);

        InOrder inOrder = inOrder(votes, txManager, redisVotes, observer);
        inOrder.verify(votes).upsert(itemId, guestId, (short) 1);
        inOrder.verify(txManager).commit(any(TransactionStatus.class));
        inOrder.verify(redisVotes).addVote(itemId, guestId);
        inOrder.verify(observer).onNext(any(Vote.class));
        inOrder.verify(observer).onCompleted();
    }

    @Test
    @SuppressWarnings("unchecked")
    void upsertVoteDoesNotTouchRedisWhenMySqlFails() {
        long itemId = 10L;
        String guestId = "guest-1";
        when(queueItems.existsById(itemId)).thenReturn(true);
        when(guests.existsById(guestId)).thenReturn(true);
        when(votes.upsert(itemId, guestId, (short) 1)).thenThrow(new RuntimeException("db error"));

        StreamObserver<Vote> observer = mock(StreamObserver.class);
        service.upsertVote(UpsertVoteRequest.newBuilder()
                .setQueueItemId(itemId).setGuestId(guestId).setValue(1).build(), observer);

        verify(txManager).rollback(any(TransactionStatus.class));
        verifyNoInteractions(redisVotes);
        verify(observer).onError(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteVoteDeletesAndCommitsMySqlBeforeRemovingFromRedis() {
        long itemId = 10L;
        String guestId = "guest-1";
        when(votes.deleteVote(itemId, guestId)).thenReturn(1);

        StreamObserver<DeleteVoteResponse> observer = mock(StreamObserver.class);
        service.deleteVote(DeleteVoteRequest.newBuilder()
                .setQueueItemId(itemId).setGuestId(guestId).build(), observer);

        InOrder inOrder = inOrder(votes, txManager, redisVotes, observer);
        inOrder.verify(votes).deleteVote(itemId, guestId);
        inOrder.verify(txManager).commit(any(TransactionStatus.class));
        inOrder.verify(redisVotes).removeVote(itemId, guestId);
        inOrder.verify(observer).onNext(argThat(DeleteVoteResponse::getDeleted));
        inOrder.verify(observer).onCompleted();
    }
}
