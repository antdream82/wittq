"""Offline 153333 scalar Pine parity. Requires private frozen reference directory.
Does not compile Pine, emulate chart scheduling, or test live alerts.
"""
import argparse
import hashlib
import json
from pathlib import Path
import verify_dd4d76 as v

ID = "153333bdb19be7beefb9c2191ae20a1b7484cf2502d957678d53f630da6d7839"
PINE = Path(__file__).resolve().parent.parent / "tqqq_153333.pine"

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("reference", type=Path)
    args = p.parse_args()
    v.DATA = args.reference
    v.ID = ID
    v.SRC = v.COMP = PINE
    market = v.load()
    for actual in (False, True):
        mode = "actual" if actual else "long"
        report = v.verify(v.run(market, actual, r4_period=1), mode, contrarian_exposure=100.0)
        print("PASS", mode, json.dumps(report, sort_keys=True))
    print("Pine SHA256", hashlib.sha256(PINE.read_bytes()).hexdigest())

if __name__ == "__main__":
    main()
