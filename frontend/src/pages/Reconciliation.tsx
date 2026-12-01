import { useState, type FormEvent } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api, type ReconException, type ReconExceptionStatus, type ReconRecord } from '../api'
import { useAuth } from '../auth'
import { Badge, Button, Card, ErrorBanner, Field, PageHeader, Pager, Stat, Table, inputClass } from '../components/ui'
import { dateTime, money } from '../format'
import { useLoad } from '../useLoad'

const statusTone: Record<ReconRecord['matchStatus'], 'green' | 'teal' | 'amber' | 'red' | 'slate'> = {
  MATCHED: 'green',
  MATCHED_BY_ATTRIBUTES: 'teal',
  DISCREPANCY: 'amber',
  DUPLICATE: 'amber',
  UNMATCHED: 'red',
}

const severityTone = { HIGH: 'red', MEDIUM: 'amber', LOW: 'slate' } as const
const exceptionTone = { OPEN: 'red', INVESTIGATING: 'amber', RESOLVED: 'green', DISMISSED: 'slate' } as const

export function Reconciliation() {
  const { hasRole } = useAuth()
  const [params, setParams] = useSearchParams()
  const selected = params.get('run')
  const [page, setPage] = useState(0)
  const runs = useLoad(() => api.reconRuns(page), [page])

  return (
    <>
      <PageHeader
        title="Reconciliation"
        description="Compare a synthetic external statement (CSV) with the ledger. Matching is deterministic, internal records come from one database snapshot, and reconciliation never edits financial records: findings are resolved by people."
      />
      {hasRole('OPERATOR') && (
        <NewRun
          onDone={(id) => {
            runs.reload()
            setParams({ run: id })
          }}
        />
      )}
      {selected && <RunDetail id={selected} canAct={hasRole('OPERATOR')} />}
      <Card title="Run history" className="mt-4">
        <ErrorBanner error={runs.error} />
        {runs.data && (
          <>
            <Table head={['Run', 'Source', 'Period', 'External', 'Internal', 'Matched', 'Exceptions', 'Open', 'By']} empty={runs.data.items.length === 0}>
              {runs.data.items.map((r) => (
                <tr key={r.id} className={r.id === selected ? 'bg-teal-500/5' : ''}>
                  <td className="px-3 py-2 font-mono text-xs">
                    <button className="text-teal-300 hover:underline" onClick={() => setParams({ run: r.id })}>
                      {dateTime(r.createdAt)}
                    </button>
                  </td>
                  <td className="px-3 py-2 text-xs text-slate-400">{r.sourceName}</td>
                  <td className="px-3 py-2 text-xs">
                    {r.periodFrom} → {r.periodTo}
                  </td>
                  <td className="num px-3 py-2">{r.externalRecords}</td>
                  <td className="num px-3 py-2">{r.internalRecords}</td>
                  <td className="num px-3 py-2">{r.matched}</td>
                  <td className="num px-3 py-2">{r.exceptions}</td>
                  <td className="num px-3 py-2">{r.openExceptions > 0 ? <Badge tone="red">{r.openExceptions}</Badge> : 0}</td>
                  <td className="px-3 py-2 text-slate-400">{r.initiatedBy}</td>
                </tr>
              ))}
            </Table>
            <Pager page={page} totalPages={runs.data.totalPages} onChange={setPage} />
          </>
        )}
      </Card>
    </>
  )
}

function NewRun({ onDone }: { onDone: (runId: string) => void }) {
  const [file, setFile] = useState<File | null>(null)
  const [accountId, setAccountId] = useState('')
  const [from, setFrom] = useState('')
  const [to, setTo] = useState('')
  const [error, setError] = useState<unknown>(null)
  const [busy, setBusy] = useState(false)
  const accounts = useLoad(() => api.accounts({ size: 100, includeSimulation: true }), [])

  async function submit(e: FormEvent) {
    e.preventDefault()
    if (!file) return
    setBusy(true)
    setError(null)
    try {
      const detail = await api.startRecon(file, accountId || undefined, from || undefined, to || undefined)
      onDone(detail.run.id)
    } catch (err) {
      setError(err)
    } finally {
      setBusy(false)
    }
  }

  return (
    <Card title="New reconciliation run">
      <form onSubmit={submit} className="grid items-start gap-3 md:grid-cols-6">
        <div className="md:col-span-2">
          <Field label="Statement CSV" hint="Columns: external_id, transaction_reference, type, amount, currency, value_date">
            <input type="file" accept=".csv,text/csv" className={inputClass} onChange={(e) => setFile(e.target.files?.[0] ?? null)} required />
          </Field>
        </div>
        <div className="md:col-span-2">
          <Field label="Account scope (optional)">
            <select className={inputClass} value={accountId} onChange={(e) => setAccountId(e.target.value)}>
              <option value="">All accounts</option>
              {accounts.data?.items
                .filter((a) => !a.systemAccount)
                .map((a) => (
                  <option key={a.id} value={a.id}>
                    {a.accountNumber} · {a.name}
                  </option>
                ))}
            </select>
          </Field>
        </div>
        <Field label="From (optional)">
          <input type="date" className={inputClass} value={from} onChange={(e) => setFrom(e.target.value)} />
        </Field>
        <Field label="To (optional)">
          <input type="date" className={inputClass} value={to} onChange={(e) => setTo(e.target.value)} />
        </Field>
        <div className="md:col-span-6">
          <Button type="submit" disabled={busy || !file}>
            {busy ? 'Reconciling…' : 'Run reconciliation'}
          </Button>
        </div>
      </form>
      <div className="mt-3">
        <ErrorBanner error={error} />
      </div>
    </Card>
  )
}

function RunDetail({ id, canAct }: { id: string; canAct: boolean }) {
  const detail = useLoad(() => api.reconRun(id), [id])
  const d = detail.data
  return (
    <div className="mt-4 space-y-4">
      <ErrorBanner error={detail.error} />
      {d && (
        <>
          <div className="grid grid-cols-2 gap-3 lg:grid-cols-5">
            <Stat label="External lines" value={d.run.externalRecords} hint={d.run.sourceName} />
            <Stat label="Internal records" value={d.run.internalRecords} hint={`${d.run.periodFrom} → ${d.run.periodTo}`} />
            <Stat label="Matched" value={d.run.matched} />
            <Stat label="Exceptions" value={d.run.exceptions} hint={`${d.run.openExceptions} still open`} />
            <Stat label="Snapshot cutoff" value={<span className="text-base">{dateTime(d.run.cutoffAt)}</span>} />
          </div>
          <Card title="External statement vs ledger">
            <Table head={['Line', 'External id', 'Statement', 'Result', 'Ledger match']}>
              {d.externalRecords.map((r) => (
                <tr key={r.id}>
                  <td className="num px-3 py-2 text-slate-400">{r.rowNumber}</td>
                  <td className="px-3 py-2 font-mono text-xs">{r.externalId}</td>
                  <td className="px-3 py-2 text-xs">
                    <span className="font-mono">{r.transactionReference ?? '(no reference)'}</span> · {r.type} ·{' '}
                    <span className="num">{money(r.amount, 'USD')}</span> {r.currency} · {r.valueDate}
                  </td>
                  <td className="px-3 py-2">
                    <Badge tone={statusTone[r.matchStatus]}>{r.matchStatus.replaceAll('_', ' ')}</Badge>
                  </td>
                  <td className="px-3 py-2 text-xs">
                    {r.matchedTransactionId ? (
                      <>
                        <Link className="font-mono text-teal-300 hover:underline" to={`/transactions/${r.matchedTransactionId}`}>
                          {r.internalReference}
                        </Link>{' '}
                        · <span className="num">{money(r.internalAmount)}</span> {r.internalCurrency} · {r.internalPostedDate}
                      </>
                    ) : (
                      <span className="text-slate-500">—</span>
                    )}
                  </td>
                </tr>
              ))}
            </Table>
          </Card>
          <Card title="Exceptions">
            <Table head={['Severity', 'Type', 'Subject', 'Expected', 'Observed', 'Difference', 'Status', 'Action']} empty={d.exceptions.length === 0}>
              {d.exceptions.map((x) => (
                <ExceptionRow key={x.id} exception={x} canAct={canAct} onChange={detail.reload} />
              ))}
            </Table>
          </Card>
        </>
      )}
    </div>
  )
}

function ExceptionRow({ exception: x, canAct, onChange }: { exception: ReconException; canAct: boolean; onChange: () => void }) {
  const { me } = useAuth()
  const [note, setNote] = useState('')
  const [error, setError] = useState<unknown>(null)
  const closed = x.status === 'RESOLVED' || x.status === 'DISMISSED'

  async function move(status: ReconExceptionStatus) {
    setError(null)
    try {
      await api.updateReconException(x.id, { status, note: note || undefined, assignedTo: status === 'INVESTIGATING' ? me?.username : undefined })
      setNote('')
      onChange()
    } catch (e) {
      setError(e)
    }
  }

  return (
    <tr className="align-top">
      <td className="px-3 py-2">
        <Badge tone={severityTone[x.severity]}>{x.severity}</Badge>
      </td>
      <td className="px-3 py-2 font-mono text-xs">{x.type}</td>
      <td className="px-3 py-2 text-xs">
        {x.externalRowNumber && <div>line {x.externalRowNumber}</div>}
        {x.transactionId && (
          <Link className="font-mono text-teal-300 hover:underline" to={`/transactions/${x.transactionId}`}>
            {x.transactionReference}
          </Link>
        )}
      </td>
      <td className="px-3 py-2 text-xs">{x.expectedValue}</td>
      <td className="px-3 py-2 text-xs">{x.observedValue}</td>
      <td className="num px-3 py-2 text-xs">{x.difference ? money(x.difference) : ''}</td>
      <td className="px-3 py-2">
        <Badge tone={exceptionTone[x.status]}>{x.status}</Badge>
        {x.resolutionNote && <div className="mt-1 max-w-[14rem] text-xs text-slate-400">{x.resolutionNote}</div>}
      </td>
      <td className="px-3 py-2">
        {canAct && !closed && (
          <div className="flex min-w-[16rem] flex-col gap-1.5">
            <input className={inputClass} placeholder="Note (required to resolve or dismiss)" value={note} onChange={(e) => setNote(e.target.value)} aria-label={`Note for ${x.type}`} />
            <div className="flex gap-1.5">
              {x.status === 'OPEN' && (
                <Button variant="secondary" onClick={() => move('INVESTIGATING')}>
                  Investigate
                </Button>
              )}
              <Button variant="secondary" onClick={() => move('RESOLVED')}>
                Resolve
              </Button>
              <Button variant="secondary" onClick={() => move('DISMISSED')}>
                Dismiss
              </Button>
            </div>
            <ErrorBanner error={error} />
          </div>
        )}
      </td>
    </tr>
  )
}

