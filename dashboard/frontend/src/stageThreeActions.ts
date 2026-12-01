import type { Row } from './api'
import type { Action, Field } from './stageOneActions'

const sha: Field = { name: 'candidate_sha', label: '候选提交哈希', required: true,
  pattern: '(?:[a-f0-9]{40}|[a-f0-9]{64})', max: 64 }

const requiredText = (name: string, label: string, max = 4000): Field =>
  ({ name, label, type: 'multiline', required: true, max })

export function createDelivery(featureId: string, version: number): Action {
  return {
    label: '登记交付候选',
    path: '/api/features/' + encodeURIComponent(featureId) + '/deliveries',
    payload: { version },
    fields: [sha, requiredText('summary', '交付摘要'), requiredText('test_plan', '测试计划'),
      requiredText('release_notes', '发布说明'), requiredText('rollback_plan', '回滚计划')],
  }
}

export function deliveryActions(delivery: Row): Action[] {
  const path = '/api/deliveries/' + encodeURIComponent(String(delivery.delivery_id))
  const payload = { version: delivery.version }
  const allowed = new Set(Array.isArray(delivery.allowed_actions) ? delivery.allowed_actions : [])
  const actions: Action[] = []
  if (allowed.has('quality')) actions.push({
    label: '提交质量证据', path: path + '/quality', payload,
    fields: [
      { name: 'kind', label: '证据类型', type: 'select', required: true,
        options: [['test', '独立测试'], ['automation', '自动化测试'], ['review', '独立审查']] },
      { name: 'execution_id', label: '执行 ID', max: 64, required: true },
      { name: 'result', label: '结论', type: 'select', required: true, options: [['passed', '通过'], ['failed', '失败']] },
      { name: 'report_path', label: '仓库内报告路径', max: 512, required: true },
      requiredText('summary', '结果摘要'),
    ],
  })
  if (allowed.has('risk')) actions.push({
    label: '登记风险', path: path + '/risk', payload,
    fields: [
      { name: 'title', label: '风险标题', max: 200, required: true },
      { name: 'bug_id', label: '关联 Bug ID（选填）', max: 64 },
      requiredText('description', '风险说明'), requiredText('mitigation', '缓解措施'),
    ],
  })
  if (allowed.has('review_issue')) actions.push({
    label: '登记审查问题', path: path + '/review-issues', payload,
    fields: [
      { name: 'execution_id', label: '审查执行 ID', max: 64, required: true },
      { name: 'title', label: '问题标题', max: 200, required: true },
      { name: 'severity', label: '严重程度', type: 'select', required: true, options: [['major', '严重'], ['minor', '一般']] },
      requiredText('detail', '问题说明'),
    ],
  })
  if (allowed.has('submit')) actions.push({ label: '提交交付审批', path: path + '/submit', payload, fields: [] })
  if (allowed.has('approve')) actions.push({ label: '批准交付', path: path + '/approve', payload, fields: [] })
  if (allowed.has('reject')) actions.push({
    label: '退回交付', path: path + '/reject', payload, fields: [requiredText('reason', '退回原因')],
  })
  if (allowed.has('integrate')) actions.push({ label: '核验 Git 并标记交付', path: path + '/integrate', payload, fields: [] })
  return actions
}

export function riskActions(delivery: Row, risk: Row): Action[] {
  const allowed = new Set(Array.isArray(risk.allowed_actions) ? risk.allowed_actions : [])
  const path = '/api/deliveries/' + encodeURIComponent(String(delivery.delivery_id))
    + '/risk/' + encodeURIComponent(String(risk.risk_id)) + '/decision'
  return (['approve', 'reject'] as const).filter(decision => allowed.has(decision)).map(decision => ({
    label: decision === 'approve' ? '批准风险接受' : '拒绝风险接受',
    path, payload: { version: delivery.version, decision }, fields: [requiredText('reason', '审批理由')],
  }))
}

export function resolveReviewIssue(delivery: Row, issue: Row): Action {
  return {
    label: '登记复审结论',
    path: '/api/deliveries/' + encodeURIComponent(String(delivery.delivery_id))
      + '/review-issues/' + encodeURIComponent(String(issue.issue_id)) + '/resolve',
    payload: { version: delivery.version },
    fields: [{ name: 'execution_id', label: '复审执行 ID', required: true, max: 64 },
      requiredText('resolution', '复审结论')],
  }
}
