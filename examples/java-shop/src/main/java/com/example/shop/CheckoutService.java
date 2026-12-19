package com.example.shop;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small checkout flow to try Codewalk on.
 *
 * <pre>
 * mvn -q compile
 * codewalk run com.example.shop.CheckoutService#checkout --input cart_vip.json
 * </pre>
 */
public class CheckoutService {
    static final double TAX_RATE = 0.08;
    static final double VIP_DISCOUNT = 0.10;

    private final PaymentGateway payments;
    private final EventPublisher events;

    public CheckoutService(PaymentGateway payments, EventPublisher events) {
        this.payments = payments;
        this.events = events;
    }

    public record Item(String sku, long priceCents, int qty) {}

    public record Cart(List<Item> items, String coupon) {}

    public record User(String id, String tier) {}

    public record Result(String status, long amount, String chargeId) {}

    static long lineTotal(Item item) {
        return item.priceCents() * item.qty();
    }

    static long applyDiscount(long subtotal, User user, String coupon) {
        long discount = 0;
        if ("vip".equals(user.tier())) {
            discount = (long) (subtotal * VIP_DISCOUNT);
        }
        if ("WELCOME5".equals(coupon) && subtotal >= 5000) {
            discount = Math.max(discount, 500);
        }
        return subtotal - discount;
    }

    public Result checkout(Cart cart, User user) {
        if (cart.items() == null || cart.items().isEmpty()) {
            return new Result("empty", 0, null);
        }

        long subtotal = 0;
        for (Item item : cart.items()) {
            subtotal += lineTotal(item);
        }

        long total = applyDiscount(subtotal, user, cart.coupon());
        long tax = Math.round(total * TAX_RATE);
        long amount = total + tax;

        PaymentGateway.Receipt receipt = payments.charge(user.id(), amount);
        if (!"succeeded".equals(receipt.status())) {
            return new Result("payment_failed", amount, null);
        }

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("user", user.id());
        event.put("amount", amount);
        event.put("charge", receipt.id());
        events.publish("orders.created", event);
        return new Result("ok", amount, receipt.id());
    }
}
