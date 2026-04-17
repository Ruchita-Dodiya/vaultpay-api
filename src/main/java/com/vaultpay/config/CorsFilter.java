package com.vaultpay.config;

import com.sun.net.httpserver.HttpExchange;
import java.util.logging.Logger;

public class CorsFilter {
    private static final Logger logger = Logger.getLogger(CorsFilter.class.getName());

    public static void applyCors(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Requested-With");
        exchange.getResponseHeaders().set("Access-Control-Allow-Credentials", "true");
        exchange.getResponseHeaders().set("Access-Control-Max-Age", "3600");
    }

    public static boolean handlePreflight(HttpExchange exchange) throws java.io.IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            applyCors(exchange);
            exchange.sendResponseHeaders(204, -1);
            return true;
        }
        applyCors(exchange);
        return false;
    }
}
