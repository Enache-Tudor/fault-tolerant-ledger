package ro.ase.ledger;

public record Entry(String key, long amount, String createdAt) {}