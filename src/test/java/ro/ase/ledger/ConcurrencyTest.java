package ro.ase.ledger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

//The failure: a client gets no answer and sends the same payment again and again
// 20 copies arrive at the same moment
// All 20 look up the key, all see "new". Money must still move once.
class ConcurrencyTest extends DbTest {
    private final TxRunner tx = new TxRunner(ds, 10);
    private final Accounts accounts = new Accounts(tx);
    private final TransferService service = new TransferService(tx);
    private UUID system, a, b;

    @BeforeEach
    void setUp() throws Exception {
        system = accounts.create(UUID.randomUUID().toString(), true);
        a = accounts.create(UUID.randomUUID().toString(), false);
        b = accounts.create(UUID.randomUUID().toString(), false);
        service.transfer(UUID.randomUUID().toString(), system, a, 100);
    }

    @Test
    void sameKeyConcurrently() throws Exception {
        String key = UUID.randomUUID().toString();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<TransferResult>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            for (int i = 0; i < 20; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return service.transfer(key, a, b, 40);
                }));
            }
            start.countDown();
            for (Future<TransferResult> f : futures) {
                assertEquals(TransferResult.Status.APPLIED,
                        f.get(60, TimeUnit.SECONDS).status());
            }
        }
        assertEquals(60L, accounts.balance(a));
        assertEquals(40L, accounts.balance(b));
        assertEquals(2L, count("SELECT count(*) FROM entries WHERE idem_key = ?", key));
    }

    @Test
    void oppositeDirections() throws Exception {
        service.transfer(UUID.randomUUID().toString(), system, b, 100);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<TransferResult>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            for (int i = 0; i < 50; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return sendUntilAnswered(a, b, 1);
                }));
                futures.add(pool.submit(() -> {
                    start.await();
                    return sendUntilAnswered(b, a, 1);
                }));
            }
            start.countDown();
            for (Future<TransferResult> f : futures) {
                assertEquals(TransferResult.Status.APPLIED,
                        f.get(60, TimeUnit.SECONDS).status());
            }
        }
        assertEquals(100L, accounts.balance(a));
        assertEquals(100L, accounts.balance(b));
        assertEquals(accounts.balance(a), sumOfEntries(a));
        assertEquals(accounts.balance(b), sumOfEntries(b));
    }

    @Test
    void sameCreateKeyConcurrently() throws Exception {
        String key = UUID.randomUUID().toString();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<UUID>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            for (int i = 0; i < 20; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return accounts.create(key, false);
                }));
            }
            start.countDown();
            UUID first = futures.getFirst().get(60, TimeUnit.SECONDS);
            for (Future<UUID> f : futures) {
                assertEquals(first, f.get(60, TimeUnit.SECONDS));
            }
        }
        assertEquals(1L, count("SELECT count(*) FROM accounts WHERE create_key = ?", key));
    }

    // Client contract from the design: on 503, send again with the same key.
    private TransferResult sendUntilAnswered(UUID from, UUID to, long amount) throws Exception {
        String key = UUID.randomUUID().toString();
        for (int send = 1; ; send++) {
            try {
                return service.transfer(key, from, to, amount);
            } catch (RetryExhaustedException e) {
                if (send == 10) throw e;
                Thread.sleep(ThreadLocalRandom.current().nextLong(500));
            }
        }
    }

    private long count(String sql, String key) throws SQLException {
        return tx.run(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    private long sumOfEntries(UUID account) throws SQLException {
        return tx.run(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT coalesce(sum(amount), 0) FROM entries WHERE account_id = ?")) {
                ps.setObject(1, account);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }
}
