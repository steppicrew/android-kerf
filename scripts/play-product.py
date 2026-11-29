#!/usr/bin/env python3
"""Creates or updates a one-time in-app product on Google Play and activates it.

    ./scripts/play-product.py store/products/kerf_pro.json

The product file gives the id, the price buyers pay in the euro countries (VAT included) and the
listings. Play converts a price into every region's currency, but treats it as net and adds each
country's tax: so the script converts the net price that comes out at the given price in Germany,
then sets every euro country to exactly the given price. Running it again with a new price updates every region. Existing buyers keep what they bought.
Needs PLAY_SERVICE_ACCOUNT_JSON (from .env); the key is only read, never printed.
"""

import json
import os
import sys
from pathlib import Path

from google.oauth2 import service_account
from googleapiclient.discovery import build

PACKAGE = "de.steppicrew.kerf"
SCOPES = ["https://www.googleapis.com/auth/androidpublisher"]


def env(name: str) -> str:
    if name in os.environ:
        return os.environ[name]
    dotenv = Path(__file__).resolve().parent.parent / ".env"
    for line in dotenv.read_text().splitlines():
        key, _, value = line.partition("=")
        if key.strip() == name:
            return os.path.expandvars(value.strip().strip("\"'"))
    sys.exit(f"{name} is not set (environment or .env)")


def micros(price: dict) -> int:
    return int(price.get("units", "0")) * 1_000_000 + int(price.get("nanos", 0)) // 1000


def money(currency: str, amount_micros: int) -> dict:
    return {"currencyCode": currency, "units": str(amount_micros // 1_000_000), "nanos": amount_micros % 1_000_000 * 1000}


def convert(monetization, price: dict) -> dict:
    return monetization.convertRegionPrices(packageName=PACKAGE, body={"price": price}).execute()


def main() -> None:
    spec = json.loads(Path(sys.argv[1]).read_text())
    credentials = service_account.Credentials.from_service_account_file(env("PLAY_SERVICE_ACCOUNT_JSON"), scopes=SCOPES)
    # The bundled discovery documents predate monetization.onetimeproducts.
    play = build("androidpublisher", "v3", credentials=credentials, static_discovery=False, cache_discovery=False)
    monetization = play.monetization()

    gross = spec["price"]
    converted = convert(monetization, gross)
    # Germany's tax-inclusive result for the gross price gives the tax factor to divide out.
    factor = micros(converted["convertedRegionPrices"]["DE"]["price"]) / micros(gross)
    converted = convert(monetization, money(gross["currencyCode"], round(micros(gross) / factor)))
    for region in converted["convertedRegionPrices"].values():
        if region["price"]["currencyCode"] == gross["currencyCode"]:
            region["price"] = gross
    regions = [
        {"regionCode": code, "price": region["price"], "availability": "AVAILABLE"}
        for code, region in sorted(converted["convertedRegionPrices"].items())
    ]
    # Countries Play adds later: the rounded prices of the euro countries and the US.
    other = {"eurPrice": gross, "usdPrice": converted["convertedRegionPrices"]["US"]["price"]}
    product = {
        "packageName": PACKAGE,
        "productId": spec["productId"],
        "listings": spec["listings"],
        "purchaseOptions": [
            {
                "purchaseOptionId": spec["purchaseOptionId"],
                # Legacy-compatible: Billing Library clients see it as a plain one-time product.
                "buyOption": {"legacyCompatible": True, "multiQuantityEnabled": False},
                "regionalPricingAndAvailabilityConfigs": regions,
                "newRegionsConfig": {
                    "usdPrice": other["usdPrice"],
                    "eurPrice": other["eurPrice"],
                    "availability": "AVAILABLE",
                },
            }
        ],
    }
    monetization.onetimeproducts().patch(
        packageName=PACKAGE,
        productId=spec["productId"],
        body=product,
        updateMask="listings,purchaseOptions",
        allowMissing=True,
        regionsVersion_version=converted["regionVersion"]["version"],
    ).execute()
    print(f"{spec['productId']}: saved with prices for {len(regions)} regions")

    monetization.onetimeproducts().purchaseOptions().batchUpdateStates(
        packageName=PACKAGE,
        productId=spec["productId"],
        body={
            "requests": [
                {
                    "activatePurchaseOptionRequest": {
                        "packageName": PACKAGE,
                        "productId": spec["productId"],
                        "purchaseOptionId": spec["purchaseOptionId"],
                    }
                }
            ]
        },
    ).execute()
    prices = converted["convertedRegionPrices"]
    sample = ", ".join(f"{code} {micros(prices[code]['price']) / 1e6:.2f} {prices[code]['price']['currencyCode']}" for code in ("DE", "AT", "US", "GB", "CH") if code in prices)
    print(f"{spec['productId']}: active ({sample})")


if __name__ == "__main__":
    main()
