import React from 'react';
import { api } from '../api.js';
import { Badge, HashChip } from './common.jsx';

function LastSync({ result, peers }) {
  if (!result) return <p className="muted">No synchronization yet. Make some offline changes, then press a sync button.</p>;
  const reports = result.reports || [];
  const before = reports.length ? Math.min(...reports.map((r) => r.opsBefore)) : 0;
  const after = reports.length ? Math.max(...reports.map((r) => r.opsAfter)) : 0;
  return (
    <div>
      <div className="stats">
        <div>
          <span className="stat">{before}</span>
          <span className="muted">operations before sync</span>
        </div>
        <div>
          <span className="stat">{result.totalOpsShipped}</span>
          <span className="muted">operations exchanged</span>
        </div>
        <div>
          <span className="stat">{after}</span>
          <span className="muted">operations after sync</span>
        </div>
        <div>
          <span className="stat">{result.totalPayloadBytes}</span>
          <span className="muted">delta size (bytes)</span>
        </div>
        <div>
          <span className="stat">{result.newConflicts}</span>
          <span className="muted">conflicts found</span>
        </div>
      </div>
      {result.order ? <p className="muted">Order: <span className="mono">{result.order.join(' → ')}</span></p> : null}
      <div className="table-wrap">
        <table>
          <thead>
            <tr>
              <th>Transfer</th>
              <th>Status</th>
              <th>Before</th>
              <th>Shipped</th>
              <th>New</th>
              <th>After</th>
              <th>Bytes</th>
              <th>ms</th>
              <th>Conflicts</th>
              <th>Valid</th>
            </tr>
          </thead>
          <tbody>
            {reports.map((r, i) => (
              <tr key={i} title={r.message}>
                <td className="mono">
                  {r.from} → {r.to}
                </td>
                <td>
                  <Badge kind={r.status === 'OK' ? 'ok' : 'bad'}>{r.status}</Badge>
                </td>
                <td>{r.opsBefore}</td>
                <td>{r.opsShipped}</td>
                <td>{r.opsNew}</td>
                <td>{r.opsAfter}</td>
                <td>{r.payloadBytes}</td>
                <td>{r.syncMs.toFixed(2)}</td>
                <td>{r.newConflicts}</td>
                <td>{r.valid ? 'yes' : 'NO'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <div className="final-state">
        <strong>Final state:</strong>{' '}
        {peers.map((p) => (
          <span key={p.id} className="final-chip">
            {p.id}: <HashChip hash={p.shortHash} valid={p.valid} />
          </span>
        ))}
      </div>
    </div>
  );
}

/** Synchronization controls + fault injection + the result of the last synchronization. */
export default function SyncPanel({ overview, selected, lastSync, perform, setLastSync, onConvergence, busy }) {
  const peer = overview.peers.find((p) => p.id === selected);
  const doSync = (fn) => perform(async () => setLastSync(await fn()));
  return (
    <div>
      <div className="row wrap">
        <button className="btn btn-primary" disabled={busy || !peer || !peer.online} onClick={() => doSync(() => api.post('/peers/' + selected + '/sync'))}>
          Sync Peer {selected}
        </button>
        <button className="btn btn-primary" disabled={busy} onClick={() => doSync(() => api.post('/sync/all'))}>
          Sync All
        </button>
        <button className="btn" disabled={busy} onClick={() => doSync(() => api.post('/sync/random', {}))}>
          Random Sync Order
        </button>
        <button
          className="btn btn-warn"
          disabled={busy}
          title="The next synchronization attempt drops after delivering 1 operation"
          onClick={() => perform(() => api.post('/faults/network', { failures: 1, deliverBeforeFailure: 1 }))}
        >
          Simulate Network Failure
        </button>
        <button className="btn btn-success" disabled={busy || !peer || peer.online} onClick={() => perform(() => api.post('/peers/' + selected + '/online'))}>
          Reconnect Peer {selected}
        </button>
        <button className="btn btn-danger" disabled={busy || !peer || !peer.online} onClick={() => perform(() => api.post('/peers/' + selected + '/offline'))}>
          Disconnect Peer {selected}
        </button>
        <button className="btn btn-accent" disabled={busy} onClick={onConvergence}>
          Run Convergence Test
        </button>
      </div>
      <div className="row wrap muted">
        <label>
          Sync mode:{' '}
          <select
            value={overview.syncMode}
            disabled={busy}
            onChange={(e) => perform(() => api.post('/cluster/mode', { mode: e.target.value }))}
          >
            <option value="DELTA">DELTA (ANVIL: only missing operations)</option>
            <option value="FULL">FULL (baseline: whole log every time)</option>
          </select>
        </label>
        {overview.pendingNetworkFailures > 0 ? <Badge kind="warn">network failure armed</Badge> : null}
        <Badge kind={overview.converged ? 'ok' : 'warn'}>{overview.converged ? 'online peers converged' : 'peers differ'}</Badge>
      </div>
      <LastSync result={lastSync} peers={overview.peers} />
    </div>
  );
}
