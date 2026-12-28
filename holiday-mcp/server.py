#!/usr/bin/env python3
"""中国法定节假日 MCP 服务（Streamable HTTP，最小依赖：Python 标准库）。

数据来自中国政府网发布的国务院办公厅年度节假日安排通知，见 holidays.json。
工具：
  - query_holiday_list(year)：查询某年放假与调休上班安排
  - query_holiday_detail(date)：查询某天是否法定节假日/调休上班日/周末/工作日
  - count_workdays(start_date, workdays)：从起始日期次日起算第 N 个工作日
不支持的年份/超出数据范围的日期明确报错，不猜测。

启动：python server.py [--host 127.0.0.1] [--port 8130] [--data holidays.json]
健康检查：GET /health    MCP 端点：POST /mcp
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from datetime import date, datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
TZ = timezone(timedelta(hours=8))  # 北京时间（无夏令时，避免 Windows 缺 tzdata）
WEEKDAYS = ["周一", "周二", "周三", "周四", "周五", "周六", "周日"]

TOOLS = [
    {
        "name": "query_holiday_list",
        "description": (
            "查询指定年份中国法定节假日放假与调休上班安排（数据来自国务院办公厅年度节假日安排通知）。"
            "返回每个节日的放假起止日期、天数和调休上班日期，以及官方通知文号与链接。"
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "year": {
                    "type": "string",
                    "description": "四位年份，例如 2026 或 2027；不传默认当前年份（北京时间）",
                }
            },
        },
    },
    {
        "name": "query_holiday_detail",
        "description": (
            "查询某一天在中国法定节假日安排中的类型：法定节假日、调休上班日、普通周末或工作日，"
            "返回节日名称、放假安排来源（国务院办公厅通知文号与链接）。用于判断某天政务大厅是否办公或计算办理时限。"
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "date": {
                    "type": "string",
                    "description": "日期，格式 YYYY-MM-DD；不传默认今天（北京时间）",
                }
            },
        },
    },
    {
        "name": "count_workdays",
        "description": (
            "从起始日期次日起往后数 N 个工作日后的日期（排除周六周日和法定节假日，调休上班日计为工作日）。"
            "用于政策中的“N 个工作日办结 / 办理时限”测算，返回结果日期、星期和跳过的休息日数量。"
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "start_date": {
                    "type": "string",
                    "description": "起始日期 YYYY-MM-DD；不传默认今天（北京时间），从其次日开始计数",
                },
                "workdays": {
                    "type": "integer",
                    "description": "工作日天数，1-200",
                },
            },
            "required": ["workdays"],
        },
    },
]


def load_data(path: str) -> dict:
    with open(path, encoding="utf-8") as file:
        return json.load(file)


class HolidayCalendar:
    def __init__(self, data: dict):
        self.data = data
        self.years = data.get("years") or {}
        if not self.years:
            raise ValueError("holidays.json 缺少 years 数据")
        self.covered_years = sorted(int(year) for year in self.years)
        self.min_year, self.max_year = self.covered_years[0], self.covered_years[-1]
        self.holiday_by_date: dict[str, dict] = {}
        self.adjusted_workdays: dict[str, dict] = {}
        for year_key, info in self.years.items():
            for holiday in info.get("holidays", []):
                start = date.fromisoformat(holiday["start"])
                end = date.fromisoformat(holiday["end"])
                if end < start:
                    raise ValueError(f"{year_key} 年 {holiday.get('name')} 放假日范围无效")
                day = start
                while day <= end:
                    self.holiday_by_date[day.isoformat()] = {
                        "name": holiday["name"],
                        "year": year_key,
                        "notice": info.get("notice", ""),
                    }
                    day += timedelta(days=1)
                for workday in holiday.get("workdays", []):
                    self.adjusted_workdays[workday] = {
                        "name": holiday["name"],
                        "year": year_key,
                        "notice": info.get("notice", ""),
                    }

    @staticmethod
    def today() -> date:
        return datetime.now(TZ).date()

    def parse_date(self, raw: str | None, field: str) -> date:
        if raw is None or str(raw).strip() == "":
            return self.today()
        try:
            return date.fromisoformat(str(raw).strip())
        except ValueError as error:
            raise ValueError(f"{field} 日期格式应为 YYYY-MM-DD：{raw}") from error

    def ensure_covered(self, day: date) -> None:
        if day.year not in self.covered_years:
            years = "、".join(str(year) for year in self.covered_years)
            raise ValueError(
                f"未收录 {day.year} 年的节假日安排（当前仅收录 {years} 年，更新于 {self.data.get('updated_at', '未知')}）；"
                "请以国务院办公厅当年通知为准，或通过联网搜索查询。"
            )

    def source_of_year(self, day: date) -> dict:
        info = self.years.get(str(day.year), {})
        return {
            "title": info.get("title", ""),
            "notice": info.get("notice", ""),
            "url": info.get("url", ""),
            "published": info.get("published", ""),
        }

    def is_workday(self, day: date) -> bool:
        iso = day.isoformat()
        if iso in self.adjusted_workdays:
            return True
        if iso in self.holiday_by_date:
            return False
        return day.weekday() < 5

    def query_holiday_list(self, year_raw) -> dict:
        if year_raw is None or str(year_raw).strip() == "":
            year = self.today().year
        else:
            try:
                year = int(str(year_raw).strip())
            except ValueError as error:
                raise ValueError(f"year 必须是四位年份：{year_raw}") from error
        key = str(year)
        if key not in self.years:
            years = "、".join(str(y) for y in self.covered_years)
            raise ValueError(
                f"未收录 {year} 年节假日安排（当前仅收录 {years} 年，更新于 {self.data.get('updated_at', '未知')}）。"
            )
        info = self.years[key]
        holidays = []
        for holiday in info.get("holidays", []):
            holidays.append({
                "name": holiday["name"],
                "start": holiday["start"],
                "end": holiday["end"],
                "days": holiday.get("days", 0),
                "workdays": holiday.get("workdays", []),
            })
        return {
            "year": year,
            "source": self.source_of_year(date(year, 1, 1)),
            "updated_at": self.data.get("updated_at", ""),
            "holidays": holidays,
            "note": "日期依据国务院办公厅发布的年度部分节假日安排通知。",
        }

    def query_holiday_detail(self, date_raw: str | None) -> dict:
        day = self.parse_date(date_raw, "date")
        self.ensure_covered(day)
        iso = day.isoformat()
        weekday = WEEKDAYS[day.weekday()]
        source = self.source_of_year(day)
        if iso in self.holiday_by_date:
            info = self.holiday_by_date[iso]
            return {
                "date": iso, "weekday": weekday, "type": "holiday", "name": info["name"],
                "is_holiday": True, "is_workday": False, "source": source,
            }
        if iso in self.adjusted_workdays:
            info = self.adjusted_workdays[iso]
            return {
                "date": iso, "weekday": weekday, "type": "adjusted_workday",
                "name": f"调休上班（{info['name']}）", "is_holiday": False, "is_workday": True,
                "source": source,
                "note": "该日为周末但因调休上班，政务大厅通常按工作日办公，以当地政务服务中心公告为准。",
            }
        if day.weekday() >= 5:
            return {
                "date": iso, "weekday": weekday, "type": "weekend", "name": "周末休息日",
                "is_holiday": False, "is_workday": False, "source": source,
            }
        return {
            "date": iso, "weekday": weekday, "type": "workday", "name": "工作日",
            "is_holiday": False, "is_workday": True, "source": source,
        }

    def count_workdays(self, start_raw: str | None, workdays_raw) -> dict:
        start = self.parse_date(start_raw, "start_date")
        self.ensure_covered(start)
        try:
            workdays = int(workdays_raw)
        except (TypeError, ValueError) as error:
            raise ValueError(f"workdays 必须是整数：{workdays_raw}") from error
        if workdays < 1 or workdays > 200:
            raise ValueError("workdays 需要在 1-200 之间")
        current = start
        counted = 0
        skipped = 0
        steps = 0
        while counted < workdays:
            current += timedelta(days=1)
            steps += 1
            if steps > 500:
                raise ValueError("工作日跨度超过 500 天，可能超过已收录的节假日数据范围，请调整起始日期或天数")
            if current.year > self.max_year:
                self.ensure_covered(current)
            if self.is_workday(current):
                counted += 1
            else:
                skipped += 1
        notices = sorted({self.source_of_year(date(year, 1, 1))["notice"]
                          for year in range(start.year, current.year + 1)
                          if str(year) in self.years})
        return {
            "start_date": start.isoformat(),
            "workdays": workdays,
            "result_date": current.isoformat(),
            "weekday": WEEKDAYS[current.weekday()],
            "skipped_rest_days": skipped,
            "rule": "从起始日期的次日起算；排除周六、周日和法定节假日，调休上班日计为工作日。",
            "source_notices": notices,
            "note": "节假日依据国务院办公厅通知；政务办理时限是否按工作日计算及是否顺延，以具体政策原文和受理机构口径为准。",
        }


def call_tool(calendar: HolidayCalendar, name: str, arguments: dict) -> dict:
    arguments = arguments if isinstance(arguments, dict) else {}
    try:
        if name == "query_holiday_list":
            payload = calendar.query_holiday_list(arguments.get("year"))
        elif name == "query_holiday_detail":
            payload = calendar.query_holiday_detail(arguments.get("date"))
        elif name == "count_workdays":
            payload = calendar.count_workdays(arguments.get("start_date"), arguments.get("workdays"))
        else:
            return {"content": [{"type": "text", "text": f"未知工具：{name}"}], "isError": True}
        return {"content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False)}], "isError": False}
    except ValueError as error:
        return {"content": [{"type": "text", "text": str(error)}], "isError": True}


def make_handler(calendar: HolidayCalendar):
    class Handler(BaseHTTPRequestHandler):
        server_version = "HolidayMcp/1.0"

        def log_message(self, fmt, *args):  # 精简日志
            sys.stderr.write("[holiday-mcp] %s - %s\n" % (self.address_string(), fmt % args))
            sys.stderr.flush()

        def _send_json(self, status: int, payload=None):
            body = b"" if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            if payload is not None:
                self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if body:
                self.wfile.write(body)

        def do_GET(self):
            if self.path.split("?")[0] == "/health":
                self._send_json(200, {
                    "status": "ok",
                    "service": "holiday-cn",
                    "years": calendar.covered_years,
                    "updated_at": calendar.data.get("updated_at", ""),
                })
            else:
                self._send_json(404, {"error": "not found"})

        def do_DELETE(self):
            if self.path.split("?")[0] == "/mcp":
                self.send_response(204)
                self.end_headers()
            else:
                self._send_json(404, {"error": "not found"})

        def do_POST(self):
            if self.path.split("?")[0] != "/mcp":
                self._send_json(404, {"error": "not found"})
                return
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                length = 0
            raw = self.rfile.read(length) if length else b"{}"
            try:
                request = json.loads(raw.decode("utf-8"))
            except Exception:
                self._send_json(400, {"jsonrpc": "2.0", "id": None,
                                      "error": {"code": -32700, "message": "Parse error"}})
                return
            if request.get("id") is None:
                # 通知（notifications/initialized 等）无需响应体
                self._send_json(202)
                return
            method = request.get("method")
            params = request.get("params") or {}
            try:
                if method == "initialize":
                    result = {
                        "protocolVersion": params.get("protocolVersion") or "2025-03-26",
                        "capabilities": {"tools": {"listChanged": False}},
                        "serverInfo": {"name": "holiday-cn", "version": "1.0.0"},
                        "instructions": (
                            "中国法定节假日与调休查询服务，数据来自国务院办公厅年度节假日安排通知（2026、2027 年）。"
                            "可查询某年放假安排、某天是否节假日或调休上班日，以及从某日起 N 个工作日后的日期。"
                        ),
                    }
                elif method == "ping":
                    result = {}
                elif method == "tools/list":
                    result = {"tools": TOOLS}
                elif method == "tools/call":
                    result = call_tool(calendar, str(params.get("name", "")), params.get("arguments") or {})
                else:
                    self._send_json(200, {"jsonrpc": "2.0", "id": request.get("id"),
                                          "error": {"code": -32601, "message": f"Method not found: {method}"}})
                    return
                self._send_json(200, {"jsonrpc": "2.0", "id": request.get("id"), "result": result})
            except Exception as error:  # noqa: BLE001 - 协议层错误回传给客户端
                self._send_json(200, {"jsonrpc": "2.0", "id": request.get("id"),
                                      "error": {"code": -32603, "message": str(error)}})

    return Handler


def main():
    try:
        sys.stdout.reconfigure(encoding="utf-8")
        sys.stderr.reconfigure(encoding="utf-8")
    except Exception:
        pass
    parser = argparse.ArgumentParser(description="中国法定节假日 MCP 服务（Streamable HTTP）")
    parser.add_argument("--host", default=os.environ.get("HOLIDAY_MCP_HOST", "127.0.0.1"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("HOLIDAY_MCP_PORT", "8130")))
    parser.add_argument("--data", default=os.path.join(BASE_DIR, "holidays.json"))
    args = parser.parse_args()
    calendar = HolidayCalendar(load_data(args.data))
    server = ThreadingHTTPServer((args.host, args.port), make_handler(calendar))
    server.daemon_threads = True
    print(f"[holiday-mcp] listening on http://{args.host}:{args.port}/mcp "
          f"(years={calendar.covered_years}, updated_at={calendar.data.get('updated_at')})", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
