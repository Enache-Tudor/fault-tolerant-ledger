package ro.ase.ledger;

public record TransferResult(Status status) {
    public enum Status {APPLIED, INSUFFICIENT_FUNDS}
}
