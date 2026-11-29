#!/usr/bin/env python3
"""Creates or updates a one-time in-app product on Google Play and activates it.

    ./scripts/play-product.py store/products/kerf_pro.json

The product file gives the id, one price and the listings; Play converts the price into every
region's currency (its own rounding, e.g. 3.99 EUR -> local "nice" prices), so all countries get
it. Running it again with a new price updates every region. Existing buyers keep what they bought.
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


def main() -> None:
    spec = json.loads(Path(sys.argv[1]).read_text())
    credentials = service_account.Credentials.from_service_account_file(env("PLAY_SERVICE_ACCOUNT_JSON"), scopes=SCOPES)
    # The bundled discovery documents predate monetization.onetimeproducts.
    play = build("androidpublisher", "v3", credentials=credentials, static_discovery=False, cache_discovery=False)
    monetization = play.monetization()

    converted = monetization.convertRegionPrices(packageName=PACKAGE, body={"price": spec["price"]}).execute()
    regions = [
        {"regionCode": code, "price": region["price"], "availability": "AVAILABLE"}
        for code, region in sorted(converted["convertedRegionPrices"].items())
    ]
    other = converted["convertedOtherRegionsPrice"]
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
    de = converted["convertedRegionPrices"].get("DE", {}).get("price", {})
    print(f"{spec['productId']}: active (Germany: {de.get('units')}.{int(de.get('nanos', 0)) // 10_000_000:02d} {de.get('currencyCode')})")


if __name__ == "__main__":
    main()
