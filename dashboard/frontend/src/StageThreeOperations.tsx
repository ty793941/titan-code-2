import { useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { api, post } from './api'
import type { Feed, Row, Scope } from './api'
import { Feedback, sourceText, useRead } from './StageOne'

type DataSource = Pick<Feed, 'source_status' | 'updated_at'>
type Activity = Row & {
  id: string
  type: string
  title: string
  status: string
  occurred_at: string | null
}
type Operations = DataSource & {
  metrics: Row
  nodes: Activity[]
  agents: Activity[]
  notifications: Activity[]
  audit: Activity[]
  search: Activity[]
}
type Answer = DataSource & { answer: string; items: Activity[] }

const types: Record<string, string> = {
  feature: 'Feature', task: '任务', bug: 'Bug', delivery: '交付', execution: '执行',
  node: '执行节点', agent: 'Agent', handoff: '交接', repository: '仓库', risk: '风险',
}
const statuses: Record<string, string> = {
  online: '在线', offline: '离线', active: '启用', disabled: '已停用', running: '执行中',
  idle: '空闲', busy: '工作中', ready: '就绪', stale: '已过期', expired: '已过期',
  assigned: '已分派', blocked: '已阻塞', pending: '待处理', implementing: '开发中',
  OPEN: '待处理', READY_FOR_RETEST: '待复测', pending_approval: '待审批',
  succeeded: '成功', failed: '失败', delivered: '已交付',
}

function Updated({ data }: { data: DataSource }) {
  return <p className="muted">{sourceText(data.source_status)} · <time>{data.updated_at}</time></p>
}

function Activities({ rows, empty, open, action }: {
  rows: Activity[]; empty: string; open?: (record: Activity) => void; action?: (record: Activity) => ReactNode
}) {
  if (!rows.length) return <p className="muted">{empty}</p>
  return <div className="table-wrap">
    <table className="operations-table">
      <thead><tr><th scope="col">记录</th><th scope="col">状态</th><th scope="col">成员</th><th scope="col">时间</th>
        {action && <th scope="col">处理</th>}</tr></thead>
      <tbody>{rows.map(row => {
        const canOpen = open && (['feature', 'task', 'bug'].includes(row.type)
          || (row.type === 'delivery' && typeof row.feature_id === 'string'))
        const record = typeof row.entity_id === 'string' ? { ...row, id: row.entity_id } : row
        return <tr key={row.type + ':' + row.id}>
          <td>{canOpen ? <button type="button" onClick={() => open(record)}>{row.title || row.id}</button> :
            <span>{row.title || row.id}</span>}
            <small className="record-id">{types[row.type] ?? row.type} · {row.id}</small></td>
          <td>{statuses[row.status] ?? row.status ?? '—'}
            {row.source_status === 'stale' && <small className="record-id">数据已过期</small>}</td>
          <td>{String(row.actor_member_id ?? row.member_id ?? '—')}</td>
          <td><time>{row.occurred_at ?? '—'}</time></td>
          {action && <td>{action(row)}</td>}
        </tr>
      })}</tbody>
    </table>
  </div>
}

const metrics = [
  ['features', 'Feature'], ['pending_tasks', '待完成任务'], ['blocked_tasks', '阻塞任务'],
  ['active_nodes', '在线节点'], ['active_agents', '活跃 Agent'], ['finished_executions', '已结束执行'],
  ['failed_executions', '失败执行'], ['execution_failure_rate', '执行失败率'],
  ['average_execution_seconds', '平均执行用时'], ['model_input_tokens', '已记录输入 Token'],
  ['model_output_tokens', '已记录输出 Token'], ['estimated_cost_usd', '已记录估算费用'],
  ['cost_status', '费用数据覆盖'],
] as const

type Team = { team_id: string; name: string; version: number; members: { member_id: string; display_name: string }[] }

function Teams({ prefix, token, refresh }: { prefix: string; token: string; refresh: number }) {
  const [changes, setChanges] = useState(0)
  const [selected, setSelected] = useState<Team>()
  const [error, setError] = useState('')
  const [saving, setSaving] = useState(false)
  const path = prefix + '/teams'
  const result = useRead<{ items: Team[]; allowed_actions: string[] }>(path, token, refresh + changes)
  const canManage = result.data?.allowed_actions.includes('create')

  async function save(form: HTMLFormElement) {
    const data = new FormData(form)
    const name = String(data.get('name')).trim()
    const body = selected ? { name, version: selected.version, member_ids: String(data.get('members'))
      .split(',').map(member => member.trim()).filter(Boolean) } : { name }
    setError('')
    setSaving(true)
    try {
      await post(selected ? path + '/' + encodeURIComponent(selected.team_id) : path, token, crypto.randomUUID(), body)
      setSelected(undefined)
      form.reset()
      setChanges(value => value + 1)
    } catch (failure) {
      setError((failure as Error).message)
    } finally {
      setSaving(false)
    }
  }

  return <section className="stage3-query-result">
    <h3>项目团队</h3>
    {!result.data && <Feedback error={result.error} />}
    {result.data?.items.length === 0 && <p className="muted">当前项目暂无团队。</p>}
    {result.data?.items.map(team => <div className="stage-actions" key={team.team_id}>
      <strong>{team.name}</strong>
      <span>{team.members.map(member => member.display_name).join('、') || '暂无成员'}</span>
      {canManage && <button type="button" disabled={saving} onClick={() => setSelected(team)}>编辑团队</button>}
    </div>)}
    {canManage && <form className="stage-actions" key={selected?.team_id ?? 'create'} onSubmit={event => {
      event.preventDefault()
      void save(event.currentTarget)
    }}>
      <label>团队名称<input name="name" maxLength={120} required defaultValue={selected?.name} /></label>
      {selected && <label>成员 ID（逗号分隔）<input name="members"
        defaultValue={selected.members.map(member => member.member_id).join(', ')} /></label>}
      <button type="submit" disabled={saving}>{selected ? '保存团队' : '创建团队'}</button>
      {selected && <button type="button" disabled={saving} onClick={() => setSelected(undefined)}>取消</button>}
    </form>}
    {error && <p role="alert" className="error">{error}</p>}
  </section>
}

function metricText(key: string, value: unknown): string {
  if (key === 'cost_status') return value === 'available' ? '全部' : value === 'partial' ? '部分' : '暂无'
  if (typeof value !== 'number') return '—'
  if (key === 'execution_failure_rate') return new Intl.NumberFormat('zh-CN', { style: 'percent', maximumFractionDigits: 1 }).format(value)
  if (key === 'average_execution_seconds') return Math.round(value).toLocaleString('zh-CN') + ' 秒'
  if (key === 'estimated_cost_usd') return new Intl.NumberFormat('zh-CN', {
    style: 'currency', currency: 'USD', maximumFractionDigits: 10,
  }).format(value)
  return value.toLocaleString('zh-CN')
}

export function StageThreeOperations({ scope, open }: { scope: Scope; open: (record: Activity) => void }) {
  const [query, setQuery] = useState('')
  const [question, setQuestion] = useState('')
  const [refresh, setRefresh] = useState(0)
  const [askCount, setAskCount] = useState(0)
  const [unreadOnly, setUnreadOnly] = useState(false)
  const [marking, setMarking] = useState('')
  const [markError, setMarkError] = useState('')
  const [notice, setNotice] = useState('')
  const pending = useRef<AbortController | null>(null)
  const keys = useRef(new Map<string, string>())
  useEffect(() => () => pending.current?.abort(), [])
  const prefix = '/api/projects/' + encodeURIComponent(scope.project)
  const params = new URLSearchParams({ limit: '20' })
  if (query) params.set('q', query)
  if (unreadOnly) params.set('unread_only', 'true')
  const overview = useRead<Operations>(prefix + '/operations?' + params, scope.token, refresh)
  const assistant = useRead<Answer>(question ? prefix + '/assistant?' + new URLSearchParams({ question }) : '',
    scope.token, askCount)

  async function markRead(id: string) {
    if (pending.current) return
    const controller = new AbortController()
    const key = keys.current.get(id) ?? crypto.randomUUID()
    pending.current = controller
    keys.current.set(id, key)
    setMarking(id)
    setMarkError('')
    try {
      await api(prefix + '/operations/notifications/' + encodeURIComponent(id) + '/read', scope.token, {
        method: 'POST', headers: { 'Idempotency-Key': key }, signal: controller.signal,
      })
      if (!controller.signal.aborted) { setNotice('通知已标为已读'); setRefresh(value => value + 1) }
    } catch (error) {
      if (!controller.signal.aborted) setMarkError((error as Error).message)
    } finally {
      if (!controller.signal.aborted) {
        pending.current = null
        setMarking('')
      }
    }
  }

  return <section className="panel stage3" aria-label="项目运营">
    <div className="section-heading">
      <div><h2>项目运营</h2>{overview.data && <Updated data={overview.data} />}</div>
      <button type="button" onClick={() => setRefresh(value => value + 1)}>刷新数据</button>
    </div>
    <div className="stage3-evidence-grid stage3-queries">
      <section>
        <h3>项目搜索</h3>
        <form className="stage-actions" onSubmit={event => {
          event.preventDefault()
          setQuery(String(new FormData(event.currentTarget).get('query') ?? '').trim())
        }}>
          <label>关键词<input name="query" maxLength={120} type="search" /></label>
          <button type="submit">搜索</button>
        </form>
      </section>
      <section>
        <h3>项目问答</h3>
        <form className="stage-actions" onSubmit={event => {
          event.preventDefault()
          const input = String(new FormData(event.currentTarget).get('question') ?? '').trim()
          if (input) { setQuestion(input); setAskCount(value => value + 1) }
        }}>
          <label>问题<input name="question" placeholder="哪些任务在等待复测？" maxLength={200} required /></label>
          <button type="submit">查询</button>
        </form>
      </section>
    </div>
    {notice && <p role="status">{notice}</p>}
    {question && <section className="stage3-query-result" aria-label="项目问答结果">
      {!assistant.data ? <Feedback error={assistant.error} /> : <>
        <p role="status">{assistant.data.answer}</p><Updated data={assistant.data} />
        {assistant.data.items.length > 0 && <Activities rows={assistant.data.items} empty="暂无关联记录。" open={open} />}
      </>}
    </section>}
    {!overview.data ? <Feedback error={overview.error} /> : <>
      <Teams prefix={prefix} token={scope.token} refresh={refresh} />
      {query && <section className="stage3-query-result" aria-label="项目搜索结果">
        <h3>搜索结果</h3><Activities rows={overview.data.search} empty="当前项目暂无匹配记录。" open={open} />
      </section>}
      <div className="workbench-grid">
        {metrics.map(([key, label]) => <div className="workbench-card" key={key}>
          <strong>{metricText(key, overview.data?.metrics[key])}</strong><span>{label}</span>
        </div>)}
      </div>
      <div className="stage3-evidence-grid stage3-operations-data">
        <section>
          <div className="section-heading">
            <h3>通知</h3>
            <label className="stage3-checkbox"><input type="checkbox" checked={unreadOnly}
              onChange={event => setUnreadOnly(event.target.checked)} />只看未读</label>
          </div>
          {markError && <p className="error" role="alert">{markError}</p>}
          <Activities rows={overview.data.notifications} empty="当前范围暂无通知。" open={open}
            action={row => row.read_at ? '已读' : <button type="button" disabled={!!marking}
              onClick={() => void markRead(row.id)}>{marking === row.id ? '正在更新…' : '标为已读'}</button>} />
        </section>
        <section><h3>审计</h3><Activities rows={overview.data.audit} empty="当前范围暂无可查看的审计记录。" /></section>
        <section><h3>节点</h3><Activities rows={overview.data.nodes} empty="暂无节点。" /></section>
        <section><h3>Agent</h3><Activities rows={overview.data.agents} empty="暂无 Agent。" /></section>
      </div>
    </>}
  </section>
}
