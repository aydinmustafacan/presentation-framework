"""Business logic only: no HTTP, no I/O. Spring calls these functions."""
import json
from datetime import date

TAX = {"DE": 0.19, "NL": 0.21, "TR": 0.20, "US": 0.0}
DISCOUNTS = [(500, 0.10), (200, 0.05)]  # order subtotal >= threshold -> discount


def _quote(order):
    lines, subtotal = [], 0.0
    for item in order["items"]:
        if item["qty"] <= 0:
            raise ValueError(f"bad qty for {item['sku']}")
        total = round(item["qty"] * item["price"], 2)
        lines.append({"sku": item["sku"], "qty": item["qty"], "total": total})
        subtotal += total
    rate = next((r for t, r in DISCOUNTS if subtotal >= t), 0.0)
    discount = round(subtotal * rate, 2)
    tax = round((subtotal - discount) * TAX.get(order.get("country", "DE"), 0.19), 2)
    return {"lines": lines, "subtotal": round(subtotal, 2), "discount": discount,
            "tax": tax, "total": round(subtotal - discount + tax, 2)}


def quote(order_json):
    """Typical request: price one order (a handful of items)."""
    return json.dumps(_quote(json.loads(order_json)))


def report(orders_json):
    """Heavier request: aggregate a batch of orders by country and month."""
    by_key = {}
    for o in json.loads(orders_json):
        q = _quote(o)
        key = (o["country"], date.fromisoformat(o["date"]).strftime("%Y-%m"))
        agg = by_key.setdefault(key, {"orders": 0, "revenue": 0.0, "tax": 0.0})
        agg["orders"] += 1
        agg["revenue"] += q["total"]
        agg["tax"] += q["tax"]
    rows = [{"country": c, "month": m, "orders": a["orders"],
             "revenue": round(a["revenue"], 2), "tax": round(a["tax"], 2)}
            for (c, m), a in sorted(by_key.items())]
    return json.dumps(rows)


# --- warm-up data: called once per context at boot, before any real traffic ---

def sample_order():
    """A typical single order, as JSON."""
    return json.dumps({"country": "NL", "items": [
        {"sku": "A1", "qty": 2, "price": 19.99}, {"sku": "B7", "qty": 1, "price": 149.0},
        {"sku": "C3", "qty": 5, "price": 4.5}]})


def sample_orders(n):
    """A batch of n orders across countries and months, as JSON."""
    countries = list(TAX)
    return json.dumps([
        {"country": countries[i % len(countries)], "date": f"2026-{1 + i % 12:02d}-15",
         "items": [{"sku": f"S{j}", "qty": 1 + j % 3, "price": 10 + j * 7.5} for j in range(1 + i % 5)]}
        for i in range(n)])
