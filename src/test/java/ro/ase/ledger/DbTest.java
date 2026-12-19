package ro.ase.ledger;

import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import javax.sql.DataSource;
import java.sql.SQLException;

public abstract class DbTest {
    static final GenericContainer<?> COCKROACH=
            new GenericContainer<>("cockroachdb/cockroach:latest-v26.2")
                    .withExposedPorts(26257, 8080)
                    .withCommand("start-single-node", "--insecure")
                    .waitingFor(Wait.forHttp("/health?ready=1").forPort(8080));
    protected static final DataSource ds;

    static{
        COCKROACH.start();
        PGSimpleDataSource pg = new PGSimpleDataSource();
        pg.setURL("jdbc:postgresql://" + COCKROACH.getHost()+":"+COCKROACH.getMappedPort(26257)+ "/defaultdb?sslmode=disable");
        pg.setUser("root");
        ds=pg;
        try{ new Db(ds).migrate();}
        catch (SQLException e){
            throw new ExceptionInInitializerError(e);
        }

    }
}
