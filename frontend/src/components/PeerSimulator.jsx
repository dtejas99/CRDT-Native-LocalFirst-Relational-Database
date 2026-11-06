import React from 'react';
import { Badge, HashChip } from './common.jsx';

/** One card per simulated peer: status, Peer ID, database status, operation count, last sync. */
export default function PeerSimulator({ peers, selected, onSelect, onToggleOnline, busy }) {
  return (
    <div className="peers">
      {peers.map((p) => (
        <div
          key={p.id}
          className={'peer ' + (selected === p.id ? 'peer-selected ' : '') + (p.online ? '' : 'peer-offline')}
          onClick={() => onSelect(p.id)}
        >
          <div className="peer-head">
            <h3>Peer {p.id}</h3>
            {p.online ? <Badge kind="ok">ONLINE</Badge> : <Badge kind="bad">OFFLINE</Badge>}
          </div>
          <dl className="facts">
            <dt>Peer ID</dt>
            <dd>
              <code>{p.id}</code>
            </dd>
            <dt>Database</dt>
            <dd>
              {p.valid ? <Badge kind="ok">VALID</Badge> : <Badge kind="bad" title={p.violations.join('\n')}>INVALID</Badge>}{' '}
              <HashChip hash={p.shortHash} valid={p.valid} />
            </dd>
            <dt>Operations</dt>
            <dd>{p.operationCount}</dd>
            <dt>Rows</dt>
            <dd>{p.rowCount}</dd>
            <dt>Last sync</dt>
            <dd>{p.lastSync ? new Date(p.lastSync).toLocaleTimeString() : 'never'}</dd>
            <dt>Clock (HLC)</dt>
            <dd className="mono">{p.clock}</dd>
          </dl>
          <button
            className="btn btn-small"
            disabled={busy}
            onClick={(e) => {
              e.stopPropagation();
              onToggleOnline(p.id, !p.online);
            }}
          >
            {p.online ? 'Disconnect' : 'Reconnect'}
          </button>
        </div>
      ))}
    </div>
  );
}
