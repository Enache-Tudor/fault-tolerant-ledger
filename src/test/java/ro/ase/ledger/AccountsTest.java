package ro.ase.ledger;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AccountsTest extends DbTest {
    private final Accounts accounts = new Accounts(ds);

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
}
