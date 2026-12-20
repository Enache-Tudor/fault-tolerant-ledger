package ro.ase.ledger;

import java.util.UUID;

public class UnknownAccountException extends RuntimeException {
    public UnknownAccountException(UUID id) {
        super("unknown account: " + id);
    }
}
