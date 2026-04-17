package com.vaultpay;

import com.sun.net.httpserver.HttpServer;
import com.vaultpay.config.DatabaseConfig;
import com.vaultpay.config.CorsFilter;
import com.vaultpay.controllers.AccountController;
import com.vaultpay.controllers.TransactionController;
import com.vaultpay.controllers.StatementController;
import com.vaultpay.controllers.AuthController;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Properties;
import java.util.logging.Logger;

public class Application {
    private static final Logger logger = Logger.getLogger(Application.class.getName());

    public static void main(String[] args) throws IOException {
        Properties props = loadProperties();
        DatabaseConfig.initialize(props.getProperty("db.url", "jdbc:sqlite:vaultpay.db"));

        int port = Integer.parseInt(props.getProperty("server.port", "8080"));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);

        AuthController authController = new AuthController(props);
        AccountController accountController = new AccountController();
        TransactionController transactionController = new TransactionController();
        StatementController statementController = new StatementController(props);

        server.createContext("/api/auth", authController::handle);
        server.createContext("/api/accounts", accountController::handle);
        server.createContext("/api/transactions", transactionController::handle);
        server.createContext("/api/statements", statementController::handle);
        server.createContext("/health", exchange -> {
            String response = "{\"status\":\"healthy\",\"service\":\"vaultpay-api\"}";
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length());
            exchange.getResponseBody().write(response.getBytes());
            exchange.getResponseBody().close();
        });

        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(
            Integer.parseInt(props.getProperty("db.pool.size", "10"))
        ));

        server.start();
        logger.info("VaultPay API running on port " + port);
    }

    private static Properties loadProperties() {
        Properties props = new Properties();
        try (var is = Application.class.getResourceAsStream("/application.properties")) {
            if (is != null) props.load(is);
        } catch (IOException e) {
            logger.warning("Could not load application.properties: " + e.getMessage());
        }
        System.getProperties().forEach((k, v) -> {
            if (k.toString().startsWith("vaultpay.")) {
                props.setProperty(k.toString().substring(9), v.toString());
            }
        });
        return props;
    }
}
