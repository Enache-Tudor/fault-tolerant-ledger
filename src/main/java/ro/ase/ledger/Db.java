package ro.ase.ledger;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

public class Db {
    private final DataSource dataSource;

    public Db(DataSource dataSource) {
        this.dataSource=dataSource;
    }

    public void migrate() throws SQLException{
        String sql;
        try(InputStream in = getClass().getResourceAsStream("/schema.sql")){
            if(in == null){
                throw new IllegalStateException("schema.sql not found on the classpath");
            }
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        catch (IOException e){
            throw new UncheckedIOException(e);
        }
        try (Connection c = dataSource.getConnection();
             Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

}
