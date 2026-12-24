import test from 'node:test'
import assert from 'node:assert/strict'
import { evidenceSources, evidenceLocation, answerWithSources, webUrl, citedSources, effectivenessText, effectivenessTone } from './evidence.js'

test('机器选择器不冒充段落序号，PDF保留页码', () => {
  assert.equal(evidenceLocation('html > body > div.main > p:nth-child(6)；字符0-8'), '网页正文摘录')
  assert.equal(evidenceLocation('附件；第 12 页；字符0-200'), '第 12 页')
  assert.equal(evidenceLocation(), '正文摘录')
})

test('来源兼容准备快照，拒绝危险地址和重复编号', () => {
  const sources = evidenceSources([
    { id: 'E1', title: '政策', sourceUrl: 'https://www.beijing.gov.cn/policy', text: '原文' },
    { id: 'E1', title: '重复' }, { id: 'bad', title: '无效' },
    { id: 'E2', url: 'javascript:alert(1)' }
  ])
  assert.equal(sources.length, 2)
  assert.equal(sources[0].url, 'https://www.beijing.gov.cn/policy')
  assert.equal(sources[1].url, '')
  assert.equal(webUrl('https://user:password@www.beijing.gov.cn'), '')
})

test('复制回答同时保留证据编号、原文和官方链接', () => {
  const copied = answerWithSources('结论 [E1]', [{ id: 'E1', title: '政策标题', url: 'https://www.beijing.gov.cn/policy', text: '依据原文' }])
  assert.match(copied, /结论 \[E1\]/)
  assert.match(copied, /政策标题/)
  assert.match(copied, /原文：依据原文/)
  assert.match(copied, /https:\/\/www.beijing.gov.cn\/policy/)
})

test('面板展示本条回答引用的编号，支持范围且排除未引用和未知片段', () => {
  const sources = [1, 2, 3, 4, 5].map(number => ({ id: `E${number}`, title: '测试政策' }))
  assert.deepEqual(citedSources('条件 [E1-E3]。材料 [E5、E99]。', sources).map(source => source.id), ['E1', 'E2', 'E3', 'E5'])
  assert.deepEqual(citedSources('没有引用', sources), [])
})

test('时效状态文案与样式映射覆盖四种状态', () => {
  assert.equal(effectivenessText({ effectiveStatus: 'EFFECTIVE', effectiveAsOf: '2026-12-16' }), '截至 2026-12-16：已施行')
  assert.equal(effectivenessText({ effectiveStatus: 'NOT_YET_EFFECTIVE', effectiveAsOf: '2026-12-16' }), '截至 2026-12-16：尚未施行')
  assert.equal(effectivenessText({ effectiveStatus: 'ABOLISHED' }), '已废止')
  assert.equal(effectivenessText({ effectiveStatus: 'UNKNOWN', effectiveAsOf: '2026-12-16' }), '截至 2026-12-16：资料未收录施行或废止日期')
  assert.equal(effectivenessText({}), '')
  assert.equal(effectivenessTone({ effectiveStatus: 'EFFECTIVE' }), 'effective')
  assert.equal(effectivenessTone({ effectiveStatus: 'NOT_YET_EFFECTIVE' }), 'pending')
  assert.equal(effectivenessTone({ effectiveStatus: 'ABOLISHED' }), 'abolished')
  assert.equal(effectivenessTone({}), 'unknown')
})
