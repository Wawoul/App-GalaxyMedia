/**
 * Multi-screen synchronisation: the group toggle, the loop length each screen is told, and the
 * server clock. The DB part needs TEST_DATABASE_URL (a throwaway database) and skips without it.
 */
import { mkdtemp, mkdir, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import type { FastifyInstance } from 'fastify';
import { mp4DurationMs } from '../lib/mp4Duration.js';

const TEST_DB = process.env.TEST_DATABASE_URL;
const describeDb = TEST_DB ? describe : describe.skip;

function box(type: string, body: Buffer): Buffer {
  const head = Buffer.alloc(8);
  head.writeUInt32BE(body.length + 8, 0);
  head.write(type, 4, 'latin1');
  return Buffer.concat([head, body]);
}

/** Just enough of an MP4: `moov` after the media data, as cameras write it. */
function mp4(seconds: number, version: 0 | 1 = 0): Buffer {
  const mvhd = Buffer.alloc(version === 1 ? 32 : 20);
  mvhd[0] = version;
  if (version === 1) {
    mvhd.writeUInt32BE(600, 20);
    mvhd.writeBigUInt64BE(BigInt(seconds * 600), 24);
  } else {
    mvhd.writeUInt32BE(1000, 12);
    mvhd.writeUInt32BE(seconds * 1000, 16);
  }
  return Buffer.concat([box('ftyp', Buffer.from('isom0000')), box('mdat', Buffer.alloc(4096)), box('moov', box('mvhd', mvhd))]);
}

describe('mp4 duration', () => {
  it('reads both header versions and gives null for anything else', async () => {
    const dir = await mkdtemp(path.join(tmpdir(), 'gm-mp4-'));
    const write = async (name: string, data: Buffer) => {
      const file = path.join(dir, name);
      await writeFile(file, data);
      return file;
    };
    expect(await mp4DurationMs(await write('a.mp4', mp4(12)))).toBe(12_000);
    expect(await mp4DurationMs(await write('b.mp4', mp4(90, 1)))).toBe(90_000);
    expect(await mp4DurationMs(await write('c.mp4', Buffer.from('not a video at all')))).toBeNull();
    expect(await mp4DurationMs(await write('d.mp4', mp4(5).subarray(0, 40)))).toBeNull();
    expect(await mp4DurationMs(path.join(dir, 'missing.mp4'))).toBeNull();
  });
});

describeDb('synchronised groups', () => {
  let app: FastifyInstance;
  let query: (text: string, params?: unknown[]) => Promise<{ rows: Record<string, any>[] }>;
  let syncForScreen: (screenId: string) => Promise<{ loopMs: number | null; wall: unknown } | null>;
  let companyId = '';
  let token = '';
  let groupId = '';
  const screens: string[] = [];

  const patch = (body: unknown, bearer = token) =>
    app.inject({ method: 'PATCH', url: `/api/groups/${groupId}`, payload: body as object, headers: { authorization: `Bearer ${bearer}` } });

  beforeAll(async () => {
    process.env.DATABASE_URL = TEST_DB;
    const { migrate } = await import('../db/migrate.js');
    const pool = await import('../db/pool.js');
    const { buildServer } = await import('../index.js');
    const { signUserToken } = await import('../lib/tokens.js');
    const { mediaPath } = await import('./media.js');
    ({ syncForScreen } = await import('./sync.js'));
    query = pool.query as typeof query;
    await migrate();
    for (const t of ['playlist_items', 'assignments', 'playlists', 'media', 'screen_groups', 'screens', 'users', 'companies']) {
      await query(`DELETE FROM ${t}`);
    }
    const insert = async (sql: string, params: unknown[]) => (await query(sql, params)).rows[0]!.id as string;
    companyId = await insert('INSERT INTO companies (name) VALUES ($1) RETURNING id', ['SyncCo']);
    const userId = await insert(
      `INSERT INTO users (email, password_hash, display_name, level, role, company_id, totp_enabled)
       VALUES ('sync@example.test', 'x', 'Sync', 'company', 'admin', $1, true) RETURNING id`,
      [companyId],
    );
    app = await buildServer();
    token = signUserToken(userId);
    groupId = await insert('INSERT INTO screen_groups (company_id, name) VALUES ($1, $2) RETURNING id', [companyId, 'Wall']);

    for (const seconds of [30, 20]) {
      const screenId = await insert('INSERT INTO screens (company_id, name, device_token_jti) VALUES ($1, $2, gen_random_uuid()) RETURNING id', [companyId, `TV ${seconds}`]);
      screens.push(screenId);
      await query('INSERT INTO screen_group_members (group_id, screen_id) VALUES ($1, $2)', [groupId, screenId]);
      const mediaId = await insert(
        `INSERT INTO media (company_id, kind, mime, original_name, size_bytes, sha256)
         VALUES ($1, 'video', 'video/mp4', 'clip.mp4', 1, $2) RETURNING id`,
        [companyId, String(seconds).padStart(64, '0')],
      );
      const file = mediaPath(companyId, mediaId, 'mp4');
      await mkdir(path.dirname(file), { recursive: true });
      await writeFile(file, mp4(seconds));
      const playlistId = await insert('INSERT INTO playlists (company_id, name) VALUES ($1, $2) RETURNING id', [companyId, `P${seconds}`]);
      await query('INSERT INTO playlist_items (playlist_id, media_id, position) VALUES ($1, $2, 0)', [playlistId, mediaId]);
      await query('INSERT INTO assignments (company_id, playlist_id, screen_id) VALUES ($1, $2, $3)', [companyId, playlistId, screenId]);
    }
  });

  afterAll(async () => { await app?.close(); });

  it('says nothing until the group is switched on', async () => {
    expect(await syncForScreen(screens[0]!)).toBeNull();
  });

  it('gives every screen the shortest loop in the group once switched on', async () => {
    expect((await patch({ sync: true })).statusCode).toBe(200);
    expect(await syncForScreen(screens[0]!)).toEqual({ loopMs: 20_000, wall: null });
    expect(await syncForScreen(screens[1]!)).toEqual({ loopMs: 20_000, wall: null });
  });

  it('gives each screen its part of the wall once the group is arranged', async () => {
    const put = (screensBody: unknown, bearer = token) =>
      app.inject({ method: 'PUT', url: `/api/groups/${groupId}/arrangement`, payload: { screens: screensBody } as object, headers: { authorization: `Bearer ${bearer}` } });
    const res = await put([
      { screenId: screens[0], x: 0, y: 0, w: 1, h: 0.5625 },
      { screenId: screens[1], x: 1, y: 0, w: 1, h: 0.5625 },
    ]);
    expect(res.statusCode).toBe(200);
    expect((await syncForScreen(screens[0]!))!.wall).toEqual({ x: 0, y: 0, w: 0.5, h: 1 });
    expect((await syncForScreen(screens[1]!))!.wall).toEqual({ x: 0.5, y: 0, w: 0.5, h: 1 });
    const groups = (await app.inject({ method: 'GET', url: `/api/companies/${companyId}/groups`, headers: { authorization: `Bearer ${token}` } })).json();
    expect(groups[0].arrangement).toHaveLength(2);

    // a screen that is not in the group, a nonsense size, and a stranger are all refused
    expect((await put([{ screenId: '00000000-0000-4000-8000-000000000000', x: 0, y: 0, w: 1, h: 1 }])).statusCode).toBe(400);
    expect((await put([{ screenId: screens[0], x: 0, y: 0, w: 0, h: 1 }])).statusCode).toBe(400);
    expect((await put([], 'nonsense')).statusCode).toBe(401);

    expect((await put([])).statusCode).toBe(200); // clearing the arrangement
    expect((await syncForScreen(screens[0]!))!.wall).toBeNull();
  });

  it('refuses a toggle without a login and a malformed one', async () => {
    expect((await patch({ sync: false }, 'nonsense')).statusCode).toBe(401);
    expect((await patch({ sync: 'yes' })).statusCode).toBe(400);
  });

  it('serves the clock without a login', async () => {
    const res = await app.inject({ method: 'GET', url: '/api/device/time' });
    expect(res.statusCode).toBe(200);
    expect(Math.abs(Number(res.body) - Date.now())).toBeLessThan(5_000);
  });
});
