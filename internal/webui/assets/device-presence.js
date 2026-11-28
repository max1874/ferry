// "Last seen" on the Devices page. Ages are measured on the server's clock (server_time), so a
// device whose clock is off still reads correctly; the page adds its own elapsed time between lists.
const FerryPresence = (() => {
  const units = [['year', 365 * 86400], ['month', 30 * 86400], ['day', 86400], ['hour', 3600], ['minute', 60], ['second', 1]];
  // Under five seconds is "just now": an open device polls every couple of seconds.
  function lastSeenText(milliseconds) {
    const seconds = Math.floor(Math.max(0, milliseconds) / 1000);
    if (seconds < 5) return 'just now';
    const days = Math.floor(seconds / 86400);
    for (const [unit, size] of units) {
      if (seconds < size) continue;
      // A month is 30 days and a year 365, so 360–364 days still read as 11 months.
      const count = unit === 'month' ? Math.min(11, Math.floor(days / 30)) : Math.floor(seconds / size);
      return `${count} ${unit}${count === 1 ? '' : 's'} ago`;
    }
    return 'just now';
  }
  // The age when the list was built: undefined if this server doesn't report presence,
  // null for a device not seen since it started recording, otherwise milliseconds.
  function ageAt(device, serverTime) {
    if (!Number.isFinite(serverTime)) return undefined;
    const seen = typeof device.last_seen_at === 'string' ? Date.parse(device.last_seen_at) : NaN;
    return Number.isFinite(seen) ? Math.max(0, serverTime - seen) : null;
  }
  function presenceText(age, elapsed) {
    if (age === undefined) return '';
    return age === null ? 'Not seen since the server update' : `Last seen ${lastSeenText(age + elapsed)}`;
  }
  return {lastSeenText, ageAt, presenceText};
})();
