package ro.ase.ledger;


import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

public class Accounts {
    private final TxRunner tx;
    public Accounts(TxRunner tx){
        this.tx = tx;

    }
    // two clients with the same new key can both get here; the unique key makes one fail with 23505,
    public UUID create(String createKey, boolean allowNegatives) throws SQLException{
        return tx.run(c-> doCreate(c, createKey, allowNegatives));

    }
    private UUID doCreate(Connection c, String createdKey, boolean allowsNegative) throws SQLException{
        try(PreparedStatement ps = c.prepareStatement("SELECT  id,allow_negative FROM accounts WHERE create_key=?")){
            ps.setString(1,createdKey);
            try(ResultSet rs = ps.executeQuery()){
                if(rs.next()){
                    if(rs.getBoolean("allow_negative")!=allowsNegative){
                        throw new KeyConflictException(createdKey);
                    }
                    return rs.getObject("id", UUID.class);
                }
            }
        }

        UUID id = UUID.randomUUID();
        int partition = Math.floorMod(id.hashCode(), 64);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO accounts (id, create_key, partition_id, allow_negative) VALUES (?, ?, ?, ?)")) {
            ps.setObject(1, id);
            ps.setString(2, createdKey);
            ps.setInt(3, partition);
            ps.setBoolean(4, allowsNegative);
            ps.executeUpdate();
        }
        return id;

    }
    public long balance(UUID id) throws SQLException{
        return tx.run(c->{
                try(PreparedStatement ps = c.prepareStatement("SELECT balance FROM accounts WHERE id= ?")) {
                    ps.setObject(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) throw new IllegalArgumentException("unknown account " + id);
                        return rs.getLong(1);
                    }
                }
        });
    }
}
