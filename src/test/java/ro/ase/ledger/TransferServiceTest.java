package ro.ase.ledger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

public class TransferServiceTest extends DbTest{
    private final Accounts accounts = new Accounts(new TxRunner(ds, 10));
    private final TransferService service = new TransferService(new TxRunner(ds, 10));
    private UUID system, a, b;

    @BeforeEach
    void setUp() throws Exception {
        system = accounts.create(UUID.randomUUID().toString(), true);
        a = accounts.create(UUID.randomUUID().toString(), false);
        b = accounts.create(UUID.randomUUID().toString(), false);
        service.transfer(UUID.randomUUID().toString(), system, a, 100);
    }

    //return [0]=how many entry rows, [1]=sum of the entrie(expected 0)
    private long[] countAndSum(String key) throws SQLException {
        try(Connection c = ds.getConnection();
            PreparedStatement ps = c.prepareStatement(
                    "SELECT count(*), coalesce(sum(amount),0) FROM entries WHERE idem_key=?"
            )
        ){
            ps.setString(1,key);
            try(ResultSet rs = ps.executeQuery()){
                rs.next();
                return new long[] {rs.getLong(1), rs.getLong(2)};
            }
        }
    }

    @Test
    void appliesOnce() throws Exception {
        String key = UUID.randomUUID().toString();

        TransferResult first = service.transfer(key, a, b, 40);
        TransferResult second = service.transfer(key, a, b, 40);

        assertEquals(TransferResult.Status.APPLIED, first.status());
        assertEquals(TransferResult.Status.APPLIED, second.status());
        assertEquals(60L, accounts.balance(a));
        assertEquals(40L, accounts.balance(b));

        long[] entries = countAndSum(key);
        assertEquals(2L, entries[0]);
        assertEquals(0L, entries[1]);
    }
    @Test
    void rejectOverdraft() throws Exception{
        String key = UUID.randomUUID().toString();

        TransferResult transfer = service.transfer(key, a, b, 101);

        //check transfer status
        assertEquals(TransferResult.Status.INSUFFICIENT_FUNDS, transfer.status());

        //check entry count and balance
        long[] result = countAndSum(key);
        assertEquals(0L, result[0]);
        assertEquals(100L, accounts.balance(a));
        assertEquals(0L, accounts.balance(b));

        service.transfer(UUID.randomUUID().toString(), system, a, 500);
        TransferResult transfer2 = service.transfer(key, a, b, 101);

        assertEquals(TransferResult.Status.INSUFFICIENT_FUNDS, transfer2.status());
    }

    @Test
    void keyReuseWithOtherPayload() throws Exception {
        String key = UUID.randomUUID().toString();

        TransferResult first = service.transfer(key, a, b, 40);
        assertEquals(TransferResult.Status.APPLIED, first.status());

        assertThrows(KeyConflictException.class,
                () -> service.transfer(key, a, b, 41));

        assertEquals(60L, accounts.balance(a));
        assertEquals(40L, accounts.balance(b));
    }

    @Test
    void invalidInput() {
        String key = UUID.randomUUID().toString();

        assertThrows(IllegalArgumentException.class, () -> service.transfer(key, a, b, 0));
        assertThrows(IllegalArgumentException.class, () -> service.transfer(key, a, b, -1));
        assertThrows(IllegalArgumentException.class, () -> service.transfer(key, a, a, 10));
    }

    @Test
    void unknownAccount() throws Exception {
        String key = UUID.randomUUID().toString();

        assertThrows(UnknownAccountException.class,
                () -> service.transfer(key, a, UUID.randomUUID(), 10));

        // nothing stored under the key, so the same key works once the account exists
        UUID c = accounts.create(UUID.randomUUID().toString(), false);
        TransferResult result = service.transfer(key, a, c, 10);

        assertEquals(TransferResult.Status.APPLIED, result.status());
        assertEquals(90L, accounts.balance(a));
        assertEquals(10L, accounts.balance(c));
    }
    @Test
    void unknownCommitIsResolved() throws Exception {
        AtomicBoolean lie = new AtomicBoolean(true);
        TransferService lying = new TransferService(
                new TxRunner(LyingCommitDataSource.wrap(ds, lie), 10));
        String key = UUID.randomUUID().toString();

        TransferResult result = lying.transfer(key, a, b, 40);

        assertFalse(lie.get());   // the lie really happened
        assertEquals(TransferResult.Status.APPLIED, result.status());
        assertEquals(60L, accounts.balance(a));
        assertEquals(40L, accounts.balance(b));

        long[] entries = countAndSum(key);
        assertEquals(2L, entries[0]);
        assertEquals(0L, entries[1]);
    }
}
