#!/usr/bin/env python3
"""
READ-ONLY diagnosis: for every collection, how much each student's piggy bank paid into it
and how much came back. Never writes anything - it only calls DynamoDB Scan.

Usage (with an AWS profile that can read the prod table):
    pip install boto3
    python3 scripts/diagnose-collection-refunds.py                       # list collections
    python3 scripts/diagnose-collection-refunds.py --collection <id>     # per-student detail

Options: --table (default groszdogrosza-prod), --region (default eu-central-1), --profile.
"""
import argparse
from collections import defaultdict
from decimal import Decimal

import boto3


def scan_all(table):
    items, kwargs = [], {}
    while True:
        page = table.scan(**kwargs)
        items.extend(page["Items"])
        if "LastEvaluatedKey" not in page:
            return items
        kwargs["ExclusiveStartKey"] = page["LastEvaluatedKey"]


def amount(value):
    return Decimal(str(value or "0").replace(",", ".").replace(" ", ""))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--table", default="groszdogrosza-prod")
    parser.add_argument("--region", default="eu-central-1")
    parser.add_argument("--profile")
    parser.add_argument("--collection", help="collection id to show per-student detail for")
    args = parser.parse_args()

    session = boto3.Session(profile_name=args.profile, region_name=args.region)
    items = scan_all(session.resource("dynamodb").Table(args.table))

    collections = {i["id"]: i for i in items if i.get("sk") == "COLLECTION"}
    students = {i["id"]: i for i in items if i.get("sk") == "STUDENT"}
    ledger = [i for i in items if str(i.get("sk", "")).startswith("LEDGER#")]

    if not args.collection:
        print(f"{'created':<26} {'status':<8} {'per student':>12}  {'class':<38} id / title")
        for c in sorted(collections.values(), key=lambda c: c["createdAt"]):
            print(f"{c['createdAt']:<26} {c['status']:<8} {str(c['baseAmountPerStudent']):>12}  "
                  f"{c.get('classId', '-'):<38} {c['id']}  {c['title']}")
        return

    cid = args.collection
    if cid not in collections:
        raise SystemExit(f"No collection {cid}")
    c = collections[cid]
    print(f"Collection: {c['title']}  status={c['status']}  per student={c['baseAmountPerStudent']}  class={c.get('classId')}")

    taken = defaultdict(Decimal)     # PIGGY_BANK_APPLIED_TO_COLLECTION for this collection
    refunded = defaultdict(Decimal)  # REMOVED_FROM_COLLECTION refundedAmount for this collection
    removals = defaultdict(int)
    for e in ledger:
        params = e.get("params") or {}
        if params.get("collectionId") != cid:
            continue
        sid = str(e["pk"]).removeprefix("STUDENT#")
        if e["eventType"] == "PIGGY_BANK_APPLIED_TO_COLLECTION":
            taken[sid] += amount(params.get("amount"))
        elif e["eventType"] == "REMOVED_FROM_COLLECTION":
            refunded[sid] += amount(params.get("refundedAmount"))
            removals[sid] += 1

    pk = f"COLLECTION#{cid}"
    still_in = {i["studentId"] for i in items if i.get("pk") == pk and str(i["sk"]).startswith("REQUIREMENT#")}
    held = defaultdict(Decimal)
    for i in items:
        if i.get("pk") == pk and str(i["sk"]).startswith("CONTRIBUTION#"):
            held[i["studentId"]] += Decimal(str(i["amount"]))

    print(f"\n{'student':<28} {'balance now':>11} {'taken':>8} {'refunded':>9} {'still held':>10} {'in coll.':>8} {'MISSING':>8}")
    total_missing = Decimal(0)
    for sid in sorted(set(taken) | set(refunded) | still_in | set(held),
                      key=lambda s: (students.get(s, {}).get("lastName", ""), s)):
        s = students.get(sid, {})
        name = f"{s.get('lastName', '?')} {s.get('firstName', '')}".strip() or sid
        # Money that left the piggy bank for this collection, minus what came back, minus
        # what is still sitting in the collection as a Contribution (that part is not lost -
        # removing the student would refund it).
        missing = taken[sid] - refunded[sid] - held[sid]
        total_missing += max(missing, Decimal(0))
        print(f"{name:<28} {str(s.get('piggyBankBalance', '?')):>11} {taken[sid]:>8} {refunded[sid]:>9} "
              f"{held[sid]:>10} {'yes' if sid in still_in else 'no':>8} {missing:>8}")
    print(f"\nTotal missing: {total_missing} zl")


if __name__ == "__main__":
    main()
