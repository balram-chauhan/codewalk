"""Talks to a payment provider over HTTP. Codewalk stubs `charge` by default."""

import json
import urllib.request

PAYMENTS_URL = "https://payments.example.com/v1/charges"


def charge(customer_id: str, amount_cents: int, currency: str = "USD") -> dict:
    body = json.dumps({"customer": customer_id, "amount": amount_cents, "currency": currency}).encode()
    req = urllib.request.Request(PAYMENTS_URL, data=body, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req) as resp:  # no timeout: Codewalk's narrator may flag this
        return json.load(resp)
