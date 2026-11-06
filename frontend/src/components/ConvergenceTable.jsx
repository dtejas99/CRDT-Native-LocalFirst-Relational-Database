import React from 'react';
import { Badge, HashChip } from './common.jsx';

export default function ConvergenceTable({ report }) {
  if (!report) return null;
  return (
    <div>
      <div className={'banner ' + (report.identicalAcrossOrders && report.allValid ? 'banner-ok' : 'banner-bad')}>
        {report.identicalAcrossOrders && report.allValid
          ? 'CONVERGED — all ' + report.results.length + ' synchronization orders produced the same hash and every state is constraint-valid.'
          : 'DIVERGENCE DETECTED — see the table below.'}
      </div>
      <table>
        <thead>
          <tr>
            <th>SYNC ORDER</th>
            <th>FINAL HASH</th>
            <th>VALID</th>
            <th>ALL PEERS EQUAL</th>
          </tr>
        </thead>
        <tbody>
          {report.results.map((r, i) => (
            <tr key={i}>
              <td className="mono">{r.orderText}</td>
              <td>
                <HashChip hash={r.shortHash} valid={r.valid} />
              </td>
              <td>{r.valid ? <Badge kind="ok">YES</Badge> : <Badge kind="bad">NO</Badge>}</td>
              <td>{r.allPeersEqual ? <Badge kind="ok">YES</Badge> : <Badge kind="bad">NO</Badge>}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
