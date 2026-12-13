package sync;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static sync.AutoSync.Status.*;

class AutoSyncTest {
    @TempDir Path dir;
    private HttpServer server;
    private String url, baseline;
    private Path file;
    private final WebDavClient client = new WebDavClient();
    private final Set<SyncCategory> scope = EnumSet.of(SyncCategory.KEYMAPS);
    private final AtomicInteger puts = new AtomicInteger();
    private volatile byte[] archive;
    private volatile int failure;
    private volatile boolean rejectWrite;

    private Snapshot cloud(String xml) {
        return new Snapshot(Map.of("keymaps/a.xml", xml.getBytes(StandardCharsets.UTF_8),
            "colors/theme.xml", "<theme/>".getBytes(StandardCharsets.UTF_8)), "other.plugin");
    }
    @BeforeEach void setup() throws Exception {
        file = Files.writeString(Files.createDirectory(dir.resolve("keymaps")).resolve("a.xml"), "<original/>");
        archive = cloud("<original/>").encode();
        baseline = cloud("<original/>").filtered(scope).fingerprint();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/dav/", ex -> {
            try (ex) {
                if (failure != 0) { ex.sendResponseHeaders(failure, -1); return; }
                ex.getResponseHeaders().set("ETag", "\"v1\"");
                switch (ex.getRequestMethod()) {
                    case "GET" -> {
                        if (archive == null) { ex.sendResponseHeaders(404, -1); return; }
                        ex.sendResponseHeaders(200, archive.length);
                        ex.getResponseBody().write(archive);
                    }
                    case "PROPFIND" -> ex.sendResponseHeaders(207, -1);
                    case "PUT" -> {
                        puts.incrementAndGet();
                        if (rejectWrite || !"\"v1\"".equals(ex.getRequestHeaders().getFirst("If-Match"))) {
                            ex.sendResponseHeaders(412, -1); return;
                        }
                        archive = ex.getRequestBody().readAllBytes();
                        ex.sendResponseHeaders(204, -1);
                    }
                    default -> ex.sendResponseHeaders(200, -1);
                }
            }
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/dav/";
    }
    @AfterEach void stop() { server.stop(0); }
    private AutoSync.Result check(String previous, boolean scheduled) throws Exception {
        return AutoSync.check(client, url, "", "", new ConfigStore(dir), "", scope, previous, () -> scheduled);
    }
    @Test void startupOnlyReadsThenScheduledUploadPreservesUnselectedAndSkipsRepeat() throws Exception {
        assertEquals(baseline, check(null, false).baseline());
        Files.writeString(file, "<changed/>");
        assertEquals(PENDING, check(baseline, false).status());
        assertEquals(0, puts.get());
        var uploaded = check(baseline, true);
        assertEquals(UPLOADED, uploaded.status());
        var result = Snapshot.decode(archive);
        assertEquals("other.plugin", result.plugins);
        assertTrue(result.files.containsKey("colors/theme.xml"));
        assertEquals(cloud("<changed/>").fingerprint(), result.fingerprint());
        assertEquals(CURRENT, check(uploaded.baseline(), true).status());
        assertEquals(1, puts.get());
    }
    @Test void initialMismatchCloudChangeAndConflictNeverOverwrite() throws Exception {
        archive = cloud("<remote/>").encode();
        assertEquals(FIRST_SYNC, check(null, true).status());
        assertEquals(CLOUD_CHANGED, check(baseline, true).status());
        Files.writeString(file, "<local/>");
        assertEquals(CONFLICT, check(baseline, true).status());
        assertEquals("<local/>", Files.readString(file));
        assertEquals(0, puts.get());
    }
    @Test void deletionAndMissingCloudRequireReview() throws Exception {
        Files.delete(file);
        assertEquals(DELETION, check(baseline, true).status());
        archive = null;
        var missing = check(baseline, true);
        assertEquals(FIRST_SYNC, missing.status());
        assertNull(missing.baseline());
        assertEquals(0, puts.get());
    }
    @Test void concurrentWriteRejectedWithoutUnconditionalRetry() throws Exception {
        var before = archive;
        Files.writeString(file, "<local/>");
        rejectWrite = true;
        var conflict = check(baseline, true);
        assertEquals(CONFLICT, conflict.status());
        assertNull(conflict.baseline());
        rejectWrite = false;
        assertEquals(FIRST_SYNC, check(conflict.baseline(), true).status());
        assertArrayEquals(before, archive);
        assertEquals(1, puts.get());
    }
    @Test void permissionAndConnectionFailuresDoNotUpload() {
        failure = 403;
        assertThrows(IOException.class, () -> check(baseline, true));
        server.stop(0);
        assertThrows(IOException.class, () -> check(baseline, true));
        assertEquals(0, puts.get());
    }
}
