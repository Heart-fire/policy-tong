---
id: beijing-policy
version: 1.0.0
name: beijing-policy
title: 北京办事
description: 已确认在北京市或其下辖区办理时，区分市级与区级口径并核对官方来源。
when_to_use: 已确认在北京市或下辖区办理政策事项，需要区分市区口径或查官方来源时。
modes: [qa, research]
priority: 100
trigger:
  region: true
resources:
  regions: references/regions.txt
  instructions:
    - references/sources.md
tools:
  - search_knowledge
  - read_document_chunk
  - web_search
  - web_fetch
---

1. 先确认本轮证据适用的市级或区级范围；如北京市统一办法和本区办事指南同时存在，分别标注条件、材料、受理机构及出处。
2. 用户只确定北京市时，可先给市级口径。仅当区级差异会改变结论时询问拟办理区；尚未确定区的用户可获得有证据支持的区际差异。
3. 按 [官方来源](references/sources.md) 区分市级发布、区级细则、办事指南。资格、金额、地址、电话和具体流程来自本轮证据。
4. `references/regions.txt` 提供北京市行政区划匹配范围，供服务端路由使用。
