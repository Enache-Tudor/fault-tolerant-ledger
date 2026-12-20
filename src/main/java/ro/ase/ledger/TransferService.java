package ro.ase.ledger;


import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

public class TransferService {
    private DataSource dataSource;
    public TransferService(DataSource dataSource) {
        this.dataSource=dataSource;
    }
    public TransferResult transfer(String key, UUID from, UUID to, long amount) throws SQLException {
        if (key == null || key.isBlank() || amount <= 0 || from.equals(to)) {
            throw new IllegalArgumentException("bad transfer request");
        }
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                TransferResult existing = findExisting(c, key, from, to, amount);
                if(existing!=null){
                    c.commit();
                    return existing;
                }
                Long fromBalance = null;
                boolean fromAllowNegative = false;
                boolean toExists = false;

                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT id, balance, allow_negative FROM accounts WHERE id IN (?, ?)")) {
                    ps.setObject(1, from);
                    ps.setObject(2, to);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            UUID id = rs.getObject("id", UUID.class);
                            if (id.equals(from)) {
                                fromBalance = rs.getLong("balance");
                                fromAllowNegative = rs.getBoolean("allow_negative");
                            } else {
                                toExists = true;
                            }
                        }
                    }
                }
                if (fromBalance == null) throw new UnknownAccountException(from);
                if (!toExists) throw new UnknownAccountException(to);
                if (!fromAllowNegative && fromBalance < amount) {
                    insertTransfer(c, key, from, to, amount, "INSUFFICIENT_FUNDS");
                    c.commit();
                    return new TransferResult(TransferResult.Status.INSUFFICIENT_FUNDS);
                }
                insertTransfer(c, key, from, to, amount, "APPLIED");

                insertEntry(c, key, from, amount*(-1));
                insertEntry(c, key, to, amount);

                addToBalance(c,from, amount*(-1));
                addToBalance(c,to,amount);

                c.commit();
                return new TransferResult(TransferResult.Status.APPLIED);
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private TransferResult findExisting(Connection c, String key, UUID from, UUID to, long amount) throws SQLException{
            try(PreparedStatement ps = c.prepareStatement("SELECT from_id, to_id, amount, status FROM transfers where idem_key=?")) {
                ps.setString(1, key);
                try(ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;//new key
                    }
                    String status = rs.getString("status");
                    if (rs.getObject("from_id", UUID.class).equals(from) &&
                            rs.getObject("to_id", UUID.class).equals(to) &&
                            rs.getLong("amount") == amount) {
                        return new TransferResult(TransferResult.Status.valueOf(status));
                    }
                    throw new KeyConflictException(key);
                }
            }
    }

    private void insertTransfer(Connection c, String key, UUID from, UUID to, long amount, String status) throws SQLException{
        try(PreparedStatement ps= c.prepareStatement("INSERT INTO transfers (idem_key, from_id,to_id, amount, status) VALUES (?,?,?,?,?)")){
            ps.setString(1, key);
            ps.setObject(2, from);
            ps.setObject(3,to);
            ps.setLong(4,amount);
            ps.setString(5, status);
            ps.executeUpdate();
        }
    }

    private void insertEntry(Connection c, String key, UUID account, long amount) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO entries (idem_key, account_id, amount) VALUES (?,?,?)")) {
            ps.setString(1, key);
            ps.setObject(2, account);
            ps.setObject(3, amount);
            ps.executeUpdate();
        }
    }
    private void addToBalance(Connection c,UUID account, long amount) throws SQLException{
        try(PreparedStatement ps = c.prepareStatement("UPDATE accounts SET balance= balance + ? WHERE id= ?")){
            ps.setLong(1, amount);
            ps.setObject(2,account);
            ps.executeUpdate();
        }
    }
}
