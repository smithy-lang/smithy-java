#!/usr/bin/env python3
"""Compare two sets of smithy-java server benchmark results (schema smithy-java/server-benchmark/...).

A result file holds open-loop points, closed-loop benchmarks, or both. The two are compared separately and
nothing is combined across them.

Open loop (primary), per point, which is one case at one offered rate, using the median across each side's
files:
  on_time_fraction.within_1ms, _5ms, _10ms, _50ms   higher is better, compared in percentage points
  latency_micros.p99, .p999                         from the scheduled time; lower is better
A point is only compared if every sample of it on both sides is valid and ran its whole window. A point that
is invalid on either side is listed and not judged: the generator, not the server, decided it. A point that
failed or was stopped early has no fractions; passing on one side and failing on the other is reported.
Open-loop points are compared only if both sides used the same rate table, connection pool, generator
threads and CPU pinning; otherwise the comparison is refused.

Closed loop (secondary), at equal connection counts, using the median across each side's files:
  requests_per_sec         higher is better
  latency_micros.p99       lower is better
  cpu_micros_per_request   lower is better
It prints geometric means of requests per second per protocol and connection count.

Benchmarks that got worse by more than the thresholds are listed, with warnings about anything that makes the
two sides incomparable. It is a report: it always exits 0. Writes <out>.json.

    python3 scripts/compare-server-throughput.py --baseline base/*.json --current new/*.json --out cmp
"""

import argparse
from fractions import Fraction
import json
import math
import os
import statistics
import sys
from typing import Dict, List, Optional

SCHEMA_PREFIX = "smithy-java/server-benchmark/"
METRICS = {
    # name: (path in a benchmark entry, True if higher is better)
    "requests_per_sec": (("requests_per_sec",), True),
    "p99_micros": (("latency_micros", "p99"), False),
    "cpu_micros_per_request": (("cpu_micros_per_request",), False),
}


OPEN_LOOP = "open_loop"
# Printed fractions have six decimals.
ROUNDING = Fraction(1, 1000000)
ON_TIME = ("within_1ms", "within_5ms", "within_10ms", "within_50ms")
OPEN_LATENCY = ("p99", "p999")


def is_open(entry: dict) -> bool:
    return entry.get("load_model") == OPEN_LOOP


def open_identity(metadata: dict) -> Optional[dict]:
    """What decides which arrivals an open-loop point offers and over what. Two results with different
    identities did not run the same workload."""
    open_loop = metadata.get("open_loop")
    if not open_loop:
        return None
    table = open_loop.get("rate_table") or {}
    return {"connection_pool": open_loop.get("connection_pool"),
            "generator_threads": open_loop.get("generator_threads"),
            "rate_table_sha256": table.get("sha256"),
            "rates_overridden": table.get("overridden_by_rates_option"),
            "rules": open_loop.get("rules")}


def exact_range(sample: dict):
    """The least and the most the share of a sample's planned arrivals on time within 50 ms can be, as exact
    fractions of counts. Printed fractions are rounded, and a proof must not rest on the rounding. Files without
    the counts fall back to the printed values, widened by the half unit they may have been rounded by."""
    planned = sample["planned"]
    if sample["stopped_early"]:
        so_far = (sample.get("on_time_count_so_far") or {}).get("within_50ms")
        if so_far is not None and "misses" in sample:
            return Fraction(so_far, planned), Fraction(planned - sample["misses"], planned)
        bounds = sample["on_time_fraction_bounds"]["within_50ms"]
        return (Fraction(str(bounds["lower"])) - ROUNDING, Fraction(str(bounds["upper"])) + ROUNDING)
    count = (sample.get("on_time_count") or {}).get("within_50ms")
    if count is not None:
        return Fraction(count, planned), Fraction(count, planned)
    printed = Fraction(str(sample["on_time_fraction"]["within_50ms"]))
    return printed - ROUNDING, printed + ROUNDING


def fail(message: str) -> None:
    raise SystemExit("error: " + message)


# Settings that decide what a sample measures. Samples are pooled into one median per benchmark, so every file
# on a side must agree on all of them.
SETUP = [("target", "server target"), ("mode", "mode"), ("instance", "instance type"), ("pinned", "pinning"),
         ("pinning", "CPU pinning"), ("concurrency_levels", "concurrency levels"),
         ("measure_seconds", "measurement window"), ("warmup_min_seconds", "warmup"), ("quick", "--quick"),
         ("injected", "injected handler cost")]


class Side:
    """One side's result files. Every file must describe the same setup and workload: their samples are pooled
    into one median per benchmark, which means nothing if they measured different things."""

    def __init__(self, label: str, paths: List[str]):
        self.label = label
        self.paths = paths
        self.runs = [self.load(path) for path in paths]
        self.metadata = self.runs[0]["metadata"]
        for path, run in zip(paths[1:], self.runs[1:]):
            for key, what in SETUP + [("open_loop", "open-loop rate table, pool, threads or rules")]:
                mine, theirs = self.metadata.get(key), run["metadata"].get(key)
                if key == "open_loop":
                    mine, theirs = open_identity(self.metadata), open_identity(run["metadata"])
                if mine != theirs:
                    fail("the %s files do not share one setup, so their samples cannot be pooled: %s is %s in %s "
                         "but %s in %s" % (label, what, json.dumps(mine), os.path.basename(paths[0]),
                                           json.dumps(theirs), os.path.basename(path)))
        self.order: List[str] = []
        self.entries: Dict[str, List[dict]] = {}
        for path, run in zip(paths, self.runs):
            for benchmark in run["benchmarks"]:
                samples = self.entries.setdefault(benchmark["id"], [])
                if not samples:
                    self.order.append(benchmark["id"])
                for key, what in (("workload_fingerprint", "workload fingerprint"), ("pinned", "pinning"),
                                  ("load_model", "load model"), ("concurrency", "concurrency"),
                                  ("offered_rps", "offered rate"), ("connection_pool", "connection pool"),
                                  ("generator_threads", "generator threads")):
                    if samples and samples[0].get(key) != benchmark.get(key):
                        fail("the %s samples of %s do not measure the same thing, so they cannot be pooled: %s is "
                             "%s in one file and %s in %s" % (label, benchmark["id"], what,
                                                              json.dumps(samples[0].get(key)),
                                                              json.dumps(benchmark.get(key)), os.path.basename(path)))
                samples.append(benchmark)

    @staticmethod
    def load(path: str) -> dict:
        with open(path, encoding="utf-8") as handle:
            run = json.load(handle)
        if not str(run.get("schema", "")).startswith(SCHEMA_PREFIX):
            fail("%s is not a server benchmark result (schema %r)" % (path, run.get("schema")))
        if not isinstance(run.get("benchmarks"), list) or not run["benchmarks"]:
            fail("%s has no benchmarks" % path)
        for benchmark in run["benchmarks"]:
            if is_open(benchmark):
                for key in ("offered_rps", "planned", "valid", "point_failed", "stopped_early"):
                    if key not in benchmark:
                        fail("%s: open-loop point %s has no %s" % (path, benchmark.get("id"), key))
                continue
            for name, (keys, _) in METRICS.items():
                value = benchmark
                for key in keys:
                    value = value.get(key) if isinstance(value, dict) else None
                if not isinstance(value, (int, float)) or value <= 0:
                    fail("%s: benchmark %s has no positive %s" % (path, benchmark.get("id"), ".".join(keys)))
        return run

    def median(self, benchmark_id: str, metric: str) -> float:
        keys, _ = METRICS[metric]
        values = []
        for entry in self.entries[benchmark_id]:
            value = entry
            for key in keys:
                value = value[key]
            values.append(float(value))
        return statistics.median(values)

    def open_ids(self) -> List[str]:
        return [i for i in self.order if is_open(self.entries[i][0])]

    def closed_ids(self) -> List[str]:
        return [i for i in self.order if not is_open(self.entries[i][0])]

    def point(self, benchmark_id: str) -> dict:
        """One side's view of an open-loop point: its state, and medians of its figures if it has any."""
        samples = self.entries[benchmark_id]
        if any(not sample["valid"] for sample in samples):
            reasons = sorted({reason for sample in samples for reason in sample.get("invalid_reasons", [])})
            return {"state": "invalid", "reasons": reasons}
        if any(sample["stopped_early"] or sample["point_failed"] for sample in samples):
            reasons = sorted({reason for sample in samples for reason in sample.get("point_failure_reasons", [])})
            view = {"state": "failed", "reasons": reasons}
            if any(sample["stopped_early"] for sample in samples):
                # A window that was stopped has no fractions or percentiles of the whole window, only a range
                # for the 50 ms fraction. Across samples, keep the widest range any of them allows.
                ranges = [exact_range(sample) for sample in samples]
                view["exact_within_50ms"] = (min(low for low, _ in ranges), max(high for _, high in ranges))
                view["bounds_within_50ms"] = {"lower": float(view["exact_within_50ms"][0]),
                                              "upper": float(view["exact_within_50ms"][1])}
                return view
        else:
            view = {"state": "passed"}
        ranges = [exact_range(sample) for sample in samples]
        view["exact_within_50ms"] = (min(low for low, _ in ranges), max(high for _, high in ranges))
        view["on_time_fraction"] = {name: statistics.median(float(sample["on_time_fraction"][name])
                                                            for sample in samples) for name in ON_TIME}
        view["latency_micros"] = {name: statistics.median(float(sample["latency_micros"][name])
                                                          for sample in samples) for name in OPEN_LATENCY}
        return view

    def count(self, predicate) -> int:
        return sum(1 for entries in self.entries.values() for entry in entries if predicate(entry))

    def warnings(self) -> List[str]:
        warnings = []
        quick = sum(1 for run in self.runs if run["metadata"].get("quick"))
        if quick:
            warnings.append("!! %s WAS MEASURED WITH --quick (%d file(s)): short warmup and window, not a result"
                            % (self.label.upper(), quick))
        injected = [run["metadata"]["injected"] for run in self.runs if run["metadata"].get("injected")]
        if injected:
            warnings.append("!! %s WAS MEASURED WITH AN INJECTED HANDLER COST (%s): a verification run, not a result"
                            % (self.label.upper(), json.dumps(injected[0], sort_keys=True)))
        unpinned = self.count(lambda entry: not entry.get("pinned"))
        if unpinned:
            warnings.append("!! %d %s sample(s) are NOT PINNED: server and load generator shared the host's CPUs"
                            % (unpinned, self.label))
        late = self.count(lambda entry: entry.get("server_reading_late"))
        if late:
            warnings.append("!! %d %s sample(s) have server_reading_late: the server's CPU was read more than 1%% of "
                            "the window after an edge, so cpu_micros_per_request does not cover the window"
                            % (late, self.label))
        invalid = self.count(lambda entry: is_open(entry) and not entry.get("valid"))
        if invalid:
            warnings.append("!! %d %s open-loop sample(s) are INVALID: the load generator did not keep its schedule "
                            "or its counts do not add up; they say nothing about the server" % (invalid, self.label))
        check = (self.metadata.get("open_loop") or {}).get("generator_self_check")
        if check is not None and not check.get("passed"):
            warnings.append("!! %s: the generator self-check FAILED on that host" % self.label.upper())
        under_warmed = self.count(lambda entry: entry.get("under_warmed"))
        if under_warmed:
            warnings.append("%d under-warmed %s sample(s)" % (under_warmed, self.label))
        counts = sorted({len(entries) for entries in self.entries.values()})
        if len(counts) > 1:
            warnings.append("%s benchmarks have between %d and %d samples" % (self.label, counts[0], counts[-1]))
        return warnings


def geomean(values: List[float]) -> float:
    return math.exp(sum(math.log(value) for value in values) / len(values))


def change_pct(baseline: float, current: float) -> float:
    return round((current / baseline - 1) * 100, 2)


def compare_open(baseline: Side, current: Side, common: List[str], threshold_pct: float,
                 threshold_points: float) -> dict:
    """Open-loop points at equal rates. Refuses if the two sides did not offer the same workload."""
    b_identity, c_identity = open_identity(baseline.metadata), open_identity(current.metadata)
    for key, what in (("rate_table_sha256", "rate tables"), ("rates_overridden", "use of --rates"),
                      ("connection_pool", "connection pools"), ("generator_threads", "generator thread counts"),
                      ("rules", "validity and failure rules")):
        b, c = (b_identity or {}).get(key), (c_identity or {}).get(key)
        if b != c:
            fail("open-loop points cannot be compared across different %s: baseline %s, current %s"
                 % (what, json.dumps(b), json.dumps(c)))
    for key, what in (("pinned", "CPU pinning"), ("pinning", "CPU pinning"),
                      ("measure_seconds", "measurement windows"), ("quick", "use of --quick")):
        b, c = baseline.metadata.get(key), current.metadata.get(key)
        if b != c:
            fail("open-loop points cannot be compared across different %s: baseline %s, current %s"
                 % (what, json.dumps(b), json.dumps(c)))
    points = []
    worse = []
    not_judged = []
    excluded = []
    for benchmark_id in common:
        b_entry, c_entry = baseline.entries[benchmark_id][0], current.entries[benchmark_id][0]
        if b_entry["offered_rps"] != c_entry["offered_rps"]:
            fail("%s was offered %s requests per second on the baseline and %s on the current side"
                 % (benchmark_id, b_entry["offered_rps"], c_entry["offered_rps"]))
        if b_entry.get("workload_fingerprint") != c_entry.get("workload_fingerprint"):
            # Another request or response under the same name is another workload.
            excluded.append({"id": benchmark_id, "reason": "the workload fingerprint differs between the sides"})
            continue
        b, c = baseline.point(benchmark_id), current.point(benchmark_id)
        row = {"id": benchmark_id, "offered_rps": current.entries[benchmark_id][0]["offered_rps"],
               "baseline": {k: v for k, v in b.items() if k != "exact_within_50ms"},
               "current": {k: v for k, v in c.items() if k != "exact_within_50ms"}}
        reasons = []
        limited = [label for label, side in (("baseline", baseline), ("current", current))
                   if any(sample.get("pool_limited") for sample in side.entries[benchmark_id])]
        if limited:
            # Not a refusal: the wait for a connection is inside latency. But the pool shaped the figures.
            row["pool_limited"] = limited
        if "invalid" in (b["state"], c["state"]):
            not_judged.append({"id": benchmark_id, "reason": "invalid on " + " and ".join(
                label for label, view in (("baseline", b), ("current", c)) if view["state"] == "invalid")})
        else:
            if b["state"] == "passed" and c["state"] == "failed":
                reasons.append("failed the point that the baseline passed")
            elif "bounds_within_50ms" in b or "bounds_within_50ms" in c:
                # A stopped window proves a range, not a value. The current side is worse only if the most it
                # can have been is below the least the baseline can have been.
                # Exact counts on both sides: the least the baseline can have been, the most the current can.
                at_least = b["exact_within_50ms"][0]
                at_most = c["exact_within_50ms"][1]
                if (at_most - at_least) * 100 < -Fraction(str(threshold_points)):
                    reasons.append("on time within_50ms at most %.2f%% against at least %.2f%%"
                                   % (float(at_most) * 100, float(at_least) * 100))
                else:
                    not_judged.append({"id": benchmark_id, "reason": "stopped early on " + " and ".join(
                        label for label, view in (("baseline", b), ("current", c))
                        if "bounds_within_50ms" in view) + "; the proved ranges do not decide"})
            if "on_time_fraction" in b and "on_time_fraction" in c:
                row["on_time_change_points"] = {}
                for name in ON_TIME:
                    change = round((c["on_time_fraction"][name] - b["on_time_fraction"][name]) * 100, 4)
                    row["on_time_change_points"][name] = change
                    if change < -threshold_points:
                        reasons.append("on time %s %s points" % (name, signed_number(change)))
                row["latency_change_pct"] = {}
                for name in OPEN_LATENCY:
                    change = change_pct(b["latency_micros"][name], c["latency_micros"][name])
                    row["latency_change_pct"][name] = change
                    if change > threshold_pct:
                        reasons.append("%s from schedule %s" % (name, signed(change)))
        if reasons:
            worse.append({"id": benchmark_id, "reasons": reasons})
        points.append(row)
    if not points:
        fail("no open-loop point is left to compare: %d excluded because the workload fingerprint differs"
             % len(excluded))
    return {"identity": c_identity, "threshold_points": threshold_points, "points": points, "worse": worse,
            "pool_limited_differs": [row["id"] for row in points if len(row.get("pool_limited", [])) == 1],
            "not_judged": not_judged, "excluded": excluded}


def compare(baseline: Side, current: Side, threshold_pct: float, threshold_points: float = 0.5) -> dict:
    warnings = baseline.warnings() + current.warnings()
    for key, what in (("target", "server targets"), ("mode", "modes"), ("instance", "instance types"),
                      ("pinning", "CPU pinning"), ("concurrency_levels", "concurrency levels"),
                      ("measure_seconds", "measurement windows")):
        b, c = baseline.metadata.get(key), current.metadata.get(key)
        if b != c:
            warnings.append("Different %s: baseline %s, current %s" % (what, json.dumps(b), json.dumps(c)))
    everything = [benchmark_id for benchmark_id in current.order if benchmark_id in baseline.entries]
    if not everything:
        fail("the two sides have no benchmark ids in common")
    for benchmark_id in everything:
        if is_open(baseline.entries[benchmark_id][0]) != is_open(current.entries[benchmark_id][0]):
            fail("%s is open loop on one side and closed loop on the other" % benchmark_id)
    common = [benchmark_id for benchmark_id in everything if not is_open(current.entries[benchmark_id][0])]
    open_common = [benchmark_id for benchmark_id in everything if is_open(current.entries[benchmark_id][0])]
    open_loop = (compare_open(baseline, current, open_common, threshold_pct, threshold_points)
                 if open_common else None)
    if open_loop and open_loop["pool_limited_differs"]:
        warnings.append("%d open-loop point(s) are pool-limited on one side only: %s"
                        % (len(open_loop["pool_limited_differs"]), ", ".join(open_loop["pool_limited_differs"])))
    everything_count = len(everything)
    if everything_count != len(baseline.entries) or everything_count != len(current.entries):
        warnings.append("Benchmark sets differ: %d only in baseline, %d only in current; compared the %d in common"
                        % (len(baseline.entries) - everything_count, len(current.entries) - everything_count,
                           everything_count))
    changed = [i for i in everything
               if baseline.entries[i][0].get("workload_fingerprint") != current.entries[i][0].get("workload_fingerprint")]
    if changed:
        warnings.append("Workload fingerprints differ for %d benchmark(s): %s"
                        % (len(changed), ", ".join(changed[:5]) + (", ..." if len(changed) > 5 else "")))

    benchmarks = []
    groups: Dict[str, List[List[float]]] = {}
    worse = []
    for benchmark_id in common:
        entry = current.entries[benchmark_id][0]
        row = {"id": benchmark_id}
        reasons = []
        for metric, (_, higher_is_better) in METRICS.items():
            b, c = baseline.median(benchmark_id, metric), current.median(benchmark_id, metric)
            change = change_pct(b, c)
            row[metric] = {"baseline": round(b, 2), "current": round(c, 2), "change_pct": change}
            got_worse = change < -threshold_pct if higher_is_better else change > threshold_pct
            if got_worse and metric != "cpu_micros_per_request":
                reasons.append("%s %s" % (metric, signed(change)))
        if reasons:
            worse.append({"id": benchmark_id, "reasons": reasons})
        benchmarks.append(row)
        level = "c%s" % entry.get("concurrency")
        # Connection counts are different workloads: nothing is combined across them.
        for group in ("%s@%s" % (entry.get("protocol"), level), level):
            pair = groups.setdefault(group, [[], []])
            pair[0].append(row["requests_per_sec"]["baseline"])
            pair[1].append(row["requests_per_sec"]["current"])
    summary = {}
    for name, (b_values, c_values) in groups.items():
        b, c = geomean(b_values), geomean(c_values)
        summary[name] = {"baseline": round(b), "current": round(c), "change_pct": change_pct(b, c),
                         "benchmark_count": len(b_values)}
    result = {
        "metadata": {
            "kind": "server-benchmark",
            "target": current.metadata.get("target"),
            "instance": current.metadata.get("instance"),
            "threshold_pct": threshold_pct,
            "baseline": describe(baseline),
            "current": describe(current),
            "warnings": warnings,
        },
        "benchmarks": benchmarks,
        "summary": {"requests_per_sec_geomean": summary, "worse": worse},
    }
    if open_loop is not None:
        result["open_loop"] = open_loop
    return result


def describe(side: Side) -> dict:
    return {"commit": side.metadata.get("commit"), "date": str(side.metadata.get("run_started_utc", ""))[:10],
            "samples": max(len(entries) for entries in side.entries.values()),
            "files": [os.path.basename(path) for path in side.paths]}


def signed(value: float) -> str:
    return signed_number(value) + "%"


def signed_number(value: float) -> str:
    return ("+" if value >= 0 else "-") + ("%g" % abs(value))


def open_report(open_loop: dict, threshold_pct: float) -> List[str]:
    lines = ["Open loop: points at equal offered rates (medians). On-time fractions are the share of all scheduled",
             "arrivals completed within the deadline of their scheduled time; changes are percentage points.",
             "  %-46s %-8s %9s %9s %9s %9s %12s %12s" % ("Point", "State", "1 ms", "5 ms", "10 ms", "50 ms",
                                                         "p99 us", "p99.9 us")]
    for row in open_loop["points"]:
        for label in ("baseline", "current"):
            view = row[label]
            cells = ["%8.2f%%" % (view["on_time_fraction"][name] * 100) for name in ON_TIME] \
                if "on_time_fraction" in view else ["        -"] * 4
            cells += ["{:,}".format(round(view["latency_micros"][name])) for name in OPEN_LATENCY] \
                if "latency_micros" in view else ["-", "-"]
            lines.append("  %-46s %-8s %9s %9s %9s %9s %12s %12s"
                         % ((row["id"] if label == "baseline" else "    current"), view["state"], *cells))
        if "on_time_change_points" in row:
            lines.append("  %-46s %-8s %9s %9s %9s %9s %12s %12s" % (
                "    change", "", *[signed_number(row["on_time_change_points"][name]) for name in ON_TIME],
                *[signed(row["latency_change_pct"][name]) for name in OPEN_LATENCY]))
    lines.append("")
    if open_loop["worse"]:
        lines.append("WORSE in %d of %d open-loop points (on-time fraction down by more than %g points, p99 or "
                     "p99.9 from schedule up by more than %g%%, or failed where the baseline passed):"
                     % (len(open_loop["worse"]), len(open_loop["points"]), open_loop["threshold_points"],
                        threshold_pct))
        lines += ["  %-46s %s" % (item["id"], ", ".join(item["reasons"])) for item in open_loop["worse"]]
    else:
        judged = len(open_loop["points"]) - len(open_loop["not_judged"])
        lines.append("%s open-loop point is worse by more than %g points on time or %g%% in p99 or p99.9."
                     % ("No" if not open_loop["not_judged"] else "Of the %d judged, no" % judged,
                        open_loop["threshold_points"], threshold_pct))
    limited = [row for row in open_loop["points"] if row.get("pool_limited")]
    if limited:
        lines.append("POOL-LIMITED (more than the declared share of arrivals waited for a connection; the wait is "
                     "inside the latencies above):")
        lines += ["  %-46s %s%s" % (row["id"], " and ".join(row["pool_limited"]),
                                    "" if len(row["pool_limited"]) == 2 else "  <- ONE SIDE ONLY")
                  for row in limited]
    if open_loop["not_judged"]:
        lines.append("NOT JUDGED (%d of %d): the generator's result was invalid, or a window was stopped early and "
                     "what it proves does not decide:" % (len(open_loop["not_judged"]), len(open_loop["points"])))
        lines += ["  %-46s %s" % (item["id"], item["reason"]) for item in open_loop["not_judged"]]
    if open_loop["excluded"]:
        lines.append("EXCLUDED, not the same workload on both sides:")
        lines += ["  %-46s %s" % (item["id"], item["reason"]) for item in open_loop["excluded"]]
    return lines + [""]


def report(result: dict) -> str:
    meta = result["metadata"]
    lines = [
        "Server benchmark: target %s on %s" % (meta["target"], meta["instance"]),
        "Baseline: commit %s, %s, %d sample(s)" % (meta["baseline"]["commit"], meta["baseline"]["date"],
                                                   meta["baseline"]["samples"]),
        "Current:  commit %s, %s, %d sample(s)" % (meta["current"]["commit"], meta["current"]["date"],
                                                   meta["current"]["samples"]),
        "",
    ]
    if "open_loop" in result:
        lines += open_report(result["open_loop"], meta["threshold_pct"])
    if not result["benchmarks"]:
        if meta["warnings"]:
            lines += ["Warnings:"] + ["  - " + warning for warning in meta["warnings"]]
        return "\n".join(lines) + "\n"
    lines += [
        "Closed loop: requests per second, geometric mean (higher is better):",
        "  %-22s %12s %12s %9s %4s" % ("Group", "Baseline", "Current", "Change", "n"),
    ]
    for name, group in result["summary"]["requests_per_sec_geomean"].items():
        lines.append("  %-22s %12s %12s %9s %4d" % (name, "{:,}".format(group["baseline"]),
                                                    "{:,}".format(group["current"]), signed(group["change_pct"]),
                                                    group["benchmark_count"]))
    lines += ["", "Per benchmark (medians): requests/s, p99 latency in microseconds, CPU microseconds per request",
              "  %-46s %21s %19s %17s" % ("Benchmark", "requests/s", "p99 us", "CPU us/request")]
    for row in result["benchmarks"]:
        lines.append("  %-46s %12s %8s %10s %8s %8s %8s" % (
            row["id"],
            "{:,}".format(round(row["requests_per_sec"]["current"])), signed(row["requests_per_sec"]["change_pct"]),
            "{:,}".format(round(row["p99_micros"]["current"])), signed(row["p99_micros"]["change_pct"]),
            "%.1f" % row["cpu_micros_per_request"]["current"], signed(row["cpu_micros_per_request"]["change_pct"])))
    worse = result["summary"]["worse"]
    lines.append("")
    if worse:
        lines.append("WORSE by more than %g%% in %d of %d closed-loop benchmarks (lower requests/s or higher p99):"
                     % (meta["threshold_pct"], len(worse), len(result["benchmarks"])))
        lines += ["  %-46s %s" % (item["id"], ", ".join(item["reasons"])) for item in worse]
    else:
        lines.append("No closed-loop benchmark is worse by more than %g%% in requests/s or p99."
                     % meta["threshold_pct"])
    if meta["warnings"]:
        lines += ["", "Warnings:"] + ["  - " + warning for warning in meta["warnings"]]
    return "\n".join(lines) + "\n"


def main(argv: List[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--baseline", nargs="+", required=True, metavar="RUN.json", help="baseline result file(s)")
    parser.add_argument("--current", nargs="+", required=True, metavar="RUN.json", help="current result file(s)")
    parser.add_argument("--out", required=True, help="output prefix; <out>.json is written")
    parser.add_argument("--threshold-pct", type=float, default=5.0,
                        help="list a benchmark as worse when requests/s drops or a p99 rises by more than this "
                             "(default %(default)s)")
    parser.add_argument("--on-time-threshold-points", type=float, default=0.5,
                        help="list an open-loop point as worse when an on-time fraction drops by more than this "
                             "many percentage points (default %(default)s)")
    args = parser.parse_args(argv)
    if not math.isfinite(args.threshold_pct) or args.threshold_pct < 0:
        parser.error("--threshold-pct must be finite and not negative")
    if not math.isfinite(args.on_time_threshold_points) or args.on_time_threshold_points < 0:
        parser.error("--on-time-threshold-points must be finite and not negative")
    result = compare(Side("baseline", args.baseline), Side("current", args.current), args.threshold_pct,
                     args.on_time_threshold_points)
    out = args.out[:-5] if args.out.endswith(".json") else args.out
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    with open(out + ".json", "w", encoding="utf-8") as handle:
        json.dump(result, handle, indent=4)
        handle.write("\n")
    sys.stdout.write(report(result))
    print("Wrote %s.json" % out)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
