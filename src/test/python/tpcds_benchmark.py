# Copyright 2026 Datastrato Inc.
"""Compare the compiler and hand-written SQL against the same stored SF1 tables."""

import argparse
import json
import math
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from statistics import median

import yaml

from trino_acceptance import CLI, GOLDEN, MODULE, cli_path, compile_query, execute, trino_server

CASES = GOLDEN.parent / "performance"
STORED_CATALOGS = {
    "generator": "connector.name=tpcds\n",
    # Preserve the source names in both the model and the reference SQL. The
    # separate generator catalog is used only when materializing the tables.
    "tpcds": (
        "connector.name=hive\n"
        "hive.metastore=file\n"
        "hive.metastore.catalog.dir=local:///metastore\n"
        "fs.native-local.enabled=true\n"
        "local.location=/tmp\n"
    ),
}
WARMUPS = 2
REPETITIONS = 9


def materialize(endpoint):
    execute(endpoint, "CREATE SCHEMA tpcds.sf1")
    table_rows = {}
    for dataset in yaml.safe_load((CASES / "model.yaml").read_text())["datasets"]:
        table = dataset["source"]
        generator = table.replace("tpcds.sf1.", "generator.sf1.")
        execute(
            endpoint,
            f"CREATE TABLE {table} WITH (format='PARQUET') AS SELECT * FROM {generator}",
        )
        execute(endpoint, f"ANALYZE {table}")
        rows, columns, _ = execute(endpoint, f"SHOW STATS FOR {table}")
        fields = [c["name"] for c in columns]
        summary = next(row for row in rows if row[fields.index("column_name")] is None)
        table_rows[table] = int(float(summary[fields.index("row_count")]))
        print(f"Materialized {table} ({table_rows[table]:,} rows)", flush=True)
    return table_rows


def measure(endpoint, folder, cli):
    queries = {
        "compiled": compile_query(cli, CASES / "model.yaml", folder / "query.json"),
        "reference": (folder / "reference.sql").read_text(),
    }
    samples = {name: [] for name in queries}
    expected = None
    for iteration in range(WARMUPS + REPETITIONS):
        # Alternate the execution order to share the page cache and JIT warmup.
        order = list(queries) if iteration % 2 == 0 else list(reversed(queries))
        for name in order:
            rows, columns, stats = execute(endpoint, queries[name])
            result = ([c["type"] for c in columns], Counter(tuple(r) for r in rows))
            if expected is None:
                expected = result
            assert (
                result == expected
            ), f"{folder.name}: {name} returned different rows or types"
            if iteration >= WARMUPS:
                sample = {
                    k: stats[k] for k in ("elapsedTimeMillis", "physicalInputBytes")
                }
                assert all(value > 0 for value in sample.values()), (
                    folder.name,
                    name,
                    sample,
                )
                samples[name].append(sample)
    return queries, samples


def summarize(samples, metric, precision):
    compiled = [run[metric] for run in samples["compiled"]]
    reference = [run[metric] for run in samples["reference"]]
    # Candidate limits enclose all observed paired ratios. Round up so a
    # rounded limit cannot reject a measurement used to establish it.
    envelope = max(1.0, *(c / r for c, r in zip(compiled, reference)))
    return {
        "compiledMedian": median(compiled),
        "referenceMedian": median(reference),
        "medianRatio": median(compiled) / median(reference),
        "observedLimit": math.ceil(envelope * precision) / precision,
    }


def compare_cases(endpoint, cli, report, calibrate):
    failures = []
    for manifest in sorted(CASES.glob("*/plan.yaml")):
        name = manifest.parent.name
        queries, samples = measure(endpoint, manifest.parent, cli)
        summary = {
            "elapsedTimeMillis": summarize(samples, "elapsedTimeMillis", 10),
            "physicalInputBytes": summarize(samples, "physicalInputBytes", 100),
        }
        report["cases"][name] = {"summary": summary, "samples": samples, "sql": queries}
        print(name, json.dumps(summary), flush=True)
        if not calibrate:
            limits = yaml.safe_load(manifest.read_text())["benchmarkMaxRatio"]
            report["cases"][name]["limits"] = limits
            for metric, numbers in summary.items():
                if numbers["medianRatio"] > limits[metric]:
                    failures.append(
                        f"{name} {metric}: {numbers['medianRatio']:.3f} > {limits[metric]}"
                    )
    return failures


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cli", type=cli_path, default=CLI)
    parser.add_argument(
        "--report", type=Path, default=MODULE / "build/tpcds-benchmark.json"
    )
    parser.add_argument(
        "--calibrate", action="store_true", help="Report candidate limits for review"
    )
    args = parser.parse_args()
    report = {
        "startedUtc": datetime.now(timezone.utc).isoformat(),
        "trino": "478",
        "scaleFactor": 1,
        "format": "PARQUET",
        "cpus": 2,
        "memory": "4g",
        "timeZone": "UTC",
        "joinReorderingStrategy": "NONE",
        "warmupsPerForm": WARMUPS,
        "samplesPerForm": REPETITIONS,
        "cases": {},
    }
    with trino_server(STORED_CATALOGS, ("--cpus", "2", "--memory", "4g")) as endpoint:
        report["tableRows"] = materialize(endpoint)
        failures = compare_cases(endpoint, args.cli, report, args.calibrate)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2) + "\n")
    print(f"Benchmark report: {args.report}")
    if failures:
        raise SystemExit("\n".join(failures))


if __name__ == "__main__":
    main()
