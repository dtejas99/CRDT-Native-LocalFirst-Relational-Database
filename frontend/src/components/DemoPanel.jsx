import React, { useEffect, useState } from 'react';
import { api } from '../api.js';
import { Badge, HashChip, StateTables } from './common.jsx';
import ConflictCard from './ConflictCard.jsx';
import ConvergenceTable from './ConvergenceTable.jsx';
import PerformanceView from './PerformanceView.jsx';

/** The eight predefined scenarios; each has a "Run Demo" button and shows a readable result. */
export default function DemoPanel() {
  const [catalog, setCatalog] = useState([]);
  const [running, setRunning] = useState(null);
  const [result, setResult] = useState(null);
  const [error, setError] = useState(null);

  useEffect(() => {
    api
      .get('/demos')
      .then((r) => setCatalog(r.demos))
      .catch((e) => setError(e.message));
  }, []);

  const run = async (id) => {
    setRunning(id);
    setError(null);
    try {
      setResult(await api.post('/demos/' + id + '/run'));
    } catch (e) {
      setError(e.message);
    } finally {
      setRunning(null);
    }
  };

  return (
    <div>
      <div className="demos">
        {catalog.map((d) => (
          <div key={d.id} className="demo">
            <h3>
              Demo {d.id}: {d.title}
            </h3>
            <p className="muted">{d.description}</p>
            <button className="btn btn-primary" disabled={running !== null} onClick={() => run(d.id)}>
              {running === d.id ? 'Running…' : 'Run Demo'}
            </button>
          </div>
        ))}
      </div>
      {error ? <div className="banner banner-bad">{error}</div> : null}
      {result ? (
        <div className="demo-result">
          <h2>
            Demo {result.id}: {result.title}{' '}
            {result.success ? <Badge kind="ok">SUCCESS</Badge> : <Badge kind="bad">UNEXPECTED RESULT</Badge>}
          </h2>
          <pre className="steps">{result.steps.join('\n')}</pre>
          {result.groups.map((g) => (
            <div key={g.label}>
              <h3>{g.label}</h3>
              <div className="group">
                {g.peers.map((p) => (
                  <div key={p.id} className="group-peer">
                    <h4>
                      Peer {p.id} <HashChip hash={p.shortHash} valid={p.valid} />
                    </h4>
                    <StateTables tables={p.tables} />
                  </div>
                ))}
              </div>
            </div>
          ))}
          {result.conflicts.length > 0 ? <h3>Conflicts and how they were resolved</h3> : null}
          {result.conflicts.map((c) => (
            <ConflictCard key={c.id} conflict={c} />
          ))}
          {result.convergence ? (
            <div>
              <h3>Convergence</h3>
              <ConvergenceTable report={result.convergence} />
            </div>
          ) : null}
          {result.benchmark ? <PerformanceView benchmark={result.benchmark} /> : null}
          <div className="banner banner-info">{result.finalMessage}</div>
        </div>
      ) : null}
    </div>
  );
}
