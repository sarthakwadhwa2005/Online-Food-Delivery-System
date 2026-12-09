package com.ofds.service;

import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;

@Component
public class PaymentSimulator {
    public boolean succeeds(String fakeInput) {
        String input = fakeInput.trim().replaceAll("\\s", "");
        if (input.equals("0000000000000000") || input.equals("fail@upi")) {
            return false;
        }
        boolean eligible = input.startsWith("4") || input.contains("@") || input.length() >= 6;
        return eligible && ThreadLocalRandom.current().nextInt(10) > 0;
    }
}
