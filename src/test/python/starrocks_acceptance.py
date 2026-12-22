# Copyright 2026 Datastrato Inc.
"""Run the packaged CLI's SQL on an isolated StarRocks database.

Dependencies: PyMySQL 1.1.2. Default: a disposable starrocks/allin1-ubuntu:4.1.4
container. --host uses an existing test server; only a newly created UUID database
is modified and the runner attempts to drop it during cleanup. Passwords are read from STARROCKS_TEST_PASSWORD.
"""
import argparse
from datetime import date, datetime
from contextlib import contextmanager
from decimal import Decimal
import json
import os
import random
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parents[3]
FIXTURE = ROOT / "src/test/resources/golden/fixtures/starrocks-retail"
CLI = ROOT / "cli/build/install/semantic-query-compiler/bin/semantic-query-compiler"
IMAGE = "starrocks/allin1-ubuntu:4.1.4"


def connect(args, host, port):
    import pymysql

    return pymysql.connect(
        host=host,
        port=int(port),
        user=args.user,
        password=os.environ.get("STARROCKS_TEST_PASSWORD", ""),
        autocommit=True,
        connect_timeout=3,
        read_timeout=120,
        charset="utf8mb4",
    )


@contextmanager
def cleanup(action):
    try:
        yield
    except BaseException:
        try:
            action()
        except Exception as error:
            print(f"Cleanup failed: {error}", file=sys.stderr)
        raise
    else:
        action()


@contextmanager
def server(args):
    import pymysql

    container = None
    try:
        if args.host:
            host, port = args.host, args.port
        else:
            container = subprocess.check_output(
                [
                    "docker",
                    "run",
                    "--rm",
                    "-d",
                    "--cpus=4",
                    "--memory=8g",
                    "-p",
                    "127.0.0.1::9030",
                    args.image,
                ],
                text=True,
            ).strip()
            mapping = subprocess.check_output(
                ["docker", "port", container, "9030/tcp"], text=True
            ).strip()
            host, port = mapping.rsplit(":", 1)
        deadline = time.monotonic() + args.startup_timeout
        last_error = None
        while time.monotonic() < deadline:
            connection = None
            try:
                connection = connect(args, host, port)
                with connection.cursor(pymysql.cursors.DictCursor) as cursor:
                    cursor.execute("SHOW BACKENDS")
                    if any(
                        str(row.get("Alive")).lower() == "true"
                        for row in cursor.fetchall()
                    ):
                        break
                last_error = RuntimeError("StarRocks has no live backend")
            except pymysql.Error as error:
                last_error = error
            if connection is not None and connection.open:
                connection.close()
            time.sleep(1)
        else:
            raise TimeoutError(f"StarRocks did not become ready: {last_error}")
        try:
            yield connection
        finally:
            if connection.open:
                connection.close()
    except BaseException:
        if container:
            try:
                subprocess.run(["docker", "logs", "--tail", "80", container], check=False)
            except OSError as error:
                print(f"Could not read Docker logs: {error}", file=sys.stderr)
            try:
                stop_container(container)
            except (OSError, subprocess.CalledProcessError) as error:
                print(f"Could not stop Docker container: {error}", file=sys.stderr)
        raise
    else:
        if container:
            stop_container(container)


def stop_container(container):
    subprocess.run(
        ["docker", "stop", container], check=True, stdout=subprocess.DEVNULL
    )


def drop_database(args, connection, cursor, database, report):
    statement = f"DROP DATABASE IF EXISTS `{database}`"
    try:
        if args.host and not connection.open:
            fresh = connect(args, args.host, args.port)
            try:
                with fresh.cursor() as cleanup_cursor:
                    cleanup_cursor.execute(statement)
            finally:
                if fresh.open:
                    fresh.close()
        else:
            cursor.execute(statement)
    except Exception as error:
        report["database"] = database
        report["database_cleanup_error"] = str(error)
        raise


def setup(cursor, database):
    cursor.execute(f"CREATE DATABASE `{database}`")
    cursor.execute(f"USE `{database}`")
    for name, columns, key in (
        ("customers", "customer_id VARCHAR(32), region VARCHAR(32)", "customer_id"),
        (
            "orders",
            "order_id BIGINT, o_custkey VARCHAR(32), amount DECIMAL(18,2)",
            "order_id",
        ),
        (
            "returns",
            "return_id BIGINT, customer_id VARCHAR(32), amount DECIMAL(18,2)",
            "return_id",
        ),
    ):
        cursor.execute(
            f"""CREATE TABLE `{name}` ({columns})
            DUPLICATE KEY (`{key}`) DISTRIBUTED BY HASH (`{key}`) BUCKETS 1
            PROPERTIES ('replication_num' = '1')"""
        )
    cursor.execute(
        """INSERT INTO customers VALUES
        ('C1','EAST'),('C1','EAST'),('C2','WEST'),('C3','NORTH'),
        ('C4',NULL),('C5','EAST'),('C5','WEST')"""
    )
    cursor.execute(
        """INSERT INTO orders VALUES
        (1,'C1',100),(1,'C1',100),(2,'C1',200),(3,'C2',300),
        (4,'C4',50),(5,'MISSING',25),(6,'C5',40),(7,'C2',NULL)"""
    )
    cursor.execute("INSERT INTO returns VALUES (1,'C1',25),(2,'C3',10),(3,'MISSING',5)")
    cursor.execute(
        """CREATE TABLE region_names (region VARCHAR(32), label VARCHAR(32))
        DUPLICATE KEY (region) DISTRIBUTED BY HASH (region) BUCKETS 1
        PROPERTIES ('replication_num' = '1')"""
    )
    cursor.execute(
        """INSERT INTO region_names VALUES ('EAST','Eastern'),('EAST','Eastern'),
        ('WEST','Western'),('NORTH','Northern')"""
    )


def cell(value):
    if value is None:
        return None
    if isinstance(value, (date, datetime)):
        return str(value)
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float, Decimal)):
        return Decimal(str(value))
    return value


def same_cell(value, wanted):
    if isinstance(value, bool) or isinstance(wanted, bool):
        return isinstance(value, bool) and isinstance(wanted, bool) and value == wanted
    if isinstance(wanted, dict) and "approx" in wanted:
        return isinstance(value, (int, float, Decimal)) and abs(
            Decimal(str(value)) - Decimal(wanted["approx"])
        ) <= Decimal(wanted["abs_tol"])
    if isinstance(wanted, (list, dict)):
        if isinstance(value, str):
            try:
                value = json.loads(value, parse_float=Decimal)
            except ValueError:
                return False
        if isinstance(wanted, list):
            return (
                isinstance(value, list)
                and len(value) == len(wanted)
                and all(same_cell(a, b) for a, b in zip(value, wanted))
            )
        return (
            isinstance(value, dict)
            and value.keys() == wanted.keys()
            and all(same_cell(value[k], wanted[k]) for k in wanted)
        )
    return cell(value) == cell(wanted)


def same_rows(actual, expected, ordered):
    def matches(left, right):
        if len(left) != len(right):
            return False
        for value, wanted in zip(left, right):
            if not same_cell(value, wanted):
                return False
        return True

    if len(actual) != len(expected):
        return False
    if ordered:
        return all(matches(left, right) for left, right in zip(actual, expected))
    candidates = [
        [i for i, candidate in enumerate(actual) if matches(candidate, row)]
        for row in expected
    ]
    owners = {}

    def assign(row, visited):
        for candidate in candidates[row]:
            if candidate in visited:
                continue
            visited.add(candidate)
            if candidate not in owners or assign(owners[candidate], visited):
                owners[candidate] = row
                return True
        return False

    return all(assign(row, set()) for row in range(len(expected)))


def check_volatile_samples(cursor, cli, model, temp, output, report):
    for metric in ("orders.tag_value", "orders.seeded_value", "orders.array_value"):
        query = {
            "dimensions": ["customers.region"],
            "metrics": [
                {"metric": metric, "alias": "first"},
                {"metric": metric, "alias": "second"},
            ],
            "filter": "orders.customer_id = 'C5'",
        }
        request = Path(temp) / "volatile.json"
        request.write_text(json.dumps(query))
        sql = subprocess.check_output(
            [
                str(cli.resolve()),
                "compile",
                "--model",
                str(model),
                "--dialect",
                "starrocks",
                "--query-file",
                str(request),
            ],
            text=True,
        )
        name = "volatile-shared-" + metric.split(".")[1]
        (output / (name + ".sql")).write_text(sql)
        cursor.execute(sql)
        rows = cursor.fetchall()
        if (
            len(rows) != 2
            or {row[0] for row in rows} != {"EAST", "WEST"}
            or any(
                row[1] != row[2] or row[1] != rows[0][1] or row[1] is None
                for row in rows
            )
        ):
            raise AssertionError(
                f"{name}: one fact must reuse its sample across groups and aliases: {rows!r}"
            )
        report["cases"].append({"name": name, "rows": rows, "status": "passed"})
        print("PASS", name, flush=True)


def check_function_catalog(cursor, report):
    cursor.execute("SHOW FULL BUILTIN FUNCTIONS")
    rows = cursor.fetchall()
    root = (
        ROOT
        / "src/main/resources/com/datastrato/gravitino/semantic/compiler/internal/sql/starrocks"
    )
    report["function_catalog"] = {}
    for kind in ("Scalar", "Aggregate"):
        expected = {
            line
            for line in (root / f"{kind.lower()}-functions-4.1.4.txt")
            .read_text()
            .splitlines()
            if line and not line.startswith("#")
        }
        actual = {row[0].split("(", 1)[0].upper() for row in rows if row[2] == kind}
        if not expected <= actual:
            raise AssertionError(
                f"Missing {kind} functions: {sorted(expected - actual)}"
            )
        report["function_catalog"][kind] = len(expected)


def check_randomized(cursor, cli, model, temp, output, report, count):
    # An independent row-based oracle: each physical fact contributes once to each
    # distinct matching region. Do not deduplicate by the model's declared primary key.
    rng = random.Random(20261210)
    request = Path(temp) / "randomized.json"
    request.write_text(
        json.dumps(
            {
                "dimensions": ["customers.region"],
                "metrics": [
                    "orders.total_revenue",
                    "orders.row_count",
                    "returns.total_returns",
                    "returns.return_count",
                ],
            }
        )
    )
    sql = subprocess.check_output(
        [
            str(cli.resolve()),
            "compile",
            "--model",
            str(model),
            "--dialect",
            "starrocks",
            "--query-file",
            str(request),
        ],
        text=True,
    )
    (output / "randomized.sql").write_text(sql)
    for iteration in range(count):
        customers = [
            (rng.choice([None, "C1", "C2", "C3"]), rng.choice([None, "EAST", "WEST"]))
            for _ in range(rng.randrange(9))
        ]
        facts = [
            [
                (
                    rng.randrange(3),
                    rng.choice([None, "C1", "C2", "C3", "MISSING"]),
                    rng.choice([None, -10, 0, 10, 20]),
                )
                for _ in range(rng.randrange(9))
            ]
            for _ in range(2)
        ]
        for table, rows in (
            ("customers", customers),
            ("orders", facts[0]),
            ("returns", facts[1]),
        ):
            cursor.execute(f"TRUNCATE TABLE `{table}`")
            if rows:
                placeholders = ",".join(["%s"] * len(rows[0]))
                cursor.executemany(
                    f"INSERT INTO `{table}` VALUES ({placeholders})", rows
                )
        branches = []
        for rows in facts:
            grouped = {}
            for _, key, amount in rows:
                regions = {
                    region
                    for customer, region in customers
                    if key is not None and customer is not None and key == customer
                } or {None}
                for region in regions:
                    total, n = grouped.get(region, (None, 0))
                    grouped[region] = (
                        (total or 0) + amount if amount is not None else total,
                        n + 1,
                    )
            branches.append(grouped)
        expected = [
            [
                region,
                *branches[0].get(region, (None, 0)),
                *branches[1].get(region, (None, 0)),
            ]
            for region in set(branches[0]) | set(branches[1])
        ]
        cursor.execute(sql)
        rows = cursor.fetchall()
        name = f"randomized-{iteration:02d}"
        if not same_rows(rows, expected, False):
            raise AssertionError(
                f"{name}: {rows!r} != {expected!r}; customers={customers!r}; facts={facts!r}"
            )
        report["cases"].append({"name": name, "rows": rows, "status": "passed"})
        print("PASS", name, flush=True)


def run(args):
    report = {
        "image": None if args.host else args.image,
        "status": "failed",
        "cases": [],
    }
    args.output.mkdir(parents=True, exist_ok=True)
    database = "ossie_test_" + uuid.uuid4().hex
    try:
        with server(args) as connection, connection.cursor() as cursor:
            cursor.execute("SELECT current_version()")
            report["engine_version"] = cursor.fetchone()[0]
            report["expected_version"] = args.expected_version
            if not (
                report["engine_version"] == args.expected_version
                or report["engine_version"].startswith(args.expected_version + "-")
            ):
                raise RuntimeError(
                    f"Expected StarRocks {args.expected_version}, got {report['engine_version']}"
                )
            cursor.execute("SELECT @@sql_mode")
            report["sql_mode"] = cursor.fetchone()[0]
            if any(
                mode in str(report["sql_mode"])
                for mode in ("ANSI_QUOTES", "NO_BACKSLASH_ESCAPES", "PIPES_AS_CONCAT")
            ):
                raise RuntimeError(
                    "Execution acceptance requires default StarRocks string literal modes"
                )
            with cleanup(lambda: drop_database(args, connection, cursor, database, report)):
                check_function_catalog(cursor, report)
                setup(cursor, database)
                with tempfile.TemporaryDirectory() as temp:
                    model = Path(temp) / "model.yaml"
                    model.write_text(
                        (FIXTURE / "model.yaml")
                        .read_text()
                        .replace("starrocks_compiler.", database + ".")
                    )
                    cases = json.loads(
                        (FIXTURE / "acceptance.json").read_text(), parse_float=Decimal
                    )
                    for case in cases:
                        request = Path(temp) / "query.json"
                        request.write_text(json.dumps(case["query"]))
                        command = [
                            str(args.cli.resolve()),
                            "compile",
                            "--model",
                            str(model),
                            "--dialect",
                            "starrocks",
                            "--query-file",
                            str(request),
                        ]
                        sql = subprocess.check_output(command, text=True)
                        (args.output / (case["name"] + ".sql")).write_text(sql)
                        cursor.execute(sql)
                        rows = cursor.fetchall()
                        expected = case["rows"]
                        if not same_rows(rows, expected, case["ordered"]):
                            raise AssertionError(
                                f"{case['name']}: {rows!r} != {expected!r}\n{sql}"
                            )
                        report["cases"].append(
                            {"name": case["name"], "rows": rows, "status": "passed"}
                        )
                        print("PASS", case["name"], flush=True)
                    check_volatile_samples(
                        cursor, args.cli, model, temp, args.output, report
                    )
                    check_randomized(
                        cursor,
                        args.cli,
                        model,
                        temp,
                        args.output,
                        report,
                        args.random_cases,
                    )
        report["status"] = "passed"
    finally:
        (args.output / "report.json").write_text(
            json.dumps(report, indent=2, default=str) + "\n"
        )
    print(f"Passed {len(report['cases'])} cases on {report['engine_version']}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--host", help="Existing disposable test server; otherwise start Docker"
    )
    parser.add_argument("--port", type=int, default=9030)
    parser.add_argument("--user", default="root")
    parser.add_argument("--image", default=IMAGE)
    parser.add_argument(
        "--expected-version",
        default="4.1.4",
        help="Required engine release, checked using current_version()",
    )
    parser.add_argument("--startup-timeout", type=int, default=240)
    parser.add_argument(
        "--random-cases",
        type=int,
        default=12,
        help="Additional seeded row-oracle cases (default: 12)",
    )
    parser.add_argument("--cli", type=Path, default=CLI)
    parser.add_argument(
        "--output", type=Path, default=ROOT / "build/starrocks-acceptance"
    )
    run(parser.parse_args())


if __name__ == "__main__":
    main()
