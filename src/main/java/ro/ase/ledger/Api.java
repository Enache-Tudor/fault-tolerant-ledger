package ro.ase.ledger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class Api {
    private final HttpServer server;
    private final ExecutorService pool;
    private final TransferService service;
    private final String token;


    private static final ObjectMapper JSON = new ObjectMapper();
    private static final System.Logger LOG = System.getLogger(Api.class.getName());

    private record TransferRequest(UUID from, UUID to, long amount) {}

    public Api(TransferService service, String token, int port) throws IOException {
        this.service = service;
        this.token = token;
        pool = Executors.newFixedThreadPool(16);
        server = HttpServer.create(new InetSocketAddress(port),0);
        server.createContext("/transfers", this::handleTransfer);
        server.setExecutor(pool);
    }

    public void start(){
        server.start();
    }

    public void stop(){
        server.stop(0);
        pool.shutdown();
    }
    private void handleTransfer(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (!("Bearer " + token).equals(auth)){
            send(exchange,401, "error", "wrong or missing token");
            return;
        }
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        if(key==null || key.isBlank()){
            send(exchange, 400, "error", "missing Idempotency-Key header");
            return;
        }
        if(key.startsWith("sys:")){
            send(exchange, 400, "error", "keys starting with sys: are reserved");
            return;
        }

        TransferRequest request;
        try{
            request = readRequest(exchange);

        }
        catch (JsonProcessingException | IllegalArgumentException e){
            send(exchange,400, "error", "invalid body: need from and to as UUIDs and amount as a whole number");
            return;
        }
        TransferResult result;
        try {
            result=service.transfer(key, request.from(),request.to(),request.amount());
        } catch (IllegalArgumentException e) {
            send(exchange, 400, "error", e.getMessage());
            return;
        } catch (UnknownAccountException e) {
            send(exchange, 404, "error", e.getMessage());
            return;
        } catch (KeyConflictException e) {
            send(exchange, 409, "error", e.getMessage());
            return;
        } catch (RetryExhaustedException e) {
            exchange.getResponseHeaders().set("Retry-After", "1");
            send(exchange, 503, "error", "temporarily unavailable, retry with the same key");
            return;
        } catch (SQLException | RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "transfer failed", e);
            send(exchange,500, "error", "internal error");
            return;
        }
        if(result.status() == TransferResult.Status.APPLIED){
            send(exchange, 200, "status", result.status().name());
        }
        else{
            send(exchange, 422, "status", result.status().name());
        }

    }

    public int port(){
        return server.getAddress().getPort();
    }
    private void send(HttpExchange exchange, int status, String name, String value) throws IOException {
        byte[] body = JSON.writeValueAsBytes(Map.of(name, value));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
    private TransferRequest readRequest(HttpExchange exchange) throws IOException {
        JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
        JsonNode amount = body.path("amount");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong()) {
            throw new IllegalArgumentException("amount must be a whole number");
        }
        UUID from = UUID.fromString(body.path("from").asText());
        UUID to = UUID.fromString(body.path("to").asText());
        return new TransferRequest(from, to, amount.longValue());
    }

}
