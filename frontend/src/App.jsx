import React, { useCallback, useEffect, useState } from 'react';
import { api } from './api.js';
import { Section, StateTables, Badge } from './components/common.jsx';
import PeerSimulator from './components/PeerSimulator.jsx';
import SqlConsole from './components/SqlConsole.jsx';
import OperationLog from './components/OperationLog.jsx';
import SyncPanel from './components/SyncPanel.jsx';
import ConflictCard from './components/ConflictCard.jsx';
import ConvergenceTable from './components/ConvergenceTable.jsx';
import PerformanceView from './components/PerformanceView.jsx';
import DemoPanel from './components/DemoPanel.jsx';
import CentralDatabase from './components/CentralDatabase.jsx';

const TABS = [
  ['simulator', 'Peer Simulator', '◈'],
  ['central', 'Central Database', '▦'],
  ['conflicts', 'Conflicts', '◇'],
  ['convergence', 'Convergence', '⌁'],
  ['performance', 'Performance', '↗'],
  ['demos', 'Demos', '✦'],
];

export default function App() {
  const [tab, setTab] = useState('simulator');
  const [overview, setOverview] = useState(null);
  const [selected, setSelected] = useState('A');
  const [detail, setDetail] = useState(null);
  const [peerDetails, setPeerDetails] = useState({});
  const [conflicts, setConflicts] = useState([]);
  const [lastSync, setLastSync] = useState(null);
  const [convergence, setConvergence] = useState(null);
  const [benchmark, setBenchmark] = useState(null);
  const [benchSize, setBenchSize] = useState('quick');
  const [error, setError] = useState(null);
  const [busy, setBusy] = useState(false);
  const [tick, setTick] = useState(0);
  const [policy, setPolicy] = useState('CASCADE_DELETE');

  const refresh = useCallback(async () => {
    const o = await api.get('/cluster');
    setOverview(o);
    return o;
  }, []);

  // initial load
  useEffect(() => {
    refresh().catch((e) => setError('Cannot reach the ANVIL backend: ' + e.message));
  }, [refresh]);

  // details of the selected peer (state tables + conflicts)
  useEffect(() => {
    if (!overview) return;
    if (!overview.peers.some((p) => p.id === selected)) {
      setSelected(overview.peers[0].id);
      return;
    }
    api.get('/peers/' + selected).then(setDetail).catch((e) => setError(e.message));
    api.get('/peers/' + selected + '/conflicts').then(setConflicts).catch((e) => setError(e.message));
  }, [overview, selected, tick]);

  useEffect(() => {
    if (!overview || tab !== 'central') return undefined;
    let cancelled = false;
    const connected = overview.peers.filter((peer) => peer.online);
    Promise.all(connected.map((peer) => api.get('/peers/' + peer.id).then((detail) => [peer.id, detail])))
      .then((entries) => {
        if (!cancelled) setPeerDetails(Object.fromEntries(entries));
      })
      .catch((e) => {
        if (!cancelled) setError('Unable to load connected peer tables: ' + e.message);
      });
    return () => {
      cancelled = true;
    };
  }, [overview, tab, tick]);

  /** Runs an action, shows errors, refreshes everything. */
  const perform = useCallback(
    async (fn) => {
      setBusy(true);
      setError(null);
      try {
        await fn();
      } catch (e) {
        setError(e.message);
      } finally {
        try {
          await refresh();
        } catch (e) {
          setError(e.message);
        }
        setTick((t) => t + 1);
        setBusy(false);
      }
    },
    [refresh]
  );

  const reset = () =>
    perform(async () => {
      await api.post('/cluster/reset', { peers: overview.peers.length, policy, bootstrap: true });
      setLastSync(null);
      setConvergence(null);
      setSelected('A');
    });

  const resizeCluster = (event) => {
    const nextCount = Number(event.target.value);
    perform(() => api.post('/cluster/resize', { peerCount: nextCount }));
  };

  const runConvergence = () =>
    perform(async () => {
      setConvergence(await api.post('/convergence', {}));
      setTab('convergence');
    });

  const runBenchmark = () =>
    perform(async () => {
      setBenchmark(await api.post('/benchmark/run', { size: benchSize }));
    });

  if (!overview) {
    return (
      <div className="page">
        <div className="brand"><div className="brand-mark">AV</div><h1>ANVIL</h1></div>
        {error ? <div className="banner banner-bad">{error}</div> : <p>Connecting to the backend…</p>}
        <p className="muted">Start the backend first: <code>cd backend &amp;&amp; mvn spring-boot:run</code></p>
      </div>
    );
  }

  return (
    <div className="page">
      <header className="app-header">
        <div className="brand">
          <div className="brand-mark" aria-hidden="true">AV</div>
          <div>
            <p className="eyebrow">Distributed systems lab</p>
            <h1>ANVIL</h1>
            <div className="header-subtitle">CRDT-Native Local-First Relational Database</div>
          </div>
          <p className="muted">A CRDT-Native Local-First Relational Database — N-peer simulator</p>
        </div>
        <div className="header-controls">
          <label className="control-field">
            <span>Cluster peers</span>
            <select value={overview.peers.length} onChange={resizeCluster} disabled={busy}>
              {[2, 3, 4, 5, 6, 8, 10].map((n) => (
                <option key={n} value={n}>
                  {n}
                </option>
              ))}
            </select>
          </label>
          <label className="control-field">
            <span>Foreign-key policy</span>
            <select value={policy} onChange={(e) => setPolicy(e.target.value)}>
              <option value="CASCADE_DELETE">CASCADE_DELETE</option>
              <option value="RESTRICT">RESTRICT</option>
            </select>
          </label>
          <button className="btn" disabled={busy} onClick={reset}>
            Reset cluster
          </button>
          <Badge kind="muted">running policy: {overview.policy}</Badge>
        </div>
      </header>

      <nav className="tabs">
        {TABS.map(([id, label, icon]) => (
          <button key={id} className={'tab ' + (tab === id ? 'tab-active' : '')} onClick={() => setTab(id)} aria-current={tab === id ? 'page' : undefined}>
            <span className="tab-icon" aria-hidden="true">{icon}</span>{label}
          </button>
        ))}
      </nav>

      {error ? (
        <div className="banner banner-bad" onClick={() => setError(null)}>
          {error} <span className="muted">(click to dismiss)</span>
        </div>
      ) : null}

      {tab === 'simulator' ? (
        <div>
          <Section title="Peer Simulator" subtitle="Every peer has its own Peer ID, HLC, operation log and database. Select a peer to work on it.">
            <PeerSimulator
              peers={overview.peers}
              selected={selected}
              onSelect={setSelected}
              busy={busy}
              onToggleOnline={(id, online) => perform(() => api.post('/peers/' + id + (online ? '/online' : '/offline')))}
            />
          </Section>
          <div className="grid2">
            <Section title="SQL Console">
              <SqlConsole peerId={selected} onExecuted={() => perform(async () => {})} />
            </Section>
            <Section title={'Database of Peer ' + selected}>{detail ? <StateTables tables={detail.tables} /> : null}</Section>
          </div>
          <Section title="Synchronization Panel" subtitle="Delta-only synchronization: only operations the receiver does not have are exchanged.">
            <SyncPanel
              overview={overview}
              selected={selected}
              lastSync={lastSync}
              setLastSync={setLastSync}
              perform={perform}
              onConvergence={runConvergence}
              busy={busy}
            />
          </Section>
          <Section title={'Operation Log of Peer ' + selected} subtitle="Shown in canonical replay order (HLC, then Peer ID).">
            <OperationLog peerId={selected} refreshKey={tick} />
          </Section>
        </div>
      ) : null}

      {tab === 'central' ? <CentralDatabase overview={overview} details={peerDetails} /> : null}

      {tab === 'conflicts' ? (
        <Section
          title={'Conflicts detected by Peer ' + selected}
          subtitle="Select another peer in the simulator tab. After synchronization all online peers hold the same conflicts."
        >
          {conflicts.length === 0 ? <p className="muted">No conflicts. Create some: insert the same key or email on two peers while they are offline, then synchronize.</p> : null}
          {conflicts.map((c) => (
            <ConflictCard key={c.id} conflict={c} />
          ))}
          {conflicts.length > 0 && detail ? (
            <div>
              <h3>Final database state of Peer {selected}</h3>
              <StateTables tables={detail.tables} />
            </div>
          ) : null}
        </Section>
      ) : null}

      {tab === 'convergence' ? (
        <Section
          title="Convergence Panel"
          subtitle="Takes the operations every peer created itself, replays them in different synchronization orders on fresh peers and compares the final state hashes."
          actions={
            <button className="btn btn-accent" disabled={busy} onClick={runConvergence}>
              Run Convergence Test
            </button>
          }
        >
          {convergence ? <ConvergenceTable report={convergence} /> : <p className="muted">Not run yet.</p>}
        </Section>
      ) : null}

      {tab === 'performance' ? (
        <Section
          title="Performance Panel"
          subtitle="Real measurements: DELTA (ANVIL) versus FULL synchronization."
          actions={
            <span className="row">
              <select value={benchSize} onChange={(e) => setBenchSize(e.target.value)}>
                <option value="quick">quick (a few seconds)</option>
                <option value="standard">standard (longer, smoother graphs)</option>
              </select>
              <button className="btn btn-primary" disabled={busy} onClick={runBenchmark}>
                {busy ? 'Running…' : 'Run Benchmark'}
              </button>
            </span>
          }
        >
          {benchmark ? <PerformanceView benchmark={benchmark} /> : <p className="muted">Not run yet.</p>}
        </Section>
      ) : null}

      {tab === 'demos' ? (
        <Section title="Demonstration scenarios" subtitle="Each demo runs on its own private peers, so it never disturbs the simulator.">
          <DemoPanel />
        </Section>
      ) : null}

      <footer className="muted">
        ANVIL allows relational databases to operate independently while offline and deterministically converge to the same constraint-valid state after synchronization.
      </footer>
    </div>
  );
}
