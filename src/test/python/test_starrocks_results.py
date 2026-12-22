# Copyright 2026 Datastrato Inc.
from contextlib import redirect_stderr
from datetime import datetime
from decimal import Decimal
from io import StringIO
import json
from pathlib import Path
from subprocess import CalledProcessError
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, patch

from starrocks_acceptance import run, same_rows, server


class TestStarRocksResults(unittest.TestCase):
    def test_high_precision_decimals_are_not_rounded_by_the_context(self):
        left = Decimal("100000000000000000000000000.01")
        right = Decimal("100000000000000000000000000.02")
        self.assertFalse(same_rows([(left,)], [[right]], False))
        self.assertTrue(same_rows([(left,)], [[Decimal(str(left) + "0")]], False))

    def test_json_booleans_are_distinct_from_numeric_values(self):
        self.assertTrue(same_rows([("[true, false]",)], [[[True, False]]], False))
        self.assertFalse(same_rows([("[true, false]",)], [[[1, 0]]], False))
        self.assertFalse(same_rows([(1,)], [[True]], False))
        self.assertFalse(same_rows([(True,)], [[1]], False))

    def test_numeric_values_preserve_null_and_duplicate_rows(self):
        self.assertTrue(
            same_rows(
                [(None, Decimal("1.00")), ("EAST", 2)], [["EAST", 2], [None, 1]], False
            )
        )
        self.assertFalse(same_rows([(None, 1)], [[0, 1]], False))
        self.assertFalse(same_rows([(None, 1), (None, 1)], [[None, 1]], False))

    def test_order_is_checked_for_pagination(self):
        self.assertFalse(same_rows([("a", 1), ("b", 2)], [["b", 2], ["a", 1]], True))
        self.assertTrue(same_rows([("a", 1), ("b", 2)], [["b", 2], ["a", 1]], False))

    def test_only_explicit_approximation_allows_rounding(self):
        approximate = [[{"approx": "1.3333333333", "abs_tol": "0.000001"}]]
        self.assertTrue(same_rows([(Decimal("1.33333333"),)], approximate, False))
        self.assertFalse(same_rows([(Decimal("1.334"),)], approximate, False))
        self.assertFalse(
            same_rows([(Decimal("1.33333333"),)], [[Decimal("1.3333333333")]], False)
        )

    def test_approximation_requires_a_numeric_value(self):
        expected = [[815, 8, 7, {"approx": "116.428571", "abs_tol": "0.000001"}]]
        self.assertFalse(same_rows([(815, 8, 7, "116.428571")], expected, False))
        self.assertTrue(same_rows([(815, 8, 7, Decimal("116.428571"))], expected, False))

    def test_unordered_rows_can_reassign_overlapping_matches(self):
        expected = [[{"approx": "1", "abs_tol": "0.000001"}], [1]]
        actual = [(1,), (Decimal("1.0000005"),)]
        self.assertTrue(same_rows(actual, expected, False))
        self.assertTrue(same_rows(actual[::-1], expected, False))
        self.assertFalse(same_rows([actual[1], actual[1]], expected, False))

    def test_complex_results_compare_values_and_preserve_array_order(self):
        self.assertTrue(
            same_rows(
                [("[1, 2.00, null]", '{"x":1,"y":2}')],
                [[[1, 2, None], {"y": 2, "x": 1}]],
                False,
            )
        )
        self.assertFalse(same_rows([("[2,1]",)], [[[1, 2]]], False))
        self.assertFalse(same_rows([('{"x":null}',)], [[{"x": 0}]], False))

    def test_native_dates_and_numeric_strings_remain_typed(self):
        self.assertTrue(
            same_rows(
                [(datetime(2026, 1, 2, 3, 4, 5), "123")],
                [["2026-01-02 03:04:05", "123"]],
                False,
            )
        )
        self.assertFalse(same_rows([("123",)], [[123]], False))


class TestAcceptanceReports(unittest.TestCase):
    def test_version_mismatch_replaces_previous_report(self):
        with TemporaryDirectory() as directory, patch("starrocks_acceptance.server") as server:
            output = Path(directory)
            report = output / "report.json"
            report.write_text('{"status": "passed"}')
            connection = server.return_value.__enter__.return_value
            cursor = connection.cursor.return_value.__enter__.return_value
            cursor.fetchone.return_value = ("4.1.3",)
            args = SimpleNamespace(host="test", output=output, expected_version="4.1.4")
            with self.assertRaisesRegex(RuntimeError, "Expected StarRocks 4.1.4"):
                run(args)
            self.assertEqual(json.loads(report.read_text())["status"], "failed")

    def test_cleanup_failure_reports_failed(self):
        cursor = MagicMock()
        cursor.fetchone.side_effect = [("4.1.4",), ("",)]

        def execute(sql):
            if sql.startswith("DROP DATABASE"):
                raise RuntimeError("drop failed")

        cursor.execute.side_effect = execute
        with (
            TemporaryDirectory() as directory,
            patch("starrocks_acceptance.server") as server,
            patch("starrocks_acceptance.check_function_catalog"),
            patch("starrocks_acceptance.setup"),
            patch("starrocks_acceptance.check_volatile_samples"),
            patch("starrocks_acceptance.check_randomized"),
        ):
            output = Path(directory)
            fixture = output / "fixture"
            fixture.mkdir()
            (fixture / "model.yaml").write_text("")
            (fixture / "acceptance.json").write_text("[]")
            connection = server.return_value.__enter__.return_value
            connection.cursor.return_value.__enter__.return_value = cursor
            args = SimpleNamespace(
                host="test", output=output, expected_version="4.1.4", cli=None, random_cases=0
            )
            with patch("starrocks_acceptance.FIXTURE", fixture):
                with self.assertRaisesRegex(RuntimeError, "drop failed"):
                    run(args)
            self.assertEqual(json.loads((output / "report.json").read_text())["status"], "failed")


    def test_host_timeout_uses_fresh_connection_and_preserves_original_error(self):
        for drop_fails in (False, True):
            with (
                self.subTest(drop_fails=drop_fails),
                TemporaryDirectory() as directory,
                patch("starrocks_acceptance.server") as engine,
                patch("starrocks_acceptance.connect") as connect,
                patch("starrocks_acceptance.check_function_catalog"),
                patch("starrocks_acceptance.setup") as setup,
                redirect_stderr(StringIO()),
            ):
                connection = engine.return_value.__enter__.return_value
                connection.open = False
                cursor = connection.cursor.return_value.__enter__.return_value
                cursor.fetchone.side_effect = [("4.1.4",), ("",)]
                timeout = RuntimeError("lost connection during query")
                setup.side_effect = timeout
                fresh = connect.return_value
                cleanup_cursor = fresh.cursor.return_value.__enter__.return_value
                if drop_fails:
                    cleanup_cursor.execute.side_effect = RuntimeError("drop failed")
                output = Path(directory)
                args = SimpleNamespace(
                    host="test", port=9030, output=output, expected_version="4.1.4"
                )
                with self.assertRaises(RuntimeError) as caught:
                    run(args)
                self.assertIs(caught.exception, timeout)
                connect.assert_called_once_with(args, "test", 9030)
                database = setup.call_args.args[1]
                cleanup_cursor.execute.assert_called_once_with(
                    f"DROP DATABASE IF EXISTS `{database}`"
                )
                fresh.close.assert_called_once()
                report = json.loads((output / "report.json").read_text())
                self.assertEqual(report["status"], "failed")
                if drop_fails:
                    self.assertEqual(report["database"], database)
                    self.assertEqual(report["database_cleanup_error"], "drop failed")
                else:
                    self.assertNotIn("database_cleanup_error", report)

    def test_docker_stop_failure_surfaces_without_masking_test_failure(self):
        for test_fails in (False, True):
            with (
                self.subTest(test_fails=test_fails),
                patch.dict(sys.modules, {"pymysql": MagicMock()}),
                patch("starrocks_acceptance.connect") as connect,
                patch("starrocks_acceptance.subprocess.check_output") as command_output,
                patch("starrocks_acceptance.subprocess.run") as command,
                redirect_stderr(StringIO()),
            ):
                command_output.side_effect = ["test-container", "127.0.0.1:9030"]
                cursor = connect.return_value.cursor.return_value.__enter__.return_value
                cursor.fetchall.return_value = [{"Alive": True}]
                stop = ["docker", "stop", "test-container"]
                stop_failure = CalledProcessError(1, stop)

                def run_command(argv, *, check, **kwargs):
                    if argv == stop and check:
                        raise stop_failure

                command.side_effect = run_command
                args = SimpleNamespace(host=None, image="test-image", startup_timeout=5)
                test_failure = RuntimeError("test failed")
                expected = test_failure if test_fails else stop_failure
                with self.assertRaises(type(expected)) as caught:
                    with server(args):
                        if test_fails:
                            raise test_failure
                self.assertIs(caught.exception, expected)
                self.assertEqual(command.call_args.args[0], stop)
                self.assertTrue(command.call_args.kwargs["check"])


if __name__ == "__main__":
    unittest.main()
