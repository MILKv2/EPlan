import assert from 'node:assert/strict';
import { test } from 'node:test';
import { warsawDate, watchedDates } from '../src/calendar.ts';

test('dates are Polish, not UTC', () => {
  // Monday 00:30 in Warsaw is still Sunday in UTC.
  assert.equal(warsawDate(new Date('2026-11-29T23:30:00Z')), '2026-11-30');
});

test('watches today and the next four school days', () => {
  assert.deepEqual(watchedDates(new Date('2026-11-24T08:00:00Z')), ['2026-11-24', '2026-11-25', '2026-11-26', '2026-11-27', '2026-11-30']);
  // Friday: over the weekend.
  assert.deepEqual(watchedDates(new Date('2026-11-27T15:00:00Z')), ['2026-11-27', '2026-11-30', '2026-12-01', '2026-12-02', '2026-12-03']);
  // Sunday: no today, and Wednesday is already watched (its substitutions can go up at the weekend).
  assert.deepEqual(watchedDates(new Date('2026-12-06T10:00:00Z')), ['2026-12-07', '2026-12-08', '2026-12-09', '2026-12-10', '2026-12-11']);
});
