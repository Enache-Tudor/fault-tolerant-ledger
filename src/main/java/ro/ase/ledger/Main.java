package ro.ase.ledger;

import org.postgresql.ds.PGSimpleDataSource;


public class Main {
    public static void main(String[] args) throws Exception {
        String dbUrl = setting("DB_URL");
        String token = setting("API_TOKEN");
        int port = Integer.parseInt(setting("PORT"));

        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(dbUrl);

        new Db(ds).migrate();
        TxRunner runner = new TxRunner(ds, 10);
        TransferService service = new TransferService(runner);
        Accounts accounts = new Accounts(runner);
        Api api = new Api(service,accounts ,token, port);
        api.start();
        System.out.println("listening on port " + api.port());
    }

    private static String setting(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("missing environment variable " + name);
        }
        return value;
    }
}