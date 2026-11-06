import React, { useEffect, useState } from 'react';
import { api } from '../api.js';
import { Badge, statusKind } from './common.jsx';

/** The selected peer's operation log in canonical replay order (HLC, then Peer ID). */
export default function OperationLog({ peerId, refreshKey }) {
  const [ops, setOps] = useState([]);
  const [error, setError] = useState(null);

  useEffect(() => {
    let cancelled = false;
    api
      .get('/peers/' + peerId + '/operations')
      .then((r) => {
        if (!cancelled) {
          setOps(r);
          setError(null);
        }
      })
      .catch((e) => {
        if (!cancelled) setError(e.message);
      });
    return () => {
      cancelled = true;
    };
  }, [peerId, refreshKey]);

  if (error) return <div className="banner banner-bad">{error}</div>;
  return (
    <div className="table-wrap log">
      <table>
        <thead>
          <tr>
            <th>Operation ID</th>
            <th>Peer ID</th>
            <th>HLC</th>
            <th>Type</th>
            <th>Table</th>
            <th>Status</th>
          </tr>
        </thead>
        <tbody>
          {ops.map((o) => (
            <tr key={o.opId} title={o.summary + '\n' + (o.detail || '')}>
              <td>
                <code>{o.opId}</code>
              </td>
              <td>{o.peerId}</td>
              <td className="mono">{o.hlc.text}</td>
              <td>{o.type}</td>
              <td>{o.table}</td>
              <td>
                <Badge kind={statusKind(o.status)} title={o.detail}>
                  {o.status}
                </Badge>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
