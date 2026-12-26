package ro.ase.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AccountApiTest extends DbTest {
    private static final HttpClient client = HttpClient.newHttpClient();
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Accounts accounts = new Accounts(new TxRunner(ds, 10));
    private final TransferService service = new TransferService(new TxRunner(ds, 10));
    private Api api;

    // History reads the database as it was about 5 seconds ago.
    // The test tables are brand new, so wait until they exist at that time too.
    @BeforeAll
    static void waitUntilHistoryCanBeRead() throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (true) {
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeQuery("SELECT count(*) FROM entries AS OF SYSTEM TIME follower_read_timestamp()");
                return;
            } catch (SQLException e) {
                if (System.currentTimeMillis() > deadline) throw e;
                Thread.sleep(500);
            }
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        api = new Api(service, accounts, "test-token", 0);
        api.start();
    }

    @AfterEach
    void stop() {
        api.stop();
    }

    private HttpResponse<String> create(String token, String key, String json) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + api.port() + "/accounts"))
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (key != null) request.header("Idempotency-Key", key);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    // no key: a read changes nothing, so repeating it is safe
    private HttpResponse<String> get(String token, String path) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + api.port() + path)).GET();
        if (token != null) request.header("Authorization", "Bearer " + token);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private UUID newAccount(boolean allowNegative) throws SQLException {
        return accounts.create(UUID.randomUUID().toString(), allowNegative);
    }

    // asks again every 500 ms until the history has the expected size, for at most 15 seconds
    private JsonNode waitForEntries(String path, int expected) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (true) {
            HttpResponse<String> response = get("test-token", path);
            assertEquals(200, response.statusCode());
            JsonNode entries = JSON.readTree(response.body());
            if (entries.size() == expected) return entries;
            if (System.currentTimeMillis() > deadline) {
                fail("wanted " + expected + " entries, got " + entries.size());
            }
            Thread.sleep(500);
        }
    }

    // ---------- POST /accounts ----------

    @Test
    void sameKeyGivesSameAccount() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = "{\"allowNegative\":false}";

        HttpResponse<String> first = create("test-token", key, body);
        HttpResponse<String> retry = create("test-token", key, body);
        HttpResponse<String> other = create("test-token", UUID.randomUUID().toString(), body);

        assertEquals(200, first.statusCode());
        assertEquals(200, retry.statusCode());
        assertEquals(first.body(), retry.body());      // same key, same id
        assertNotEquals(first.body(), other.body());   // new key, new id
        assertTrue(first.body().startsWith("{\"id\":\""));
    }

    @Test
    void sameKeyOtherPayload() throws Exception {
        String key = UUID.randomUUID().toString();
        HttpResponse<String> first = create("test-token",key, "{\"allowNegative\":false}");
        HttpResponse<String> retry = create("test-token",key,"{\"allowNegative\":true}");

        assertEquals(200, first.statusCode());
        assertEquals(409, retry.statusCode());
    }

    @Test
    void badBody() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = "{}";

        HttpResponse<String> response = create("test-token",key,body);

        assertEquals(400, response.statusCode());
        assertEquals("{\"error\":\"invalid body: need allowNegative as true or false\"}", response.body());
    }

    @Test
    void createWithoutToken() throws Exception {
        HttpResponse<String> response = create(null, UUID.randomUUID().toString(), "{\"allowNegative\":false}");

        assertEquals(401, response.statusCode());
    }

    @Test
    void createWithoutKey() throws Exception {
        HttpResponse<String> response = create("test-token", null, "{\"allowNegative\":false}");

        assertEquals(400, response.statusCode());
    }

    @Test
    void createWithSystemKey() throws Exception {
        HttpResponse<String> response = create("test-token", "sys:abc", "{\"allowNegative\":false}");

        assertEquals(400, response.statusCode());
    }

    @Test
    void wrongMethod() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + api.port() + "/accounts"))
                .header("Authorization", "Bearer test-token")
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(405, response.statusCode());
        assertEquals("POST", response.headers().firstValue("Allow").orElse("none"));
    }

    // ---------- GET /accounts/{id}/balance ----------

    @Test
    void balanceAfterTransfer() throws Exception {
        UUID bank = newAccount(true);
        UUID a = newAccount(false);
        service.transfer(UUID.randomUUID().toString(), bank, a, 100);

        HttpResponse<String> response = get("test-token", "/accounts/" + a + "/balance");   // no waiting: exact at once

        assertEquals(200, response.statusCode());
        assertEquals("{\"balance\":100}", response.body());
    }

    @Test
    void balanceUnknownAccount() throws Exception {
        UUID nobody = UUID.randomUUID();

        HttpResponse<String> response = get("test-token", "/accounts/" + nobody + "/balance");

        assertEquals(404, response.statusCode());
        assertEquals("{\"error\":\"unknown account: " + nobody + "\"}", response.body());
    }

    @Test
    void balanceBadId() throws Exception {
        HttpResponse<String> response = get("test-token", "/accounts/hello/balance");

        assertEquals(400, response.statusCode());
        assertEquals("{\"error\":\"account id must be a UUID\"}", response.body());
    }

    @Test
    void balanceWithoutToken() throws Exception {
        HttpResponse<String> response = get(null, "/accounts/" + newAccount(false) + "/balance");

        assertEquals(401, response.statusCode());
    }

    @Test
    void balanceWrongMethod() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + api.port() + "/accounts/" + newAccount(false) + "/balance"))
                .header("Authorization", "Bearer test-token")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(405, response.statusCode());
        assertEquals("GET", response.headers().firstValue("Allow").orElse("none"));
    }

    @Test
    void unknownPath() throws Exception {
        HttpResponse<String> response = get("test-token", "/accounts/" + newAccount(false) + "/something");

        assertEquals(404, response.statusCode());
        assertEquals("{\"error\":\"not found\"}", response.body());
    }

    // ---------- GET /accounts/{id}/entries ----------

    @Test
    void entriesNewestFirst() throws Exception {
        UUID bank = newAccount(true);
        UUID a = newAccount(false);
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        service.transfer(first, bank, a, 100);
        service.transfer(second, a, bank, 30);

        JsonNode entries = waitForEntries("/accounts/" + a + "/entries", 2);

        assertEquals(second, entries.get(0).path("key").asText());
        assertEquals(-30, entries.get(0).path("amount").asLong());   // money out
        assertEquals(first, entries.get(1).path("key").asText());
        assertEquals(100, entries.get(1).path("amount").asLong());   // money in
        Instant newer = Instant.parse(entries.get(0).path("createdAt").asText());
        Instant older = Instant.parse(entries.get(1).path("createdAt").asText());
        assertTrue(newer.isAfter(older));
    }

    @Test
    void entriesOfNewAccount() throws Exception {
        UUID a = newAccount(false);

        HttpResponse<String> response = get("test-token", "/accounts/" + a + "/entries");   // at once: must not be 404

        assertEquals(200, response.statusCode());
        assertEquals("[]", response.body());
    }

    @Test
    void entriesLimit() throws Exception {
        UUID bank = newAccount(true);
        UUID a = newAccount(false);
        for (int amount = 1; amount <= 51; amount++) {
            service.transfer(UUID.randomUUID().toString(), bank, a, amount);
        }
        String path = "/accounts/" + a + "/entries";

        assertEquals(51, waitForEntries(path + "?limit=200", 51).size());   // the maximum is allowed
        assertEquals(50, waitForEntries(path, 50).size());                  // no limit means 50

        JsonNode two = waitForEntries(path + "?limit=2", 2);
        assertEquals(51, two.get(0).path("amount").asLong());               // the newest ones
        assertEquals(50, two.get(1).path("amount").asLong());
    }

    @Test
    void entriesBadLimit() throws Exception {
        String path = "/accounts/" + newAccount(false) + "/entries?limit=";

        for (String limit : new String[] {"0", "-1", "201", "1.5", "abc", ""}) {
            HttpResponse<String> response = get("test-token", path + limit);
            assertEquals(400, response.statusCode(), "limit=" + limit);
            assertTrue(response.body().contains("limit"), "limit=" + limit);   // the error is about the limit
        }
    }

    @Test
    void entriesUnknownAccount() throws Exception {
        UUID nobody = UUID.randomUUID();

        HttpResponse<String> response = get("test-token", "/accounts/" + nobody + "/entries");

        assertEquals(404, response.statusCode());
        assertEquals("{\"error\":\"unknown account: " + nobody + "\"}", response.body());
    }

    @Test
    void entriesBadId() throws Exception {
        HttpResponse<String> response = get("test-token", "/accounts/hello/entries");

        assertEquals(400, response.statusCode());
        assertEquals("{\"error\":\"account id must be a UUID\"}", response.body());
    }

    @Test
    void entriesWithoutToken() throws Exception {
        HttpResponse<String> response = get(null, "/accounts/" + newAccount(false) + "/entries");

        assertEquals(401, response.statusCode());
    }
}
