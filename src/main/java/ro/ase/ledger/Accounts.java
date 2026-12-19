package ro.ase.ledger;


import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

public class Accounts {
    private final DataSource ds;
    public Accounts(DataSource ds){
        this.ds = ds;

    }
    // two clients with the same new key can both get here; the unique key makes one fail with 23505,
    // retried in Task 3
    public UUID create(String createKey, boolean allowNegatives) throws SQLException{
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id FROM accounts WHERE create_key = ?")) {
            ps.setString(1, createKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getObject(1, UUID.class);
            }
        }
        UUID id = UUID.randomUUID();
        int partition = Math.floorMod(id.hashCode(), 64);
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO accounts (id, create_key, partition_id, allow_negative) VALUES (?, ?, ?, ?)")) {
            ps.setObject(1, id);
            ps.setString(2, createKey);
            ps.setInt(3, partition);
            ps.setBoolean(4, allowNegatives);
            ps.executeUpdate();
        }
        return id;

    }
    public long balance(UUID id) throws SQLException{
        try(Connection c = ds.getConnection();
            PreparedStatement ps = c.prepareStatement("SELECT balance FROM accounts WHERE id= ?")){
            ps.setObject(1, id);
            try(ResultSet rs = ps.executeQuery()){
                if(!rs.next()) throw new IllegalArgumentException("unknown account " + id);
                return rs.getLong(1);
            }
        }


    }
}
