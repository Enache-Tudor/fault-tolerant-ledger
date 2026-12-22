package ro.ase.ledger;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AccountsTest extends DbTest {
    private final Accounts accounts = new Accounts(new TxRunner(ds, 10));

    @Test
    void newAccountHasZeroBalance() throws Exception {
        UUID id = accounts.create(UUID.randomUUID().toString(), false);
        assertEquals(0L, accounts.balance(id));
    }
    @Test
    void sameCreateKeyReturnsSameAccount() throws Exception {
        String key = UUID.randomUUID().toString();
        UUID first = accounts.create(key, false);
        UUID second = accounts.create(key, false);
        assertEquals(first, second);
    }

    @Test
    void sameCreateKeyOtherPayload() throws SQLException {
        String key = UUID.randomUUID().toString();
        UUID acc = accounts.create(key, false);
        assertThrows(KeyConflictException.class, ()->{
           UUID acc2=accounts.create(key, true);
        });
    }
}
