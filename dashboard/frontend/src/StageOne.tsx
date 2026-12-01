import { useEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { api, post } from './api'
import type { Feed, Row, Scope } from './api'
import { createFeature, featureActions, taskActions } from './stageOneActions'
import type { Action, Field } from './stageOneActions'

const countLinks = [
  ['owned_features', '我负责的 Feature', 'features', 'me'],
  ['pending_features', '待接收的 Feature'],
  ['assigned_tasks', '指派给我的任务', 'tasks', 'assigned_to_me'],
  ['delegated_tasks', '我委派的任务', 'tasks', 'delegated_by_me'],
  ['awaiting_verification', '待我验收', 'tasks', 'verify_by_me'],
  ['pending_approvals', '待我审批'],
] as const

const names: Record<string, string> = {
  feature_id: 'Feature', task_id: '任务', description: '描述', title: '标题', status: '状态',
  owner_member_id: '负责人', priority: '优先级', assignee_member_id: '接收成员',
  verifier_member_id: '验收成员', approver_member_id: '审批成员', submitter_member_id: '提交成员', repository_id: '仓库', spec_directory: '规范目录',
  revision_id: '规范修订', current_spec_revision_id: '当前修订', spec_revision_id: '规范修订',
  commit_sha: 'Git 提交', acceptance_criteria: '验收标准', handoff_id: '交接',
  result_version: '结果版本', version: '版本', summary: '摘要', evidence_id: '证据',
  task_type: '任务类型', updated_at: '更新时间', created_at: '创建时间', decision: '决策',
  recipient_member_id: '接收成员', sender_member_id: '交接发起者', reason: '原因',
  approved: '已批准', rejected: '已退回', pending_approval: '待审批', superseded: '已替换',
  implementing: '实施中', validating: '验证中', specifying: '规格编制中',
  pending_acceptance: '待接收', ready_for_delivery: '待交付', delivered: '已交付',
  pending: '待处理', assigned: '已委派', accepted: '已接收', in_progress: '进行中',
  submitted: '已提交', completed: '已完成', rework: '返工', cancelled: '已取消',
  urgent: '紧急', high: '高', normal: '普通', low: '低',
}

export type StageOneView = 'dashboard' | 'features' | 'tasks'
type Destination = { view: StageOneView; filter?: string; id?: string; feature?: string }
type Dashboard = {
  member_id: string
  project_role: string
  counts: Partial<Record<typeof countLinks[number][0], number>>
  updated_at: string
  source_status: Feed['source_status']
}
type Page = Feed & { next_cursor: string | null }

export function useRead<T>(path: string, token: string, refresh = 0, keepPrevious = false): { data?: T; error?: string; refreshing?: boolean } {
  const [result, setResult] = useState<{ path: string; refresh: number; data?: T; error?: string }>()
  useEffect(() => {
    if (!path) return
    const controller = new AbortController()
    api<T>(path, token, { signal: controller.signal })
      .then(data => { if (!controller.signal.aborted) setResult({ path, refresh, data }) })
      .catch((error: Error) => { if (!controller.signal.aborted) setResult({ path, refresh, error: error.message }) })
    return () => controller.abort()
  }, [path, token, refresh])
  if (result?.path === path && result.refresh === refresh) return result
  return keepPrevious && result?.path === path && result.data !== undefined
    ? { data: result.data, refreshing: true } : {}
}

export function sourceText(status: Feed['source_status']) {
  return { live: '实时', cached: '缓存', stale: '已过期' }[status]
}

function stringValue(value: unknown): string {
  if (value === undefined || value === null || value === '') return '—'
  return String(value)
}

function dataLabel(key: string, value: unknown) {
  return key === 'status' || key === 'priority' ? names[String(value)] ?? stringValue(value) : stringValue(value)
}

export function Feedback({ error }: { error?: string }) {
  return error ? <p className="error" role="alert">{error}</p> : <p role="status">正在加载…</p>
}

function Summary({ record }: { record: Row }) {
  return <dl>{Object.entries(record).filter(([field, value]) =>
    names[field] && ['string', 'number'].includes(typeof value)).map(([field, value]) =>
    <div key={field}><dt>{names[field]}</dt><dd>{dataLabel(field, value)}</dd></div>)}</dl>
}

function DialogField({ field }: { field: Field }) {
  const common = { name: field.name, required: field.required, defaultValue: field.initial }
  return <label>{field.label}
    {field.type === 'select' ? <select {...common}>
      {!field.initial && <option value="">请选择</option>}
      {field.options?.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
    </select> : field.type === 'multiline'
      ? <textarea {...common} maxLength={field.max} rows={3} />
      : <input {...common} maxLength={field.max} pattern={field.pattern} />}
  </label>
}

export function ActionForm({ action, token, close, done }: {
  action: Action; token: string; close: () => void; done: (record: Row) => void
}) {
  const request = useRef<AbortController | null>(null)
  const lastRequest = useRef<{ key: string; data: string } | null>(null)
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  useEffect(() => () => request.current?.abort(), [])

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (request.current) return
    const formData = new FormData(event.currentTarget)
    const payload = { ...action.payload }
    for (const field of action.fields) {
      const value = String(formData.get(field.name) ?? '').trim()
      if (field.required && !value) {
        setError(`请填写${field.label}`)
        return
      }
      if (!value) continue
      if (field.name === 'evidence_ids') {
        const evidence = value.split(/[\s,，]+/).filter(Boolean)
        if (evidence.length < 1 || evidence.length > 20 || evidence.some(item => item.length > 64)) {
          setError('请填写 1–20 个证据 ID，每个最多 64 个字符。')
          return
        }
        payload[field.name] = evidence
      } else {
        payload[field.name] = value
      }
    }
    const data = JSON.stringify(payload)
    if (lastRequest.current?.data !== data) lastRequest.current = { data, key: crypto.randomUUID() }
    const controller = new AbortController()
    request.current = controller
    setPending(true)
    setError('')
    try {
      const result = await post<Row>(action.path, token, lastRequest.current.key, payload, controller.signal)
      if (!controller.signal.aborted) done(result)
    } catch (error) {
      if (!controller.signal.aborted) setError((error as Error).message)
    } finally {
      if (!controller.signal.aborted) {
        request.current = null
        setPending(false)
      }
    }
  }

  return <form className="action-form" onSubmit={submit}>
    <h3>{action.label}</h3>
    {action.fields.map(field => <DialogField key={field.name} field={field} />)}
    {error && <p className="error" role="alert">{error}</p>}
    <div className="stage-actions">
      <button type="submit" disabled={pending}>{pending ? '正在提交…' : '确认'}</button>
      <button type="button" onClick={close} disabled={pending}>取消</button>
    </div>
  </form>
}

function Workbench({ dashboard, open }: { dashboard: Dashboard; open: (destination: Destination) => void }) {
  return <section className="panel">
    <h2>工作台</h2>
    <p className="muted">{dashboard.member_id} · {sourceText(dashboard.source_status)} · <time>{dashboard.updated_at}</time></p>
    <div className="workbench-grid">
      {countLinks.map(([key, label, view, filter]) => {
        const content = <><strong>{dashboard.counts[key] ?? '—'}</strong><span>{label}</span></>
        return view ? <button key={key} className="workbench-card" onClick={() => open({ view, filter })}>{content}</button>
          : <div key={key} className="workbench-card">{content}</div>
      })}
    </div>
  </section>
}

function Entries({ scope, destination, dashboard, open, openSpec, openDelivery, refresh, changed }: {
  scope: Scope; destination: Destination; dashboard: Dashboard; open: (destination: Destination) => void
  openSpec: (feature: string, revision: string) => void; openDelivery: (feature: string) => void
  refresh: number; changed: () => void
}) {
  const { view, filter = '', id = '', feature = '' } = destination
  const [cursorHistory, setCursorHistory] = useState<string[]>([])
  const [action, setAction] = useState<Action>()
  const [notice, setNotice] = useState('')
  const features = view === 'features'
  const params = new URLSearchParams({ project_id: scope.project })
  if (filter) params.set(features ? 'owner_member_id' : 'view', filter)
  if (!features && feature) params.set('feature_id', feature)
  const cursor = cursorHistory.at(-1)
  if (cursor) params.set('cursor', cursor)
  const list = useRead<Page>(`/api/${view}?${params}`, scope.token, refresh)
  const detail = useRead<Row>(id ? `/api/${view}/${encodeURIComponent(id)}` : '', scope.token, refresh)
  const record = detail.data
  const allowed = new Set<string>(Array.isArray(record?.allowed_actions) ? record.allowed_actions : [])
  const revision = (record?.current_revision ?? {}) as Row
  const handoff = (record?.handoff ?? {}) as Row
  const evidence = Array.isArray(record?.evidence) ? record.evidence as Row[] : []
  const results = Array.isArray(record?.results) ? record.results as Row[] : []
  const actions = record ? (features ? featureActions(record, allowed, revision) : taskActions(record, allowed, handoff)) : []

  function completed(result: Row) {
    setNotice(`${action?.label}成功`)
    setAction(undefined)
    changed()
    if (!id && result.feature_id) open({ ...destination, id: String(result.feature_id) })
  }

  return <section className="panel">
    <div className="section-heading">
      <div><h2>{features ? 'Feature' : '任务'}</h2>
        {list.data && <p className="muted">{sourceText(list.data.source_status)} · <time>{list.data.updated_at}</time></p>}</div>
      <div className="stage-actions">
        <label>列表范围<select value={filter} onChange={event => open({ view, feature, filter: event.target.value })}>
          <option value="">全部</option>
          {features ? <option value="me">我负责的</option> : <>
            <option value="assigned_to_me">指派给我</option>
            <option value="delegated_by_me">由我委派</option>
            <option value="verify_by_me">由我验收</option>
          </>}
        </select></label>
        {feature && <button onClick={() => open({ view, filter })}>清除 Feature 筛选</button>}
        <button onClick={() => { setAction(undefined); changed() }}>刷新</button>
        {features && dashboard.project_role === 'project_owner' && <button
          onClick={() => { open({ ...destination, id: undefined }); setNotice(''); setAction(createFeature(scope.project)) }}>创建 Feature</button>}
      </div>
    </div>
    {feature && <p className="muted">Feature {feature}</p>}
    {notice && <p role="status">{notice}</p>}
    {!id && action && <ActionForm key={action.label} action={action} token={scope.token}
      close={() => setAction(undefined)} done={completed} />}
    {!list.data && <Feedback error={list.error} />}
    {list.data?.items.length === 0 && <p className="muted">当前范围暂无记录。</p>}
    {!!list.data?.items.length && <div className="table-wrap"><table>
      <thead><tr><th scope="col">标题</th><th scope="col">状态</th>
        <th scope="col">{features ? '负责人' : '接收成员'}</th><th scope="col">更新时间</th></tr></thead>
      <tbody>{list.data.items.map(row => {
        const itemId = String(features ? row.feature_id : row.task_id)
        return <tr key={itemId}>
          <td><button aria-current={itemId === id} onClick={() => {
            setAction(undefined)
            setNotice('')
            open({ ...destination, id: itemId })
          }}>{String(row.title ?? itemId)}</button><small className="record-id">{itemId}</small></td>
          <td>{dataLabel('status', row.status)}</td>
          <td>{stringValue(features ? row.owner_member_id : row.assignee_member_id)}</td>
          <td>{stringValue(row.updated_at)}</td>
        </tr>
      })}</tbody>
    </table></div>}
    {(cursorHistory.length > 0 || list.data?.next_cursor) && <div className="stage-actions pager">
      <button disabled={!cursorHistory.length} onClick={() => setCursorHistory(history => history.slice(0, -1))}>上一页</button>
      <span>第 {cursorHistory.length + 1} 页</span>
      <button disabled={!list.data?.next_cursor} onClick={() => {
        const next = list.data?.next_cursor
        if (next) setCursorHistory(history => [...history, next])
      }}>下一页</button>
    </div>}
    {id && <section className="detail" aria-label={features ? 'Feature 详情' : '任务详情'}>
      <h3>{String(record?.title ?? id)}</h3>
      {!record && <Feedback error={detail.error} />}
      {record && <>
        <Summary record={record} />
        {!!features && !!revision.revision_id && <><h3>当前规范修订</h3><Summary record={revision} /></>}
        {!features && !!handoff.handoff_id && <><h3>交接</h3><Summary record={handoff} /></>}
        {!features && !!evidence.length && <><h3>Git 证据</h3><ul>{evidence.map(item =>
          <li key={String(item.evidence_id)}><Summary record={item} /></li>)}</ul></>}
        {!features && !!results.length && <><h3>任务结果</h3><ul>{results.map(item =>
          <li key={String(item.result_version)}><Summary record={item} /></li>)}</ul></>}
        <div className="stage-actions">
          {features && <button onClick={() => open({ view: 'tasks', feature: id })}>查看关联任务</button>}
          {features && <button onClick={() => openDelivery(id)}>查看交付与门禁</button>}
          {features && !!revision.revision_id && <button
            onClick={() => openSpec(id, String(revision.revision_id))}>查看规范一致性</button>}
          {!features && !!record.feature_id && <button
            onClick={() => open({ view: 'features', id: String(record.feature_id) })}>查看所属 Feature</button>}
          {actions.map(current => <button key={current.label}
            onClick={() => { setNotice(''); setAction(current) }}>{current.label}</button>)}
        </div>
        {action && <ActionForm key={action.label} action={action} token={scope.token}
          close={() => setAction(undefined)} done={completed} />}
      </>}
    </section>}
  </section>
}

export function StageOne({ scope, destination, open, openSpec, openDelivery }: {
  scope: Scope; destination: Destination; open: (destination: Destination) => void
  openSpec: (feature: string, revision: string) => void
  openDelivery: (feature: string) => void
}) {
  const [refresh, setRefresh] = useState(0)
  const params = new URLSearchParams({ project_id: scope.project })
  const dashboard = useRead<Dashboard>('/api/dashboard/me?' + params, scope.token,
    destination.view === 'dashboard' ? refresh : 0)
  if (!dashboard.data) return <section className="panel"><Feedback error={dashboard.error} /></section>
  if (destination.view === 'dashboard') return <Workbench dashboard={dashboard.data} open={open} />
  return <Entries key={`${destination.view}:${destination.filter ?? ''}:${destination.feature ?? ''}`}
    scope={scope} destination={destination} dashboard={dashboard.data} open={open} openSpec={openSpec} openDelivery={openDelivery}
    refresh={refresh} changed={() => setRefresh(value => value + 1)} />
}
