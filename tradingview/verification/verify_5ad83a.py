"""Offline 5ad83a scalar Pine parity. Requires private frozen reference directory.
Does not compile Pine, emulate chart scheduling, or test live alerts.
"""
import argparse
import hashlib
import json
from pathlib import Path
import verify_dd4d76 as v

ID = "5ad83a6ebc19c80b3052dead6ef81299dc027aefc3fed3608176300bbc78df3d"
PINE = Path(__file__).resolve().parent.parent / "tqqq_5ad83a.pine"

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
        report = v.verify(v.run(market, actual), mode, contrarian_exposure=97.5)
        print("PASS", mode, json.dumps(report, sort_keys=True))
    print("Pine SHA256", hashlib.sha256(PINE.read_bytes()).hexdigest())

if __name__ == "__main__":
    main()
