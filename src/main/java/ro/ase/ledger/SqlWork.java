package ro.ase.ledger;

import java.sql.Connection;
import java.sql.SQLException;


//apply=single abstract method
//functionalInterface=interface with one method, allow to pass a lamba
@FunctionalInterface
public interface SqlWork<T> {
    T apply(Connection c) throws SQLException;
}
