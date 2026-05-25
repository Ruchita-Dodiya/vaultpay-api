package com.vaultpay.controllers;

import com.sun.net.httpserver.HttpExchange;
import com.vaultpay.config.CorsFilter;
import com.vaultpay.config.DatabaseConfig;
import com.vaultpay.util.JsonHelper;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.logging.Logger;

public class StatementController {
    private static final Logger logger = Logger.getLogger(StatementController.class.getName());
    private final String uploadDir;
    private final String pdfTool;

    public StatementController(Properties props) {
        this.uploadDir = props.getProperty("statement.upload.dir", "statements");
        this.pdfTool = props.getProperty("pdf.tool", "wkhtmltopdf");
        new File(uploadDir).mkdirs();
    }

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

            if ("POST".equals(method) && path.endsWith("/upload-xml")) {
                parseXmlStatement(exchange);
            } else if ("POST".equals(method) && path.endsWith("/generate-pdf")) {
                generatePdfStatement(exchange);
            } else if ("GET".equals(method)) {
                listStatements(exchange);
            } else {
                JsonHelper.sendError(exchange, "Not found", 404);
            }
        } catch (Exception e) {
            logger.severe("Statement error: " + e.getMessage());
            JsonHelper.sendError(exchange, "Internal server error", 500);
        }
    }

    private void parseXmlStatement(HttpExchange exchange) throws Exception {
        byte[] xmlData = exchange.getRequestBody().readAllBytes();

        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        org.w3c.dom.Document doc = builder.parse(new ByteArrayInputStream(xmlData));

        doc.getDocumentElement().normalize();
        org.w3c.dom.NodeList transactions = doc.getElementsByTagName("transaction");

        List<Map<String, Object>> parsed = new ArrayList<>();
        int imported = 0;

        try (Connection conn = DatabaseConfig.getConnection()) {
            for (int i = 0; i < transactions.getLength(); i++) {
                org.w3c.dom.Element tx = (org.w3c.dom.Element) transactions.item(i);

                String ref = getElementText(tx, "reference");
                String amountStr = getElementText(tx, "amount");
                String type = getElementText(tx, "type");
                String description = getElementText(tx, "description");
                String date = getElementText(tx, "date");

                double amount = 0;
                try { amount = Double.parseDouble(amountStr); } catch (NumberFormatException ignored) {}

                PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO transactions (transaction_ref, amount, type, status, description, created_at) VALUES (?, ?, ?, 'imported', ?, ?)"
                );
                ps.setString(1, ref != null ? ref : "XML-" + UUID.randomUUID().toString().substring(0, 8));
                ps.setDouble(2, amount);
                ps.setString(3, type != null ? type : "credit");
                ps.setString(4, description);
                ps.setString(5, date);
                ps.executeUpdate();
                imported++;

                Map<String, Object> record = new LinkedHashMap<>();
                record.put("reference", ref);
                record.put("amount", amount);
                record.put("type", type);
                parsed.add(record);
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("message", "XML statement parsed");
        response.put("transactions_imported", imported);
        response.put("records", parsed);
        JsonHelper.sendJson(exchange, response, 200);
    }

    private void generatePdfStatement(HttpExchange exchange) throws Exception {
        Map<String, Object> body = JsonHelper.parseBody(exchange);
        int accountId = ((Number) body.getOrDefault("account_id", 0)).intValue();
        String periodStart = (String) body.getOrDefault("period_start", "");
        String periodEnd = (String) body.getOrDefault("period_end", "");

        if (accountId == 0 || periodStart.isEmpty() || periodEnd.isEmpty()) {
            JsonHelper.sendError(exchange, "account_id, period_start, and period_end required", 400);
            return;
        }

        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT account_number FROM accounts WHERE id = ?"
            );
            ps.setInt(1, accountId);
            ResultSet rs = ps.executeQuery();
            if (!rs.next()) {
                JsonHelper.sendError(exchange, "Account not found", 404);
                return;
            }

            String accountNumber = rs.getString("account_number");
            String htmlContent = buildStatementHtml(conn, accountId, accountNumber, periodStart, periodEnd);

            File tmpHtml = File.createTempFile("statement_", ".html");
            try (FileWriter fw = new FileWriter(tmpHtml)) {
                fw.write(htmlContent);
            }

            String outputFile = uploadDir + "/" + accountNumber + "_" + periodStart + "_" + periodEnd + ".pdf";

            String cmd = pdfTool + " --quiet " + tmpHtml.getAbsolutePath() + " " + outputFile;
            Process process = Runtime.getRuntime().exec(new String[]{"/bin/sh", "-c", cmd});
            int exitCode = process.waitFor();
            tmpHtml.delete();

            if (exitCode != 0) {
                JsonHelper.sendError(exchange, "PDF generation failed", 500);
                return;
            }

            PreparedStatement saveSt = conn.prepareStatement(
                "INSERT INTO statements (account_id, period_start, period_end, file_path, format) VALUES (?, ?, ?, ?, 'pdf')"
            );
            saveSt.setInt(1, accountId);
            saveSt.setString(2, periodStart);
            saveSt.setString(3, periodEnd);
            saveSt.setString(4, outputFile);
            saveSt.executeUpdate();

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("message", "Statement generated");
            response.put("file", outputFile);
            JsonHelper.sendJson(exchange, response, 200);
        }
    }

    private void listStatements(HttpExchange exchange) throws Exception {
        Map<String, String> params = JsonHelper.parseQueryParams(exchange.getRequestURI().getQuery());
        int accountId = Integer.parseInt(params.getOrDefault("account_id", "0"));

        try (Connection conn = DatabaseConfig.getConnection()) {
            PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM statements WHERE account_id = ? ORDER BY created_at DESC"
            );
            ps.setInt(1, accountId);
            ResultSet rs = ps.executeQuery();

            List<Map<String, Object>> statements = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> st = new LinkedHashMap<>();
                st.put("id", rs.getInt("id"));
                st.put("period_start", rs.getString("period_start"));
                st.put("period_end", rs.getString("period_end"));
                st.put("format", rs.getString("format"));
                st.put("created_at", rs.getString("created_at"));
                statements.add(st);
            }

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("statements", statements);
            JsonHelper.sendJson(exchange, response, 200);
        }
    }

    private String buildStatementHtml(Connection conn, int accountId, String accountNumber, String start, String end) throws Exception {
        PreparedStatement ps = conn.prepareStatement(
            "SELECT * FROM transactions WHERE (from_account_id = ? OR to_account_id = ?) AND created_at BETWEEN ? AND ? ORDER BY created_at"
        );
        ps.setInt(1, accountId);
        ps.setInt(2, accountId);
        ps.setString(3, start);
        ps.setString(4, end);
        ResultSet rs = ps.executeQuery();

        StringBuilder rows = new StringBuilder();
        while (rs.next()) {
            rows.append(String.format("<tr><td>%s</td><td>%s</td><td>%.2f %s</td><td>%s</td><td>%s</td></tr>",
                rs.getString("created_at"), rs.getString("transaction_ref"),
                rs.getDouble("amount"), rs.getString("currency"),
                rs.getString("type"), rs.getString("status")));
        }

        return String.format("""
            <!DOCTYPE html><html><head><title>VaultPay Statement</title>
            <style>body{font-family:Arial;margin:40px}h1{color:#1a365d}table{width:100%%;border-collapse:collapse}th{background:#2b6cb0;color:white;padding:10px}td{padding:8px;border-bottom:1px solid #e2e8f0}</style>
            </head><body>
            <h1>Account Statement</h1>
            <p>Account: %s | Period: %s to %s</p>
            <table><tr><th>Date</th><th>Reference</th><th>Amount</th><th>Type</th><th>Status</th></tr>%s</table>
            </body></html>""", accountNumber, start, end, rows.toString());
    }

    private String getElementText(org.w3c.dom.Element parent, String tagName) {
        org.w3c.dom.NodeList list = parent.getElementsByTagName(tagName);
        if (list.getLength() > 0) return list.item(0).getTextContent();
        return null;
    }
}
