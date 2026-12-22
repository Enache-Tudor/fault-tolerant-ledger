package ro.ase.ledger;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static ro.ase.ledger.DbTest.ds;

public class TxRunnerTest {
    @Test
    void retriesSerializationFailure() throws SQLException {
        AtomicInteger calls = new AtomicInteger();
        int result = new TxRunner(ds, 10, 1).run(c -> {
            if (calls.incrementAndGet() <= 2) throw new SQLException("conflict", "40001");
            return 7;
        });
        assertEquals(7, result);
        assertEquals(3, calls.get());
    }

    @Test
    void givesUpAfterMaxAttempts() throws SQLException{
        AtomicInteger calls = new AtomicInteger();
        assertThrows(RetryExhaustedException.class, () ->
                new TxRunner(ds, 10, 1).run(c -> {
                    calls.incrementAndGet();
                    throw new SQLException("conflict", "40001");
                })
        );
        assertEquals(10, calls.get());
    }

    @Test
    void doesNotRetryOtherErrors(){
        AtomicInteger calls = new AtomicInteger();
        SQLException e = assertThrows(SQLException.class, () ->
                new TxRunner(ds, 10, 1).run(c->{
                    calls.incrementAndGet();
                    throw new SQLException("bad", "42601");
                })
                );
        assertEquals(1,calls.get());
        assertEquals("42601", e.getSQLState());
    }

    @Test
    void doesNotRetryRuntimeException(){
        AtomicInteger calls = new AtomicInteger();
        assertThrows(KeyConflictException.class, () ->{
            new TxRunner(ds, 10, 1).run(c->{
                calls.incrementAndGet();
                throw new KeyConflictException("k");
            });
        });
        assertEquals(1, calls.get());
    }
    @Test
    void keepsOriginalErrorWhenRollbackFails() {
        AtomicInteger calls = new AtomicInteger();
        SQLException e = assertThrows(SQLException.class, () ->
                new TxRunner(ds, 10, 1).run(c -> {
                    calls.incrementAndGet();
                    c.close();   // connection dead, rollback will fail
                    throw new SQLException("bad", "42601");
                })
        );
        assertEquals("42601", e.getSQLState());
        assertEquals(1, calls.get());
    }


}
