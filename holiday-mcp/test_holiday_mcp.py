#!/usr/bin/env python3
"""节假日 MCP 服务的数据与协议测试（仅标准库）。"""
from __future__ import annotations

import json
import os
import sys
import threading
import unittest
import urllib.request
from http.server import ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server  # noqa: E402


def load_calendar() -> server.HolidayCalendar:
    return server.HolidayCalendar(server.load_data(os.path.join(os.path.dirname(os.path.abspath(__file__)), "holidays.json")))


class HolidayDataTest(unittest.TestCase):
    def test_official_2026_2027_data_points(self):
        cal = load_calendar()
        self.assertEqual([2026, 2027], cal.covered_years)
        self.assertEqual(33, sum(h["days"] for h in cal.query_holiday_list("2026")["holidays"]))
        self.assertEqual(29, sum(h["days"] for h in cal.query_holiday_list("2027")["holidays"]))
        self.assertEqual(11, len(cal.adjusted_workdays))  # 2026 年 6 个调休上班日 + 2027 年 5 个
        self.assertEqual("国办发明电〔2025〕7号", cal.query_holiday_list("2026")["source"]["notice"])
        self.assertEqual("国办发明电〔2026〕10号", cal.query_holiday_list("2027")["source"]["notice"])

    def test_holiday_detail_types(self):
        cal = load_calendar()
        self.assertEqual("holiday", cal.query_holiday_detail("2026-01-01")["type"])
        self.assertEqual("元旦", cal.query_holiday_detail("2026-01-01")["name"])
        adjusted = cal.query_holiday_detail("2026-01-04")
        self.assertEqual("adjusted_workday", adjusted["type"])
        self.assertTrue(adjusted["is_workday"])
        self.assertEqual("workday", cal.query_holiday_detail("2026-01-05")["type"])
        self.assertEqual("weekend", cal.query_holiday_detail("2026-01-10")["type"])
        self.assertEqual("holiday", cal.query_holiday_detail("2027-02-05")["type"])
        self.assertEqual("adjusted_workday", cal.query_holiday_detail("2027-02-14")["type"])

    def test_unknown_years_fail_loudly(self):
        cal = load_calendar()
        with self.assertRaises(ValueError) as ctx:
            cal.query_holiday_list("2025")
        self.assertIn("未收录 2025 年", str(ctx.exception))
        with self.assertRaises(ValueError):
            cal.query_holiday_detail("2028-01-01")
        with self.assertRaises(ValueError):
            cal.query_holiday_detail("2026-1-1")

    def test_count_workdays(self):
        cal = load_calendar()
        # 2026-12-31(周四) 次日起：1/1-1/3 元旦假期，1/4 周一工作日①，1/5 周二工作日②
        result = cal.count_workdays("2026-12-31", 2)
        self.assertEqual("2027-01-05", result["result_date"])
        self.assertEqual("周二", result["weekday"])
        # 2026-01-01 次日起：1/2-1/3 假期/周末，1/4(周日)调休上班 = 第 1 个工作日
        self.assertEqual("2026-01-04", cal.count_workdays("2026-01-01", 1)["result_date"])
        # 2026-09-30 次日起：10/1-10/7 国庆假期，10/8 周四为第 1 个工作日
        self.assertEqual("2026-10-08", cal.count_workdays("2026-09-30", 1)["result_date"])
        self.assertIn("国办发明电〔2025〕7号", cal.count_workdays("2026-12-31", 2)["source_notices"])
        self.assertIn("国办发明电〔2026〕10号", cal.count_workdays("2026-12-31", 2)["source_notices"])
        with self.assertRaises(ValueError):
            cal.count_workdays("2026-12-28", 0)
        with self.assertRaises(ValueError):
            cal.count_workdays("2026-12-28", 201)
        with self.assertRaises(ValueError):
            cal.count_workdays("2027-12-31", 1)  # 次日进入 2028 年（未收录），报错不猜

    def test_protocol_call_tool_results(self):
        cal = load_calendar()
        ok = server.call_tool(cal, "query_holiday_detail", {"date": "2026-10-01"})
        self.assertFalse(ok["isError"])
        payload = json.loads(ok["content"][0]["text"])
        self.assertEqual("holiday", payload["type"])
        self.assertEqual("国庆节", payload["name"])
        bad = server.call_tool(cal, "query_holiday_detail", {"date": "2030-01-01"})
        self.assertTrue(bad["isError"])
        self.assertIn("未收录", bad["content"][0]["text"])
        unknown = server.call_tool(cal, "nope", {})
        self.assertTrue(unknown["isError"])


class HolidayProtocolTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cal = load_calendar()
        cls.httpd = ThreadingHTTPServer(("127.0.0.1", 0), server.make_handler(cal))
        cls.httpd.daemon_threads = True
        cls.port = cls.httpd.server_address[1]
        cls.thread = threading.Thread(target=cls.httpd.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()

    def _post(self, payload):
        data = json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}/mcp", data=data, method="POST",
                                     headers={"Content-Type": "application/json",
                                              "Accept": "application/json, text/event-stream"})
        with urllib.request.urlopen(req, timeout=5) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw else None)

    def test_health(self):
        with urllib.request.urlopen(f"http://127.0.0.1:{self.port}/health", timeout=5) as resp:
            body = json.loads(resp.read().decode("utf-8"))
        self.assertEqual("ok", body["status"])
        self.assertEqual([2026, 2027], body["years"])

    def test_mcp_initialize_list_and_call(self):
        status, init = self._post({"jsonrpc": "2.0", "id": 1, "method": "initialize",
                                   "params": {"protocolVersion": "2025-03-26", "capabilities": {},
                                              "clientInfo": {"name": "test", "version": "0.1"}}})
        self.assertEqual(200, status)
        self.assertEqual("holiday-cn", init["result"]["serverInfo"]["name"])
        self.assertIn("tools", init["result"]["capabilities"])

        status, _ = self._post({"jsonrpc": "2.0", "method": "notifications/initialized"})
        self.assertEqual(202, status)

        status, listed = self._post({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
        names = [tool["name"] for tool in listed["result"]["tools"]]
        self.assertEqual(["query_holiday_list", "query_holiday_detail", "count_workdays"], names)

        status, called = self._post({"jsonrpc": "2.0", "id": 3, "method": "tools/call",
                                     "params": {"name": "count_workdays",
                                                "arguments": {"start_date": "2026-12-31", "workdays": 2}}})
        result = called["result"]
        self.assertFalse(result["isError"])
        payload = json.loads(result["content"][0]["text"])
        self.assertEqual("2027-01-05", payload["result_date"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
