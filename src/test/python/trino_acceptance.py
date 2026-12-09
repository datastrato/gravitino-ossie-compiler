# Copyright 2026 Datastrato Inc.
"""Execute the shared semantic compiler cases on a disposable Trino 478 instance."""
import argparse
import csv
import json
import os
import random
import re
import shutil
import struct
import subprocess
import tempfile
import time
import urllib.parse
import urllib.request
from collections import Counter, defaultdict
from contextlib import contextmanager
from decimal import Decimal
from pathlib import Path

import yaml

if not __debug__:
    raise RuntimeError(
        "Trino validation requires assertions. Unset PYTHONOPTIMIZE and omit -O or -OO."
    )

GOLDEN = Path(__file__).resolve().parents[1] / "resources" / "golden"
MODULE = Path(__file__).resolve().parents[3]
CLI = MODULE / "cli/build/install/semantic-query-compiler/bin/semantic-query-compiler"


@contextmanager
def trino_server(catalogs=None, docker_options=()):
    with tempfile.TemporaryDirectory() as temp:
        mounts = []
        for name, config in (catalogs or {"sales": "connector.name=memory\n"}).items():
            catalog = Path(temp) / f"{name}.properties"
            catalog.write_text(config)
            mounts.extend(["-v", f"{catalog}:/etc/trino/catalog/{catalog.name}:ro"])
        container = subprocess.check_output(
            [
                "docker",
                "run",
                "--rm",
                "-d",
                "-p",
                "127.0.0.1::8080",
                *docker_options,
                *mounts,
                "trinodb/trino:478",
            ],
            text=True,
        ).strip()
        try:
            port = subprocess.check_output(
                ["docker", "port", container, "8080/tcp"], text=True
            ).strip()
            url = "http://" + port
            for _ in range(120):
                try:
                    if not json.load(
                        urllib.request.urlopen(url + "/v1/info", timeout=2)
                    )["starting"]:
                        break
                except OSError:
                    pass
                time.sleep(1)
            else:
                raise TimeoutError("Trino did not start in two minutes")
            yield url
        finally:
            subprocess.run(
                ["docker", "stop", container], check=False, stdout=subprocess.DEVNULL
            )


class TrinoQueryError(AssertionError):
    def __init__(self, error, sql):
        super().__init__(error["message"] + "\n" + sql)
        self.name = error["errorName"]


def execute(endpoint, sql):
    headers = {
        "X-Trino-User": "compiler_test",
        "X-Trino-Time-Zone": "UTC",
        "X-Trino-Client-Capabilities": "PARAMETRIC_DATETIME",
        "X-Trino-Session": "join_reordering_strategy=NONE",
    }
    request = urllib.request.Request(
        endpoint + "/v1/statement",
        data=sql.strip().rstrip(";").encode(),
        headers=headers,
    )
    rows, columns = [], []
    deadline = time.monotonic() + 240
    while time.monotonic() < deadline:
        with urllib.request.urlopen(request, timeout=45) as response:
            page = json.load(response)
        if "error" in page:
            raise TrinoQueryError(page["error"], sql)
        rows.extend(page.get("data", []))
        columns = page.get("columns", columns)
        if "nextUri" not in page:
            return rows, columns, page["stats"]
        next_uri = urllib.parse.urlsplit(page["nextUri"])
        request = urllib.request.Request(
            endpoint + next_uri.path + ("?" + next_uri.query if next_uri.query else ""),
            headers=headers,
        )
    raise TimeoutError(sql)


def cli_path(argument):
    return Path(shutil.which(argument) or argument).resolve()


def invoke_cli(cli, operation, model, query, dialect, options=()):
    return subprocess.run(
        [
            str(cli.resolve()),
            operation,
            "--model",
            str(model),
            "--dialect",
            dialect,
            "--query-file",
            str(query),
            *options,
        ],
        capture_output=True,
    )


def compile_query(cli, model, query):
    outcome = invoke_cli(cli, "compile", model, query, "trino")
    outcome.check_returncode()
    return outcome.stdout.decode("utf-8")


def read_json_output(data):
    def unique_fields(pairs):
        obj = dict(pairs)
        if len(obj) != len(pairs):
            raise ValueError("Duplicate field in JSON output")
        return obj

    return json.loads(data, object_pairs_hook=unique_fields)


def json_value(value):
    # Python considers True equal to 1; the Explain and diagnostic schemas distinguish them.
    return json.dumps(value, sort_keys=True, allow_nan=False)


def check_diagnostic(actual, expected, label):
    assert all(key in actual for key in expected), (label, actual)
    assert json_value({key: actual[key] for key in expected}) == json_value(expected), (label, actual)


def check_cli_case(cli, folder, model, dialect, options):
    expected = folder / "expected"
    errors_path = expected / "error.json"
    errors = json.loads(errors_path.read_text()) if errors_path.exists() else {}
    sql = None
    for operation in ("compile", "explain"):
        label = f"{folder.name}/{dialect}/{operation}"
        outcome = invoke_cli(
            cli,
            operation,
            model,
            folder / "query.json",
            dialect,
            [*options, "--diagnostics-format=json"],
        )
        diagnostic = errors.get(operation)
        if diagnostic is not None:
            stderr = outcome.stderr.decode("utf-8")
            status = 2 if diagnostic["code"] == "E_INVALID_INPUT" else 1
            assert outcome.returncode == status and not outcome.stdout, (label, stderr)
            first = read_json_output(stderr)["diagnostics"][0]
            check_diagnostic(first, diagnostic, label)
            continue

        assert outcome.returncode == 0, (label, outcome.stderr.decode("utf-8"))
        if operation == "compile":
            assert outcome.stdout == (expected / f"{dialect}.sql").read_bytes(), label
            sql = outcome.stdout.decode("utf-8")
        else:
            plan = read_json_output((expected / "plan.json").read_text())
            assert json_value(read_json_output(outcome.stdout)) == json_value(plan), label
    return sql


def cell(value):
    if value is None:
        return None
    if isinstance(value, (dict, list)):
        return json.dumps(value, separators=(",", ":"), sort_keys=True)
    return str(value)


def canonical_value(value, signature, is_dimension):
    if value is None:
        return None
    kind = signature["rawType"]
    args = signature["arguments"]
    if kind in ("real", "double"):
        assert not isinstance(value, bool), f"Invalid {kind} value: {value!r}"
        number = float(value)
        if kind == "real":
            number = struct.unpack("!f", struct.pack("!f", number))[0]
        # Grouping may retain either zero as its key. A metric's sign is observable.
        return 0.0 if is_dimension and number == 0 else number
    if kind == "decimal":
        assert not isinstance(value, bool), f"Invalid decimal value: {value!r}"
        amount = Decimal(value)
        if amount.is_zero():
            return "0"
        text = format(amount, "f")
        return text.rstrip("0").rstrip(".") if "." in text else text
    if isinstance(value, Decimal):
        integer = int(value)
        assert value == integer, f"Unexpected fractional value for {kind}: {value}"
        value = integer
    if kind == "map":
        key_type, item_type = (arg["value"] for arg in args)
        complex_key = key_type["rawType"] in ("map", "array", "row")
        if isinstance(value, dict):
            assert not complex_key, "Use [key, value] pairs for complex MAP keys"
            value = value.items()
        entries = []
        for key, item in value:
            key = canonical_value(key, key_type, is_dimension)
            if not complex_key:
                key = json.dumps(key) if isinstance(key, bool) else str(key)
            entries.append([key, canonical_value(item, item_type, is_dimension)])
        return sorted(entries, key=lambda pair: cell(pair[0]))
    if kind == "array":
        return [canonical_value(item, args[0]["value"], is_dimension) for item in value]
    if kind == "row":
        assert len(value) == len(args), value
        return [
            canonical_value(item, arg["value"]["typeSignature"], is_dimension)
            for item, arg in zip(value, args)
        ]
    return value


def result_row(row, columns, dimension_count):
    return tuple(
        cell(canonical_value(value, col["typeSignature"], i < dimension_count))
        for i, (value, col) in enumerate(zip(row, columns))
    )


def csv_cell(text, signature, is_dimension):
    if text == r"\N":
        return None
    if signature["rawType"] in ("map", "array", "row"):
        # Decode each number at its Trino type's precision in canonical_value.
        value = json.loads(text, parse_int=Decimal, parse_float=Decimal)
    elif signature["rawType"] == "boolean":
        spelling = text.lower()
        assert spelling in ("true", "false"), f"Invalid BOOLEAN in expected result: {text!r}"
        value = spelling == "true"
    else:
        value = text[1:] if text.startswith("\\\\") else text
    return cell(canonical_value(value, signature, is_dimension))


def output_identifier(name):
    if name.startswith('"') and name.endswith('"'):
        return name[1:-1].replace('""', '"')
    return name.upper()


def sort_groups(endpoint, sql, query, columns):
    # Give projection slots distinct SQL aliases, including outputs with the same display label.
    outputs = []
    for group, member in (("dimensions", "field"), ("metrics", "metric")):
        for entry in query.get(group, []):
            alias = entry.get("alias") if isinstance(entry, dict) else None
            if alias is None:
                reference = entry[member] if isinstance(entry, dict) else entry
                alias = re.search(r'("(?:[^"]|"")*"|[^."]+)$', reference).group(0)
            outputs.append(output_identifier(alias))
    slots = [outputs.index(output_identifier(k["output"])) for k in query["order_by"]]
    aliases = ", ".join(f"c{i}" for i in range(len(outputs)))
    keys = ", ".join(f"c{i}" for i in slots)
    # DENSE_RANK assigns one group to equal Trino values, including different zone
    # spellings of a single instant. The original query's returned order is checked below.
    source = sql.strip().rstrip(";")
    rows, _, _ = execute(
        endpoint,
        f"SELECT s.*, dense_rank() OVER (ORDER BY {keys}) FROM ({source}) AS s({aliases})",
    )
    dimension_count = len(query.get("dimensions", []))
    return {result_row(row[:-1], columns, dimension_count): row[-1] for row in rows}


def check_rows(endpoint, sql, label, query, got, want, columns):
    if query.get("limit") is not None or query.get("offset") is not None:
        assert got == want, (label, got, want)
        return
    assert Counter(got) == Counter(want), (label, got, want)
    if got != want and query.get("order_by"):
        groups = sort_groups(endpoint, sql, query, columns)
        assert [groups[row] for row in got] == [groups[row] for row in want], (label, got, want)


def project_value(expr, signature, depth=0):
    kind = signature["rawType"]
    args = signature["arguments"]
    if kind in ("time with time zone", "timestamp with time zone"):
        return f"({expr} AT TIME ZONE 'UTC')"
    if kind == "row":
        fields = [f"{expr}[{i + 1}]" for i in range(len(args))]
        values = [
            project_value(field, arg["value"]["typeSignature"], depth + 1)
            for field, arg in zip(fields, args)
        ]
        if values != fields:
            return f"IF({expr} IS NULL, NULL, ROW({', '.join(values)}))"
    if kind == "array":
        item = f"item{depth}"
        value = project_value(item, args[0]["value"], depth + 1)
        if value != item:
            return f"transform({expr}, {item} -> {value})"
    if kind == "map":
        # HTTP object keys are display strings. Transport the typed keys and values separately.
        entry = f"entry{depth}"
        key = project_value(f"{entry}[1]", args[0]["value"], depth + 1)
        item = project_value(f"{entry}[2]", args[1]["value"], depth + 1)
        entries = f"map_entries({expr})"
        if key == f"{entry}[1]" and item == f"{entry}[2]":
            return entries
        return f"transform({entries}, {entry} -> ROW({key}, {item}))"
    return expr


def read_result(endpoint, sql, dimension_count):
    rows, columns, _ = execute(endpoint, sql)
    slots = [f"c{i}" for i in range(len(columns))]
    projection = [project_value(slot, col["typeSignature"]) for slot, col in zip(slots, columns)]
    if projection != slots:
        source = sql.strip().rstrip(";")
        sql = f"SELECT {', '.join(projection)} FROM ({source}) AS s({', '.join(slots)})"
        # Keep the original ORDER BY when the comparison projection makes it a nested query.
        rows, _, _ = execute(endpoint, "WITH SESSION skip_redundant_sort = false " + sql)
    return sql, columns, [result_row(row, columns, dimension_count) for row in rows]


def check_reference(endpoint, label, query, reference, columns, got):
    dimension_count = len(query.get("dimensions", []))
    reference, ref_columns, want = read_result(endpoint, reference, dimension_count)
    assert [c["type"] for c in columns] == [c["type"] for c in ref_columns], label
    check_rows(endpoint, reference, label, query, got, want, columns)


def run_java_fixture(cli, main_class, *args):
    (jar,) = (cli.resolve().parents[1] / "lib").glob("*.jar")
    classpath = os.pathsep.join(map(str, (MODULE / "build/classes/java/test", jar)))
    return json.loads(subprocess.check_output(["java", "-cp", classpath, main_class, *args]))


def restricted_sql(cli, folder, model, path_budget=None, *, dialect="trino"):
    args = [model, folder / "query.json"]
    if path_budget is not None:
        args.append(str(path_budget))
    result = run_java_fixture(
        cli, "com.datastrato.gravitino.semantic.compiler.api.TestCompilerFactory", *args
    )
    expected = folder / "expected"
    error = expected / "error.json"
    diagnostic = json.loads(error.read_text()).get("compile") if error.is_file() else None
    if diagnostic is not None:
        assert result["success"] is False, result
        check_diagnostic(result["diagnostics"][0], diagnostic, folder.name)
        return None
    assert result["success"] is True, result["diagnostics"]
    sql = result["value"]["sql"]
    assert sql.encode("utf-8") == (expected / f"{dialect}.sql").read_bytes(), folder.name
    return sql


def run_setup(endpoint, cli, *files):
    parser = "com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoFixtureStatements"
    for statement in run_java_fixture(cli, parser, *files):
        execute(endpoint, statement)


def run_cases(endpoint, cli):
    run_setup(endpoint, cli, *sorted(GOLDEN.glob("fixtures/*/data/setup.sql")))
    successes = native = cli_cases = 0
    for folder in sorted(path for path in (GOLDEN / "cases").iterdir() if path.is_dir()):
        expected = folder / "expected"
        manifest = yaml.safe_load((folder / "case.yaml").read_text())
        model = (
            GOLDEN / "fixtures" / manifest["fixture"] / "model.yaml"
            if "fixture" in manifest
            else folder / "model.yaml"
        )
        path_budget = manifest.get("pathBudget")
        sql = None
        for dialect in manifest["dialects"]:
            is_trino = dialect.lower() == "trino"
            if is_trino and manifest.get("nativeAggregateFilter") is False:
                sql = restricted_sql(cli, folder, model, path_budget, dialect=dialect)
                continue
            options = ["--path-search-limit", str(path_budget)] if path_budget is not None else []
            compiled = check_cli_case(cli, folder, model, dialect, options)
            cli_cases += 1
            if is_trino:
                sql = compiled
        if sql is None:
            continue
        setup = folder / "data/setup.sql"
        if setup.is_file():
            run_setup(endpoint, cli, setup)
        q = json.loads((folder / "query.json").read_text())
        dimension_count = len(q.get("dimensions", []))
        result_sql, columns, got = read_result(endpoint, sql, dimension_count)
        with (expected / "result.csv").open(newline="") as output:
            reader = csv.reader(output)
            names = next(reader)
            assert [c["name"] for c in columns] == names, folder.name
            types = [c["typeSignature"] for c in columns]
            want = [
                tuple(csv_cell(v, types[i], i < dimension_count) for i, v in enumerate(row))
                for row in reader
            ]
        if manifest.get("resultAssertion") == "subset":
            # A volatile filter can omit any group, but cannot change or duplicate its row.
            assert not (Counter(got) - Counter(want)), (folder.name, got, want)
        else:
            check_rows(endpoint, result_sql, folder.name, q, got, want, columns)
        reference = folder / "reference.sql"
        if reference.exists():
            check_reference(endpoint, folder.name, q, reference.read_text(), columns, got)
            native += 1
        successes += 1
    print(f"{cli_cases} packaged CLI cases passed Compile and Explain", flush=True)
    print(
        f"{successes} Trino result cases passed, including {native} hand-written SQL comparisons",
        flush=True,
    )


def source(columns, rows):
    def literal(value):
        if value is None:
            return "CAST(NULL AS INTEGER)"
        return str(value)

    values = ", ".join("(" + ", ".join(map(literal, row)) + ")" for row in rows)
    return "SELECT * FROM (VALUES " + values + ") AS v(" + ", ".join(columns) + ")"


def dataset(name, columns, rows):
    def expression(value):
        return {"dialects": [{"dialect": "TRINO", "expression": value}]}

    ds = {
        "name": name,
        "source": source(columns, rows),
        "fields": [
            {"name": col, "expression": expression("source." + col)} for col in columns
        ],
    }
    if name in ("orders", "refunds"):
        ds["metrics"] = [
            {"name": "total", "expression": expression("SUM(amount)")},
            {"name": "quantity", "expression": expression("COUNT(*)")},
        ]
    return ds


def relationship(start, end, field, target):
    return {
        "name": start + "_to_" + end,
        "from": start,
        "to": end,
        "from_columns": [field],
        "to_columns": [target],
    }


def differential(endpoint, cli, work, corpus):
    # Odd/even seeds alternate COUNT/SUM and one/two homes. All rows participate as a bag.
    seeds = [7, 8, 19, 20, 31, 32, 43, 44]
    for i, seed in enumerate(seeds):
        rng = random.Random(seed)
        branches = {"orders": [(1, 3), (1, 3), (4, None), (None, 7)]}
        if i % 3:
            branches["refunds"] = [(2, None), (5, 2)]
        for data in branches.values():
            data += [
                (rng.choice([None, 1, 2, 3, 4]), rng.choice([None, 1, 5, 9]))
                for _ in range(4)
            ]
        customers = [(1, 2), (1, 2), (1, 3), (3, None), (None, 7)]
        regions = [(2, 10), (2, 10), (3, 20)]
        two_hops = bool(i % 2)
        limited = i % 4 == 1
        kind = "quantity" if i % 3 == 2 else "total"
        dsets = [dataset(n, ["customer_id", "amount"], r) for n, r in branches.items()]
        dsets.append(dataset("customers", ["id", "region_id"], customers))
        rels = [relationship(n, "customers", "customer_id", "id") for n in branches]
        if two_hops:
            dsets.append(dataset("regions", ["id", "num"], regions))
            rels.append(relationship("customers", "regions", "region_id", "id"))
        model = {
            "version": "0.3.0",
            "name": "generated",
            "datasets": dsets,
            "relationships": rels,
        }
        query = {
            "dimensions": ["regions.num" if two_hops else "customers.region_id"],
            "metrics": [
                {"metric": n + "." + kind, "alias": n + "_value"} for n in branches
            ],
        }
        if limited:
            query["filter"] = "customers.region_id = 2"
        grouped = []
        for data in branches.values():
            groups = defaultdict(list)
            for key, amount in data:
                matches = [v for k, v in customers if key is not None and k == key] or [
                    None
                ]
                if limited:
                    matches = [v for v in matches if v == 2]
                if two_hops:
                    matches = [
                        value
                        for region in matches
                        for value in ([v for k, v in regions if k == region] or [None])
                    ]
                for dimension in set(matches):
                    groups[dimension].append(amount)
            grouped.append(groups)
        expected = []
        for dimension in set().union(*(g.keys() for g in grouped)):
            values = []
            for groups in grouped:
                nums = [v for v in groups[dimension] if v is not None]
                values.append(
                    len(groups[dimension])
                    if kind == "quantity"
                    else sum(nums) if nums else None
                )
            expected.append((dimension, *values))
        temp = work / str(seed)
        temp.mkdir(parents=True, exist_ok=True)
        m, q = temp / "model.yaml", temp / "query.json"
        m.write_text(yaml.safe_dump(model))
        q.write_text(json.dumps(query))
        collect_expressions(corpus, model, query, f"seed {seed}")
        sql = compile_query(cli, m, q)
        got, _, _ = execute(endpoint, sql)
        assert Counter(map(tuple, got)) == Counter(expected), (
            seed,
            temp,
            got,
            expected,
        )
    print(f"{len(seeds)} differential seeds passed", flush=True)


def composite_metric_on_empty_input(endpoint, cli, work):
    model = yaml.safe_load((GOLDEN / "fixtures/retail/model.yaml").read_text())
    returns = next(ds for ds in model["datasets"] if ds["name"] == "returns")
    returns["metrics"].append(
        {
            "name": "ratio",
            "expression": {
                "dialects": [{"dialect": "TRINO", "expression": "100 / COUNT(*)"}]
            },
        }
    )
    folder = work / "composite-empty-input"
    folder.mkdir(parents=True, exist_ok=True)
    m, q = folder / "model.yaml", folder / "query.json"
    m.write_text(yaml.safe_dump(model))
    query = {
        "dimensions": ["customers.region"],
        "metrics": ["orders.total_revenue", "returns.ratio"],
    }

    # EAST has orders and one return. WEST has orders and no returns.
    query["filter"] = "customers.region = 'EAST'"
    q.write_text(json.dumps(query))
    rows, _, _ = execute(endpoint, compile_query(cli, m, q))
    assert rows == [["EAST", 350, 100]], rows

    query["filter"] = "customers.region = 'WEST'"
    q.write_text(json.dumps(query))
    try:
        execute(endpoint, compile_query(cli, m, q))
    except TrinoQueryError as error:
        assert error.name == "DIVISION_BY_ZERO", error
    else:
        raise AssertionError("Expected division by zero for the missing returns branch")
    print("Composite aggregate passed for both present and absent branches", flush=True)


def volatile_model_values(endpoint, cli, work):
    directory = work / "volatile-model-values"
    directory.mkdir(parents=True, exist_ok=True)
    model_file, query_file = directory / "model.yaml", directory / "query.json"
    facts = dataset("orders", ["id", "amount"], [])
    facts["source"] = "SELECT id, 1 AS amount FROM UNNEST(sequence(1, 1000)) AS r(id)"

    def member(name, expression):
        return {
            "name": name,
            "expression": {
                "dialects": [{"dialect": "TRINO", "expression": expression}]
            },
        }

    facts["fields"].extend(
        [
            member("in_cohort", "source.id = 1 OR rand() < 0.5"),
            member("draw", "random(1)"),
            member("plugin_cohort", "source.id = 1 OR my_coin()"),
            member("maybe_array", "TRY(transform(ARRAY[1], x -> x / random(2)))"),
        ]
    )
    facts["metrics"].append(member("sample", "SUM(rand())"))
    model_file.write_text(
        yaml.safe_dump({"name": "cohort", "version": "0.3.0", "datasets": [facts]})
    )
    query_file.write_text(
        json.dumps(
            {
                "dimensions": ["orders.in_cohort"],
                "metrics": [
                    "orders.quantity",
                    {"metric": "orders.sample", "alias": "a"},
                    {"metric": "orders.sample", "alias": "b"},
                ],
                "filter": "orders.in_cohort",
            }
        )
    )
    rows, _, _ = execute(endpoint, compile_query(cli, model_file, query_file))
    # id=1 always qualifies. Every other returned row must belong to that same TRUE group.
    assert len(rows) == 1, rows
    cohort, count, first, second = rows[0]
    assert cohort is True and 1 <= count <= 1000 and first == second, rows
    for field in ("draw", "maybe_array"):
        query_file.write_text(
            json.dumps(
                {
                    "dimensions": [
                        {"field": "orders." + field, "alias": alias}
                        for alias in ("a", "b")
                    ],
                    "metrics": ["orders.quantity"],
                }
            )
        )
        rows, _, _ = execute(endpoint, compile_query(cli, model_file, query_file))
        assert (
            all(a == b for a, b, _ in rows)
            and sum(count for _, _, count in rows) == 1000
        ), rows
        if field == "draw":
            assert rows == [[0, 0, 1000]], rows
    query_file.write_text(
        json.dumps(
            {
                "dimensions": ["orders.plugin_cohort"],
                "metrics": ["orders.quantity"],
                "filter": "orders.plugin_cohort",
            }
        )
    )
    udf = "WITH FUNCTION my_coin() RETURNS BOOLEAN NOT DETERMINISTIC RETURN (rand() < 0.5) "
    rows, _, _ = execute(endpoint, udf + compile_query(cli, model_file, query_file))
    assert len(rows) == 1 and rows[0][0] is True and 1 <= rows[0][1] <= 1000, rows
    print("Volatile model fields and aliased metrics retained their values", flush=True)


def materialize_facts(endpoint, facts, table):
    execute(endpoint, f"CREATE TABLE {table} AS {facts['source']}")
    facts["source"] = table


def independent_lookups(endpoint, cli, work):
    # Each fact contributes once per distinct pair of dimension values, including NULL.
    facts = [(1, 1, 150), (1, 1, 150), (1, 1, 50), (None, 1, 120), (9, 9, 180)]
    regions = [(1, 10), (1, 10), (1, 20), (None, 90)]
    classes = [(1, 30), (1, 30), (1, 40)]
    ds = [
        dataset("orders", ["region_key", "class_key", "amount"], facts),
        dataset("regions", ["id", "num"], regions),
        dataset("classes", ["id", "num"], classes),
    ]
    edges = [
        relationship("orders", "regions", "region_key", "id"),
        relationship("orders", "classes", "class_key", "id"),
    ]
    model = {
        "name": "lookups",
        "version": "0.3.0",
        "datasets": ds,
        "relationships": edges,
    }
    directory = work / "independent-lookups"
    directory.mkdir(parents=True, exist_ok=True)
    model_file, query_file = directory / "model.yaml", directory / "query.json"
    expected = defaultdict(int)
    for region_key, class_key, amount in facts:
        if amount < 100:
            continue
        left = {v for k, v in regions if k is not None and k == region_key} or {None}
        right = {v for k, v in classes if k is not None and k == class_key} or {None}
        for region in left:
            for category in right:
                expected[region, category] += amount
    query = {
        "dimensions": [
            {"field": "regions.num", "alias": "region"},
            {"field": "classes.num", "alias": "category"},
        ],
        "metrics": ["orders.total"],
        "filter": "orders.amount >= 100",
    }
    query_file.write_text(json.dumps(query))
    for general in (False, True):
        # A computed dimension exercises row deduplication on both inline and named facts.
        if general:
            ds[1]["fields"][1]["expression"]["dialects"][0][
                "expression"
            ] = "source.num + 0"
            model_file.write_text(yaml.safe_dump(model))
            inline_sql = compile_query(cli, model_file, query_file)
            assert "ROW_NUMBER() OVER ()" in inline_sql, inline_sql
            assert Counter(map(tuple, execute(endpoint, inline_sql)[0])) == Counter(
                (*key, value) for key, value in expected.items()
            )
            materialize_facts(endpoint, ds[0], "sales.default.independent_orders")
        model_file.write_text(yaml.safe_dump(model))
        sql = compile_query(cli, model_file, query_file)
        assert sql.count('"orders"."amount" >= 100') == 1, sql
        assert ("ROW_NUMBER() OVER ()" in sql) == general, sql
        if general:
            assert sql.count('"independent_orders"') == 1, sql
        got = execute(endpoint, sql)[0]
        assert Counter(map(tuple, got)) == Counter(
            (*key, value) for key, value in expected.items()
        )
    query["filter"] = "rand() < 0.5"
    query_file.write_text(json.dumps(query))
    volatile_sql = compile_query(cli, model_file, query_file)
    assert volatile_sql.upper().count("RAND()") == 1, volatile_sql
    print(
        "Dimension lookups and row deduplication matched the per-row results",
        flush=True,
    )


def plan_nodes(node):
    yield node
    for child in node["inputs"]:
        yield from plan_nodes(child)


def filter_on_lookup_field(endpoint, cli, work):
    directory = work / "lookup-filter"
    directory.mkdir(parents=True, exist_ok=True)
    m, q = directory / "model.yaml", directory / "query.json"
    orders = dataset("orders", ["customer_id", "amount"], [(1, 100), (2, 40), (3, 25)])
    materialize_facts(endpoint, orders, "sales.default.segment_orders")
    customers = dataset("customers", ["id", "region", "segment"], [])
    customers["source"] = (
        "SELECT * FROM (VALUES (1, 'EAST', 'SMB'), (1, 'EAST', 'ENT'), "
        "(2, 'WEST', CAST(NULL AS VARCHAR))) AS v(id, region, segment)"
    )
    model = {
        "name": "sales",
        "version": "0.3.0",
        "datasets": [orders, customers],
        "relationships": [relationship("orders", "customers", "customer_id", "id")],
    }
    m.write_text(yaml.safe_dump(model))
    query = {
        "dimensions": [{"field": "customers.region", "alias": "area"}],
        "metrics": ["orders.total"],
    }
    for general in (False, True):
        for predicate, expected in [
            ("customers.segment IS NOT NULL", [("EAST", 100)]),
            ("customers.segment IS NULL", [("WEST", 40), (None, 25)]),
            ("customers.segment = 'ENT'", [("EAST", 100)]),
        ]:
            query["filter"] = predicate
            if general:
                # All amounts are nonnegative. Requiring the home field selects the general plan.
                query["filter"] += " AND orders.amount >= 0"
                query["extensions"] = ["cross-dataset-filter"]
            q.write_text(json.dumps(query))
            sql = compile_query(cli, m, q)
            explanation = invoke_cli(cli, "explain", m, q, "trino")
            explanation.check_returncode()
            nodes = list(plan_nodes(json.loads(explanation.stdout)["plan"]))
            lookups = [node for node in nodes if node["type"] == "DIMENSION_LOOKUP"]
            dedup = [node for node in nodes if node["type"] == "ROW_DEDUPLICATION"]
            if general:
                assert not lookups and len(dedup) == 1, nodes
                assert dedup[0]["inputs"][0]["type"] == "FILTER", nodes
                assert set(dedup[0]["fields"]) == {
                    "orders.customer_id",
                    "orders.amount",
                }, nodes
            else:
                assert not dedup and len(lookups) == 1, nodes
                assert lookups[0]["keys"] == ["customers.id"], nodes
                assert lookups[0]["groupingFields"] == ["customers.region"], nodes
            got = execute(endpoint, sql)[0]
            assert Counter(map(tuple, got)) == Counter(expected), (
                general,
                predicate,
                got,
            )
    # Each NULL-key fact survives the join; zero still matches its own dimension.
    orders["source"] = (
        "SELECT * FROM (VALUES (CAST(NULL AS BIGINT), 1), (CAST(NULL AS BIGINT), 1), "
        "(CAST(0 AS BIGINT), 4)) AS v(customer_id, amount)"
    )
    materialize_facts(endpoint, orders, "sales.default.nullable_orders")
    customers["source"] = (
        "SELECT CAST(0 AS BIGINT) AS id, 'ZERO' AS region, 'present' AS segment"
    )
    query["filter"] = (
        "(customers.segment IS NULL OR customers.segment = 'present') AND orders.amount > 0"
    )
    m.write_text(yaml.safe_dump(model))
    q.write_text(json.dumps(query))
    sql = compile_query(cli, m, q)
    assert sql.count('"nullable_orders"') == 1 and "ROW_NUMBER() OVER ()" in sql, sql
    assert Counter(map(tuple, execute(endpoint, sql)[0])) == Counter(
        [(None, 2), ("ZERO", 4)]
    )
    print(
        "Both deduplication plans matched the segment filters and kept NULL and zero separate",
        flush=True,
    )


def filter_equal_instants_by_local_date(endpoint, cli, work):
    directory = work / "local-date-filter"
    directory.mkdir(parents=True, exist_ok=True)
    orders = dataset(
        "orders",
        ["id", "order_day", "amount"],
        [(1, "DATE '2024-01-01'", 10), (1, "DATE '2023-12-31'", 20)],
    )
    utc = "2024-01-01 00:30:00.000 UTC"
    pacific = "2023-12-31 16:30:00.000 America/Los_Angeles"
    events = dataset(
        "events",
        ["id", "seen_at"],
        [(1, f"TIMESTAMP '{utc}'"), (1, f"TIMESTAMP '{pacific}'")],
    )
    materialize_facts(endpoint, orders, "sales.default.local_date_orders")
    materialize_facts(endpoint, events, "sales.default.local_date_events")
    model = {
        "name": "sales",
        "version": "0.3.0",
        "datasets": [orders, events],
        "relationships": [relationship("orders", "events", "id", "id")],
    }
    model_file, query_file = directory / "model.yaml", directory / "query.json"
    model_file.write_text(yaml.safe_dump(model))
    for day, extensions, expected_zones in [
        ("DATE '2023-12-31'", [], [pacific]),
        ("orders.order_day", ["cross-dataset-filter"], [pacific, utc]),
    ]:
        query_file.write_text(
            json.dumps(
                {
                    "dimensions": ["events.seen_at"],
                    "metrics": ["orders.total"],
                    "filter": f"CAST(events.seen_at AS DATE) = {day}",
                    "extensions": extensions,
                }
            )
        )
        sql = compile_query(cli, model_file, query_file)
        rows, columns, _ = execute(endpoint, sql)
        # The two zone representations group together. Each order must survive its date filter.
        assert len(rows) == 1 and rows[0][0] in expected_zones and rows[0][1] == 30, (
            day,
            rows,
            sql,
        )
        assert [col["type"] for col in columns] == [
            "timestamp(3) with time zone",
            "bigint",
        ]


def named_fact_sources(endpoint, cli, work):
    directory = work / "named-fact-sources"
    directory.mkdir(parents=True, exist_ok=True)
    model_file, query_file = directory / "model.yaml", directory / "query.json"
    orders = dataset("orders", ["customer_id", "amount"], [])
    customers = dataset("customers", ["id", "region"], [])
    model = {
        "name": "sales",
        "version": "0.3.0",
        "datasets": [orders, customers],
        "relationships": [relationship("orders", "customers", "customer_id", "id")],
    }

    def check(query, expected):
        model_file.write_text(yaml.safe_dump(model))
        query_file.write_text(json.dumps(query))
        sql = compile_query(cli, model_file, query_file)
        table = orders["source"].split(".")[-1]
        assert sql.count(f'"{table}"') == 1 and "ROW_NUMBER() OVER ()" in sql, sql
        assert execute(endpoint, sql)[0] == expected, sql

    orders["source"] = "sales.default.daily_sample"
    execute(
        endpoint,
        "CREATE VIEW sales.default.daily_sample AS SELECT orderkey, 100 AS amount "
        "FROM tpch.tiny.orders ORDER BY rand() LIMIT 1",
    )
    orders["fields"][0]["expression"]["dialects"][0][
        "expression"
    ] = "CAST(source.orderkey AS VARCHAR)"
    customers["source"] = "SELECT '0' AS id, 'east' AS region"
    # Every sampled order has a positive key, so the LEFT JOIN always retains its amount.
    check(
        {"dimensions": ["customers.region"], "metrics": ["orders.total"]}, [[None, 100]]
    )

    orders["source"] = "sales.default.hourly_visits"
    execute(
        endpoint,
        "CREATE TABLE sales.default.hourly_visits AS "
        "SELECT 1 AS customer_id, 10 AS amount, approx_set(42) AS visitor_sketch",
    )
    orders["fields"][0]["expression"]["dialects"][0][
        "expression"
    ] = "source.customer_id"
    orders["fields"].append(
        {
            "name": "has_visitor_data",
            "expression": {
                "dialects": [
                    {
                        "dialect": "TRINO",
                        "expression": "source.visitor_sketch IS NOT NULL",
                    }
                ]
            },
        }
    )
    customers["source"] = "SELECT 1 AS id, 'east' AS region"
    check(
        {
            "dimensions": ["customers.region", "orders.has_visitor_data"],
            "metrics": ["orders.quantity"],
        },
        [["east", True, 1]],
    )
    print(
        "Sampled views retained their fact and HyperLogLog presence grouped correctly",
        flush=True,
    )


def sort_and_pagination(endpoint, cli, work):
    directory = work / "non-orderable-key"
    directory.mkdir(parents=True, exist_ok=True)
    model_file, query_file = directory / "model.yaml", directory / "query.json"
    facts = dataset("orders", ["tags", "amount"], [(1, 100)])
    facts["source"] = "sales.default.pagination_tags"

    def install_tags(expression):
        execute(
            endpoint,
            f"CREATE OR REPLACE VIEW {facts['source']} AS SELECT {expression} AS tags, amount "
            "FROM (VALUES ('web', 100), ('store', 100)) AS t(channel, amount)",
        )

    def compile_sort(**options):
        query = {"dimensions": ["orders.tags"], "metrics": ["orders.total"], **options}
        query_file.write_text(json.dumps(query))
        return compile_query(cli, model_file, query_file)

    order = [{"output": "total", "direction": "DESC"}]
    for datatype in (None, "Opaque"):
        if datatype is not None:
            facts["fields"][0]["datatype"] = datatype
        model_file.write_text(
            yaml.safe_dump({"name": "sorts", "version": "0.3.0", "datasets": [facts]})
        )
        plain = compile_sort(order_by=order)
        pages = [compile_sort(order_by=order, limit=1), compile_sort(limit=1)]

        # Run the same compiled SQL against both physical types.
        install_tags("MAP(ARRAY['channel'], ARRAY[channel])")
        rows = execute(endpoint, plain)[0]
        assert sorted((tags["channel"], amount) for tags, amount in rows) == [
            ("store", 100), ("web", 100)
        ]
        for sql in pages:
            try:
                execute(endpoint, sql)
            except TrinoQueryError as error:
                assert error.name == "TYPE_MISMATCH", error
            else:
                raise AssertionError("Trino accepted pagination on a MAP key: " + sql)

        install_tags("ARRAY[channel]")
        assert sorted(execute(endpoint, plain)[0]) == [[["store"], 100], [["web"], 100]]
        for sql in pages:
            assert execute(endpoint, sql)[0] == [[["store"], 100]], sql
    print("MAP and ARRAY sorting and pagination passed with omitted and Opaque types", flush=True)


def check_search_outcomes(cli, work):
    directory = work / "search-outcomes"
    directory.mkdir(parents=True, exist_ok=True)
    model = yaml.safe_load((GOLDEN.parent / "performance/model.yaml").read_text())
    model_file, query_file = directory / "model.yaml", directory / "query.json"
    query_file.write_text(
        json.dumps(
            {
                "dimensions": ["customer_address.ca_state"],
                "metrics": ["store_sales.total"],
            }
        )
    )
    for connected in (True, False):
        if not connected:
            model["relationships"] = [
                r for r in model["relationships"] if r["to"] != "customer_address"
            ]
        model_file.write_text(yaml.safe_dump(model))
        for operation in ("compile", "explain"):
            for limit, expected in [
                (1, "E_PATH_SEARCH_LIMIT"),
                (50000, None if connected else "E_NO_PATH"),
            ]:
                options = [
                    "--diagnostics-format=json",
                    "--path-search-limit",
                    str(limit),
                ]
                response = invoke_cli(
                    cli, operation, model_file, query_file, "trino", options
                )
                if expected is None:
                    response.check_returncode()
                    assert (
                        response.stdout
                        == invoke_cli(
                            cli, operation, model_file, query_file, "trino"
                        ).stdout
                    )
                else:
                    assert response.returncode == 1 and not response.stdout, response
                    (error,) = json.loads(response.stderr)["diagnostics"]
                    assert error["code"] == expected, error
                    if expected == "E_PATH_SEARCH_LIMIT":
                        assert all(
                            name in error["message"]
                            for name in ("store_sales", "customer_address")
                        ), error
    print(
        "Compile and Explain distinguished an interrupted path search from a confirmed missing path",
        flush=True,
    )


def plan_checks(endpoint, cli, work, execute_queries=False):
    perf = GOLDEN.parent / "performance"
    model = perf / "model.yaml"
    fact_tables = {
        dataset["source"].rsplit(".", 1)[-1]
        for dataset in yaml.safe_load(model.read_text())["datasets"]
        if dataset.get("metrics")
    }
    for manifest in sorted(perf.glob("*/*plan.yaml")):
        folder = manifest.parent
        prefix = manifest.name.removesuffix("plan.yaml")
        label = (folder.name + "-" + prefix).rstrip("-")
        sql = compile_query(cli, model, folder / (prefix + "query.json"))
        spec = yaml.safe_load(manifest.read_text())
        plan = execute(endpoint, "EXPLAIN (TYPE DISTRIBUTED) " + sql)[0][0][0]
        work.mkdir(parents=True, exist_ok=True)
        (work / (label + ".plan.txt")).write_text(plan)
        scans = Counter(re.findall(r"table = tpcds:(\w+):sf1\.0\b", plan))
        unexpected_facts = (scans.keys() & fact_tables) - spec["scans"].keys()
        assert not unexpected_facts, (label, "unexpected fact scans", unexpected_facts)
        for table, limit in spec["scans"].items():
            assert 0 < scans[table] <= limit, (label, table, scans[table], limit)
        joins = [line for line in plan.splitlines() if "Join[" in line]
        if "leftEquiJoins" in spec:
            assert "CrossJoin" not in plan, (label, "unexpected cross join")
            assert len(joins) == spec["leftEquiJoins"], (label, joins)
            assert all("LeftJoin[" in j and "criteria = (" in j for j in joins), (
                label,
                joins,
            )
        # Trino appends numeric suffixes to distinguish symbols from repeated table scans.
        pairs = set()
        for join in joins:
            criteria = join.partition("criteria = (")[2].partition(")")[0]
            for left, right in re.findall(r"(\w+) = (\w+)", criteria):
                pairs.add(
                    tuple(sorted(re.sub(r"_\d+$", "", key) for key in (left, right)))
                )
        for keys in spec["joinKeys"]:
            assert tuple(sorted(keys)) in pairs, (label, keys, joins)
        for j in joins:
            assert "criteria = (" in j and "criteria = ()" not in j, (label, j)
        if "equijoinCount" in spec:
            assert len(joins) == spec["equijoinCount"] and "CrossJoin" not in plan, (
                label,
                joins,
            )
        if execute_queries or spec.get("compareRows", False):
            got, columns, _ = execute(endpoint, sql)
            reference = (folder / (prefix + "reference.sql")).read_text()
            want, ref_columns, _ = execute(endpoint, reference)
            types = [column["type"] for column in columns]
            ref_types = [column["type"] for column in ref_columns]
            assert types == ref_types, (label, types, ref_types)
            assert Counter(map(tuple, got)) == Counter(map(tuple, want)), label
        print(f"TPC-DS SF1 {label} passed", flush=True)


def collect_expressions(corpus, model, query, origin, parse_errors=None):
    # Invalid documents have their own golden diagnostics. Extract SQL only where a
    # declaration or query entry actually supplies it.
    def entries(obj, key):
        value = obj.get(key) if isinstance(obj, dict) else None
        return value if isinstance(value, list) else []

    def named(obj, key):
        return [
            item for item in entries(obj, key)
            if isinstance(item, dict) and isinstance(item.get("name"), str)
        ]

    declarations = named(model, "datasets")
    datasets = tuple(sorted(dataset["name"] for dataset in declarations))
    errors = dict(parse_errors or {})

    def record(location, sql):
        if not isinstance(sql, str):
            return
        error = errors.pop(location, "")
        corpus.setdefault(
            (datasets, sql, error),
            {
                "datasets": datasets,
                "sql": sql,
                "origin": origin + "/" + location,
                "location": location,
                "error": error,
            },
        )

    def members(items, prefix):
        for member in items:
            for variant in entries(member.get("expression"), "dialects"):
                if isinstance(variant, dict) and str(variant.get("dialect")).lower() == "trino":
                    record(prefix + member["name"], variant.get("expression"))

    for dataset in declarations:
        for kind in ("fields", "metrics"):
            members(named(dataset, kind), dataset["name"] + "." + kind + ".")
    members(named(model, "metrics"), "metrics.")
    if isinstance(query, dict):
        record("filter", query.get("filter"))
    for index, dimension in enumerate(entries(query, "dimensions")):
        if isinstance(dimension, dict):
            record(f"dimensions[{index}]", dimension.get("expression"))
    if errors:
        raise AssertionError(
            f"{origin}: unmatched parseErrors entries {sorted(errors)}"
        )


def golden_expressions(cli=CLI):
    corpus = {}
    paths = sorted(GOLDEN.rglob("model.yaml"))
    models = run_java_fixture(
        cli, "com.datastrato.gravitino.semantic.compiler.api.GoldenModelDocuments", *paths
    )
    visited = set()
    for path in sorted((GOLDEN / "cases").glob("*/case.yaml")):
        manifest = yaml.safe_load(path.read_text())
        directory = path.parent
        fixture = (
            GOLDEN / "fixtures" / manifest["fixture"]
            if "fixture" in manifest
            else directory
        )
        model = fixture / "model.yaml"
        visited.add(model)
        if str(model) not in models:
            errors = directory / "expected/error.json"
            expected = json.loads(errors.read_text()) if errors.is_file() else {}
            assert all(
                expected.get(op, {}).get("code") == "E_INVALID_INPUT" for op in ("compile", "explain")
            ), f"{directory.name}: unreadable model {model}"
            continue
        query = json.loads((directory / "query.json").read_text())
        collect_expressions(
            corpus, models[str(model)], query, directory.name, manifest.get("parseErrors")
        )
    for model in sorted(set(paths) - visited):
        collect_expressions(
            corpus, models[str(model)], {}, str(model.relative_to(GOLDEN))
        )
    return corpus


def verify_expression_trees(cli, corpus):
    classes = MODULE / "build/classes/java/test"
    (jar,) = (cli.resolve().parents[1] / "lib").glob("*.jar")
    subprocess.run(
        [
            "docker",
            "run",
            "--rm",
            "-i",
            "--entrypoint",
            "java",
            "-v",
            f"{classes}:/checks:ro",
            "-v",
            f"{jar}:/compiler.jar:ro",
            "trinodb/trino:478",
            "-cp",
            "/checks:/usr/lib/trino/lib/*:/compiler.jar",
            "com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoExpressionRoundTrips",
        ],
        input=json.dumps(list(corpus.values())),
        text=True,
        check=True,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cli", type=cli_path, default=CLI)
    parser.add_argument("--work", type=Path, default=MODULE / "build/trino-acceptance")
    parser.add_argument(
        "--execute-tpcds",
        action="store_true",
        help="Also execute each SF1 query and its hand-written reference",
    )
    args = parser.parse_args()
    corpus = golden_expressions(args.cli)
    with trino_server() as endpoint:
        run_cases(endpoint, args.cli)
        differential(endpoint, args.cli, args.work, corpus)
        composite_metric_on_empty_input(endpoint, args.cli, args.work)
        verify_expression_trees(args.cli, corpus)
        volatile_model_values(endpoint, args.cli, args.work)
        independent_lookups(endpoint, args.cli, args.work)
        filter_on_lookup_field(endpoint, args.cli, args.work)
        filter_equal_instants_by_local_date(endpoint, args.cli, args.work)
        named_fact_sources(endpoint, args.cli, args.work)
        sort_and_pagination(endpoint, args.cli, args.work)
        check_search_outcomes(args.cli, args.work)
        plan_checks(endpoint, args.cli, args.work, args.execute_tpcds)


if __name__ == "__main__":
    main()
