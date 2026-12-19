package com.example.shop;

/** Talks to the payment provider. In the walkthrough it is stubbed, so nobody is charged. */
public interface PaymentGateway {
    record Receipt(String id, String status) {}

    Receipt charge(String userId, long amountCents);
}
