export type Row = Record<string, unknown>
export type Feed = { items: Row[]; updated_at: string; source_status: 'live' | 'cached' | 'stale' }
export type Finding = {
  rule_id: string
  severity: string
  file_path: string
  line_number: number
  task_id: string
  message: string
  blocking: boolean
}
export type Report = {
  report_id: string
  revision_id: string
  revision_status: string
  commit_sha: string
  status: 'passed' | 'blocked'
  finding_count: number
  analyzed_at: string
  findings: Finding[]
}

export async function api<T>(path: string, token: string, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers)
  headers.set('Authorization', `Bearer ${token}`)
  headers.set('Accept', 'application/json')
  const response = await fetch(path, { ...init, cache: 'no-store', headers })
  if (!response.ok) {
    const payload = await response.json().catch(() => null)
    const message = payload?.detail?.message || payload?.message
    throw new Error(typeof message === 'string' ? message : `中心 API 返回 HTTP ${response.status}`)
  }
  return response.json() as Promise<T>
}

export type Scope = { project: string; feature: string; token: string }

export async function post<T>(path: string, token: string, key: string, body: Row, signal?: AbortSignal): Promise<T> {
  return api<T>(path, token, { method: 'POST', headers: {
    'Content-Type': 'application/json', 'Idempotency-Key': key,
  }, body: JSON.stringify(body), signal })
}
