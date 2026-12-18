/**
 * "Where are we now" on the schedule calendar. The calendar's times are the SCREEN's clock, not the
 * admin's, so the line has to be placed using the screen's time zone - an admin abroad would
 * otherwise see it hours away from what the TV is actually doing.
 */
import type { Assignment } from '../types';

export interface LocalNow {
  day: number; // 0 = Sunday, matching the calendar's columns
  date: string; // "YYYY-MM-DD"
  minutes: number; // since local midnight
  label: string; // "Friday 14:32"
}

const SHORT = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
const LONG = ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'];

export function nowIn(timeZone: string, at: Date = new Date()): LocalNow {
  const format = (zone: string | undefined) =>
    new Intl.DateTimeFormat('en-GB', {
      timeZone: zone, weekday: 'short', year: 'numeric', month: '2-digit', day: '2-digit',
      hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
    }).formatToParts(at);
  let parts: Intl.DateTimeFormatPart[];
  try {
    parts = format(timeZone || undefined);
  } catch {
    parts = format(undefined); // a time zone name this browser does not know
  }
  const get = (type: string) => parts.find((p) => p.type === type)?.value ?? '';
  const day = Math.max(0, SHORT.indexOf(get('weekday')));
  return {
    day,
    date: `${get('year')}-${get('month')}-${get('day')}`,
    minutes: Number(get('hour')) * 60 + Number(get('minute')),
    label: `${LONG[day]} ${get('hour')}:${get('minute')}`,
  };
}

const toMinutes = (time: string) => Number(time.slice(0, 2)) * 60 + Number(time.slice(3, 5));
const dayNumber = (date: string) => Date.parse(`${date.slice(0, 10)}T00:00:00Z`) / 86_400_000;

/** Same rules as the server and player (server/src/lib/schedule.ts): keep the three in step. */
function isActive(a: Assignment, now: LocalNow): boolean {
  const timed = !!(a.start_time && a.end_time);
  const start = timed ? toMinutes(a.start_time!) : 0;
  const end = timed ? toMinutes(a.end_time!) : 0;
  const overnight = timed && start > end;
  // The small hours of an overnight slot belong to the day it started on.
  const tail = overnight && now.minutes < end;
  const today = dayNumber(now.date) - (tail ? 1 : 0);
  const weekday = tail ? (now.day + 6) % 7 : now.day;

  if (a.start_date && today < dayNumber(a.start_date)) return false;
  if (a.end_date && today > dayNumber(a.end_date)) return false;
  if (a.days_of_week?.length && !a.days_of_week.includes(weekday)) return false;
  if (a.week_interval > 1 && a.start_date) {
    const days = today - dayNumber(a.start_date);
    if (days >= 0 && Math.floor(days / 7) % a.week_interval !== 0) return false;
  }
  if (!timed) return true;
  return overnight ? now.minutes >= start || now.minutes < end : now.minutes >= start && now.minutes < end;
}

/**
 * The assignment a screen is playing now: highest priority, then direct-to-screen over group, then
 * newest (the list arrives newest first).
 */
export function activeNow(assignments: Assignment[], now: LocalNow): Assignment | undefined {
  return assignments
    .filter((a) => isActive(a, now))
    .sort((x, y) => y.priority - x.priority || Number(!!y.screen_id) - Number(!!x.screen_id))[0];
}
