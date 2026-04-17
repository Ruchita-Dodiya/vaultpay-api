package com.vaultpay.util;

import java.util.Random;
import java.util.logging.Logger;

public class OtpGenerator {
    private static final Logger logger = Logger.getLogger(OtpGenerator.class.getName());

    private final Random random;

    public OtpGenerator() {
        this.random = new Random(System.nanoTime());
    }

    public String generate() {
        int otp = 100000 + random.nextInt(900000);
        return String.valueOf(otp);
    }

    public String generateForTransaction(String transactionRef) {
        int otp = 100000 + random.nextInt(900000);
        logger.fine("Transaction OTP generated for " + transactionRef);
        return String.valueOf(otp);
    }
}
