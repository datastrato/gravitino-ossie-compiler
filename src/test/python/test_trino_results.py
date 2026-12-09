# Copyright 2026 Datastrato Inc.
import unittest
from unittest.mock import patch

from trino_acceptance import check_reference, csv_cell, result_row


class TestTrinoResults(unittest.TestCase):
    def test_float_csv_compares_at_the_declared_precision(self):
        for kind, value, equivalent, different in (
            ("real", 10000000.0, "1.0E7", "10000001"),
            ("double", 0.0001, "1.0E-4", "0.00010000000000000002"),
            ("real", 0.1, "0.10000000149011612", "0.10000000894069672"),
            ("double", 0.1, "1.0E-1", "0.10000000149011612"),
            ("double", "Infinity", "Infinity", "-Infinity"),
            ("real", "NaN", "NaN", "0"),
        ):
            with self.subTest(kind=kind, equivalent=equivalent):
                signature = {"rawType": kind, "arguments": []}
                actual = result_row([value], [{"typeSignature": signature}], 0)[0]
                self.assertEqual(csv_cell(equivalent, signature, False), actual)
                self.assertNotEqual(csv_cell(different, signature, False), actual)

    def test_group_key_can_change_zero_sign_but_metric_cannot(self):
        query = {"dimensions": ["facts.key"], "metrics": ["facts.amount"]}
        for kind in ("real", "double"):
            with self.subTest(kind=kind):
                signature = {"rawType": kind, "arguments": []}
                columns = [{"type": kind, "typeSignature": signature}] * 2
                actual = [result_row([0.0, -0.0], columns, 1)]
                expected = (csv_cell("-0", signature, True), csv_cell("-0", signature, False))
                self.assertEqual(actual, [expected])
                with patch("trino_acceptance.execute") as execute:
                    execute.return_value = ([[-0.0, -0.0]], columns, {})
                    check_reference(None, "zeros", query, "SELECT key, amount", columns, actual)
                    execute.return_value = ([[-0.0, 0.0]], columns, {})
                    with self.assertRaises(AssertionError):
                        check_reference(None, "zeros", query, "SELECT key, amount", columns, actual)

    def test_nested_zeros_follow_their_output_column(self):
        for kind in ("real", "double"):
            with self.subTest(kind=kind):
                number = {"rawType": kind, "arguments": []}
                array = {"rawType": "array", "arguments": [{"kind": "TYPE", "value": number}]}
                columns = [{"typeSignature": array}] * 2
                actual = result_row([[0.0], [-0.0]], columns, 1)
                for text in ("[-0]", "[-0.0]"):
                    expected = (csv_cell(text, array, True), csv_cell(text, array, False))
                    self.assertEqual(actual, expected)
                self.assertNotEqual(actual[1], csv_cell("[0]", array, False))
                with self.assertRaises(AssertionError):
                    csv_cell("[false]", array, False)

    def test_integer_array_retains_bigint_precision(self):
        bigint = {"rawType": "bigint", "arguments": []}
        array = {"rawType": "array", "arguments": [{"kind": "TYPE", "value": bigint}]}
        expected = csv_cell("[-0,9007199254740993]", array, False)
        actual = result_row([[0, 9007199254740993]], [{"typeSignature": array}], 0)
        self.assertEqual(actual, (expected,))
        with self.assertRaises(AssertionError):
            csv_cell("[9007199254740993.5]", array, False)

    def test_decimal_array_preserves_all_significant_digits(self):
        decimal = {
            "rawType": "decimal",
            "arguments": [{"kind": "LONG", "value": 38}, {"kind": "LONG", "value": 18}],
        }
        array = {"rawType": "array", "arguments": [{"kind": "TYPE", "value": decimal}]}
        amount = "12345678901234567890.123456789012345678"
        actual = result_row([["2.100000000000000000", amount]], [{"typeSignature": array}], 1)
        self.assertEqual(actual, (csv_cell(f"[2.10, {amount}]", array, True),))
        self.assertNotEqual(actual, (csv_cell(f"[2.10, {amount[:-1]}9]", array, True),))

    def test_boolean_csv_preserves_nulls_and_varchar_spelling(self):
        boolean = {"rawType": "boolean", "arguments": []}
        varchar = {"rawType": "varchar", "arguments": []}
        for value in (True, False):
            actual = result_row([value], [{"typeSignature": boolean}], 0)[0]
            self.assertEqual(csv_cell(str(value).lower(), boolean, False), actual)
            self.assertEqual(csv_cell(str(value), boolean, False), actual)
        self.assertIsNone(csv_cell(r"\N", boolean, False))
        self.assertNotEqual(csv_cell("True", varchar, False), csv_cell("true", varchar, False))
        with self.assertRaises(AssertionError):
            csv_cell("unknown", boolean, False)
