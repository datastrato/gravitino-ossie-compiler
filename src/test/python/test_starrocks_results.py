# Copyright 2026 Datastrato Inc.
from datetime import datetime
from decimal import Decimal
import unittest

from starrocks_acceptance import same_rows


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


if __name__ == "__main__":
    unittest.main()
