import type { FastifyInstance } from 'fastify';
import { query } from '../db/pool.js';
import { effectiveTimezone } from '../lib/effectiveTimezone.js';
import { mp4DurationMs } from '../lib/mp4Duration.js';
import { nowInTimezone, resolveActive, type ScheduleEntry } from '../lib/schedule.js';
import { wallRect, type WallRect } from '../lib/wall.js';
import { extFromMime } from '../lib/uploads.js';
import { mediaPath } from './media.js';

/** Matches the player's defaults, so the server and the TV agree on a loop's length. */
const IMAGE_MS = 10_000;

/** Public: the server's clock, which synchronised players steer by. Nothing else is revealed. */
export function syncRoutes(app: FastifyInstance): void {
  app.get('/api/device/time', async (_req, reply) =>
    reply.header('cache-control', 'no-store').type('text/plain').send(String(Date.now())));
}

/**
 * The sync information for one screen's manifest: null when none of its groups is synchronised.
 * `loopMs` is the shortest current loop among all the screens playing in step, so every screen
 * starts again together (longer content is trimmed). It is recalculated on each manifest fetch, so
 * schedule and playlist changes reach the other screens within a minute.
 */
export async function syncForScreen(screenId: string): Promise<{ loopMs: number | null; wall: WallRect | null } | null> {
  const { rows: peers } = await query<{ id: string; company_id: string; timezone: string | null }>(
    `SELECT DISTINCT s.id, s.company_id, s.timezone
     FROM screen_group_members mine
     JOIN screen_groups g ON g.id = mine.group_id AND g.sync
     JOIN screen_group_members m ON m.group_id = g.id
     JOIN screens s ON s.id = m.screen_id AND s.device_token_jti IS NOT NULL -- an unpaired screen plays nothing
     WHERE mine.screen_id = $1`,
    [screenId],
  );
  if (peers.length === 0) return null;

  let loopMs: number | null = null;
  for (const peer of peers) {
    const total = await currentLoopMs(peer);
    if (total && (loopMs === null || total < loopMs)) loopMs = total;
  }
  return { loopMs, wall: await wallFor(screenId) };
}

/**
 * This screen's part of the video wall, when its synchronised group has been arranged: it then shows
 * that part of one big picture instead of a whole picture of its own.
 */
async function wallFor(screenId: string): Promise<WallRect | null> {
  const { rows } = await query<{ group_id: string; screen_id: string; x: number; y: number; w: number; h: number }>(
    `SELECT g.id AS group_id, m.screen_id, m.x, m.y, m.w, m.h
     FROM screen_group_members mine
     JOIN screen_groups g ON g.id = mine.group_id AND g.sync
     JOIN screen_group_members m ON m.group_id = g.id AND m.x IS NOT NULL
     WHERE mine.screen_id = $1 AND mine.x IS NOT NULL
     ORDER BY g.id`,
    [screenId],
  );
  const first = rows[0]?.group_id; // in two walls at once, the first wins - a screen can only show one
  if (!first) return null;
  return wallRect(
    rows.filter((r) => r.group_id === first).map((r) => ({ screenId: r.screen_id, x: r.x, y: r.y, w: r.w, h: r.h })),
    screenId,
  );
}

/** How long the playlist this screen is showing right now takes to play once; null if unknown. */
async function currentLoopMs(screen: { id: string; company_id: string; timezone: string | null }): Promise<number | null> {
  const { rows: groups } = await query<{ name: string; timezone: string | null }>(
    `SELECT g.name, g.timezone FROM screen_group_members m JOIN screen_groups g ON g.id = m.group_id WHERE m.screen_id = $1`,
    [screen.id],
  );
  const { rows } = await query<Record<string, any>>(
    `SELECT id, playlist_id, blackout, screen_id, created_at, priority, days_of_week, start_time, end_time,
            week_interval, to_char(start_date, 'YYYY-MM-DD') AS start_date, to_char(end_date, 'YYYY-MM-DD') AS end_date
     FROM assignments
     WHERE company_id = $2 AND (screen_id = $1 OR group_id IN (SELECT group_id FROM screen_group_members WHERE screen_id = $1))`,
    [screen.id, screen.company_id],
  );
  const entries: ScheduleEntry[] = rows.map((a) => ({
    id: a.id, playlistId: a.playlist_id, blackout: a.blackout, isDirect: a.screen_id !== null,
    createdAt: (a.created_at as Date).toISOString(), priority: a.priority, daysOfWeek: a.days_of_week,
    startTime: a.start_time, endTime: a.end_time, startDate: a.start_date, endDate: a.end_date,
    weekInterval: a.week_interval,
  }));
  const active = resolveActive(entries, nowInTimezone(effectiveTimezone(screen.timezone, groups)));
  if (!active?.playlistId || active.blackout) return null;

  const { rows: items } = await query<{
    duration_ms: number | null; media_id: string; kind: string; mime: string; company_id: string; length: string | null;
  }>(
    `SELECT i.duration_ms, m.id AS media_id, m.kind, m.mime, m.company_id, m.duration_ms AS length
     FROM playlist_items i JOIN media m ON m.id = i.media_id
     WHERE i.playlist_id = $1 AND i.enabled ORDER BY i.position`,
    [active.playlistId],
  );
  let total = 0;
  for (const item of items) {
    const ms = item.duration_ms ?? (item.kind === 'video' ? await videoLengthMs(item) : IMAGE_MS);
    if (!ms) return null; // an unreadable video: better no shared length than a wrong one
    total += ms;
  }
  return total || null;
}

/** Read once from the file, then remembered (0 = tried and could not). */
async function videoLengthMs(m: { media_id: string; company_id: string; mime: string; length: string | null }): Promise<number> {
  if (m.length !== null) return Number(m.length);
  const ms = (await mp4DurationMs(mediaPath(m.company_id, m.media_id, extFromMime(m.mime)))) ?? 0;
  await query('UPDATE media SET duration_ms = $2 WHERE id = $1', [m.media_id, ms]);
  return ms;
}
