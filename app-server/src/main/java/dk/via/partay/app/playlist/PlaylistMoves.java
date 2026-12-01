package dk.via.partay.app.playlist;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Works out which moves turn one playlist order into another. Pure Java, no Spring.
 *
 * <p>Spotify moves one item per call ({@code range_start}, {@code insert_before}), so the fewest moves
 * means the fewest calls. The songs in the longest run that already has the right relative order stay
 * where they are. Every other song moves once. One vote usually moves one song, so it costs one call.
 * The elements must be distinct.
 */
public final class PlaylistMoves {

    /**
     * One Spotify reorder call: take the item at {@code rangeStart} and insert it before the item that
     * sits at {@code insertBefore} now. {@code insertBefore == size} moves it to the end.
     */
    public record Move(int rangeStart, int insertBefore) {

        /** The same move for a list that starts {@code offset} places further down. */
        public Move shifted(int offset) {
            return new Move(rangeStart + offset, insertBefore + offset);
        }
    }

    private PlaylistMoves() {
    }

    /**
     * @param current the order now
     * @param wanted  the same elements in the order they should have
     * @return the moves to apply in order, each to the result of the one before
     * @throws IllegalArgumentException when the lists do not hold the same distinct elements
     */
    public static <T> List<Move> between(List<T> current, List<T> wanted) {
        checkSameDistinctElements(current, wanted);
        int n = current.size();
        Set<T> staying = longestRightOrder(current, wanted);

        List<T> local = new ArrayList<>(current);
        List<Move> moves = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            T item = wanted.get(i);
            if (staying.contains(item)) {
                continue;
            }
            int from = local.indexOf(item);
            int after = i == 0 ? -1 : local.indexOf(wanted.get(i - 1)); // the item must land right behind this one
            if (from == after + 1) {
                continue;
            }
            Move move = new Move(from, after + 1);
            apply(local, move);
            moves.add(move);
        }
        return moves;
    }

    /** Applies one move to the list, the way Spotify does. */
    public static <T> void apply(List<T> list, Move move) {
        T item = list.remove(move.rangeStart());
        int to = move.insertBefore() > move.rangeStart() ? move.insertBefore() - 1 : move.insertBefore();
        list.add(to, item);
    }

    /** The longest run of elements that has the same relative order in both lists (O(n squared), n is small). */
    private static <T> Set<T> longestRightOrder(List<T> current, List<T> wanted) {
        int n = current.size();
        int[] target = new int[n]; // target[i] = where current[i] should end up
        for (int i = 0; i < n; i++) {
            target[i] = wanted.indexOf(current.get(i));
        }
        int[] length = new int[n]; // length of the longest run that ends at i
        int[] before = new int[n]; // the run's previous index, -1 at the start
        int bestEnd = -1;
        for (int i = 0; i < n; i++) {
            length[i] = 1;
            before[i] = -1;
            for (int j = 0; j < i; j++) {
                if (target[j] < target[i] && length[j] + 1 > length[i]) {
                    length[i] = length[j] + 1;
                    before[i] = j;
                }
            }
            if (bestEnd < 0 || length[i] > length[bestEnd]) {
                bestEnd = i;
            }
        }
        Set<T> staying = new HashSet<>();
        for (int i = bestEnd; i >= 0; i = before[i]) {
            staying.add(current.get(i));
        }
        return staying;
    }

    private static <T> void checkSameDistinctElements(List<T> current, List<T> wanted) {
        Set<T> currentSet = new HashSet<>(current);
        if (currentSet.size() != current.size() || current.size() != wanted.size()
                || !currentSet.equals(new HashSet<>(wanted))) {
            throw new IllegalArgumentException("The lists must hold the same distinct elements");
        }
    }
}
