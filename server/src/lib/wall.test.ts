import { describe, expect, it } from 'vitest';
import { wallRect, type Placed } from './wall.js';

const p = (screenId: string, x: number, y: number, w = 1, h = 0.5): Placed => ({ screenId, x, y, w, h });

describe('wallRect', () => {
  it('splits a row of three into thirds', () => {
    const row = [p('a', 0, 0), p('b', 1, 0), p('c', 2, 0)];
    expect(wallRect(row, 'a')).toEqual({ x: 0, y: 0, w: 0.333333, h: 1 });
    expect(wallRect(row, 'c')).toEqual({ x: 0.666667, y: 0, w: 0.333333, h: 1 });
  });

  it('does not care where on the canvas the wall sits', () => {
    const moved = [p('a', 5, 3), p('b', 6, 3)];
    expect(wallRect(moved, 'b')).toEqual({ x: 0.5, y: 0, w: 0.5, h: 1 });
  });

  it('handles a 2x2 grid, a gap for the bezels, and a portrait screen', () => {
    const grid = [p('a', 0, 0), p('b', 1, 0), p('c', 0, 0.5), p('d', 1, 0.5)];
    expect(wallRect(grid, 'd')).toEqual({ x: 0.5, y: 0.5, w: 0.5, h: 0.5 });
    const gap = [p('a', 0, 0), p('b', 1.1, 0)];
    expect(wallRect(gap, 'b')).toEqual({ x: 0.52381, y: 0, w: 0.47619, h: 1 });
    const mixed = [p('a', 0, 0, 1, 0.5), p('b', 1, 0, 0.5, 1)];
    expect(wallRect(mixed, 'a')).toEqual({ x: 0, y: 0, w: 0.666667, h: 0.5 });
  });

  it('is null without a wall: one screen, an unplaced screen', () => {
    expect(wallRect([p('a', 0, 0)], 'a')).toBeNull();
    expect(wallRect([p('a', 0, 0), p('b', 1, 0)], 'zzz')).toBeNull();
  });
});
