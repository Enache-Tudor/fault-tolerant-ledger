package ro.ase.ledger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

public class ApiTest extends DbTest{
    private Accounts accounts = new Accounts(new TxRunner(ds, 10));
    private TransferService service = new TransferService(new TxRunner(ds,10));
    private UUID a,b,system;
    private Api api;
    private static HttpClient client = HttpClient.newHttpClient();
    private HttpResponse<String> post(String token, String key, String json) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + api.port() + "/transfers"))
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (key != null) request.header("Idempotency-Key", key);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
    @BeforeEach
    void setUp() throws Exception {
        system = accounts.create(UUID.randomUUID().toString(), true);
        a = accounts.create(UUID.randomUUID().toString(), false);
        b = accounts.create(UUID.randomUUID().toString(), false);
        service.transfer(UUID.randomUUID().toString(), system, a, 100);
        api = new Api(service,accounts ,"test-token",0);
        api.start();
    }

    private String json(UUID from, UUID to, String amount) {
        return "{\"from\":\"" + from + "\",\"to\":\"" + to + "\",\"amount\":" + amount + "}";
    }

    @AfterEach
    void stop(){
        api.stop();
    }
    @Test
    void wrongToken() throws Exception {
        // prepare
        String key = UUID.randomUUID().toString();

        // send
        HttpResponse<String> response = post("bad-token", key, json(a, b, "40"));

        // check
        assertEquals(401, response.statusCode());
        assertEquals(100L, accounts.balance(a));   // no money moved
    }

    @Test
    void missingToken() throws Exception {
        String key = UUID.randomUUID().toString();

        HttpResponse<String> response = post(null, key, json(a,b,"40"));

        assertEquals(401, response.statusCode());
        assertEquals(100L,accounts.balance(a));
    }

    @Test
    void missingKey() throws Exception {
        HttpResponse<String> response = post("test-token", null, json(a,b,"40"));

        assertEquals(400, response.statusCode());
        assertEquals(100L, accounts.balance(a));
    }


    @Test
    void zeroAmount() throws Exception {
        String key = UUID.randomUUID().toString();

        HttpResponse<String> response = post("test-token", key, json(a,b,"0"));
        assertEquals(400, response.statusCode());
        assertEquals(100L, accounts.balance(a));
    }

    @Test
    void systemKey() throws Exception {
        HttpResponse<String> response = post("test-token", "sys:abc", json(a,b,"40"));
        assertEquals(400, response.statusCode());
        assertEquals(100L, accounts.balance(a));
    }

    @Test
    void sameAccount() throws Exception{
        String key = UUID.randomUUID().toString();
        HttpResponse<String> response = post("test-token", key, json(a,a,"40"));
        assertEquals(400, response.statusCode());
        assertEquals(100L, accounts.balance(a));
    }

    @Test
    void brokenJson() throws Exception {
        String key = UUID.randomUUID().toString();

        HttpResponse<String> response = post("test-token", key, "{oops");   // not JSON

        assertEquals(400, response.statusCode());
        assertEquals(100L, accounts.balance(a));
    }

    @Test
    void missingAmount() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = "{\"from\":\"" + a + "\",\"to\":\"" + b + "\"}";

        HttpResponse<String> response = post("test-token", key, body);

        assertEquals(400, response.statusCode());
        assertEquals(100L, accounts.balance(a));
    }

    @Test
    void fractionalAmount() throws Exception {
        String key = UUID.randomUUID().toString();

        HttpResponse<String> response = post("test-token", key, json(a,b,"1.5"));

        assertEquals(400, response.statusCode());
        assertEquals(100L, accounts.balance(a));
    }

    @Test
    void overdraft() throws Exception {
        String key = UUID.randomUUID().toString();

        HttpResponse<String> response = post("test-token", key, json(a,b,"101"));

        assertEquals("{\"status\":\"INSUFFICIENT_FUNDS\"}", response.body());
        assertEquals(422, response.statusCode());
        assertEquals(100L, accounts.balance(a));
    }

    @Test
    void applied() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = json(a, b, "40");

        HttpResponse<String> first = post("test-token", key, body);
        HttpResponse<String> second = post("test-token", key, body);   // the retry

        assertEquals(200, first.statusCode());
        assertEquals(200, second.statusCode());
        assertEquals("{\"status\":\"APPLIED\"}", first.body());
        assertEquals("{\"status\":\"APPLIED\"}", second.body());
        assertEquals(60L, accounts.balance(a));   // moved once
        assertEquals(40L, accounts.balance(b));
    }

    @Test
    void unknownAccount() throws Exception {
        String key = UUID.randomUUID().toString();
        HttpResponse<String> response = post("test-token", key, json(a,UUID.randomUUID(), "40"));

        assertEquals(404, response.statusCode());
        assertEquals(100L, accounts.balance(a));
    }
    @Test
    void keyReuse() throws Exception {
        String key = UUID.randomUUID().toString();
        HttpResponse<String> response = post("test-token", key, json(a,b,"40"));
        HttpResponse<String> response2 = post("test-token", key, json(a,b,"41"));

        assertEquals(200, response.statusCode());
        assertEquals(409, response2.statusCode());
        assertEquals(60L, accounts.balance(a));
    }
    @Test
    void retriesExhausted() throws Exception {
        DataSource alwaysConflicts = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> { throw new SQLException("conflict", "40001"); });

        api.stop();   // swap the good server for one with the fake database
        api = new Api(new TransferService(new TxRunner(alwaysConflicts, 10, 1)),accounts ,"test-token", 0);
        api.start();

        HttpResponse<String> response = post("test-token", UUID.randomUUID().toString(), json(a, b, "40"));

        assertEquals(503, response.statusCode());
        assertTrue(response.headers().firstValue("Retry-After").isPresent());
        assertEquals(100L, accounts.balance(a));
    }
    @Test
    void unexpectedError() throws Exception {
        DataSource brokenSql = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> { throw new SQLException("secret sql test", "42601"); });

        api.stop();   // swap the good server for one with the fake database
        api = new Api(new TransferService(new TxRunner(brokenSql, 10, 1)), accounts,"test-token", 0);
        api.start();

        HttpResponse<String> response = post("test-token", UUID.randomUUID().toString(), json(a, b, "40"));

        assertEquals(500, response.statusCode());
        assertEquals("{\"error\":\"internal error\"}", response.body());
        assertEquals(100L, accounts.balance(a));
    }
    @Test
    void wrongMethod() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + api.port() + "/transfers"))
                .header("Authorization", "Bearer test-token")
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(405, response.statusCode());
        assertEquals("POST", response.headers().firstValue("Allow").orElse("none"));
    }
}
