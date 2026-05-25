package com.vaultpay.controllers;

import com.sun.net.httpserver.HttpExchange;
import com.vaultpay.config.CorsFilter;
import com.vaultpay.config.DatabaseConfig;
import com.vaultpay.util.JsonHelper;

import java.io.IOException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.logging.Logger;

public class TransactionController {
    private static final Logger logger = Logger.getLogger(TransactionController.class.getName());

    public void handle(HttpExchange exchange) throws IOException {
        if (CorsFilter.handlePreflight(exchange)) return;

        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();

        try {
            String token = JsonHelper.extractToken(exchange);
            if (token == null) {
                JsonHelper.sendError(exchange, "Authentication required", 401);
                return;
            }

            if ("GET".equals(method) && path.endsWith("/search")) {
                searchTransactions(exchange);
            } else if ("GET".equals(method) && path.matches(".*/transactions/\\d+$")) {
                String txId = path.substring(path.lastIndexOf('/') + 1);
                getTransaction(exchange, Integer.parseInt(txId));
            } else if ("GET".equals(method)) {
                listTransactions(exchange);
            } else if ("POST".equals(method) && path.endsWith("/batch-import")) {
                batchImport(exchange);
            } else if ("POST".equals(method) && path.endsWith("/verify-integrity")) {
                verifyIntegrity(exchange);
            } else {
                JsonHelper.sendError(exchange, "Not found", 404);
            }
        } catch (Exception e) {
            logger.severe("Transaction error: " + e.getMessage());
            JsonHelper.sendError(exchange, "Internal server error", 500);
        }
    }

    private void searchTransactions(HttpExchange exchange) throws Exception {
        Map<String, String> params = JsonHelper.parseQueryParams(exchange.getRequestURI().getQuery());
        String query = params.getOrDefault("q", "");
        String dateFrom = params.getOrDefault("from", "");
        String dateTo = params.getOrDefault("to", "");
        String type = params.getOrDefault("type", "");

        StringBuilder sql = new StringBuilder(
            "SELECT t.*, a1.account_number as from_account, a2.account_number as to_account " +
            "FROM transactions t " +
            "LEFT JOIN accounts a1 ON t.from_account_id = a1.id " +
            "LEFT JOIN accounts a2 ON t.to_account_id = a2.id WHERE 1=1"
        );

        List<Object> sqlParams = new ArrayList<>();

        if (!query.isEmpty()) {
            sql.append(" AND (t.transaction_ref LIKE ? OR t.description LIKE ?)");
            String likeQuery = "%" + query + "%";
            sqlParams.add(likeQuery);
            sqlParams.add(likeQuery);
        }
        if (!dateFrom.isEmpty()) {
            sql.append(" AND t.created_at >= ?");
            sqlParams.add(dateFrom);
        }
        if (!dateTo.isEmpty()) {
            sql.append(" AND t.created_at <= ?");
            sqlParams.add(dateTo);
        }
        if (!type.isEmpty()) {
            sql.append(" AND t.type = ?");
            sqlParams.add(type);
        }

        sql.append(" ORDER BY t.created_at DESC LIMIT 100");

        try (Connection conn = DatabaseConfig.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {

            for (int i = 0; i < sqlParams.size(); i++) {
                ps.setObject(i + 1, sqlParams.get(i));
            }

            List<Map<String, Object>> transactions = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    transactions.add(resultSetToMap(rs));
                }
            }

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("transactions", transactions);
            response.put("count", transactions.size());
            JsonHelper.sendJson(exchange, response, 200);
        }
    }

    private void getTransaction(HttpExchange exchange, int txId) throws Exception {
        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT t.*, a1.account_number as from_account, a2.account_number as to_account " +
                "FROM transactions t " +
                "LEFT JOIN accounts a1 ON t.from_account_id = a1.id " +
                "LEFT JOIN accounts a2 ON t.to_account_id = a2.id WHERE t.id = ?"
            );
            ps.setInt(1, txId);
            ResultSet rs = ps.executeQuery();

            if (!rs.next()) {
                JsonHelper.sendError(exchange, "Transaction not found", 404);
                return;
            }
            JsonHelper.sendJson(exchange, resultSetToMap(rs), 200);
        }
    }

    private void listTransactions(HttpExchange exchange) throws Exception {
        Map<String, String> params = JsonHelper.parseQueryParams(exchange.getRequestURI().getQuery());
        int limit = Math.min(Integer.parseInt(params.getOrDefault("limit", "50")), 200);
        int offset = Integer.parseInt(params.getOrDefault("offset", "0"));

        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT t.*, a1.account_number as from_account, a2.account_number as to_account " +
                "FROM transactions t " +
                "LEFT JOIN accounts a1 ON t.from_account_id = a1.id " +
                "LEFT JOIN accounts a2 ON t.to_account_id = a2.id " +
                "ORDER BY t.created_at DESC LIMIT ? OFFSET ?"
            );
            ps.setInt(1, limit);
            ps.setInt(2, offset);
            ResultSet rs = ps.executeQuery();

            List<Map<String, Object>> transactions = new ArrayList<>();
            while (rs.next()) {
                transactions.add(resultSetToMap(rs));
            }

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("transactions", transactions);
            response.put("count", transactions.size());
            JsonHelper.sendJson(exchange, response, 200);
        }
    }

    private void batchImport(HttpExchange exchange) throws Exception {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");

        if (contentType != null && contentType.contains("application/octet-stream")) {
            byte[] data = exchange.getRequestBody().readAllBytes();
            java.io.ObjectInputStream ois = new java.io.ObjectInputStream(
                new java.io.ByteArrayInputStream(data)
            );
            Object imported = ois.readObject();
            ois.close();

            if (imported instanceof List<?> records) {
                int processed = 0;
                try (Connection conn = DatabaseConfig.getConnection()) {
                    for (Object record : records) {
                        if (record instanceof Map<?, ?> txData) {
                            PreparedStatement ps = conn.prepareStatement(
                                "INSERT INTO transactions (transaction_ref, amount, type, status, description) VALUES (?, ?, ?, 'imported', ?)"
                            );
                            ps.setString(1, "IMP-" + UUID.randomUUID().toString().substring(0, 8));
                            ps.setDouble(2, ((Number) txData.getOrDefault("amount", 0)).doubleValue());
                            ps.setString(3, (String) txData.getOrDefault("type", "transfer"));
                            ps.setString(4, (String) txData.getOrDefault("description", ""));
                            ps.executeUpdate();
                            processed++;
                        }
                    }
                }
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("message", "Batch import complete");
                response.put("records_processed", processed);
                JsonHelper.sendJson(exchange, response, 200);
            } else {
                JsonHelper.sendError(exchange, "Invalid import data format", 400);
            }
        } else {
            JsonHelper.sendError(exchange, "Content-Type must be application/octet-stream", 400);
        }
    }

    private void verifyIntegrity(HttpExchange exchange) throws Exception {
        Map<String, Object> body = JsonHelper.parseBody(exchange);
        int transactionId = ((Number) body.getOrDefault("transaction_id", 0)).intValue();

        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement("SELECT * FROM transactions WHERE id = ?");
            ps.setInt(1, transactionId);
            ResultSet rs = ps.executeQuery();

            if (!rs.next()) {
                JsonHelper.sendError(exchange, "Transaction not found", 404);
                return;
            }

            String data = rs.getString("transaction_ref") + rs.getDouble("amount") +
                          rs.getString("type") + rs.getString("created_at");

            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(data.getBytes());
            StringBuilder computed = new StringBuilder();
            for (byte b : digest) computed.append(String.format("%02x", b));

            String stored = rs.getString("checksum");
            boolean valid = stored != null && stored.equals(computed.toString());

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("transaction_id", transactionId);
            response.put("checksum_valid", valid);
            response.put("computed_checksum", computed.toString());
            JsonHelper.sendJson(exchange, response, 200);
        }
    }

    private Map<String, Object> resultSetToMap(ResultSet rs) throws Exception {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", rs.getInt("id"));
        map.put("transaction_ref", rs.getString("transaction_ref"));
        map.put("from_account", rs.getString("from_account"));
        map.put("to_account", rs.getString("to_account"));
        map.put("amount", rs.getDouble("amount"));
        map.put("currency", rs.getString("currency"));
        map.put("type", rs.getString("type"));
        map.put("status", rs.getString("status"));
        map.put("description", rs.getString("description"));
        map.put("created_at", rs.getString("created_at"));
        return map;
    }
}
