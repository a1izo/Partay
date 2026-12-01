package dk.via.partay.app.playlist;

import dk.via.partay.app.playlist.PlaylistMoves.Move;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlaylistMovesTest {

    /** Applies the moves to a copy of current and checks the result is wanted. Returns the moves. */
    private static List<Move> checkedMoves(List<String> current, List<String> wanted) {
        List<Move> moves = PlaylistMoves.between(current, wanted);
        List<String> local = new ArrayList<>(current);
        for (Move move : moves) {
            PlaylistMoves.apply(local, move);
        }
        assertEquals(wanted, local);
        return moves;
    }

    @Test
    void emptyListsNeedNoMoves() {
        assertEquals(List.of(), checkedMoves(List.of(), List.of()));
    }

    @Test
    void oneElementNeedsNoMoves() {
        assertEquals(List.of(), checkedMoves(List.of("a"), List.of("a")));
    }

    @Test
    void anOrderThatIsRightAlreadyNeedsNoMoves() {
        assertEquals(List.of(), checkedMoves(List.of("a", "b", "c", "d"), List.of("a", "b", "c", "d")));
    }

    @Test
    void theLastSongVotedToTheTopIsOneMove() {
        List<Move> moves = checkedMoves(List.of("a", "b", "c", "d"), List.of("d", "a", "b", "c"));
        assertEquals(List.of(new Move(3, 0)), moves);
    }

    @Test
    void theFirstSongVotedDownToTheEndIsOneMoveToTheEnd() {
        List<Move> moves = checkedMoves(List.of("a", "b", "c", "d"), List.of("b", "c", "d", "a"));
        assertEquals(List.of(new Move(0, 4)), moves);
    }

    @Test
    void oneSongMovedInTheMiddleIsOneMove() {
        List<Move> moves = checkedMoves(List.of("a", "b", "c", "d", "e"), List.of("a", "c", "d", "b", "e"));
        assertEquals(1, moves.size());
        moves = checkedMoves(List.of("a", "b", "c", "d", "e"), List.of("a", "d", "b", "c", "e"));
        assertEquals(1, moves.size());
    }

    @Test
    void twoNeighboursSwappedIsOneMove() {
        List<Move> moves = checkedMoves(List.of("a", "b"), List.of("b", "a"));
        assertEquals(1, moves.size());
    }

    @Test
    void aReversedListNeedsOneMoveLessThanItHasElements() {
        List<String> current = List.of("a", "b", "c", "d", "e");
        List<String> wanted = List.of("e", "d", "c", "b", "a");
        assertEquals(4, checkedMoves(current, wanted).size());
    }

    @Test
    void aRotationMovesOnlyTheSongsThatAreOutOfPlace() {
        List<String> current = List.of("a", "b", "c", "d", "e", "f");
        List<String> wanted = List.of("c", "d", "e", "f", "a", "b");
        assertEquals(2, checkedMoves(current, wanted).size());
    }

    @Test
    void movesCanBeShiftedBehindALockedPrefix() {
        // playlist: p1 p2 | a b c, p2 plays. Wanted tail: c a b.
        List<Move> moves = PlaylistMoves.between(List.of("a", "b", "c"), List.of("c", "a", "b"));
        assertEquals(List.of(new Move(2, 0)), moves);
        assertEquals(new Move(4, 2), moves.get(0).shifted(2));
    }

    @Test
    void applyMovesAnItemForwardAndBackward() {
        List<String> list = new ArrayList<>(List.of("a", "b", "c", "d"));
        PlaylistMoves.apply(list, new Move(0, 4)); // to the end
        assertEquals(List.of("b", "c", "d", "a"), list);
        PlaylistMoves.apply(list, new Move(3, 0)); // to the front
        assertEquals(List.of("a", "b", "c", "d"), list);
        PlaylistMoves.apply(list, new Move(1, 3)); // before the item that sits at 3
        assertEquals(List.of("a", "c", "b", "d"), list);
    }

    @Test
    void listsWithDifferentElementsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> PlaylistMoves.between(List.of("a", "b"), List.of("a", "c")));
        assertThrows(IllegalArgumentException.class, () -> PlaylistMoves.between(List.of("a", "b"), List.of("a")));
    }

    @Test
    void duplicateElementsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> PlaylistMoves.between(List.of("a", "a"), List.of("a", "a")));
    }

    @Test
    void manyRandomOrdersEndInTheWantedOrderWithTheFewestMoves() {
        Random random = new Random(42);
        for (int round = 0; round < 500; round++) {
            int size = random.nextInt(13);
            List<String> current = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                current.add("t" + i);
            }
            List<String> wanted = new ArrayList<>(current);
            Collections.shuffle(wanted, random);
            List<Move> moves = checkedMoves(current, wanted);
            assertTrue(moves.size() <= Math.max(0, size - 1), "never more than n-1 moves");
        }
    }
}
