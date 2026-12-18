import { useEffect, useRef, useState } from 'react';
import { api } from '../api';
import type { Group, Screen } from '../types';

/**
 * Lay a group's screens out like Windows' display settings: drag each screen to where it hangs on the
 * wall. Edges snap to their neighbours, and a deliberate gap stands for the bezel. Sizes are in
 * "screen widths" (1 = one landscape TV's width), so only the shape matters, not pixels.
 */
interface Box { screenId: string; name: string; x: number; y: number; w: number; h: number }

const UNIT = 150; // pixels per screen width, on this canvas
const TV_H = 9 / 16;
const SNAP = 0.06;

/** Pull [value] to the nearest of [targets] when it is within reach. */
function snap(value: number, targets: number[]): number {
  let best = value;
  let bestDistance = SNAP;
  for (const t of targets) {
    if (Math.abs(t - value) < bestDistance) { best = t; bestDistance = Math.abs(t - value); }
  }
  return best;
}

function inARow(screens: { id: string; name: string }[]): Box[] {
  return screens.map((s, i) => ({ screenId: s.id, name: s.name, x: i, y: 0, w: 1, h: TV_H }));
}

export function WallArranger({ group, screens, onClose, onSaved }: {
  group: Group;
  screens: Screen[];
  onClose: () => void;
  onSaved: () => Promise<void>;
}) {
  const members = screens.filter((s) => s.group_ids.includes(group.id));
  const [boxes, setBoxes] = useState<Box[]>([]);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const drag = useRef<{ id: string; dx: number; dy: number } | null>(null);
  const canvas = useRef<HTMLDivElement>(null);

  // Start from what is saved; anything not yet placed goes in after the others.
  useEffect(() => {
    const saved = new Map((group.arrangement ?? []).map((a) => [a.screen_id, a]));
    const placed: Box[] = [];
    const rest: Screen[] = [];
    for (const s of members) {
      const a = saved.get(s.id);
      if (a) placed.push({ screenId: s.id, name: s.name, x: a.x, y: a.y, w: a.w, h: a.h });
      else rest.push(s);
    }
    const right = placed.reduce((m, b) => Math.max(m, b.x + b.w), 0);
    setBoxes([...placed, ...inARow(rest).map((b) => ({ ...b, x: right + b.x + (placed.length ? 0.1 : 0) }))]);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [group.id]);

  useEffect(() => {
    const move = (e: MouseEvent) => {
      const d = drag.current;
      if (!d || !canvas.current) return;
      const rect = canvas.current.getBoundingClientRect();
      setBoxes((all) => {
        const me = all.find((b) => b.screenId === d.id);
        if (!me) return all;
        const others = all.filter((b) => b.screenId !== d.id);
        let x = Math.max(0, (e.clientX - rect.left - d.dx) / UNIT);
        let y = Math.max(0, (e.clientY - rect.top - d.dy) / UNIT);
        // this box's left or right edge meets a neighbour's left or right edge; likewise top and bottom
        x = snap(x, others.flatMap((o) => [o.x, o.x + o.w, o.x - me.w, o.x + o.w - me.w]));
        y = snap(y, others.flatMap((o) => [o.y, o.y + o.h, o.y - me.h, o.y + o.h - me.h]));
        return all.map((b) => (b.screenId === d.id ? { ...b, x, y } : b));
      });
    };
    const up = () => { drag.current = null; };
    window.addEventListener('mousemove', move);
    window.addEventListener('mouseup', up);
    return () => { window.removeEventListener('mousemove', move); window.removeEventListener('mouseup', up); };
  }, []);

  const right = boxes.reduce((m, b) => Math.max(m, b.x + b.w), 0);
  const bottom = boxes.reduce((m, b) => Math.max(m, b.y + b.h), 0);
  const left = boxes.reduce((m, b) => Math.min(m, b.x), Infinity);
  const top = boxes.reduce((m, b) => Math.min(m, b.y), Infinity);
  const wallW = boxes.length ? right - left : 0;
  const wallH = boxes.length ? bottom - top : 0;
  const ratio = wallH > 0 ? wallW / wallH : 0;

  const save = async (clear = false) => {
    setSaving(true);
    setError('');
    try {
      await api(`/api/groups/${group.id}/arrangement`, {
        method: 'PUT',
        body: { screens: clear ? [] : boxes.map((b) => ({ screenId: b.screenId, x: b.x, y: b.y, w: b.w, h: b.h })) },
      });
      await onSaved();
      onClose();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'could not save');
      setSaving(false);
    }
  };

  const turn = (id: string) =>
    setBoxes((all) => all.map((b) => (b.screenId === id ? { ...b, w: b.h, h: b.w } : b)));

  return (
    <div className="panel wall">
      <div className="row" style={{ justifyContent: 'space-between' }}>
        <strong>Arrange the screens in “{group.name}”</strong>
        <button type="button" className="secondary" onClick={onClose}>Close</button>
      </div>
      {members.length < 2 ? (
        <p className="muted">Put at least two screens in this group (on the Screens page) to arrange them.</p>
      ) : (
        <>
          <p className="muted">
            Drag each screen to where it hangs. Leave a small gap where the frames are. One picture
            is then shown across all of them, and each screen shows its own part.
          </p>
          <div ref={canvas} className="wall-canvas" style={{ height: Math.max(220, (bottom + 0.6) * UNIT) }}>
            {boxes.map((b) => (
              <div
                key={b.screenId}
                className="wall-box"
                style={{ left: b.x * UNIT, top: b.y * UNIT, width: b.w * UNIT, height: b.h * UNIT }}
                onMouseDown={(e) => {
                  const r = e.currentTarget.getBoundingClientRect();
                  drag.current = { id: b.screenId, dx: e.clientX - r.left, dy: e.clientY - r.top };
                  e.preventDefault();
                }}
              >
                <span>{b.name}</span>
                <button type="button" title="Turn sideways" className="wall-turn"
                  onMouseDown={(e) => e.stopPropagation()} onClick={() => turn(b.screenId)}>⟳</button>
              </div>
            ))}
          </div>
          {ratio > 0 && (
            <p className="muted">
              Whole wall is <strong>{ratio.toFixed(2)} : 1</strong> - make the video that shape
              (for example <strong>{Math.round(ratio * 1080)} × 1080</strong>), or it will be stretched.
              Give every screen in the group the same playlist.
            </p>
          )}
          {error && <div className="error">{error}</div>}
          <div className="row">
            <button type="button" disabled={saving} onClick={() => void save()}>Save arrangement</button>
            <button type="button" className="secondary" disabled={saving} onClick={() => setBoxes(inARow(members))}>
              Reset to a row
            </button>
            {(group.arrangement?.length ?? 0) > 0 && (
              <button type="button" className="secondary" disabled={saving} onClick={() => void save(true)}>
                Remove arrangement
              </button>
            )}
          </div>
        </>
      )}
    </div>
  );
}
