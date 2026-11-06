import React from 'react';

export function Badge({ kind, children, title }) {
  return (
    <span className={'badge badge-' + kind} title={title}>
      {children}
    </span>
  );
}

export function statusKind(status) {
  switch (status) {
    case 'APPLIED':
      return 'ok';
    case 'REJECTED':
    case 'EVICTED':
    case 'CASCADED':
      return 'bad';
    default:
      return 'muted';
  }
}

export function Section({ title, subtitle, children, actions }) {
  return (
    <section className="card">
      <div className="card-head">
        <div>
          <h2>{title}</h2>
          {subtitle ? <p className="muted">{subtitle}</p> : null}
        </div>
        {actions ? <div className="card-actions">{actions}</div> : null}
      </div>
      {children}
    </section>
  );
}

export function cell(v) {
  return v === null || v === undefined ? <span className="null">NULL</span> : String(v);
}

/** Renders the tables of a peer (as returned by /api/peers/{id} or demo groups). */
export function StateTables({ tables }) {
  if (!tables || tables.length === 0) return <p className="muted">No tables yet.</p>;
  return (
    <div className="tables">
      {tables.map((t) => (
        <div key={t.name} className="table-wrap">
          <h4>
            {t.name} <span className="muted">({t.rows.length} rows)</span>
          </h4>
          <table>
            <thead>
              <tr>
                {t.columns.map((c) => (
                  <th key={c}>{c === t.primaryKey ? c + ' 🔑' : c}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {t.rows.map((r, i) => (
                <tr key={i}>
                  {r.map((v, j) => (
                    <td key={j}>{cell(v)}</td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ))}
    </div>
  );
}

export function HashChip({ hash, valid }) {
  return (
    <code className={'hash ' + (valid === false ? 'hash-bad' : '')} title={'valid: ' + valid}>
      {hash}
    </code>
  );
}
