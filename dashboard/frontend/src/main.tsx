import { useEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { createRoot } from 'react-dom/client'
import { api } from './api'
import type { Feed, Report, Row, Scope } from './api'
import { StageOne } from './StageOne'
import type { StageOneView } from './StageOne'
import { StageThreeDelivery } from './StageThreeDelivery'
import { StageThreeOperations } from './StageThreeOperations'
import './style.css'

const views = {
  issues: { label: 'Bug 中心', id: 'bug_id', fields: ['title', 'status', 'severity', 'updated_at'], timeline: true },
  handoffs: { label: '交接', id: 'handoff_id', fields: ['task_id', 'recipient_member_id', 'status', 'reason', 'source_status'], timeline: true },
  sessions: { label: '会话与恢复', id: 'session_id', fields: ['agent_id', 'task_id', 'status', 'updated_at'], timeline: true },
  executions: { label: '执行记录', id: 'execution_id', fields: ['task_id', 'agent_id', 'status', 'attempt'], timeline: true },
  nodes: { label: '节点状态', id: 'node_id', fields: ['member_id', 'status', 'last_heartbeat_at', 'source_status'], timeline: false },
  retries: { label: '调度与重试', id: 'retry_id', fields: ['task_id', 'status', 'next_run_at'], timeline: false },
} as const
type View = keyof typeof views
type Detail = { record: Row; timeline?: Feed }

const labels: Record<string, string> = {
  title: '标题', status: '状态', severity: '严重性', updated_at: '更新时间',
  task_id: '任务', recipient_member_id: '接收成员', agent_id: 'Agent', member_id: '成员',
  attempt: '执行尝试', last_heartbeat_at: '最后心跳', next_run_at: '下次运行',
  source_status: '数据状态', reason: '原因', root_cause: '根因分析', fix_summary: '修复摘要', commit_sha: '提交哈希',
  developer_tests: '开发测试', retest_summary: '复测说明', rejection_reason: '打回原因',
  iteration_number: '轮次', evidence_type: '证据类型',
}

const sourceStatus = { live: '实时', cached: '缓存', stale: '已过期' }

function displayField(key: string, value: unknown): string {
  return key === 'source_status' && typeof value === 'string' && value in sourceStatus
    ? sourceStatus[value as keyof typeof sourceStatus]
    : display(value)
}

function display(value: unknown): string {
  if (value === undefined || value === null || value === '') return '—'
  return typeof value === 'object' ? JSON.stringify(value) : String(value)
}

function FeedStatus({ feed }: { feed: Feed }) {
  return <p className="muted">{sourceStatus[feed.source_status]} · <time>{feed.updated_at}</time></p>
}

function Fields({ record }: { record: Row }) {
  const fields = Object.entries(record).filter(([key, value]) =>
    !['iterations', 'evidence', 'allowed_actions'].includes(key) &&
    value !== null && typeof value !== 'object')
  return <dl>{fields.map(([key, value]) => <div key={key}>
    <dt>{labels[key] ?? key}</dt><dd>{displayField(key, value)}</dd>
  </div>)}</dl>
}

function Records({ view, scope, initialRecord }: { view: View; scope: Scope; initialRecord?: Row }) {
  const [feed, setFeed] = useState<Feed>()
  const [detail, setDetail] = useState<Detail>()
  const [activeId, setActiveId] = useState('')
  const [error, setError] = useState('')
  const [detailError, setDetailError] = useState('')
  const [loading, setLoading] = useState(true)
  const [refresh, setRefresh] = useState(0)
  const detailRequest = useRef<AbortController | null>(null)
  const viewConfig = views[view]

  useEffect(() => {
    const controller = new AbortController()
    const params = new URLSearchParams({ project_id: scope.project, limit: '20' })
    api<Feed>(`/api/${view}?${params}`, scope.token, { signal: controller.signal })
      .then(setFeed)
      .catch((error: Error) => { if (!controller.signal.aborted) setError(error.message) })
      .finally(() => { if (!controller.signal.aborted) setLoading(false) })
    return () => {
      controller.abort()
      detailRequest.current?.abort()
    }
  }, [scope, view, refresh])

  useEffect(() => {
    if (initialRecord) void select(initialRecord)
  }, [initialRecord])

  async function select(record: Row) {
    detailRequest.current?.abort()
    const controller = new AbortController()
    detailRequest.current = controller
    const id = String(record[viewConfig.id])
    setActiveId(id)
    setDetail(undefined)
    setDetailError('')
    try {
      const path = `/api/${view}/${encodeURIComponent(id)}`
      const [current, timeline] = await Promise.all([
        view === 'issues' ? api<Row>(path, scope.token, { signal: controller.signal }) : record,
        viewConfig.timeline ? api<Feed>(path + '/timeline', scope.token, { signal: controller.signal }) : undefined,
      ])
      if (!controller.signal.aborted) setDetail({ record: current, timeline })
    } catch (error) {
      if (!controller.signal.aborted) setDetailError((error as Error).message)
    }
  }

  const iterations = Array.isArray(detail?.record.iterations) ? detail.record.iterations as Row[] : []
  const evidence = Array.isArray(detail?.record.evidence) ? detail.record.evidence as Row[] : []

  return <section className="panel">
    <div className="section-heading">
      <div><h2>{viewConfig.label}</h2>{feed && <FeedStatus feed={feed} />}</div>
      <button onClick={() => {
        setFeed(undefined)
        setDetail(undefined)
        setActiveId('')
        setError('')
        setLoading(true)
        setRefresh(refresh + 1)
      }}>刷新</button>
    </div>
    {loading && <p role="status">正在加载…</p>}
    {error && <p className="error" role="alert">{error}</p>}
    {feed?.items.length === 0 && <p className="muted">此项目暂无记录。</p>}
    {!!feed?.items.length && <div className="table-wrap"><table>
      <thead><tr><th scope="col">编号</th>{viewConfig.fields.map(field =>
        <th key={field} scope="col">{labels[field]}</th>)}</tr></thead>
      <tbody>{feed.items.map(record => {
        const id = display(record[viewConfig.id])
        return <tr key={id}>
          <td><button className="text-button" aria-current={activeId === id} onClick={() => void select(record)}>{id}</button></td>
          {viewConfig.fields.map(field => <td key={field}>{displayField(field, record[field])}</td>)}
        </tr>
      })}</tbody>
    </table></div>}
    {activeId && <section className="detail" aria-label="记录详情">
      <h3>{activeId}</h3>
      {!detail && !detailError && <p role="status">正在加载详情…</p>}
      {detailError && <p className="error" role="alert">{detailError}</p>}
      {detail && <>
        <Fields record={detail.record} />
        {view === 'issues' && <>
          <h3>修复轮次</h3>
          {iterations.length ? <ol>{iterations.map((row, index) =>
            <li key={display(row.iteration_id ?? index)}><Fields record={row} /></li>)}</ol> : <p className="muted">暂无修复轮次。</p>}
          <h3>证据</h3>
          {evidence.length ? <ul>{evidence.map((row, index) =>
            <li key={display(row.evidence_id ?? index)}><Fields record={row} /></li>)}</ul> : <p className="muted">暂无证据。</p>}
        </>}
        {detail.timeline && <>
          <h3>时间线</h3>
          <FeedStatus feed={detail.timeline} />
          {detail.timeline.items.length ? <ol>{detail.timeline.items.map((event, index) =>
            <li key={`${display(event.id)}-${index}`}><strong>{display(event.source)}</strong> · {display(event.status)}
              <br /><time>{display(event.occurred_at)}</time></li>)}</ol> : <p className="muted">暂无时间线事件。</p>}
        </>}
      </>}
    </section>}
  </section>
}

function SpecAnalysis({ scope, initialRevision = '' }: { scope: Scope; initialRevision?: string }) {
  const [revision, setRevision] = useState(initialRevision)
  const [report, setReport] = useState<Report>()
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  const request = useRef<AbortController | null>(null)

  useEffect(() => () => request.current?.abort(), [])

  async function load(create: boolean) {
    request.current?.abort()
    const controller = new AbortController()
    request.current = controller
    setPending(true)
    setError('')
    setReport(undefined)
    const revisionId = revision.trim()
    const path = `/api/features/${encodeURIComponent(scope.feature)}/spec-analysis`
    const query = !create && revisionId ? '?' + new URLSearchParams({ revision_id: revisionId }) : ''
    const options = create ? {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ revision_id: revisionId }),
    } : {}
    try {
      const current = await api<Report>(path + query, scope.token, { ...options, signal: controller.signal })
      if (!controller.signal.aborted) setReport(current)
    } catch (error) {
      if (!controller.signal.aborted) setError((error as Error).message)
    } finally {
      if (!controller.signal.aborted) setPending(false)
    }
  }

  return <section className="panel">
    <h2>规范一致性</h2>
    {!scope.feature ? <p className="muted">输入 Feature ID 并应用范围后可查询报告。</p> : <form
      className="analysis-form"
      onSubmit={event => { event.preventDefault(); void load(false) }}>
      <label>规范修订 ID<input value={revision} maxLength={64} onChange={event => setRevision(event.target.value)}
        placeholder="留空时读取当前批准修订" /></label>
      <button type="submit" disabled={pending}>查询报告</button>
      <button type="button" disabled={pending || !revision.trim()} onClick={() => void load(true)}>生成报告</button>
    </form>}
    {pending && <p role="status">正在读取中心 API…</p>}
    {error && <p className="error" role="alert">{error}</p>}
    {report && <div className="detail">
      <h3>{report.status === 'blocked' ? '存在阻断项' : '通过'} · {report.finding_count} 项发现</h3>
      <p className="muted">{report.revision_id} · {report.revision_status} · <time>{report.analyzed_at}</time></p>
      <p className="code">{report.commit_sha}</p>
      <ul>{report.findings.map((finding, index) =>
        <li key={`${finding.rule_id}-${index}`}>
          <strong>{finding.rule_id}</strong> · {finding.message} {finding.blocking && '（阻断）'}
          <br /><small>{finding.file_path}:{finding.line_number} {finding.task_id}</small>
        </li>)}</ul>
    </div>}
  </section>
}

function App() {
  const [scope, setScope] = useState<Scope>()
  const [scopeVersion, setScopeVersion] = useState(0)
  const [active, setActive] = useState<View | 'spec' | 'delivery' | 'operations' | StageOneView>('dashboard')
  const [stageOne, setStageOne] = useState<{ view: StageOneView; filter?: string; id?: string; feature?: string }>({ view: 'dashboard' })
  const [specSelection, setSpecSelection] = useState<{ feature: string; revision: string }>()
  const [deliverySelection, setDeliverySelection] = useState<{ feature: string; id?: string }>()
  const [recordSelection, setRecordSelection] = useState<Row>()

  function openStageOne(destination: typeof stageOne) {
    setStageOne(destination)
    setActive(destination.view)
  }

  function openDelivery(feature: string, id?: string) {
    setDeliverySelection({ feature, id })
    setActive('delivery')
  }

  function openOperation(record: Row) {
    const id = String(record.id)
    if (record.type === 'feature') openStageOne({ view: 'features', id })
    if (record.type === 'task') openStageOne({ view: 'tasks', id })
    if (record.type === 'bug') {
      setRecordSelection({ bug_id: id })
      setActive('issues')
    }
    if (record.type === 'delivery' && typeof record.feature_id === 'string') openDelivery(record.feature_id, id)
  }

  function apply(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const fields = new FormData(event.currentTarget)
    setScope({
      project: String(fields.get('project')).trim(),
      feature: String(fields.get('feature')).trim(),
      token: String(fields.get('token')).trim(),
    })
    setScopeVersion(version => version + 1)
    openStageOne({ view: 'dashboard' })
    setSpecSelection(undefined)
    setDeliverySelection(undefined)
    setRecordSelection(undefined)
  }

  return <main>
    <header><h1>协作管理台</h1></header>
    <form className="scope" onSubmit={apply}>
      <label>项目 ID<input name="project" maxLength={64} required /></label>
      <label>Feature ID<input name="feature" maxLength={64} /></label>
      <label>成员访问令牌<input name="token" type="password" autoComplete="off" required /></label>
      <button type="submit">应用范围</button>
    </form>
    <nav aria-label="协作数据">
      {([['dashboard', '工作台'], ['features', 'Feature'], ['tasks', '任务']] as const).map(([view, label]) =>
        <button key={view} aria-current={active === view} onClick={() => openStageOne({ view })}>{label}</button>)}
      {Object.entries(views).map(([view, { label }]) => <button key={view} aria-current={active === view}
        onClick={() => { setRecordSelection(undefined); setActive(view as View) }}>{label}</button>)}
      <button aria-current={active === 'spec'} onClick={() => { setSpecSelection(undefined); setActive('spec') }}>规范一致性</button>
      <button aria-current={active === 'delivery'} onClick={() => openDelivery(scope?.feature ?? '')}>质量与交付</button>
      <button aria-current={active === 'operations'} onClick={() => setActive('operations')}>项目运营</button>
    </nav>
    {!scope?.project || !scope.token ? <p className="muted">输入项目 ID 和成员令牌以读取授权记录。</p> :
      active === 'spec' ? <SpecAnalysis key={`${scopeVersion}-${specSelection?.revision ?? ''}`}
        scope={specSelection ? { ...scope, feature: specSelection.feature } : scope}
        initialRevision={specSelection?.revision} /> :
        active === 'delivery' ? <StageThreeDelivery
          key={`${scopeVersion}-${deliverySelection?.feature ?? ''}-${deliverySelection?.id ?? ''}`}
          scope={{ ...scope, feature: deliverySelection?.feature ?? scope.feature }} initialId={deliverySelection?.id} /> :
        active === 'operations' ? <StageThreeOperations key={scopeVersion} scope={scope} open={openOperation} /> :
        active === 'dashboard' || active === 'features' || active === 'tasks'
          ? <StageOne key={scopeVersion} scope={scope} destination={stageOne} open={openStageOne}
              openSpec={(feature, revision) => { setSpecSelection({ feature, revision }); setActive('spec') }}
              openDelivery={openDelivery} />
          : <Records key={`${scopeVersion}-${active}`} view={active} scope={scope} initialRecord={recordSelection} />}
  </main>
}

createRoot(document.getElementById('root')!).render(<App />)
