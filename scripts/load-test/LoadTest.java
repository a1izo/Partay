import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * S4-08 end-to-end test (T5, risk 8): 50 simulated guests join one party, add songs and vote at the same time
 * against the running App Server. Checks the definition of done: a queue change reaches the guests within 1 s.
 *
 * <p>Run with the JDK only, no build: start MySQL, T3 and T2, then from the repo root
 * <pre>java scripts/load-test/LoadTest.java [appServerUrl] [guests]</pre>
 * Defaults: http://localhost:8080 and 50 guests. Works in Spotify mock mode and live mode.
 *
 * <p>What it measures:
 * <ul>
 *   <li>the time of every request (join, search, add, vote, read queue): median, 95th percentile, max,</li>
 *   <li>the live update time: from a vote request leaving the client until the WebSocket message for it
 *       arrives at a listening guest (what a phone waits for before its queue refreshes),</li>
 *   <li>that no like is lost: the likes in the final queue equal the likes the guests sent.</li>
 * </ul>
 * The playlist order (within 3 s) needs a host Spotify login. ConcurrentVoteReorderTest (S3-09) covers it.
 */
public class LoadTest {

    private static final Pattern GUEST_ID = Pattern.compile("\"guestId\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern JOIN_CODE = Pattern.compile("\"joinCode\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TRACK_ID = Pattern.compile("\"spotifyTrackId\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern ITEM_ID = Pattern.compile("\"itemId\"\\s*:\\s*(\\d+)");
    private static final Pattern UPVOTES = Pattern.compile("\"upvotes\"\\s*:\\s*(\\d+)");
    private static final String[] QUERIES = {"love", "night", "dance", "the", "summer", "heart", "party", "girl", "you", "me"};

    private final String base;
    private final int guests;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, List<Long>> timings = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();
    private final Map<Integer, AtomicInteger> statuses = new ConcurrentHashMap<>();

    LoadTest(String base, int guests) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.guests = guests;
    }

    public static void main(String[] args) throws Exception {
        String url = args.length > 0 ? args[0] : "http://localhost:8080";
        int n = args.length > 1 ? Integer.parseInt(args[1]) : 50;
        System.exit(new LoadTest(url, n).run() ? 0 : 1);
    }

    record Reply(int status, String body, long ms) {
    }

    private Reply send(String kind, String method, String path, String json, String guestId) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10));
        if (guestId != null) {
            b.header("X-Guest-Id", guestId);
        }
        if (json != null) {
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        long start = System.nanoTime();
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            timings.computeIfAbsent(kind, k -> Collections.synchronizedList(new ArrayList<>())).add(ms);
            statuses.computeIfAbsent(r.statusCode(), k -> new AtomicInteger()).incrementAndGet();
            if (r.statusCode() >= 500) {
                failures.computeIfAbsent(kind, k -> new AtomicInteger()).incrementAndGet();
            }
            return new Reply(r.statusCode(), r.body(), ms);
        } catch (Exception e) {
            failures.computeIfAbsent(kind, k -> new AtomicInteger()).incrementAndGet();
            return new Reply(-1, e.getMessage(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }

    private static String first(Pattern p, String body) {
        Matcher m = p.matcher(body == null ? "" : body);
        return m.find() ? m.group(1) : null;
    }

    boolean run() throws Exception {
        Reply health = send("health", "GET", "/api/health", null, null);
        if (health.status() != 200) {
            System.out.println("App Server not reachable at " + base + " (" + health.body() + ")");
            return false;
        }
        Reply created = send("create", "POST", "/api/parties",
                "{\"name\":\"Load test\",\"hostNickname\":\"Host\",\"songLimitPerGuest\":3}", null);
        String code = first(JOIN_CODE, created.body());
        if (code == null) {
            System.out.println("Could not create a party: " + created.status() + " " + created.body());
            return false;
        }
        System.out.printf("Party %s, %d guests, App Server %s%n", code, guests, base);

        // A listening phone: records when each live update arrives.
        List<Long> updateArrivals = Collections.synchronizedList(new ArrayList<>());
        String wsUrl = base.replaceFirst("^http", "ws") + "/ws/queue?joinCode=" + code;
        WebSocket ws = null;
        try {
            ws = http.newWebSocketBuilder().buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                    updateArrivals.add(System.nanoTime());
                    socket.request(1);
                    return null;
                }
            }).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            System.out.println("WebSocket " + wsUrl + " not available: " + e.getMessage());
        }

        // 1. Everyone joins at once.
        String[] ids = new String[guests];
        runAll(g -> {
            Reply r = send("join", "POST", "/api/parties/" + code + "/guests", "{\"nickname\":\"Guest" + g + "\"}", null);
            ids[g] = first(GUEST_ID, r.body());
        });
        long joined = java.util.Arrays.stream(ids).filter(java.util.Objects::nonNull).count();

        // 2. Everyone searches and adds a song. A song that is queued already is a 409, like on a real phone.
        Random random = new Random(7);
        List<Long> itemIds = Collections.synchronizedList(new ArrayList<>());
        runAll(g -> {
            if (ids[g] == null) {
                return;
            }
            String q = QUERIES[g % QUERIES.length];
            Reply s = send("search", "GET", "/api/search?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8) + "&limit=10", null, ids[g]);
            Matcher m = TRACK_ID.matcher(s.body() == null ? "" : s.body());
            List<String> tracks = new ArrayList<>();
            while (m.find()) {
                tracks.add(m.group(1));
            }
            Collections.shuffle(tracks, new Random(g));
            for (String t : tracks) {
                Reply add = send("add", "POST", "/api/parties/" + code + "/queue", "{\"spotifyTrackId\":\"" + t + "\"}", ids[g]);
                if (add.status() == 201) {
                    String item = first(ITEM_ID, add.body());
                    if (item != null) {
                        itemIds.add(Long.parseLong(item));
                    }
                    break;
                }
            }
        });
        if (itemIds.isEmpty()) {
            System.out.println("No song could be added. Check the search and the Spotify mode.");
            return false;
        }

        // 3. Everyone likes 1 to 4 songs at once. The time of each vote is kept to match the live updates.
        List<long[]> voteTimes = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger sentLikes = new AtomicInteger();
        List<Long> items = List.copyOf(itemIds);
        int[][] plan = new int[guests][];
        for (int g = 0; g < guests; g++) {
            int count = Math.min(items.size(), 1 + random.nextInt(4));
            plan[g] = random.ints(count * 4L, 0, items.size()).distinct().limit(count).toArray();
        }
        runAll(g -> {
            if (ids[g] == null) {
                return;
            }
            for (int i : plan[g]) {
                long sent = System.nanoTime();
                Reply v = send("vote", "PUT", "/api/parties/" + code + "/queue/" + items.get(i) + "/vote", "{\"value\":1}", ids[g]);
                if (v.status() == 200) {
                    sentLikes.incrementAndGet();
                    voteTimes.add(new long[]{sent});
                }
            }
        });
        Thread.sleep(1500); // let the last live updates arrive

        // 4. Read the queue like a phone does and count the likes.
        Reply finalQueue = send("queue", "GET", "/api/parties/" + code + "/queue", null, ids[0]);
        Matcher up = UPVOTES.matcher(finalQueue.body() == null ? "" : finalQueue.body());
        int storedLikes = 0;
        while (up.find()) {
            storedLikes += Integer.parseInt(up.group(1));
        }

        // Live update time: for each vote, the first WebSocket message that came after it was sent.
        List<Long> arrivals;
        synchronized (updateArrivals) {
            arrivals = new ArrayList<>(updateArrivals);
        }
        Collections.sort(arrivals);
        List<Long> liveMs = new ArrayList<>();
        for (long[] v : voteTimes) {
            int idx = Collections.binarySearch(arrivals, v[0]);
            int at = idx >= 0 ? idx : -idx - 1;
            if (at < arrivals.size()) {
                liveMs.add(TimeUnit.NANOSECONDS.toMillis(arrivals.get(at) - v[0]));
            }
        }
        if (ws != null) {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        }

        System.out.println();
        System.out.printf("Guests joined: %d of %d%n", joined, guests);
        System.out.printf("Songs added: %d (other adds were duplicates or over the song limit)%n", items.size());
        System.out.printf("Likes sent: %d, likes in the queue: %d%n", sentLikes.get(), storedLikes);
        System.out.println();
        System.out.println("| Request | Count | Median ms | 95th pct ms | Max ms | Errors |");
        System.out.println("|---|---|---|---|---|---|");
        for (String kind : List.of("join", "search", "add", "vote", "queue")) {
            List<Long> t = timings.getOrDefault(kind, List.of());
            System.out.printf("| %s | %d | %d | %d | %d | %d |%n", kind, t.size(), pct(t, 50), pct(t, 95), max(t),
                    failures.getOrDefault(kind, new AtomicInteger()).get());
        }
        System.out.printf("| live update (vote to WebSocket) | %d | %d | %d | %d | - |%n", liveMs.size(), pct(liveMs, 50),
                pct(liveMs, 95), max(liveMs));
        System.out.println();
        System.out.println("HTTP statuses: " + new java.util.TreeMap<>(statuses));

        boolean likesOk = sentLikes.get() == storedLikes;
        boolean liveOk = !liveMs.isEmpty() && pct(liveMs, 95) < 1000;
        boolean noErrors = failures.values().stream().mapToInt(AtomicInteger::get).sum() == 0;
        System.out.println();
        System.out.println((likesOk ? "PASS" : "FAIL") + "  no like lost");
        System.out.println((liveOk ? "PASS" : "FAIL") + "  95% of live updates under 1 s");
        System.out.println((noErrors ? "PASS" : "FAIL") + "  no server errors or timeouts");
        return likesOk && liveOk && noErrors;
    }

    private interface GuestTask {
        void run(int guest) throws Exception;
    }

    /** Runs the task for every guest at the same moment, as many phones would. */
    private void runAll(GuestTask task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(guests, 50));
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Void>> all = new ArrayList<>();
        for (int g = 0; g < guests; g++) {
            int guest = g;
            all.add(CompletableFuture.runAsync(() -> {
                try {
                    start.await();
                    task.run(guest);
                } catch (Exception e) {
                    failures.computeIfAbsent("client", k -> new AtomicInteger()).incrementAndGet();
                }
            }, pool));
        }
        start.countDown();
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        pool.shutdown();
    }

    private static long pct(List<Long> values, int p) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Long> sorted;
        synchronized (values) {
            sorted = new ArrayList<>(values);
        }
        Collections.sort(sorted);
        int index = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private static long max(List<Long> values) {
        synchronized (values) {
            return values.stream().mapToLong(Long::longValue).max().orElse(0);
        }
    }
}
