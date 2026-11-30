import type { Row } from './api'

export type Field = {
  name: string
  label: string
  type?: 'text' | 'multiline' | 'select'
  options?: readonly (readonly [string, string])[]
  initial?: string
  required?: boolean
  max?: number
  pattern?: string
}
export type Action = { label: string; path: string; fields: Field[]; payload?: Row }

const commitSha: Field = { name: 'commit_sha', label: '完整 Git 提交哈希', required: true,
  pattern: '(?:[a-f0-9]{40}|[a-f0-9]{64})', max: 64 }
const reason: Field = { name: 'reason', label: '原因', type: 'multiline', max: 1000 }
const criteria: Field = { name: 'acceptance_criteria', label: '验收标准', type: 'multiline', required: true, max: 1000 }
const title: Field = { name: 'title', label: '标题', required: true, max: 200 }
const taskTypes = [
  ['specification', '规格'], ['planning', '计划'], ['implementation', '实现'], ['bug_fix', '缺陷修复'],
  ['testing', '测试'], ['review', '审查'], ['delivery', '交付'],
] as const

export const createFeature = (project: string): Action => ({
  label: '创建 Feature',
  path: '/api/features',
  payload: { project_id: project },
  fields: [
    title, { name: 'owner_member_id', label: '负责人成员 ID', required: true, max: 64 },
    { name: 'description', label: '描述', type: 'multiline' },
    { name: 'priority', label: '优先级', type: 'select', initial: 'normal',
      options: [['urgent', '紧急'], ['high', '高'], ['normal', '普通'], ['low', '低']] },
    { name: 'repository_id', label: '仓库 ID', max: 64 },
    { name: 'spec_directory', label: '规范目录', max: 512 },
  ],
})

export function featureActions(feature: Row, allowed: Set<string>, revision: Row): Action[] {
  const path = '/api/features/' + encodeURIComponent(String(feature.feature_id))
  const payload = { version: feature.version }
  const revisionId = revision.revision_id ?? feature.current_spec_revision_id
  const actions: Action[] = []
  if (allowed.has('accept')) actions.push({ label: '接收 Feature', path: path + '/accept', fields: [], payload })
  if (allowed.has('submit_revision')) {
    const directory = String(feature.spec_directory ?? '')
    actions.push({ label: '提交规范修订', path: path + '/spec-revisions', payload,
      fields: [{ name: 'repository_id', label: '仓库 ID', initial: String(feature.repository_id ?? ''), required: true, max: 64 },
        commitSha, ...(['spec', 'plan', 'tasks'].map(name => ({
          name: name + '_path', label: name + '.md 路径', initial: directory ? `${directory}/${name}.md` : '',
          required: true, max: 512,
        })))],
    })
  }
  if (revisionId && (allowed.has('approve_revision') || allowed.has('reject_revision'))) {
    const decisionPath = path + '/spec-revisions/' + encodeURIComponent(String(revisionId)) + '/decision'
    if (allowed.has('approve_revision')) actions.push({ label: '批准规范', path: decisionPath, fields: [], payload: { ...payload, decision: 'approve' } })
    if (allowed.has('reject_revision')) actions.push({ label: '退回规范', path: decisionPath, fields: [{ ...reason, required: true }], payload: { ...payload, decision: 'reject' } })
  }
  if (allowed.has('create_task')) actions.push({
    label: '登记任务', path: path + '/tasks',
    fields: [title, { name: 'task_type', label: '任务类型', type: 'select', options: taskTypes, required: true },
      criteria, { name: 'spec_revision_id', label: '规范修订 ID', max: 64,
        initial: revision.status === 'approved' ? String(revisionId) : undefined }],
  })
  return actions
}

export function taskActions(task: Row, allowed: Set<string>, handoff: Row): Action[] {
  const path = '/api/tasks/' + encodeURIComponent(String(task.task_id))
  const payload = { version: task.version }
  const resultPayload = { ...payload, result_version: task.result_version }
  const actions: Action[] = []
  if (allowed.has('reassign')) actions.push({ label: task.status === 'pending' ? '委派任务' : '重新委派',
    path: path + '/reassign', payload, fields: [
      { name: 'assignee_member_id', label: '接收成员 ID', required: true, max: 64 },
      { name: 'verifier_member_id', label: '验收成员 ID', max: 64 },
      { ...criteria, initial: String(task.acceptance_criteria ?? '') }, reason,
    ] })
  const handoffId = handoff.handoff_id ?? task.handoff_id
  if (handoffId && (allowed.has('accept') || allowed.has('reject'))) {
    const handoffPath = '/api/handoffs/' + encodeURIComponent(String(handoffId)) + '/respond'
    if (allowed.has('accept')) actions.push({ label: '接收交接', path: handoffPath, fields: [], payload: { ...payload, response: 'ACCEPT' } })
    if (allowed.has('reject')) actions.push({ label: '拒绝交接', path: handoffPath, fields: [{ ...reason, required: true }],
        payload: { ...payload, response: 'REJECT_ASSIGNMENT' } })
  }
  if (allowed.has('start')) actions.push({ label: '开始任务', path: path + '/start', fields: [], payload })
  if (allowed.has('add_evidence')) actions.push({ label: '登记 Git 证据', path: path + '/evidence', fields: [commitSha], payload })
  if (allowed.has('submit')) actions.push({ label: '提交任务结果', path: path + '/submit', payload, fields: [
    { name: 'summary', label: '结果摘要', type: 'multiline', required: true, max: 1000 },
    { name: 'evidence_ids', label: '证据 ID（多个请用空格或逗号分隔）', type: 'multiline', required: true, max: 1300 },
  ] })
  if (allowed.has('verify')) actions.push(
    { label: '验收通过', path: path + '/verify', payload: { ...resultPayload, decision: 'accept' }, fields: [] },
    { label: '退回返工', path: path + '/verify', payload: { ...resultPayload, decision: 'rework' }, fields: [{ ...reason, required: true }] })
  if (allowed.has('confirm')) actions.push({ label: '确认纳入', path: path + '/confirm-integration',
    payload: resultPayload, fields: [] })
  return actions
}
