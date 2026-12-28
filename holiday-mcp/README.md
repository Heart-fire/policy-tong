# holiday-cn：中国法定节假日 MCP 服务（本地自建）

政策通外部 MCP 客户端接入用的轻量 Streamable HTTP MCP 服务，仅依赖 Python 3 标准库。
用途：查询法定节假日/调休安排，判断某天是否工作日，计算 N 个工作日后的日期（政策办理时限）。

## 数据来源与更新

`holidays.json` 按国务院办公厅年度通知逐条录入，当前收录 **2026、2027** 年：

| 年份 | 文号 | 官方原文 |
| --- | --- | --- |
| 2026 | 国办发明电〔2025〕7号 | https://www.gov.cn/zhengce/zhengceku/202511/content_7047091.htm |
| 2027 | 国办发明电〔2026〕10号 | https://www.gov.cn/zhengce/content/202611/content_7085101.htm |

每年 11 月前后国务院办公厅发布下一年安排后：打开官方通知 → 在 `holidays.json` 的 `years` 新增该年条目（`notice/title/url/published/holidays[].start/end/days/workdays`）→ 更新 `updated_at` → 跑 `python -I test_holiday_mcp.py`。**未收录年份会明确返回错误，不猜测放假日期。**

## 启动

```bash
python -I holiday-mcp/server.py --host 127.0.0.1 --port 8130
# 环境变量：HOLIDAY_MCP_HOST / HOLIDAY_MCP_PORT
# 健康检查：curl http://127.0.0.1:8130/health
```

MCP 端点：`http://127.0.0.1:8130/mcp`（Streamable HTTP，无认证；本机回环）。
管理后台 → 问答管理 → MCP 工具 → 新增：传输 `Streamable HTTP`、URL 填上面地址、认证「无认证」→ 测试连接 → 同步工具目录。

## 工具（3 个）

| 工具 | 参数 | 说明 |
| --- | --- | --- |
| `query_holiday_list` | `year`（可选，默认当年） | 返回该年各节日放假起止日期、天数、调休上班日、官方通知来源 |
| `query_holiday_detail` | `date`（可选，默认今天，YYYY-MM-DD） | 返回某天类型：`holiday` / `adjusted_workday` / `weekend` / `workday` 及节日名称、来源 |
| `count_workdays` | `start_date`（可选，默认今天）、`workdays`（1–200） | 从起始日期次日起算第 N 个工作日，排除周末与法定节假日，调休上班日计为工作日 |

工具输出均为 JSON 文本；参数错误、未收录年份、超出数据范围返回 `isError: true` 与原因。

## 测试

```bash
python -I holiday-mcp/test_holiday_mcp.py
```

覆盖：2026/2027 官方数据计数（2026 年放假 33 天/调休 6 天，2027 年 29 天/调休 5 天）、某日类型（含调休上班日）、跨年工作日计算（2026-12-31 起 2 个工作日 → 2027-01-05）、未收录年份报错、MCP 协议 `initialize → tools/list → tools/call`。

## 可靠性说明

- 独立常驻进程（非临时脚本），`ThreadingHTTPServer`，监听 127.0.0.1；`/health` 可用于探活。
- 数据人工按官方通知维护并带 `updated_at`、文号、URL；工具输出附带来源文号，便于回答里标注依据。
- 服务不可用时，政策通侧 `McpRuntimeService` 会把调用失败作为工具失败回传模型并降级到联网搜索，不影响主问答；已同步的工具目录仍保存在数据库快照中。
