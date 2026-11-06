import React from 'react';
import { Badge } from './common.jsx';

function OpBox({ title, op, winner }) {
  return (
    <div className={'opbox ' + (winner ? 'opbox-win' : 'opbox-lose')}>
      <div className="opbox-title">
        {title} {winner ? <Badge kind="ok">WINNER</Badge> : <Badge kind="bad">REJECTED / REMOVED</Badge>}
      </div>
      <div>
        <strong>Peer {op.peerId}</strong> · op <code>{op.opId}</code>
      </div>
      <div className="mono">{op.summary}</div>
      <div className="muted">
        HLC <code>{op.hlc.text}</code>
      </div>
    </div>
  );
}

/** Human-readable explanation of one conflict, as required by the explainable-conflict feature. */
export default function ConflictCard({ conflict }) {
  const c = conflict;
  return (
    <div className="conflict">
      <div className="conflict-head">
        <Badge kind={c.type === 'FOREIGN_KEY' ? 'warn' : 'bad'}>{c.type.replace('_', ' ')} CONFLICT</Badge>
        <span className="muted">
          table <code>{c.table}</code> · {c.constraint}
        </span>
      </div>
      <div className="opboxes">
        <OpBox title={"Peer " + c.opA.peerId + " operation"} op={c.opA} winner={c.winnerOpId === c.opA.opId} />
        <OpBox title={"Peer " + c.opB.peerId + " operation"} op={c.opB} winner={c.winnerOpId === c.opB.opId} />
      </div>
      <dl className="facts">
        <dt>Rule used</dt>
        <dd>
          <code>{c.rule}</code> — {c.ruleDescription}
        </dd>
        <dt>Winning operation</dt>
        <dd>
          <code>{c.winnerOpId}</code> (Peer {c.winnerPeer})
        </dd>
        <dt>Final action</dt>
        <dd>{c.finalAction}</dd>
      </dl>
      <details open>
        <summary>Full explanation</summary>
        <pre className="explain">{c.explanation}</pre>
      </details>
    </div>
  );
}
