import { useState } from 'react'
import type { Feed, Row, Scope } from './api'
import { ActionForm, Feedback, useRead } from './StageOne'
import type { Action } from './stageOneActions'
import { createDelivery, deliveryActions, resolveReviewIssue, riskActions } from './stageThreeActions'

type FeatureDeliveries = {
  deliveries: Row[]
  repository_id: string
  revision_id: string
  default_branch: string
  allowed_actions: string[]
}
type DeliveryDetail = Row & {
  quality: Row[]
  risks: Row[]
  checks: { code: string; passed: boolean; detail: string }[]
  history: Row[]
  ci_reports?: Row[]
  review_issues?: Row[]
  commit?: { sha: string; subject: string; authored_at: string; files: string[] }
}

const stateLabels: Record<string, string> = {
  draft: '草稿', pending: '待审批', submitted: '待审批', pending_approval: '待审批',
  approved: '已批准', accepted: '已接受', rejected: '已退回', superseded: '已替换',
  stale: '已失效', delivered: '已交付', integrated: '已交付', passed: '通过', failed: '失败',
}

const qualityLabels: Record<string, string> = { test: '独立测试', automation: '自动化测试', review: '独立审查' }
const gateLabels: Record<string, string> = {
  spec: '批准规范与一致性', tasks: '必交任务', bugs: '缺陷处置', git: '候选提交',
  baseline: '批准规范', spec_analysis: '规范一致性', task_results: '必交任务', git_candidate: '候选提交',
  ci_report: 'CI 测试报告', review_issues: '审查问题',
  test: '独立测试', automation: '自动化测试', review: '独立审查', handoffs: '交接',
  materials: '交付材料', risks: '风险审批', candidate: '候选基线',
}

function viewText(value: unknown): string {
  return typeof value === 'string' || typeof value === 'number' ? String(value) : '—'
}

function stateText(value: unknown): string {
  const text = viewText(value)
  return stateLabels[text.toLowerCase()] ?? text
}

function eventReason(value: unknown): string | undefined {
  try {
    const data = typeof value === 'string' ? JSON.parse(value) as Row : value as Row | undefined
    return typeof data?.reason === 'string' && data.reason ? data.reason : undefined
  } catch {
    return undefined
  }
}

function TextRows({ record, fields }: { record: Row; fields: [string, string][] }) {
  return <dl className="stage3-text">
    {fields.map(([key, label]) => <div key={key}><dt>{label}</dt><dd>{viewText(record[key])}</dd></div>)}
  </dl>
}

function Review({ delivery, choose, refreshing }: { delivery: DeliveryDetail; choose: (action: Action) => void; refreshing?: boolean }) {
  const passed = delivery.checks.filter(check => check.passed).length
  return <>
    <section className="stage3-gates" aria-label="交付门禁">
      <div className="section-heading">
        <h3>交付门禁</h3>
        <span className="muted">{passed} / {delivery.checks.length} 项通过</span>
      </div>
      {!delivery.checks.length ? <p className="muted">当前候选暂无门禁结果。</p> : <ul>
        {delivery.checks.map(check => <li key={check.code}>
          <span className={check.passed ? 'stage3-good' : 'stage3-blocked'}>
            {check.passed ? '通过' : '阻断'}
          </span>
          <div><strong>{gateLabels[check.code.toLowerCase()] ?? check.code}</strong><div>{check.detail}</div></div>
        </li>)}
      </ul>}
    </section>
    <div className="stage3-evidence-grid">
      <section>
        <h3>质量证据</h3>
        {!delivery.quality.length && <p className="muted">当前候选暂无测试或审查证据。</p>}
        {delivery.quality.map(row => <details key={String(row.quality_id)}>
          <summary>{qualityLabels[viewText(row.kind)] ?? viewText(row.kind)} · {stateText(row.result)}
            <small>{viewText(row.created_at)}</small>
          </summary>
          <TextRows record={row} fields={[
            ['summary', '结果摘要'], ['report_path', '报告路径'],
            ['member_id', '成员'], ['agent_id', 'Agent'], ['task_id', '任务'], ['session_id', '会话'],
            ['execution_id', '执行'], ['worktree_id', '工作区'], ['candidate_sha', '候选提交'],
          ]} />
        </details>)}
      </section>
      <section>
        <h3>风险与处置</h3>
        {!delivery.risks.length && <p className="muted">当前候选暂无风险登记。</p>}
        {delivery.risks.map(row => <details key={String(row.risk_id)}>
          <summary>{viewText(row.title)} · {stateText(row.status)}</summary>
          <TextRows record={row} fields={[
            ['bug_id', '关联 Bug'], ['description', '风险说明'], ['mitigation', '缓解措施'], ['reason', '审批理由'],
          ]} />
          <div className="stage-actions">
            {riskActions(delivery, row).map(action => <button key={action.label} disabled={refreshing} onClick={() => choose(action)}>{action.label}</button>)}
          </div>
        </details>)}
      </section>
    </div>
    <div className="stage3-evidence-grid">
      <section>
        <h3>CI 测试报告</h3>
        {(delivery.ci_reports ?? []).map(row => <details key={String(row.run_id)}>
          <summary>{viewText(row.run_id)} · {row.failures === 0 ? '通过' : '失败'}</summary>
          <TextRows record={row} fields={[[ 'total', '用例总数' ], [ 'failures', '失败数量' ], [ 'recorded_at', '登记时间' ]]} />
        </details>)}
      </section>
      <section>
        <h3>审查问题</h3>
        {(delivery.review_issues ?? []).map(row => <details key={String(row.issue_id)}>
          <summary>{viewText(row.title)} · {row.status === 'resolved' ? '已复审' : '待解决'}</summary>
          <TextRows record={row} fields={[[ 'detail', '问题说明' ], [ 'reviewer_member_id', '原审查人' ],
            [ 'execution_id', '发现执行' ], [ 'resolution', '复审结论' ], [ 'resolution_execution_id', '复审执行' ]]} />
          {Array.isArray(row.allowed_actions) && row.allowed_actions.includes('resolve') &&
            <button type="button" disabled={refreshing} onClick={() => choose(resolveReviewIssue(delivery, row))}>登记复审结论</button>}
        </details>)}
      </section>
    </div>
  </>
}

function Candidate({ scope, featureId, id, refresh, changed }: {
  scope: Scope; featureId: string; id: string; refresh: number; changed: () => void
}) {
  const [action, setAction] = useState<Action>()
  const [notice, setNotice] = useState('')
  const detail = useRead<DeliveryDetail>('/api/deliveries/' + encodeURIComponent(id), scope.token, refresh, true)
  const delivery = detail.data
  if (!delivery) return <Feedback error={detail.error} />
  if (delivery.feature_id !== featureId) return <p role="alert" className="error">当前候选不属于所选 Feature。</p>

  function choose(current: Action) {
    setNotice('')
    setAction(current)
  }

  return <section className="detail stage3-candidate" aria-label="交付候选详情">
    <div className="section-heading">
      <div><h3>候选 {viewText(delivery.delivery_id)}</h3>
        <p className="muted">版本 {viewText(delivery.version)} · {stateText(delivery.status)}</p></div>
      <div className="stage-actions">{deliveryActions(delivery).map(current =>
        <button key={current.path} disabled={detail.refreshing} onClick={() => choose(current)}>{current.label}</button>)}</div>
    </div>
    {notice && <p role="status">{notice}</p>}
    {action && !detail.refreshing && <ActionForm key={action.path + action.label} action={action} token={scope.token}
      close={() => setAction(undefined)} done={() => {
        setNotice(action.label + '成功')
        setAction(undefined)
        changed()
      }} />}
    <TextRows record={delivery} fields={[
      ['candidate_sha', '候选提交'], ['base_sha', '基准提交'], ['target_branch', '目标分支'], ['revision_id', '规范修订'],
    ]} />
    <Review delivery={delivery} choose={choose} refreshing={detail.refreshing} />
    <div className="stage3-evidence-grid">
      <section>
        <h3>Git 提交</h3>
        {delivery.commit ? <>
          <TextRows record={delivery.commit} fields={[
            ['subject', '提交说明'], ['authored_at', '提交时间'], ['sha', '哈希'],
          ]} />
          {delivery.commit.files.length > 0 && <ul className="stage3-files" aria-label="修改的文件">
            {delivery.commit.files.map(file => <li key={file}><code>{file}</code></li>)}
          </ul>}
        </> : <p className="muted">当前暂无可读取的 Git 提交详情。</p>}
      </section>
      <section>
        <h3>交付材料</h3>
        <TextRows record={delivery} fields={[
          ['summary', '交付摘要'], ['test_plan', '测试计划'], ['release_notes', '发布说明'], ['rollback_plan', '回滚计划'],
        ]} />
      </section>
    </div>
    <section className="stage3-history">
      <h3>审批与交付记录</h3>
      {!delivery.history.length ? <p className="muted">当前候选暂无操作记录。</p> :
        <ol>{delivery.history.map(row => <li key={String(row.event_id)}>
          <strong>{viewText(row.event_type)}</strong> · {viewText(row.actor_member_id)} · <time>{viewText(row.occurred_at)}</time>
          {eventReason(row.data) && <p>{eventReason(row.data)}</p>}
        </li>)}</ol>}
    </section>
  </section>
}

function Deliveries({ scope, featureId, initialId }: { scope: Scope; featureId: string; initialId?: string }) {
  const [id, setId] = useState(initialId ?? '')
  const [action, setAction] = useState<Action>()
  const [refresh, setRefresh] = useState(0)
  const path = '/api/features/' + encodeURIComponent(featureId)
  const feature = useRead<Row>(path, scope.token, refresh, true)
  const selected = feature.data?.project_id === scope.project ? feature.data : undefined
  const list = useRead<FeatureDeliveries>(selected ? path + '/delivery' : '', scope.token, refresh, true)
  if (!feature.data) return <Feedback error={feature.error} />
  if (!selected) return <p role="alert" className="error">当前 Feature 不在所选项目中。</p>
  if (!list.data) return <Feedback error={list.error} />

  function changed() {
    setRefresh(version => version + 1)
  }

  return <>
    <div className="section-heading">
      <div><h3>{viewText(selected.title)}</h3>
        <p className="muted">{featureId} · {viewText(list.data.repository_id)} · {viewText(list.data.default_branch)}</p></div>
      <div className="stage-actions">
        <button disabled={list.refreshing || feature.refreshing} onClick={() => { setAction(undefined); changed() }}>刷新门禁</button>
        {list.data.allowed_actions.includes('create') && typeof selected.version === 'number' &&
          <button disabled={list.refreshing || feature.refreshing}
            onClick={() => setAction(createDelivery(featureId, Number(selected.version)))}>登记交付候选</button>}
      </div>
    </div>
    {action && <ActionForm action={action} token={scope.token} close={() => setAction(undefined)} done={row => {
      setAction(undefined)
      if (typeof row.delivery_id === 'string') setId(row.delivery_id)
      changed()
    }} />}
    {!list.data.deliveries.length && <p className="muted">此 Feature 暂无交付候选。</p>}
    {list.data.deliveries.length > 0 && <div className="table-wrap">
      <table><thead><tr><th scope="col">候选提交</th><th scope="col">状态</th><th scope="col">目标分支</th><th scope="col">更新于</th></tr></thead>
        <tbody>{list.data.deliveries.map(row => <tr key={String(row.delivery_id)}>
          <td><button type="button" aria-current={id === row.delivery_id}
            onClick={() => { setAction(undefined); setId(String(row.delivery_id)) }}>
            <code>{viewText(row.candidate_sha).slice(0, 12)}</code></button>
            <small className="record-id">{viewText(row.delivery_id)}</small></td>
          <td>{stateText(row.status)}</td><td>{viewText(row.target_branch)}</td>
          <td><time>{viewText(row.updated_at ?? row.created_at)}</time></td>
        </tr>)}</tbody>
      </table>
    </div>}
    {id && <Candidate key={id} scope={scope} featureId={featureId} id={id} refresh={refresh} changed={changed} />}
  </>
}

export function StageThreeDelivery({ scope, initialId }: { scope: Scope; initialId?: string }) {
  const [featureId, setFeatureId] = useState(scope.feature)
  const params = new URLSearchParams({ project_id: scope.project, limit: '100' })
  const features = useRead<Feed>('/api/features?' + params, scope.token)

  return <section className="panel stage3" aria-label="质量与交付">
    <div className="section-heading">
      <h2>质量与交付</h2>
      <form className="stage-actions" onSubmit={event => {
        event.preventDefault()
        setFeatureId(String(new FormData(event.currentTarget).get('feature_id') ?? '').trim())
      }}>
        <label>Feature<input name="feature_id" list="stage3-features" maxLength={64} required defaultValue={featureId} /></label>
        <datalist id="stage3-features">{features.data?.items.map(feature =>
          <option key={String(feature.feature_id)} value={String(feature.feature_id)}>{viewText(feature.title)}</option>)}</datalist>
        <button type="submit">查看交付</button>
      </form>
    </div>
    {featureId ? <Deliveries key={featureId} scope={scope} featureId={featureId}
      initialId={featureId === scope.feature ? initialId : undefined} /> : <p className="muted">选择或输入 Feature ID。</p>}
  </section>
}
