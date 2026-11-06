import React, { useState } from 'react';
import { api } from '../api.js';
import { cell } from './common.jsx';

const EXAMPLES = [
  "INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')",
  "INSERT INTO student VALUES (4, 'Tejas', 'tejas@college.edu', 10)",
  "UPDATE student SET name = 'Asha K' WHERE id = 1",
  'DELETE FROM department WHERE id = 30',
  'SELECT * FROM student ORDER BY id',
  'SELECT * FROM department',
];

/** Executes CREATE / INSERT / UPDATE / DELETE / SELECT on the selected peer. Works while offline. */
export default function SqlConsole({ peerId, onExecuted }) {
  const [sql, setSql] = useState(EXAMPLES[0]);
  const [result, setResult] = useState(null);
  const [error, setError] = useState(null);
  const [loading, setLoading] = useState(false);

  const run = async () => {
    setLoading(true);
    setError(null);
    try {
      const r = await api.post('/peers/' + peerId + '/sql', { sql });
      setResult(r);
    } catch (e) {
      setResult(null);
      setError(e.message);
    } finally {
      setLoading(false);
      onExecuted();
    }
  };

  return (
    <div>
      <div className="muted">
        Running on <strong>Peer {peerId}</strong>. Local writes are checked against PRIMARY KEY, UNIQUE, NOT NULL and FOREIGN KEY immediately.
      </div>
      <textarea
        className="sql"
        rows={3}
        value={sql}
        onChange={(e) => setSql(e.target.value)}
        spellCheck={false}
      />
      <div className="row">
        <button className="btn btn-primary" disabled={loading || !sql.trim()} onClick={run}>
          Execute on Peer {peerId}
        </button>
        <select
          value=""
          onChange={(e) => {
            if (e.target.value) setSql(e.target.value);
          }}
        >
          <option value="">Example statements…</option>
          {EXAMPLES.map((x) => (
            <option key={x} value={x}>
              {x}
            </option>
          ))}
        </select>
      </div>
      {error ? <div className="banner banner-bad">Rejected: {error}</div> : null}
      {result ? (
        <div>
          <div className="banner banner-ok">
            {result.statementType}: {result.message}
          </div>
          {result.columns.length > 0 ? (
            <table>
              <thead>
                <tr>
                  {result.columns.map((c) => (
                    <th key={c}>{c}</th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {result.rows.map((r, i) => (
                  <tr key={i}>
                    {r.map((v, j) => (
                      <td key={j}>{cell(v)}</td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
