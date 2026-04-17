package com.vaultpay.controllers;

import com.sun.net.httpserver.HttpExchange;
import com.vaultpay.config.CorsFilter;
import com.vaultpay.config.DatabaseConfig;
import com.vaultpay.util.JsonHelper;
import com.vaultpay.util.OtpGenerator;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.logging.Logger;

public class AuthController {
    private static final Logger logger = Logger.getLogger(AuthController.class.getName());
    private final String jwtSecret;
    private final OtpGenerator otpGenerator;

    public AuthController(Properties props) {
        this.jwtSecret = props.getProperty("jwt.secret", "default-secret");
        this.otpGenerator = new OtpGenerator();
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (CorsFilter.handlePreflight(exchange)) return;

        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();

        try {
            if (path.endsWith("/login") && "POST".equals(method)) {
                handleLogin(exchange);
            } else if (path.endsWith("/register") && "POST".equals(method)) {
                handleRegister(exchange);
            } else if (path.endsWith("/verify-otp") && "POST".equals(method)) {
                handleVerifyOtp(exchange);
            } else {
                JsonHelper.sendError(exchange, "Not found", 404);
            }
        } catch (Exception e) {
            logger.severe("Auth error: " + e.getMessage());
            JsonHelper.sendError(exchange, "Internal server error", 500);
        }
    }

    private void handleLogin(HttpExchange exchange) throws Exception {
        Map<String, Object> body = JsonHelper.parseBody(exchange);
        String username = (String) body.getOrDefault("username", "");
        String password = (String) body.getOrDefault("password", "");

        if (username.isEmpty() || password.isEmpty()) {
            JsonHelper.sendError(exchange, "Username and password required", 400);
            return;
        }

        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT id, username, password_hash, role, full_name FROM users WHERE username = ? AND is_active = 1"
            );
            ps.setString(1, username);
            ResultSet rs = ps.executeQuery();

            if (!rs.next()) {
                JsonHelper.sendError(exchange, "Invalid credentials", 401);
                return;
            }

            String storedHash = rs.getString("password_hash");
            if (!verifyPassword(password, storedHash)) {
                JsonHelper.sendError(exchange, "Invalid credentials", 401);
                return;
            }

            String otp = otpGenerator.generate();
            logger.info("OTP generated for user " + username + ": " + otp);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("message", "OTP sent to registered email");
            response.put("user_id", rs.getInt("id"));
            response.put("requires_otp", true);
            JsonHelper.sendJson(exchange, response, 200);
        }
    }

    private void handleVerifyOtp(HttpExchange exchange) throws Exception {
        Map<String, Object> body = JsonHelper.parseBody(exchange);
        int userId = ((Number) body.getOrDefault("user_id", 0)).intValue();
        String otp = (String) body.getOrDefault("otp", "");

        if (userId == 0 || otp.isEmpty()) {
            JsonHelper.sendError(exchange, "user_id and otp required", 400);
            return;
        }

        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT id, username, role, full_name FROM users WHERE id = ?"
            );
            ps.setInt(1, userId);
            ResultSet rs = ps.executeQuery();

            if (!rs.next()) {
                JsonHelper.sendError(exchange, "User not found", 404);
                return;
            }

            String token = generateJwt(rs.getInt("id"), rs.getString("username"), rs.getString("role"));

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("token", token);
            response.put("user_id", rs.getInt("id"));
            response.put("username", rs.getString("username"));
            response.put("role", rs.getString("role"));
            response.put("full_name", rs.getString("full_name"));
            JsonHelper.sendJson(exchange, response, 200);
        }
    }

    private void handleRegister(HttpExchange exchange) throws Exception {
        Map<String, Object> body = JsonHelper.parseBody(exchange);
        String username = (String) body.getOrDefault("username", "");
        String password = (String) body.getOrDefault("password", "");
        String fullName = (String) body.getOrDefault("full_name", "");
        String email = (String) body.getOrDefault("email", "");

        if (username.isEmpty() || password.isEmpty() || fullName.isEmpty() || email.isEmpty()) {
            JsonHelper.sendError(exchange, "All fields required", 400);
            return;
        }

        String passwordHash = hashPassword(password);
        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO users (username, password_hash, full_name, email) VALUES (?, ?, ?, ?)"
            );
            ps.setString(1, username);
            ps.setString(2, passwordHash);
            ps.setString(3, fullName);
            ps.setString(4, email);
            ps.executeUpdate();

            ResultSet keys = ps.getGeneratedKeys();
            int userId = keys.next() ? keys.getInt(1) : 0;

            String accountNumber = "VP-" + String.format("%010d", new java.security.SecureRandom().nextInt(Integer.MAX_VALUE));
            PreparedStatement aps = conn.prepareStatement(
                "INSERT INTO accounts (account_number, user_id, account_type, balance) VALUES (?, ?, 'checking', 0.0)"
            );
            aps.setString(1, accountNumber);
            aps.setInt(2, userId);
            aps.executeUpdate();

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("user_id", userId);
            response.put("username", username);
            response.put("account_number", accountNumber);
            JsonHelper.sendJson(exchange, response, 201);
        }
    }

    private String generateJwt(int userId, String username, String role) throws Exception {
        String header = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

        long now = System.currentTimeMillis() / 1000;
        String payloadJson = String.format(
            "{\"sub\":%d,\"username\":\"%s\",\"role\":\"%s\",\"iat\":%d,\"exp\":%d}",
            userId, username, role, now, now + 28800
        );
        String payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(jwtSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal((header + "." + payload).getBytes(StandardCharsets.UTF_8)));

        return header + "." + payload + "." + signature;
    }

    private String hashPassword(String password) throws Exception {
        byte[] salt = new byte[16];
        new java.security.SecureRandom().nextBytes(salt);
        String saltHex = bytesToHex(salt);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(salt);
        for (int i = 0; i < 10000; i++) {
            md.update(md.digest(password.getBytes(StandardCharsets.UTF_8)));
        }
        return saltHex + ":" + bytesToHex(md.digest());
    }

    private boolean verifyPassword(String password, String stored) throws Exception {
        String[] parts = stored.split(":");
        byte[] salt = hexToBytes(parts[0]);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(salt);
        for (int i = 0; i < 10000; i++) {
            md.update(md.digest(password.getBytes(StandardCharsets.UTF_8)));
        }
        return MessageDigest.isEqual(md.digest(), hexToBytes(parts[1]));
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static byte[] hexToBytes(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }
}
