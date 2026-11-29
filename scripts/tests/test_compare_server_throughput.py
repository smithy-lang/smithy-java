import importlib.util
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("throughput", ROOT / "scripts/compare-server-throughput.py")
throughput = importlib.util.module_from_spec(spec)
spec.loader.exec_module(throughput)

BASE = {
    # id: (requests_per_sec, p99 micros, cpu micros per request)
    "rpcv2Cbor_PutItem_S@c1": (20000.0, 80.0, 30.0),
    "rpcv2Cbor_PutItem_S@c256": (400000.0, 1500.0, 50.0),
    "restJson1_GetObject_S@c1": (18000.0, 90.0, 33.0),
    "restJson1_GetObject_S@c256": (360000.0, 1700.0, 55.0),
}


def run(values, quick=False, injected=None, pinned=True, target="current-netty", levels=(1, 256),
        under_warmed=False, fingerprint="fp"):
    benchmarks = []
    for benchmark_id, (rps, p99, cpu) in values.items():
        concurrency = int(benchmark_id.split("@c")[1])
        entry = {"id": benchmark_id, "case_id": benchmark_id.split("@")[0],
                 "protocol": "RestJson1" if benchmark_id.startswith("restJson1") else "RpcV2Cbor",
                 "load_model": "closed_loop", "concurrency": concurrency, "workload_fingerprint": fingerprint,
                 "pinned": pinned,
                 "requests_per_sec": rps, "latency_micros": {"avg": p99 / 3, "p50": p99 / 4, "p90": p99 / 2,
                                                             "p99": p99, "p999": p99 * 2, "max": p99 * 5},
                 "cpu_micros_per_request": cpu, "ops_per_cpu_sec": 1e6 / cpu, "server_cpu_utilization": 0.95,
                 "under_warmed": under_warmed}
        benchmarks.append(entry)
    metadata = {"target": target, "mode": "http", "instance": "m7i.metal-24xl", "quick": quick, "pinned": pinned,
                "pinning": {"pinned": str(pinned).lower(), "server_cpus": "0-15,48-63"},
                "concurrency_levels": list(levels), "measure_seconds": 10, "commit": "aaaaaaa",
                "run_started_utc": "2026-11-28T00:00:00Z"}
    if injected:
        metadata["injected"] = injected
    return {"schema": "smithy-java/server-benchmark/2", "metadata": metadata, "benchmarks": benchmarks}


OPEN = {
    # id: (on-time fractions within 1, 5, 10, 50 ms, p99 micros, p99.9 micros)
    "rpcv2Cbor_PutItem_S@r600000": ((0.97, 0.995, 0.999, 1.0), 2500.0, 9000.0),
    "restJson1_GetObject_S@r900000": ((0.90, 0.98, 0.995, 0.9999), 6000.0, 30000.0),
}


def open_run(points, invalid=(), failed=(), stopped=(), pool=1024, threads=8, table="sha-a", overridden=False,
             pinned=True, closed=None, quick=False, self_check=None, fingerprints=None, min_on_time=0.99,
             measure_seconds=10, rates=None, bounds=(0.2, 0.9), pool_limited=(), counts=None):
    """A result file with open-loop points, and closed-loop benchmarks too if given."""
    result = run(closed if closed is not None else {}, quick=quick, pinned=pinned)
    for benchmark_id, (fractions, p99, p999) in points.items():
        entry = {"id": benchmark_id, "case_id": benchmark_id.split("@")[0],
                 "protocol": "RestJson1" if benchmark_id.startswith("restJson1") else "RpcV2Cbor",
                 "load_model": "open_loop",
                 "offered_rps": (rates or {}).get(benchmark_id, int(benchmark_id.split("@r")[1])),
                 "connection_pool": pool, "generator_threads": threads,
                 "workload_fingerprint": (fingerprints or {}).get(benchmark_id, "fp"),
                 "pinned": pinned, "planned": 6000000,
                 "valid": benchmark_id not in invalid,
                 "invalid_reasons": ["schedule delay p99 400 us exceeds 100 us"] if benchmark_id in invalid else [],
                 "point_failed": benchmark_id in failed or benchmark_id in stopped,
                 "point_failure_reasons": ["below 99%"] if benchmark_id in failed or benchmark_id in stopped else [],
                 "stopped_early": benchmark_id in stopped, "pool_limited": benchmark_id in pool_limited}
        if benchmark_id in stopped:
            entry["on_time_fraction_bounds"] = {"within_50ms": {"lower": bounds[0], "upper": bounds[1]}}
        else:
            entry["on_time_fraction"] = dict(zip(("within_1ms", "within_5ms", "within_10ms", "within_50ms"),
                                                 fractions))
            entry["latency_micros"] = {"avg": p99 / 5, "p50": p99 / 10, "p90": p99 / 2, "p99": p99, "p999": p999,
                                       "max": p999 * 3}
        if counts and benchmark_id in counts:
            planned, on_time, misses = counts[benchmark_id]
            entry["planned"] = planned
            if benchmark_id in stopped:
                entry["on_time_count_so_far"] = {"within_50ms": on_time}
                entry["misses"] = misses
            else:
                entry["on_time_count"] = {"within_50ms": on_time}
        result["benchmarks"].append(entry)
    result["metadata"]["open_loop"] = {"connection_pool": pool, "generator_threads": threads,
                                       "rate_table": {"id": "t", "sha256": table,
                                                      "overridden_by_rates_option": overridden},
                                       "rules": {"point_fails": {"on_time_fraction_within_50ms_below": min_on_time}}}
    result["metadata"]["measure_seconds"] = measure_seconds
    if self_check is not None:
        result["metadata"]["open_loop"]["generator_self_check"] = {"passed": self_check}
    return result


def shifted(points, fractions=0.0, latency=1.0, only=None):
    return {key: ((tuple(f + fractions for f in fs), p99 * latency, p999 * latency)
                  if only is None or key in only else (fs, p99, p999))
            for key, (fs, p99, p999) in points.items()}


def scaled(values, rps=1.0, p99=1.0, cpu=1.0, only=None):
    return {key: ((r * rps, p * p99, c * cpu) if only is None or key in only else (r, p, c))
            for key, (r, p, c) in values.items()}


class CompareServerThroughputTests(unittest.TestCase):
    def compare(self, baseline, current, extra=()):
        with tempfile.TemporaryDirectory() as directory:
            paths = {"b": [], "c": []}
            for side, runs in (("b", baseline), ("c", current)):
                for index, content in enumerate(runs):
                    path = os.path.join(directory, "%s%d.json" % (side, index))
                    Path(path).write_text(json.dumps(content))
                    paths[side].append(path)
            out = os.path.join(directory, "out")
            with patch("sys.stdout.write") as written, patch("builtins.print"):
                code = throughput.main(["--baseline", *paths["b"], "--current", *paths["c"], "--out", out, *extra])
            self.assertEqual(code, 0)
            text = "".join(call.args[0] for call in written.call_args_list)
            return json.loads(Path(out + ".json").read_text()), text

    def test_identical_runs_have_no_changes_and_no_warnings(self):
        result, text = self.compare([run(BASE)] * 3, [run(BASE)] * 3)
        self.assertEqual(result["metadata"]["warnings"], [])
        self.assertEqual(result["summary"]["worse"], [])
        self.assertEqual({row["requests_per_sec"]["change_pct"] for row in result["benchmarks"]}, {0.0})
        self.assertIn("No closed-loop benchmark is worse by more than 5% in requests/s or p99.", text)
        geomeans = result["summary"]["requests_per_sec_geomean"]
        self.assertEqual(set(geomeans), {"RpcV2Cbor@c1", "RpcV2Cbor@c256", "RestJson1@c1", "RestJson1@c256",
                                         "c1", "c256"})
        self.assertEqual(geomeans["c256"]["baseline"], round((400000.0 * 360000.0) ** 0.5))
        self.assertEqual(geomeans["c256"]["benchmark_count"], 2)

    def test_lower_throughput_is_worse_even_when_cpu_per_request_improves(self):
        # Contention: at 256 connections throughput falls 83% while CPU per request falls too.
        loaded = {"rpcv2Cbor_PutItem_S@c256", "restJson1_GetObject_S@c256"}
        locked = scaled(BASE, rps=0.17, p99=6.0, cpu=0.85, only=loaded)
        result, text = self.compare([run(BASE)] * 3, [run(locked)] * 3)
        worse = {item["id"]: item["reasons"] for item in result["summary"]["worse"]}
        self.assertEqual(set(worse), loaded)
        self.assertEqual(worse["rpcv2Cbor_PutItem_S@c256"], ["requests_per_sec -83%", "p99_micros +500%"])
        self.assertEqual(result["summary"]["requests_per_sec_geomean"]["c256"]["change_pct"], -83.0)
        self.assertEqual(result["summary"]["requests_per_sec_geomean"]["c1"]["change_pct"], 0.0)
        self.assertIn("WORSE by more than 5% in 2 of 4 closed-loop benchmarks", text)
        row = next(r for r in result["benchmarks"] if r["id"] == "rpcv2Cbor_PutItem_S@c256")
        self.assertEqual(row["cpu_micros_per_request"]["change_pct"], -15.0)

    def test_higher_p99_alone_is_worse_and_higher_throughput_is_not(self):
        slower_tail = scaled(BASE, rps=1.2, p99=1.5)
        result, _ = self.compare([run(BASE)] * 3, [run(slower_tail)] * 3)
        self.assertEqual(len(result["summary"]["worse"]), 4)
        self.assertEqual(result["summary"]["worse"][0]["reasons"], ["p99_micros +50%"])
        self.assertEqual(result["summary"]["requests_per_sec_geomean"]["c1"]["change_pct"], 20.0)
        self.assertNotIn("overall", result["summary"]["requests_per_sec_geomean"])

    def test_cpu_per_request_is_reported_but_is_not_a_verdict(self):
        hungrier = scaled(BASE, cpu=1.5)
        result, text = self.compare([run(BASE)] * 3, [run(hungrier)] * 3)
        self.assertEqual(result["summary"]["worse"], [])
        self.assertEqual(result["benchmarks"][0]["cpu_micros_per_request"]["change_pct"], 50.0)
        self.assertIn("+50%", text)

    def test_medians_across_samples_and_a_configurable_threshold(self):
        noisy = [run(scaled(BASE, rps=factor)) for factor in (0.5, 0.97, 0.98)]
        result, _ = self.compare([run(BASE)] * 3, noisy)
        self.assertEqual({row["requests_per_sec"]["change_pct"] for row in result["benchmarks"]}, {-3.0})
        self.assertEqual(result["summary"]["worse"], [])
        strict, _ = self.compare([run(BASE)] * 3, noisy, ["--threshold-pct", "2"])
        self.assertEqual(len(strict["summary"]["worse"]), 4)

    def test_warns_about_quick_injected_and_unpinned_runs_and_makes_no_saturation_claim(self):
        result, text = self.compare(
            [run(BASE)] * 3,
            [run(BASE, quick=True, injected={"spin_micros": 50, "lock_sleep_micros": 0}, pinned=False,
                 under_warmed=True)] * 3)
        warnings = result["metadata"]["warnings"]
        self.assertTrue(warnings[0].startswith("!! CURRENT WAS MEASURED WITH --quick (3 file(s))"))
        self.assertTrue(warnings[1].startswith("!! CURRENT WAS MEASURED WITH AN INJECTED HANDLER COST"))
        self.assertIn("!! 12 current sample(s) are NOT PINNED: server and load generator shared the host's CPUs",
                      warnings)
        self.assertFalse(any("saturat" in w for w in warnings))
        self.assertIn("12 under-warmed current sample(s)", warnings)
        self.assertFalse(any("server_reading_late" in w for w in warnings))
        late = run(BASE)
        late["benchmarks"][0]["server_reading_late"] = True
        result, _ = self.compare([run(BASE)] * 3, [late] * 3)
        self.assertTrue(any(w.startswith("!! 3 current sample(s) have server_reading_late")
                            for w in result["metadata"]["warnings"]))
        self.assertTrue(any(w.startswith("Different CPU pinning") for w in warnings))
        self.assertIn("  - !! CURRENT WAS MEASURED WITH --quick", text)

    def test_warns_about_different_setups_benchmark_sets_and_workloads(self):
        fewer = {key: value for key, value in BASE.items() if key.endswith("@c1")}
        result, _ = self.compare([run(BASE)] * 3,
                                 [run(fewer, target="new-engine", levels=(1,), fingerprint="other")] * 3)
        warnings = result["metadata"]["warnings"]
        self.assertIn('Different server targets: baseline "current-netty", current "new-engine"', warnings)
        self.assertIn("Different concurrency levels: baseline [1, 256], current [1]", warnings)
        self.assertIn("Benchmark sets differ: 2 only in baseline, 0 only in current; compared the 2 in common", warnings)
        self.assertTrue(any(w.startswith("Workload fingerprints differ for 2 benchmark(s)") for w in warnings))
        self.assertEqual(len(result["benchmarks"]), 2)

    def test_files_on_one_side_must_share_setup_before_their_samples_are_pooled(self):
        # The second and third files differ from the first. Reading only the first file's metadata would pool
        # all three into one median without a word.
        differing = {
            "CPU pinning": dict(pinned_cpus="0-7,48-55"),
            "concurrency levels": dict(levels=(1, 64)),
            "server target": dict(target="new-engine"),
            "--quick": dict(quick=True),
            "injected handler cost": dict(injected={"spin_micros": 50, "lock_sleep_micros": 0}),
        }
        for what, change in differing.items():
            odd = run(BASE, **{k: v for k, v in change.items() if k != "pinned_cpus"})
            if "pinned_cpus" in change:
                odd["metadata"]["pinning"]["server_cpus"] = change["pinned_cpus"]
            for side in ("baseline", "current"):
                files = [run(BASE), run(BASE), odd]
                with self.assertRaises(SystemExit, msg=what) as raised:
                    if side == "baseline":
                        self.compare(files, [run(BASE)] * 3)
                    else:
                        self.compare([run(BASE)] * 3, files)
                message = str(raised.exception)
                self.assertIn("the %s files do not share one setup" % side, message)
                self.assertIn(what, message)
                self.assertIn("%s2.json" % side[0], message)

    def test_unpinned_or_different_workload_samples_are_not_pooled_with_the_others(self):
        unpinned = run(BASE)
        for entry in unpinned["benchmarks"]:
            entry["pinned"] = False
        other_workload = run(BASE)
        other_workload["benchmarks"][1]["workload_fingerprint"] = "changed"
        for odd, what in ((unpinned, "pinning"), (other_workload, "workload fingerprint")):
            with self.assertRaises(SystemExit) as raised:
                self.compare([run(BASE)] * 3, [run(BASE), odd, run(BASE)])
            message = str(raised.exception)
            self.assertIn("the current samples of", message)
            self.assertIn(what, message)
            self.assertIn("c1.json", message)

    def test_a_setup_difference_between_the_two_sides_is_a_warning_drawn_from_every_file(self):
        # All current files agree with each other and differ from the baseline: comparable, with a warning.
        result, _ = self.compare([run(BASE)] * 3, [run(BASE, levels=(1, 512))] * 3)
        self.assertIn("Different concurrency levels: baseline [1, 256], current [1, 512]",
                      result["metadata"]["warnings"])

    def test_rejects_files_that_are_not_server_throughput_results(self):
        client = {"schema": "smithy-java/e2e-ops-cpusec/2", "metadata": {}, "benchmarks": [
            {"id": "x", "ops_per_cpu_sec": 1}]}
        old_server = {"schema": "smithy-java/server-throughput/1", "metadata": {}, "benchmarks": [
            {"id": "x", "requests_per_sec": 1}]}
        missing = run(BASE)
        del missing["benchmarks"][0]["latency_micros"]["p99"]
        for bad, message in ((client, "not a server benchmark result"), (old_server, "not a server benchmark result"),
                             (missing, "no positive latency_micros.p99")):
            with self.assertRaises(SystemExit) as raised:
                self.compare([run(BASE)], [bad])
            self.assertIn(message, str(raised.exception))
        other = {"other_case@c1": (1.0, 1.0, 1.0)}
        with self.assertRaises(SystemExit) as raised:
            self.compare([run(BASE)], [run(other)])
        self.assertIn("no benchmark ids in common", str(raised.exception))


    def test_open_loop_points_are_compared_at_equal_rates_on_fractions_and_latency_from_schedule(self):
        result, text = self.compare([open_run(OPEN)] * 3, [open_run(shifted(OPEN, fractions=-0.0001, latency=1.02))])
        open_loop = result["open_loop"]
        self.assertEqual([row["id"] for row in open_loop["points"]], list(OPEN))
        row = open_loop["points"][0]
        self.assertEqual(row["offered_rps"], 600000)
        self.assertEqual(row["baseline"]["state"], "passed")
        self.assertEqual(row["on_time_change_points"]["within_1ms"], -0.01)
        self.assertEqual(row["latency_change_pct"], {"p99": 2.0, "p999": 2.0})
        self.assertEqual(open_loop["worse"], [])
        self.assertEqual(result["benchmarks"], [], "no closed-loop benchmarks in these files")
        self.assertIn("No open-loop point is worse by more than 0.5 points on time or 5% in p99 or p99.9.", text)
        self.assertNotIn("Closed loop", text)

    def test_a_lower_on_time_fraction_or_a_higher_tail_from_schedule_is_worse(self):
        fewer = shifted(OPEN, fractions=-0.02, only={"rpcv2Cbor_PutItem_S@r600000"})
        slower = shifted(OPEN, latency=1.5, only={"restJson1_GetObject_S@r900000"})
        result, text = self.compare([open_run(OPEN)], [open_run({**fewer, "restJson1_GetObject_S@r900000":
                                                               slower["restJson1_GetObject_S@r900000"]})])
        worse = {item["id"]: item["reasons"] for item in result["open_loop"]["worse"]}
        self.assertEqual(set(worse), set(OPEN))
        self.assertIn("on time within_1ms -2 points", worse["rpcv2Cbor_PutItem_S@r600000"])
        self.assertEqual(worse["restJson1_GetObject_S@r900000"], ["p99 from schedule +50%",
                                                                  "p999 from schedule +50%"])
        self.assertIn("WORSE in 2 of 2 open-loop points", text)
        relaxed, _ = self.compare([open_run(OPEN)], [open_run(fewer)], ["--on-time-threshold-points", "3"])
        self.assertEqual(relaxed["open_loop"]["worse"], [])

    def test_an_invalid_point_is_not_judged_and_a_failed_point_is_reported(self):
        first, second = list(OPEN)
        result, text = self.compare([open_run(OPEN)], [open_run(OPEN, invalid={first}, stopped={second})])
        open_loop = result["open_loop"]
        self.assertEqual(open_loop["not_judged"], [{"id": first, "reason": "invalid on current"}])
        self.assertEqual(open_loop["worse"], [{"id": second, "reasons": ["failed the point that the baseline passed"]}])
        stopped = open_loop["points"][1]["current"]
        self.assertEqual(stopped["state"], "failed")
        self.assertNotIn("on_time_fraction", stopped, "a stopped window has no fractions")
        self.assertNotIn("on_time_change_points", open_loop["points"][1])
        self.assertTrue(any("INVALID" in warning for warning in result["metadata"]["warnings"]))
        self.assertIn("NOT JUDGED", text)
        # One invalid sample among several makes the whole point invalid: a median must not hide it.
        mixed, _ = self.compare([open_run(OPEN)] * 2, [open_run(OPEN), open_run(OPEN, invalid={first})])
        self.assertEqual(mixed["open_loop"]["not_judged"][0]["id"], first)

    def test_refuses_open_loop_points_from_different_rate_tables_pools_threads_or_pinning(self):
        for different, what in ((dict(table="sha-b"), "rate tables"), (dict(pool=4096), "connection pools"),
                                (dict(threads=16), "generator thread counts"), (dict(overridden=True), "use of --rates"),
                                (dict(pinned=False), "CPU pinning")):
            with self.assertRaises(SystemExit) as raised:
                self.compare([open_run(OPEN)], [open_run(OPEN, **different)])
            self.assertIn("open-loop points cannot be compared across different " + what, str(raised.exception))
        with self.assertRaises(SystemExit) as raised:
            self.compare([open_run(OPEN), open_run(OPEN, pool=4096)], [open_run(OPEN)])
        self.assertIn("do not share one setup", str(raised.exception))

    def test_refuses_open_loop_points_measured_by_different_rules_windows_or_rates(self):
        first = list(OPEN)[0]
        for different, what in ((dict(min_on_time=0.9), "different validity and failure rules"),
                                (dict(measure_seconds=2), "different measurement windows"),
                                (dict(quick=True), "different use of --quick"),
                                (dict(rates={first: 500000}), "was offered 600000 requests per second on the "
                                                              "baseline and 500000 on the current side")):
            with self.assertRaises(SystemExit) as raised:
                self.compare([open_run(OPEN)], [open_run(OPEN, **different)])
            self.assertIn(what, str(raised.exception))

    def test_a_point_whose_workload_differs_is_excluded_not_judged_as_an_improvement(self):
        first, second = list(OPEN)
        # The same case and rate, but a smaller fixture: faster, and not the same workload.
        smaller = open_run(shifted(OPEN, fractions=0.01, latency=0.5, only={first}), fingerprints={first: "other"})
        result, text = self.compare([open_run(OPEN)], [smaller])
        open_loop = result["open_loop"]
        self.assertEqual([row["id"] for row in open_loop["points"]], [second])
        self.assertEqual(open_loop["excluded"],
                         [{"id": first, "reason": "the workload fingerprint differs between the sides"}])
        self.assertIn("EXCLUDED, not the same workload on both sides", text)
        with self.assertRaises(SystemExit) as raised:
            self.compare([open_run(OPEN)], [open_run(OPEN, fingerprints={first: "x", second: "y"})])
        self.assertIn("no open-loop point is left to compare", str(raised.exception))

    def test_a_stopped_window_is_worse_only_where_its_bounds_prove_it_and_is_otherwise_not_judged(self):
        first, second = list(OPEN)
        below = {first: ((0.5, 0.9, 0.95, 0.989), 60000.0, 90000.0), second: OPEN[second]}
        baseline = open_run(below, failed={first})
        # The baseline completed 98.9% within 50 ms. A current window stopped with at most 90% is worse.
        proved, text = self.compare([baseline], [open_run(below, stopped={first}, bounds=(0.2, 0.9))])
        self.assertEqual(proved["open_loop"]["worse"],
                         [{"id": first, "reasons": ["on time within_50ms at most 90.00% against at least 98.90%"]}])
        self.assertEqual(proved["open_loop"]["not_judged"], [])
        # Stopped with at most 98.95%: it failed, as the baseline did, and nothing more is proved.
        open_question, text = self.compare([baseline], [open_run(below, stopped={first}, bounds=(0.2, 0.9895))])
        self.assertEqual(open_question["open_loop"]["worse"], [])
        self.assertEqual(open_question["open_loop"]["not_judged"],
                         [{"id": first, "reason": "stopped early on current; the proved ranges do not decide"}])
        self.assertNotIn("No open-loop point is worse", text)
        self.assertIn("Of the 1 judged, no open-loop point is worse", text)
        # Both stopped: the baseline's least against the current's most.
        both, _ = self.compare([open_run(below, stopped={first}, bounds=(0.6, 0.9))],
                               [open_run(below, stopped={first}, bounds=(0.1, 0.5))])
        self.assertEqual(len(both["open_loop"]["worse"]), 1)

    def test_a_file_with_both_load_models_is_compared_per_model(self):
        both = open_run(OPEN, closed=BASE, self_check=False)
        result, text = self.compare([both], [open_run(OPEN, closed=scaled(BASE, rps=0.5), self_check=True)])
        self.assertEqual(len(result["open_loop"]["points"]), 2)
        self.assertEqual(len(result["benchmarks"]), 4)
        self.assertEqual(result["open_loop"]["worse"], [])
        self.assertEqual(len(result["summary"]["worse"]), 4)
        self.assertEqual(set(result["summary"]["requests_per_sec_geomean"]),
                         {"RpcV2Cbor@c1", "RpcV2Cbor@c256", "RestJson1@c1", "RestJson1@c256", "c1", "c256"})
        self.assertIn("Open loop", text)
        self.assertIn("Closed loop", text)
        self.assertTrue(any("self-check FAILED" in warning and "BASELINE" in warning
                            for warning in result["metadata"]["warnings"]))


    def test_pool_limited_points_are_judged_and_a_difference_between_the_sides_is_a_warning(self):
        first, second = list(OPEN)
        result, text = self.compare([open_run(OPEN, pool_limited={first, second})],
                                    [open_run(shifted(OPEN, fractions=-0.02), pool_limited={first})])
        open_loop = result["open_loop"]
        self.assertEqual({item["id"] for item in open_loop["worse"]}, {first, second}, "still judged")
        self.assertEqual(open_loop["points"][0]["pool_limited"], ["baseline", "current"])
        self.assertEqual(open_loop["points"][1]["pool_limited"], ["baseline"])
        self.assertEqual(open_loop["pool_limited_differs"], [second])
        self.assertTrue(any("pool-limited on one side only: " + second in warning
                            for warning in result["metadata"]["warnings"]))
        self.assertIn("POOL-LIMITED", text)
        self.assertIn("ONE SIDE ONLY", text)


    def test_a_stopped_and_a_full_window_are_compared_on_exact_counts_not_on_rounded_fractions(self):
        first, second = list(OPEN)
        planned = 10000000
        # The baseline ran its window: 9,799,995 of 10,000,000 on time, printed as 0.98 after rounding to
        # six decimals would be 0.979999 or 0.98; here it is printed rounded UP to 0.98.
        baseline = open_run({first: ((0.5, 0.9, 0.95, 0.98), 60000.0, 90000.0), second: OPEN[second]},
                            failed={first}, counts={first: (planned, 9799995, 0)})
        # The current window was stopped with exactly 250,000 misses: at most 9,750,000 on time, 0.975.
        # The threshold is 0.5 points. 0.98 - 0.975 = 0.5 exactly on the printed values; on the counts the
        # baseline is 0.9799995, so the drop is 0.49995 points: inside the threshold. Not a proved regression.
        current = open_run({first: OPEN[first], second: OPEN[second]}, stopped={first}, bounds=(0.1, 0.975),
                           counts={first: (planned, 1000000, 250000)})
        result, _ = self.compare([baseline], [current])
        self.assertEqual(result["open_loop"]["worse"], [])
        self.assertEqual(result["open_loop"]["not_judged"][0]["id"], first)
        # One more miss than the threshold allows is a proved regression: 9,799,995 - 50,000 - 1.
        proved, _ = self.compare([baseline], [open_run({first: OPEN[first], second: OPEN[second]}, stopped={first},
                                                       bounds=(0.1, 0.975),
                                                       counts={first: (planned, 1000000, 250006)})])
        self.assertEqual([item["id"] for item in proved["open_loop"]["worse"]], [first])
        # Files without counts: the printed values are widened by what rounding can hide, never trusted as exact.
        printed, _ = self.compare(
            [open_run({first: ((0.5, 0.9, 0.95, 0.98), 60000.0, 90000.0), second: OPEN[second]}, failed={first})],
            [open_run(OPEN, stopped={first}, bounds=(0.1, 0.975))])
        self.assertEqual(printed["open_loop"]["worse"], [], "exactly at the threshold on printed values")


if __name__ == "__main__":
    unittest.main()
