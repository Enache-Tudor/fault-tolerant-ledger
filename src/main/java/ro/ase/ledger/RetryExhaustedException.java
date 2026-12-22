package ro.ase.ledger;

import java.sql.SQLException;

public class RetryExhaustedException extends RuntimeException {
    public RetryExhaustedException(int attempts, SQLException last) {
        super("gave up after " + attempts + " attempts", last);
    }
}