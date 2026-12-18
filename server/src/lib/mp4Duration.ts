import { open, type FileHandle } from 'node:fs/promises';

/**
 * Length of an MP4/MOV file in milliseconds, from its `moov > mvhd` header. Reads only box headers,
 * so a large file costs a few small reads wherever `moov` sits (phones and cameras often put it at
 * the end). Returns null for anything else or anything damaged - never throws.
 */
export async function mp4DurationMs(file: string): Promise<number | null> {
  let handle: FileHandle | null = null;
  try {
    handle = await open(file, 'r');
    const { size } = await handle.stat();
    const moov = await findBox(handle, 'moov', 0, size);
    if (!moov) return null;
    const mvhd = await findBox(handle, 'mvhd', moov.start, moov.end);
    if (!mvhd) return null;
    const body = Buffer.alloc(32);
    const { bytesRead } = await handle.read(body, 0, body.length, mvhd.start);
    const version = body[0];
    if (bytesRead < (version === 1 ? 32 : 20)) return null;
    // version/flags, created, modified, timescale, duration (64-bit fields in version 1)
    const timescale = body.readUInt32BE(version === 1 ? 20 : 12);
    const duration = version === 1 ? Number(body.readBigUInt64BE(24)) : body.readUInt32BE(16);
    if (!timescale || !duration) return null;
    return Math.round((duration / timescale) * 1000);
  } catch {
    return null;
  } finally {
    await handle?.close();
  }
}

/** The body of the first box of `type` between `from` and `to`. */
async function findBox(handle: FileHandle, type: string, from: number, to: number) {
  const header = Buffer.alloc(16);
  let at = from;
  for (let guard = 0; guard < 1000 && at + 8 <= to; guard++) {
    const { bytesRead } = await handle.read(header, 0, 16, at);
    if (bytesRead < 8) return null;
    let length = header.readUInt32BE(0);
    let headerLength = 8;
    if (length === 1) { // 64-bit size follows the type
      if (bytesRead < 16) return null;
      length = Number(header.readBigUInt64BE(8));
      headerLength = 16;
    } else if (length === 0) length = to - at; // runs to the end
    if (length < headerLength) return null;
    if (header.toString('latin1', 4, 8) === type) return { start: at + headerLength, end: Math.min(to, at + length) };
    at += length;
  }
  return null;
}
