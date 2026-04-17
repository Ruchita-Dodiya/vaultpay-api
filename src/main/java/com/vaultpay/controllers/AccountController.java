package com.vaultpay.controllers;

import com.sun.net.httpserver.HttpExchange;
import com.vaultpay.config.CorsFilter;
import com.vaultpay.config.DatabaseConfig;
import com.vaultpay.util.JsonHelper;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.logging.Logger;

public class AccountController {
    private static final Logger logger = Logger.getLogger(AccountController.class.getName());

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

            if ("GET".equals(method) && path.matches(".*/accounts/\\d+$")) {
                String accountId = path.substring(path.lastIndexOf('/') + 1);
                getAccount(exchange, Integer.parseInt(accountId));
            } else if ("GET".equals(method)) {
                listAccounts(exchange);
            } else if ("POST".equals(method) && path.endsWith("/transfer")) {
                handleTransfer(exchange);
            } else {
                JsonHelper.sendError(exchange, "Not found", 404);
            }
        } catch (Exception e) {
            logger.severe("Account error: " + e.getMessage());
            JsonHelper.sendError(exchange, "Internal server error", 500);
        }
    }

    private void getAccount(HttpExchange exchange, int accountId) throws Exception {
        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT a.*, u.full_name as owner_name FROM accounts a JOIN users u ON a.user_id = u.id WHERE a.id = ?"
            );
            ps.setInt(1, accountId);
            ResultSet rs = ps.executeQuery();

            if (!rs.next()) {
                JsonHelper.sendError(exchange, "Account not found", 404);
                return;
            }

            Map<String, Object> account = new LinkedHashMap<>();
            account.put("id", rs.getInt("id"));
            account.put("account_number", rs.getString("account_number"));
            account.put("account_type", rs.getString("account_type"));
            account.put("balance", rs.getDouble("balance"));
            account.put("currency", rs.getString("currency"));
            account.put("status", rs.getString("status"));
            account.put("owner_name", rs.getString("owner_name"));
            account.put("created_at", rs.getString("created_at"));

            JsonHelper.sendJson(exchange, account, 200);
        }
    }

    private void listAccounts(HttpExchange exchange) throws Exception {
        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT a.id, a.account_number, a.account_type, a.balance, a.currency, a.status, a.created_at FROM accounts a WHERE a.status = 'active'"
            );
            ResultSet rs = ps.executeQuery();
            List<Map<String, Object>> accounts = new ArrayList<>();

            while (rs.next()) {
                Map<String, Object> account = new LinkedHashMap<>();
                account.put("id", rs.getInt("id"));
                account.put("account_number", rs.getString("account_number"));
                account.put("account_type", rs.getString("account_type"));
                account.put("balance", rs.getDouble("balance"));
                account.put("currency", rs.getString("currency"));
                account.put("status", rs.getString("status"));
                accounts.add(account);
            }

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("accounts", accounts);
            response.put("count", accounts.size());
            JsonHelper.sendJson(exchange, response, 200);
        }
    }

    private void handleTransfer(HttpExchange exchange) throws Exception {
        Map<String, Object> body = JsonHelper.parseBody(exchange);
        int fromAccountId = ((Number) body.getOrDefault("from_account_id", 0)).intValue();
        int toAccountId = ((Number) body.getOrDefault("to_account_id", 0)).intValue();
        double amount = ((Number) body.getOrDefault("amount", 0.0)).doubleValue();
        String description = (String) body.getOrDefault("description", "Wire transfer");

        if (fromAccountId == 0 || toAccountId == 0 || amount <= 0) {
            JsonHelper.sendError(exchange, "Invalid transfer parameters", 400);
            return;
        }

        if (fromAccountId == toAccountId) {
            JsonHelper.sendError(exchange, "Cannot transfer to the same account", 400);
            return;
        }

        try (Connection conn = DatabaseConfig.getConnection()) {
            conn.setAutoCommit(false);
            try {
                PreparedStatement checkBalance = conn.prepareStatement(
                    "SELECT balance FROM accounts WHERE id = ? AND status = 'active'"
                );
                checkBalance.setInt(1, fromAccountId);
                ResultSet rs = checkBalance.executeQuery();

                if (!rs.next()) {
                    JsonHelper.sendError(exchange, "Source account not found", 404);
                    conn.rollback();
                    return;
                }

                if (rs.getDouble("balance") < amount) {
                    JsonHelper.sendError(exchange, "Insufficient funds", 400);
                    conn.rollback();
                    return;
                }

                PreparedStatement debit = conn.prepareStatement(
                    "UPDATE accounts SET balance = balance - ? WHERE id = ?"
                );
                debit.setDouble(1, amount);
                debit.setInt(2, fromAccountId);
                debit.executeUpdate();

                PreparedStatement credit = conn.prepareStatement(
                    "UPDATE accounts SET balance = balance + ? WHERE id = ?"
                );
                credit.setDouble(1, amount);
                credit.setInt(2, toAccountId);
                credit.executeUpdate();

                String txRef = "TX-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase();
                PreparedStatement txn = conn.prepareStatement(
                    "INSERT INTO transactions (transaction_ref, from_account_id, to_account_id, amount, type, status, description, completed_at) VALUES (?, ?, ?, ?, 'transfer', 'completed', ?, CURRENT_TIMESTAMP)"
                );
                txn.setString(1, txRef);
                txn.setInt(2, fromAccountId);
                txn.setInt(3, toAccountId);
                txn.setDouble(4, amount);
                txn.setString(5, description);
                txn.executeUpdate();

                conn.commit();

                Map<String, Object> response = new LinkedHashMap<>();
                response.put("transaction_ref", txRef);
                response.put("status", "completed");
                response.put("amount", amount);
                JsonHelper.sendJson(exchange, response, 200);
            } catch (Exception e) {
                conn.rollback();
                throw e;
            }
        }
    }
}
