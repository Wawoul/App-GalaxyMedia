/**
 * Video wall geometry. Screens in a group are placed on a shared canvas (the "arrangement"); each TV
 * plays the whole picture but shows only its own part. The server works out that part, as fractions
 * of the whole wall, so the player needs no geometry beyond "scale up and shift".
 */
export interface Placed {
  screenId: string;
  x: number;
  y: number;
  w: number;
  h: number;
}

/** A screen's part of the wall, each value 0..1 of the wall's width or height. */
export interface WallRect {
  x: number;
  y: number;
  w: number;
  h: number;
}

const round = (n: number) => Math.round(n * 1e6) / 1e6; // a stable value, so an unchanged wall never looks changed

/** null when there is no wall to speak of: fewer than two placed screens, or this one is not placed. */
export function wallRect(members: Placed[], screenId: string): WallRect | null {
  const me = members.find((m) => m.screenId === screenId);
  if (!me || members.length < 2) return null;
  const left = Math.min(...members.map((m) => m.x));
  const top = Math.min(...members.map((m) => m.y));
  const width = Math.max(...members.map((m) => m.x + m.w)) - left;
  const height = Math.max(...members.map((m) => m.y + m.h)) - top;
  if (width <= 0 || height <= 0) return null;
  return {
    x: round((me.x - left) / width),
    y: round((me.y - top) / height),
    w: round(me.w / width),
    h: round(me.h / height),
  };
}
