package io.freemytv;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Small JVM regression suite, with no Android framework, network, or credentials. */
public final class LauncherTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static void titleLinks() {
        String prime = "https://app.primevideo.com/detail?";
        check(TitleLinks.primeDetail(prime + "gti=abc"), "Prime title");
        check(TitleLinks.primeDetail(prime + "ref=test&gti=abc%3A123"), "Prime extra fields");
        check(!TitleLinks.primeDetail(prime + "gti="), "empty title");
        check(!TitleLinks.primeDetail(prime + "othergti=abc"), "similar parameter");
        check(!TitleLinks.primeDetail("https://example.org/detail?gti=x"), "different service");
        check(!TitleLinks.primeDetail(null) && !TitleLinks.primeDetail("bad url"), "missing or invalid link");
        check(TitleLinks.serviceName("appletv+").equals("apple tv"), "Apple subscription");
        check(TitleLinks.serviceName("amazon prime").equals("prime video"), "Prime subscription");
        check(TitleLinks.serviceName("apple tv channel").equals("apple tv channel"), "keep channels separate");
    }

    private static void navigation() {
        CardRail rail = new CardRail(5);
        rail.remember(4, 1, "movie:3");
        check(rail.restore(4, 1, n -> "movie:7") == 0, "last saved title removed");
        rail.remember(0, 5, "movie:42");
        rail.remember(1, 1, "tv:42");
        check(rail.restore(0, 6, n -> n == 2 ? "movie:42" : "movie:3") == 2, "title moved");
        check(rail.restore(1, 3, n -> n == 1 ? "tv:42" : "movie:42") == 1, "separate tabs");
        check(rail.restore(0, 2, n -> "other") == 1, "shorter catalogue");
        check(rail.restore(0, 0, n -> { throw new AssertionError("empty"); }) == 0, "empty catalogue");
        check(!rail.visited(2), "new tab");
        rail.reset();
        check(!rail.visited(0) && rail.restore(1, 5, n -> "tv:42") == 0, "Home resets position");
        for (int count = 1; count <= CatalogPolicy.MAX; count++) for (int i = 0; i < count; i++) {
            int shown = Math.min(count, 6);
            int offset = CardRail.firstVisible(i, count, 6);
            check(offset >= 0 && offset <= i && i < offset + shown && offset + shown <= count, "cinema focus visible");
            int size = Math.min(count, 7);
            int first = CardRail.windowStart(i, count, size);
            check(first >= 0 && first <= i && first + size > i && first + size <= count, "position outside rail");
        }
    }

    private static void catalogue() throws Exception {
        for (int batch = 3; batch <= 10; batch++) {
            int shown = CatalogPolicy.limit(1, batch);
            check(shown == batch, "first batch");
            for (int page = 2; shown < 50; page++) {
                int more = CatalogPolicy.nextBatch(shown, 90, batch);
                check(more > 0 && more <= batch, "batch size");
                shown += more;
                check(shown == CatalogPolicy.limit(page, batch), "same page size and partial last page");
            }
            check(shown == 50 && CatalogPolicy.nextBatch(shown, 60, batch) == 0, "hard cap");
            check(CatalogPolicy.limit(1000, batch) == 50 && CatalogPolicy.limit(0, batch) == batch, "page clamps");
        }
        check(CatalogPolicy.PAGE == 10 && CatalogPolicy.nextBatch(40, 43, 10) == 3, "sparse catalogue");
        check("tt1234567".equals(CatalogPolicy.id("null", "tt1234567")), "fallback to root imdb_id");
        check(CatalogPolicy.id(null, "12").isEmpty(), "no guessing by title");
        check(CatalogPolicy.rating("8.2/10").equals("8.2"), "alternate IMDb score");
        for (String bad : new String[]{"N/A","",null,"80%","11","9.8/100","0.0"}) {
            check(CatalogPolicy.rating(bad).isEmpty(), "not an IMDb rating");
        }
        long hour = CatalogPolicy.HOUR, now = 100 * hour;
        check(CatalogPolicy.freshRating(now, now - 7 * hour, "7.9"), "rated titles last longer");
        check(!CatalogPolicy.freshRating(now, now - 6 * hour, ""), "refresh unrated releases");
        check(!CatalogPolicy.freshRating(now, now - 24 * hour, "8"), "daily refresh");
        check(!CatalogPolicy.canQuery(now, now + hour, 0, 0), "pause on service quota");
        check(!CatalogPolicy.canQuery(now, 0, now - hour, CatalogPolicy.DAILY_BUDGET), "local quota");
        check(CatalogPolicy.canQuery(now, 0, now - 24 * hour, CatalogPolicy.DAILY_BUDGET), "new window");
        File dir = java.nio.file.Files.createTempDirectory("catalog-test").toFile();
        try {
            CatalogCache cache = new CatalogCache(dir);
            AtomicInteger calls = new AtomicInteger();
            CatalogCache.Load load = () -> "filme" + calls.incrementAndGet();
            check(cache.get("movie1", hour, load).equals("filme1"), "first fetch");
            check(new CatalogCache(dir).get("movie1", hour, load).equals("filme1"), "disk after restart");
            check(cache.get("tv1", hour, load).equals("filme2"), "separate ids");
            check(cache.get("tv1", 0, load).equals("filme3"), "expired disk cache");
            try {
                cache.get("movie1", 0, () -> { throw new IOException(); });
                throw new AssertionError("must report network failure");
            } catch (IOException expected) {}
            check(cache.get("movie1", hour, load).equals("filme1"), "failed refresh preserves good data");
        } finally {
            for (File file : dir.listFiles()) file.delete();
            dir.delete();
        }
    }

    private static java.io.InputStream dataset(String text) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream zip = new java.util.zip.GZIPOutputStream(out)) {
            zip.write(text.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        return new java.io.ByteArrayInputStream(out.toByteArray());
    }

    private static void officialRatings() throws IOException {
        File index = File.createTempFile("imdb-test", ".bin");
        String header = "tconst\taverageRating\tnumVotes\n";
        try {
            String data = header + "tt0001025\t7.8\t413\n" + "tt0000001\t1.0\t20\r\n" + "tt12345678\t10.0\t500";
            check(ImdbIndex.update(index, dataset(data), 3) == 3, "read daily file");
            check(ImdbIndex.lookup(index, "tt0001025").equals("7.8"), "record in shared bucket");
            check(ImdbIndex.lookup(index, "tt0000001").equals("1.0"), "leading zeroes");
            check(ImdbIndex.lookup(index, "tt12345678").equals("10.0"), "eight digit ID");
            check(ImdbIndex.lookup(index, "tt0002049").isEmpty(), "wrong title in same block");
            for (String text : new String[]{header, header + "tt0012345\t15.0\t3\n", "invalid", header + "tt1234567\t7.8\t12"}) {
                try {
                    ImdbIndex.update(index, dataset(text), 2);
                    throw new AssertionError("invalid index replaced valid copy");
                } catch (IOException expected) {}
                check(ImdbIndex.lookup(index, "tt0001025").equals("7.8"), "keep previous file");
            }
            StringBuilder big = new StringBuilder(header);
            for (int n = 1; n <= 1500; n++) big.append("tt").append(1024 * n + 3).append("\t6.2\t5\n");
            check(ImdbIndex.update(index, dataset(big.toString()), 1500) == 1500, "buffer and block growth");
            check(ImdbIndex.lookup(index, "tt1536003").equals("6.2"), "last record");
        } finally {
            index.delete();
        }
    }

    private static void network() {
        for (String url : new String[]{"https://caldav.icloud.com/", "https://p01-caldav.icloud.com:443/abc/Cal%20Name/"}) {
            check(ServicePolicy.calendarEndpoint(URI.create(url)), "calendar should accept " + url);
        }
        for (String url : new String[]{"http://caldav.icloud.com/", "https://noticloud.com/",
                "https://caldav.icloud.com.example.org/", "https://example.org@caldav.icloud.com/",
                "https://caldav.icloud.com:444/", "/relative", "https://caldav.icloud.com/a#b"}) {
            check(!ServicePolicy.calendarEndpoint(URI.create(url)), "calendar should reject " + url);
        }
        check(ServicePolicy.retryDelay(" 12 ", 99) == 12000, "Retry-After");
        for (String header : new String[]{null, "bad", "0", "-1", "9223372036854775807"}) {
            check(ServicePolicy.retryDelay(header, 99) == 99, "invalid retry");
        }
        long at = 1_000_000_000L;
        check(ServicePolicy.liveScore(at, at - 45_000, "in", ""), "live score");
        check(!ServicePolicy.liveScore(at, 0, "in", ""), "restored fixture has no score");
        check(!ServicePolicy.liveScore(at, at - 120_000, "in", ""), "stale score");
        check(!ServicePolicy.liveScore(at, at, "pre", ""), "kickoff alone is insufficient");
        check(!ServicePolicy.liveScore(at, at, "post", "HALFTIME"), "finished game");
        check(ServicePolicy.liveScore(at, at, "in", "HALFTIME"), "halftime");
        check(ServicePolicy.nearGame(at, at + 300_000), "five minutes to kickoff");
        check(!ServicePolicy.nearGame(at, at + 301_000), "future game");
        check(!ServicePolicy.nearGame(at, at - 4*3600_000L), "finished window");
        check(ServicePolicy.offerLifetime(true, false) == 24 * 3600_000L, "all prices expire daily");
        check(ServicePolicy.offerLifetime(false, true) == 6 * 3600_000L, "empty response expires early");
        check(ServicePolicy.offerLifetime(false, false) == 7 * 24 * 3600_000L, "stable subscription");
        check(!ServicePolicy.fresh(100, 101, 20), "clock moved backwards");
        check(!ServicePolicy.fresh(100, 0, 300), "missing cache");
        check(ServicePolicy.fresh(100, 99, 2), "valid cache");
        check(!ServicePolicy.fresh(100, 98, 2), "expired cache");
    }

    private static void calendar() {
        check(!ICloudCalendar.configured(), "tests must have no iCloud account");
        check(ICloudCalendar.addEvent("fixture", "Jogo", 0, 3600000, "", 10) == ICloudCalendar.NOT_SET,
                "an unconfigured calendar must not send an event");
        check(ICloudCalendar.removeEvent("fixture") == ICloudCalendar.NOT_SET, "no account for removal");
        String title = "São Paulo x Grêmio 🏆 • semifinal da competição de futebol • transmissão ao vivo";
        String data = ICloudCalendar.ics("fixture", title, 0, 3600000, "Canal A, B;\nC", 10);
        check(data.endsWith("END:VCALENDAR\r\n"), "closing calendar");
        check(data.contains("DTSTART:19700101T000000Z\r\nDTEND:19700101T010000Z"), "UTC hours");
        check(data.contains("TRIGGER:-PT10M\r\n"), "alarm");
        check(data.contains("DESCRIPTION:Canal A\\, B\\;\\nC\r\n"), "escape notes");
        check(data.contains("\r\n ") && data.replace("\r\n ", "").contains("SUMMARY:" + title), "fold Unicode");
        for (String line : data.split("\r\n")) {
            check(line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 75, "line too long");
        }
    }

    private static void concurrentImages() throws Exception {
        File key = new File("test-poster");
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ImageTransfers transfers = new ImageTransfers();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Runnable request = () -> {
            try {
                transfers.fetch(key, () -> {
                    calls.incrementAndGet();
                    entered.countDown();
                    try {
                        if (!release.await(4, TimeUnit.SECONDS)) throw new IOException("timed out");
                    } catch (InterruptedException e) { throw new IOException(e); }
                });
            } catch (Throwable failure) { error.set(failure); }
        };
        Thread first = new Thread(request), second = new Thread(request);
        first.start();
        check(entered.await(2, TimeUnit.SECONDS), "transfer not started");
        second.start();
        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (second.getState() != Thread.State.WAITING && System.nanoTime() < end) Thread.sleep(1);
            check(second.getState() == Thread.State.WAITING, "identical fetch did not join");
            transfers.fetch(new File("different"), () -> {});
        } finally {
            release.countDown();
            first.join(3000);
            second.join(3000);
        }
        check(!first.isAlive() && !second.isAlive() && error.get() == null && calls.get() == 1, "single download");
        try {
            transfers.fetch(key, () -> { throw new IOException("offline"); });
            throw new AssertionError("lost error");
        } catch (IOException e) {
            check("offline".equals(e.getMessage()), "original failure");
        }
        transfers.fetch(key, () -> calls.incrementAndGet());
        check(calls.get() == 2, "retry after failure");
    }

    private static void motion() {
        for (int hz : new int[]{24, 30, 50, 60, 90, 120}) {
            Spring focus = new Spring(0.32f, 0.78f, 0);
            for (int step = 0; step < hz * 2; step++) {
                if (step < hz / 2) focus.target = step % 2;
                else focus.target = 1;
                focus.step(1f / hz);
                check(Float.isFinite(focus.value) && focus.value >= -0.15f && focus.value <= 1.15f, "overshoot");
            }
            check(focus.settled() && focus.value == 1f, "focus did not settle");
        }
    }

    public static void main(String[] args) throws Exception {
        titleLinks();
        navigation();
        catalogue();
        officialRatings();
        network();
        calendar();
        concurrentImages();
        motion();
        System.out.println("Launcher core: " + checks + " assertions passed.");
    }
}

// Test-only substitutes. The core suite never reads the generated personal Config or invokes Android logging.
final class Config {
    static final String ICLOUD_USER = "", ICLOUD_PASSWORD = "", ICLOUD_CALENDAR = "";
}

final class AppLog {
    static void w(String text) { throw new AssertionError(text); }
}
