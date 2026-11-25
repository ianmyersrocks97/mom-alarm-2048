#!/usr/bin/env python3
"""Reference model for ios/state-fixtures.json. Runs anywhere (no Swift needed) and proves the fixture is self-consistent.
The real runner is ios/ADHDCore/Tests (Mac only); this keeps the two honest. Usage: python check-fixtures.py"""
import json, pathlib, sys

fx = json.loads((pathlib.Path(__file__).parent / "state-fixtures.json").read_text(encoding="utf-8"))
K = fx["constants"]


class M:  # one occurrence + its alert session
    def __init__(self):
        self.occ, self.alert, self.board = "active", "alerting", 1
        self.fu = list(K["followUpOffsetsSec"])
        self.armed = True
        self.cancelled = self.scheduled = 0
        self.result = None

    def step(self, op):
        self.cancelled = self.scheduled = 0
        self.result = None
        o = op["op"]
        if o == "fire":
            pass
        elif o == "dismiss":
            pass  # dismissal never changes anything
        elif o == "systemStop":
            if self.occ == "active":
                self.alert = "silenced"
                self.cancelled, self.fu = len(self.fu), []
        elif o == "openChallenge":
            if self.occ == "active" and self.alert != "silenced":
                self.alert = "acknowledged"
                at = op["atSec"]
                rest = [d for d in self.fu if d > at]
                shift = max(0, at + K["engageSec"] - rest[0]) if rest else 0
                if shift:
                    self.cancelled = self.scheduled = len(rest)
                    rest = [d + shift for d in rest]
                self.fu = rest
        elif o == "solve":
            if op.get("occ", "o1") != "o1":
                self.result = "rejected"
            elif self.occ == "completed":
                self.result = "already"
            elif self.occ != "active" or op.get("board", f"b{self.board}") != f"b{self.board}" or op["tier"] < K["winTier"]:
                self.result = "rejected"
            else:
                self.result, self.occ = "ok", "completed"
                self.cancelled, self.fu = len(self.fu), []
        elif o == "lose":
            if self.occ == "active":
                self.board += 1
        else:
            raise SystemExit(f"unknown op {o}")

    def view(self):
        return {"occ": self.occ, "alert": self.alert, "followUps": len(self.fu), "followUpDueSec": self.fu,
                "cancelled": self.cancelled, "scheduled": self.scheduled, "result": self.result,
                "board": f"b{self.board}", "scheduleArmed": self.armed}


bad = n = 0
for case in fx["cases"]:
    m = M()
    for i, st in enumerate(case["steps"]):
        m.step(st)
        for k, want in st.get("expect", {}).items():
            n += 1
            got = m.view()[k]
            if got != want:
                bad += 1
                print(f"FAIL {case['name']} step {i} {st['op']}: {k} want {want!r} got {got!r}")
print(f"{n} expectations, {bad} failed, {len(fx['cases'])} cases")
sys.exit(1 if bad else 0)
