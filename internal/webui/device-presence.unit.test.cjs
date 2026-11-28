const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const vm = require('node:vm');
const {lastSeenText, ageAt, presenceText} = vm.runInNewContext(readFileSync(join(__dirname, 'assets/device-presence.js'), 'utf8') + '\n;FerryPresence');

test('last seen reads in seconds, minutes, hours, days, months and years', () => {
  const s = 1000, m = 60 * s, h = 60 * m, d = 24 * h;
  for (const [age, text] of [[-5, 'just now'], [0, 'just now'], [4999, 'just now'], [5 * s, '5 seconds ago'], [59 * s + 999, '59 seconds ago'],
    [m, '1 minute ago'], [2 * m, '2 minutes ago'], [59 * m, '59 minutes ago'], [h, '1 hour ago'], [23 * h, '23 hours ago'],
    [d, '1 day ago'], [29 * d, '29 days ago'], [30 * d, '1 month ago'], [59 * d, '1 month ago'], [60 * d, '2 months ago'],
    [364 * d, '11 months ago'], [365 * d, '1 year ago'], [3 * 365 * d + 10 * d, '3 years ago']]) {
    assert.equal(lastSeenText(age), text, `${age} ms`);
  }
});

test('ages use the server clock; unrecorded and unreported presence stay distinct', () => {
  const now = Date.parse('2026-11-28T19:00:00Z');
  assert.equal(ageAt({last_seen_at: '2026-11-28T18:57:30.5Z'}, now), 149500);
  assert.equal(ageAt({last_seen_at: '2026-11-28T19:00:05Z'}, now), 0, 'never negative');
  assert.equal(ageAt({}, now), null); assert.equal(ageAt({last_seen_at: 'garbage'}, now), null);
  assert.equal(ageAt({last_seen_at: '2026-11-28T18:57:30Z'}, NaN), undefined, 'an older server sends no server_time');
  assert.equal(presenceText(undefined, 0), '');
  assert.equal(presenceText(null, 0), 'Not seen since the server update');
  assert.equal(presenceText(55 * 1000, 10 * 1000), 'Last seen 1 minute ago', 'time since the list counts too');
});
