import React, { useEffect, useMemo, useState } from 'react';
import { Badge, HashChip, Section } from './common.jsx';

function tableMap(detail) {
  return new Map((detail && detail.tables ? detail.tables : []).map((table) => [table.name, table]));
}

function schemaKey(table) {
  return JSON.stringify({ columns: table.columns, primaryKey: table.primaryKey });
}

function recordsKey(table) {
  return JSON.stringify(table.rows);
}

function statusLabel(kind, value) {
  if (kind === 'schema') return value ? 'SCHEMA MATCH' : 'SCHEMA MISMATCH';
  if (kind === 'rows') return value ? 'ROWS MATCH' : 'ROW COUNT DIFFERS';
  return value ? 'CONVERGED' : 'RECORDS DIFFER';
}

function statusKind(value, warning = false) {
  if (value) return 'ok';
  return warning ? 'warn' : 'bad';
}

function TableViewer({ table, sourcePeers, schemaMatch, rowCountsMatch, recordsMatch, converged }) {
  if (!table) return <div className="central-table-empty"><h3>Select a common table</h3><p className="muted">Choose a table from the list to inspect its live records.</p></div>;
  return (
    <div className="central-table-viewer">
      <div className="central-viewer-head">
        <div>
          <p className="eyebrow">Virtual cluster-wide view</p>
          <h3>{table.name}</h3>
          <p className="muted">{table.rows.length} rows · source snapshot: Peer {sourcePeers[0]}</p>
        </div>
        <div className="central-statuses">
          <Badge kind="ok">COMMON</Badge>
          <Badge kind={statusKind(schemaMatch, true)}>{statusLabel('schema', schemaMatch)}</Badge>
          <Badge kind={statusKind(recordsMatch, true)}>{statusLabel('records', recordsMatch)}</Badge>
          <Badge kind={statusKind(converged, true)}>{converged ? 'CONVERGED' : 'UNKNOWN'}</Badge>
        </div>
      </div>
      <p className="muted central-source">Comparing connected peers: {sourcePeers.join(', ')}. Foreign-key metadata is not exposed by the current table snapshot API.</p>
      <div className="table-wrap central-data-grid">
        {table.rows.length === 0 ? <p className="muted central-empty-records">This common table currently has no records.</p> : (
          <table>
            <thead>
              <tr>{table.columns.map((column) => <th key={column}>{column}{column === table.primaryKey ? '  🔑' : ''}</th>)}</tr>
            </thead>
            <tbody>
              {table.rows.map((row, rowIndex) => (
                <tr key={rowIndex}>{row.map((value, columnIndex) => <td key={columnIndex} className={columnIndex === 0 ? 'mono' : ''}>{value === null || value === undefined ? <span className="null">NULL</span> : String(value)}</td>)}</tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
      {!rowCountsMatch ? <div className="banner banner-warn">Connected peers have different row counts for this table; the viewer shows the first connected peer's records.</div> : null}
    </div>
  );
}

export default function CentralDatabase({ overview, details }) {
  const connectedPeers = overview.peers.filter((peer) => peer.online);
  const loaded = connectedPeers.filter((peer) => details[peer.id]);
  const ready = connectedPeers.length > 0 && loaded.length === connectedPeers.length;
  const [selectedTable, setSelectedTable] = useState(null);

  const tables = useMemo(() => {
    if (!ready) return [];
    const maps = loaded.map((peer) => tableMap(details[peer.id]));
    const names = [...maps[0].keys()].filter((name) => maps.every((map) => map.has(name)));
    return names.map((name) => {
      const snapshots = maps.map((map) => map.get(name));
      const schemaMatch = snapshots.every((snapshot) => schemaKey(snapshot) === schemaKey(snapshots[0]));
      const rowCountsMatch = snapshots.every((snapshot) => snapshot.rows.length === snapshots[0].rows.length);
      const recordsMatch = snapshots.every((snapshot) => recordsKey(snapshot) === recordsKey(snapshots[0]));
      return { name, table: snapshots[0], schemaMatch, rowCountsMatch, recordsMatch };
    });
  }, [details, loaded, ready]);

  useEffect(() => {
    if (!tables.some((table) => table.name === selectedTable)) setSelectedTable(tables[0]?.name || null);
  }, [tables, selectedTable]);

  const selected = tables.find((table) => table.name === selectedTable);
  const allStatesConverged = ready && overview.converged;
  const totalRows = tables.reduce((sum, table) => sum + table.table.rows.length, 0);

  return (
    <div className="central-page">
      <Section title="Central Database" subtitle="Shared tables across connected peers." actions={<Badge kind={ready ? 'ok' : 'muted'}>{ready ? 'LIVE VIEW' : 'UNAVAILABLE'}</Badge>}>
        <div className="central-metrics">
          <div><span className="eyebrow">Common tables</span><strong>{ready ? tables.length : '—'}</strong></div>
          <div><span className="eyebrow">Connected peers</span><strong>{connectedPeers.length} / {overview.peers.length}</strong></div>
          <div><span className="eyebrow">Rows in view</span><strong>{ready ? totalRows : '—'}</strong></div>
          <div><span className="eyebrow">Cluster state</span><strong>{allStatesConverged ? 'Converged' : ready ? 'Compare' : 'Unavailable'}</strong></div>
        </div>
        <div className="central-status">
          <div className="central-status-mark" aria-hidden="true">▦</div>
          <div>
            <h3>{ready ? 'Virtual cluster-wide database view' : connectedPeers.length === 0 ? 'No connected peers' : 'Loading peer schemas'}</h3>
            <p className="muted">{ready ? 'Tables are included only when present in every connected peer. Records below are sourced from the first connected peer and compared against the others.' : connectedPeers.length === 0 ? 'Connect at least one peer to inspect its available tables.' : `Loading table snapshots for ${connectedPeers.length} connected peer${connectedPeers.length === 1 ? '' : 's'}…`}</p>
          </div>
          <Badge kind={ready ? 'ok' : 'muted'}>{connectedPeers.length === 1 ? 'SINGLE PEER' : 'CONNECTED PEERS'}</Badge>
        </div>
      </Section>

      <Section title="Common Tables" subtitle="Select a table to inspect its actual schema and records across the connected-peer comparison.">
        {!ready ? <div className="central-table-empty"><h3>{connectedPeers.length === 0 ? 'No common tables available' : 'Discovering common tables'}</h3><p className="muted">{connectedPeers.length === 0 ? 'Disconnected peers are excluded from this view.' : 'Peer table snapshots are being loaded from the existing API.'}</p></div> : tables.length === 0 ? <div className="central-table-empty"><h3>No tables shared by all connected peers</h3><p className="muted">A table is listed here only when every connected peer exposes it in its current local schema.</p></div> : (
          <div className="central-browser">
            <aside className="central-table-nav" aria-label="Common database tables">
              <div className="eyebrow">Tables · {tables.length}</div>
              {tables.map((entry) => <button key={entry.name} className={'central-table-link ' + (entry.name === selectedTable ? 'central-table-link-selected' : '')} onClick={() => setSelectedTable(entry.name)}><span aria-hidden="true">▦</span><span>{entry.name}</span><small>{entry.table.rows.length} rows</small></button>)}
            </aside>
            <TableViewer table={selected?.table} sourcePeers={connectedPeers.map((peer) => peer.id)} schemaMatch={selected?.schemaMatch} rowCountsMatch={selected?.rowCountsMatch} recordsMatch={selected?.recordsMatch} converged={allStatesConverged && selected?.recordsMatch} />
          </div>
        )}
      </Section>

      <Section title="Peer topology" subtitle="Common table names do not guarantee identical schemas or records. The comparison above reports those differences explicitly.">
        <div className="table-wrap"><table><thead><tr><th>Peer ID</th><th>Connectivity</th><th>Database</th><th>Rows</th><th>State hash</th><th>Last sync</th></tr></thead><tbody>{overview.peers.map((peer) => <tr key={peer.id}><td className="mono">{peer.id}</td><td><Badge kind={peer.online ? 'ok' : 'bad'}>{peer.online ? 'ONLINE' : 'OFFLINE'}</Badge></td><td><Badge kind={peer.valid ? 'ok' : 'bad'}>{peer.valid ? 'VALID' : 'INVALID'}</Badge></td><td>{peer.rowCount}</td><td><HashChip hash={peer.shortHash} valid={peer.valid} /></td><td>{peer.lastSync ? new Date(peer.lastSync).toLocaleTimeString() : 'never'}</td></tr>)}</tbody></table></div>
      </Section>
    </div>
  );
}
