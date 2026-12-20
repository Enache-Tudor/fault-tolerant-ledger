package ro.ase.ledger;

public class KeyConflictException extends RuntimeException {
    public KeyConflictException(String key) {
        super("key has been used with another payload: " + key);
    }
}
