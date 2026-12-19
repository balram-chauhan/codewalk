"""A small checkout flow to try Codewalk on.

    codewalk run shop.checkout:checkout --input examples/cart_vip.json --config examples/codewalk.json
"""

from shop import events, payments

TAX_RATE = 0.08
VIP_DISCOUNT = 0.10


def line_total(item: dict) -> int:
    return item["price_cents"] * item["qty"]


def apply_discount(subtotal: int, user: dict, coupon: str | None) -> int:
    discount = 0
    if user.get("tier") == "vip":
        discount = int(subtotal * VIP_DISCOUNT)
    if coupon == "WELCOME5" and subtotal >= 5000:
        discount = max(discount, 500)
    return subtotal - discount


def checkout(cart: dict, user: dict) -> dict:
    if not cart.get("items"):
        return {"status": "empty"}

    subtotal = 0
    for item in cart["items"]:
        subtotal += line_total(item)

    total = apply_discount(subtotal, user, cart.get("coupon"))
    tax = round(total * TAX_RATE)
    amount = total + tax

    receipt = payments.charge(user["id"], amount)
    if receipt.get("status") != "succeeded":
        return {"status": "payment_failed", "reason": receipt.get("error")}

    events.publish("orders.created", {"user": user["id"], "amount": amount, "charge": receipt["id"]})
    return {"status": "ok", "amount": amount, "charge_id": receipt["id"]}
