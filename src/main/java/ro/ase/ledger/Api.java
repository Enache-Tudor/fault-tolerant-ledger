package ro.ase.ledger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class Api {
    private final HttpServer server;
    private final ExecutorService pool;
    private final TransferService service;
    private final String token;
    private final Accounts accounts;


    private static final ObjectMapper JSON = new ObjectMapper();
    private static final System.Logger LOG = System.getLogger(Api.class.getName());

    private record TransferRequest(UUID from, UUID to, long amount) {}

    public Api(TransferService service, Accounts accounts, String token, int port) throws IOException {
        this.service = service;
        this.token = token;
        this.accounts=accounts;
        pool = Executors.newFixedThreadPool(16);
        server = HttpServer.create(new InetSocketAddress(port),0);
        server.createContext("/transfers", this::handleTransfer);
        server.createContext("/accounts", this::handleAccounts);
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
        if (!tokenOk(exchange)) return;
        if (!methodOk(exchange, "POST")) return;
        String key = readKey(exchange);
        if (key == null) return;

        // try 1: read the body
        TransferRequest request;
        try {
            request = readRequest(exchange);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            send(exchange, 400, "error", "invalid body: need from and to as UUIDs and amount as a whole number");
            return;
        }

        // try 2: move the money
        TransferResult result;
        try {
            result = service.transfer(key, request.from(), request.to(), request.amount());
        } catch (SQLException | RuntimeException e) {
            sendFailure(exchange, e);
            return;
        }

        if (result.status() == TransferResult.Status.APPLIED) {
            send(exchange, 200, "status", result.status().name());
        } else {
            send(exchange, 422, "status", result.status().name());
        }
    }
    private void handleAccounts(HttpExchange exchange) throws IOException {
        if (!tokenOk(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String[] parts = path.split("/");   // "/accounts/ID/balance" gives "", "accounts", "ID", "balance"

        if (path.equals("/accounts")) {
            createAccount(exchange);
        } else if (parts.length == 4 && parts[1].equals("accounts") && parts[3].equals("balance")) {
            readBalance(exchange, parts[2]);
        } else if (parts.length == 4 && parts[1].equals("accounts") && parts[3].equals("entries")) {
            readEntries(exchange, parts[2]);
        }
        else {
            send(exchange, 404, "error", "not found");
        }
    }
    private void createAccount(HttpExchange exchange) throws IOException {
        if (!methodOk(exchange, "POST")) return;

        String key = readKey(exchange);
        if(key==null) return;

        boolean allowNegative;
        try{
            allowNegative =readAllowNegative(exchange);
        }
        catch (JsonProcessingException | IllegalArgumentException e){
            send(exchange,400, "error","invalid body: need allowNegative as true or false");
            return;
        }

        UUID id;
        try{
            id = accounts.create(key,allowNegative);
        }
        catch (SQLException | RuntimeException e){
            sendFailure(exchange,e);
            return;
        }

        send(exchange,200,"id", id.toString());
    }

    public int port(){
        return server.getAddress().getPort();
    }
    private void send(HttpExchange exchange, int status, String name, Object value) throws IOException {
        sendJson(exchange, status, Map.of(name, value));
    }

    private void sendJson(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] body = JSON.writeValueAsBytes(value);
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
    // true = token is good. false = 401 is already sent, stop.
    private boolean tokenOk(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (!("Bearer " + token).equals(auth)) {
            send(exchange, 401, "error", "wrong or missing token");
            return false;
        }
        return true;
    }
    // true = right method. false = 405 is already sent, stop.
    private boolean methodOk(HttpExchange exchange, String allowed) throws IOException {
        if (!exchange.getRequestMethod().equals(allowed)) {
            exchange.getResponseHeaders().set("Allow", allowed);
            send(exchange, 405, "error", "method not allowed");
            return false;
        }
        return true;
    }
    // returns the key. null = 400 is already sent, stop.
    private String readKey(HttpExchange exchange) throws IOException {
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");

        if(key==null || key.isBlank()){
            send(exchange, 400, "error", "missing Idempotency-Key header");
            return null;
        }
        if(key.startsWith("sys:")){
            send(exchange, 400, "error", "keys starting with sys: are reserved");
            return null;
        }
        return key;

    }
    private void sendFailure(HttpExchange exchange, Exception e) throws IOException {
        switch (e) {
            case IllegalArgumentException bad -> send(exchange, 400, "error", bad.getMessage());
            case UnknownAccountException unknown -> send(exchange, 404, "error", unknown.getMessage());
            case KeyConflictException conflict -> send(exchange, 409, "error", conflict.getMessage());
            case RetryExhaustedException tired -> {
                exchange.getResponseHeaders().set("Retry-After", "1");
                send(exchange, 503, "error", "temporarily unavailable, retry with the same key");
            }
            default -> {
                LOG.log(System.Logger.Level.ERROR, "request failed", e);
                send(exchange, 500, "error", "internal error");
            }
        }
    }
    private boolean readAllowNegative(HttpExchange exchange) throws IOException {
        JsonNode allow = JSON.readTree(exchange.getRequestBody().readAllBytes()).path("allowNegative");
        if (!allow.isBoolean()) {
            throw new IllegalArgumentException("allowNegative must be true or false");
        }
        return allow.booleanValue();
    }
    private void readBalance(HttpExchange exchange, String idText) throws IOException {
        if (!methodOk(exchange, "GET")) return;
        UUID id;
        try {
            id = UUID.fromString(idText);
        } catch (IllegalArgumentException e) {
            send(exchange, 400, "error", "account id must be a UUID");
            return;
        }
        long balance;
        try {
            balance = accounts.balance(id);
        } catch (SQLException | RuntimeException e) {
            sendFailure(exchange, e);
            return;
        }

        send(exchange, 200, "balance", balance);
    }
    private int readLimit(HttpExchange exchange) {
        String query = exchange.getRequestURI().getQuery();   // the part after "?", or null
        if (query == null) return 50;
        for (String part : query.split("&")) {
            if (part.startsWith("limit=")) {
                int limit = Integer.parseInt(part.substring("limit=".length()));
                if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit out of range");
                return limit;
            }
        }
        return 50;
    }
    private void readEntries(HttpExchange exchange, String idText) throws IOException {
        if(!methodOk(exchange,"GET")) return;

        int limit;
        try{
            limit = readLimit(exchange);
        }
        catch (IllegalArgumentException e){
            send(exchange, 400, "error", "limit must be a whole number from 1 to 200");
            return;
        }
        UUID id;
        try {
            id = UUID.fromString(idText);
        } catch (IllegalArgumentException e) {
            send(exchange, 400, "error", "account id must be a UUID");
            return;
        }
        List<Entry> entries;
        try{
            entries = accounts.entries(id, limit);
        }
        catch (SQLException | RuntimeException e) {
            sendFailure(exchange,e);
            return;
        }
        sendJson(exchange,200,entries);
    }

}
