package ro.ase.ledger;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;

public class TxRunner {
    private final DataSource ds;
    private int maxAttempts;
    private long baseDelayMs;//prod =10ms, test=1ms

    public TxRunner(DataSource ds, int maxAttempts) { this(ds, maxAttempts, 10); }

    public TxRunner(DataSource ds, int maxAttempts, long baseDelayMs) {
        this.ds=ds;
        this.maxAttempts=maxAttempts;
        this.baseDelayMs=baseDelayMs;
    }
    public <T> T run(SqlWork<T> work) throws SQLException {
        for(int attempts = 1; ;attempts++){
            try{
                return runOnce(work);
            }
            catch (SQLException e){
                if(!isRetryable(e))
                    throw e;
                if(attempts==maxAttempts){
                    throw new  RetryExhaustedException(attempts, e);
                }
            }
            sleepBeforeRetry(attempts);
        }
    }
    private <T> T runOnce(SqlWork<T> work) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                T result = work.apply(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                rollback(c,e);
                throw e;
            }
        }
    }

    private boolean isRetryable(SQLException e){
        String state = e.getSQLState();
        if("40001".equals(state) || "40003".equals(state) || "23505".equals(state))
            return true;
        if(state!=null){
            if(state.startsWith("08"))
                return true;
        }
        return false;
    }

    private void sleepBeforeRetry(int attempts) {
        long cap = Math.min(1000, baseDelayMs << (attempts - 1));
        long delay = ThreadLocalRandom.current().nextLong(cap + 1);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ie);
        }
    }

    private void rollback(Connection c, Exception e){
        try{
            c.rollback();
        }
        catch (SQLException rollBackerror){
            e.addSuppressed(rollBackerror);
        }
    }
}