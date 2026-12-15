const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync(__dirname + '/assets/time-zone.js', 'utf8') + '\nthis.api = FerryTimeDisplay;';
function api(deviceZone = 'America/Sao_Paulo') {
  const scope = {Date, Intl:{
    DateTimeFormat:function(locale = [], options = {}) {
      return new Intl.DateTimeFormat(locale, {timeZone:deviceZone, ...options});
    },
    supportedValuesOf:Intl.supportedValuesOf,
  }};
  vm.runInNewContext(source, scope);
  return {display:scope.api, changeDeviceZone(value) { deviceZone = value; }};
}

test('no override follows the current OS zone without changing UTC instants', () => {
  const {display:f, changeDeviceZone} = api(), instant = '2026-01-01T00:30:00Z';
  assert.equal(f.zone, 'America/Sao_Paulo');
  assert.equal(f.format(instant, 'time', undefined, 'en-GB'), '21:30');
  assert.equal(f.format(instant, 'date', undefined, 'en-GB'), '31/12/2025');
  changeDeviceZone('Asia/Tokyo');
  assert.equal(f.zone, 'Asia/Tokyo');
  assert.equal(f.format(instant, 'time', undefined, 'en-GB'), '09:30');
  assert.equal(f.format(instant, 'date', undefined, 'en-GB'), '01/01/2026');
  assert.equal(new Date(instant).toISOString(), '2026-01-01T00:30:00.000Z');
});

test('custom IANA choice stays fixed until disabled, then follows the current OS zone', () => {
  const {display:f, changeDeviceZone} = api(), instant = '2026-01-01T00:30:00Z';
  f.setZone('America/New_York');
  assert.equal(f.format(instant, 'time', undefined, 'en-GB'), '19:30');
  changeDeviceZone('Asia/Tokyo');
  assert.equal(f.zone, 'America/New_York');
  assert.equal(f.format(instant, 'time', undefined, 'en-GB'), '19:30');
  f.setZone(null);
  assert.equal(f.zone, 'Asia/Tokyo');
  assert.equal(f.format(instant, 'time', undefined, 'en-GB'), '09:30');
});

test('display formatting respects IANA daylight-saving transitions, midnight and non-hour offsets', () => {
  const {display:f} = api();
  const fmt = (instant, zone, style = 'time') => f.format(instant, style, zone, 'en-GB');
  assert.equal(fmt('2026-03-08T06:59:00Z', 'America/New_York'), '01:59');
  assert.equal(fmt('2026-03-08T07:00:00Z', 'America/New_York'), '03:00');
  assert.equal(fmt('2026-11-01T05:30:00Z', 'America/New_York'), '01:30');
  assert.equal(fmt('2026-11-01T06:30:00Z', 'America/New_York'), '01:30');
  assert.equal(fmt('2026-01-01T00:30:00Z', 'America/Sao_Paulo', 'date'), '31/12/2025');
  assert.equal(fmt('2026-01-01T00:30:00Z', 'Asia/Kathmandu'), '06:15');
  assert.equal(fmt('2026-01-01T00:30:00Z', 'UTC', 'date'), '01/01/2026');
});

test('unsupported choices use the current OS zone and supported aliases retain their identity', () => {
  const {display:f, changeDeviceZone} = api();
  for (const invalid of ['Local', 'UTC+03:00', '', '../UTC', 'Unknown/Region']) assert.equal(f.supported(invalid), false);
  f.setZone('Unknown/Region');
  assert.equal(f.zone, 'America/Sao_Paulo');
  changeDeviceZone('Asia/Tokyo');
  assert.equal(f.zone, 'Asia/Tokyo');
  assert.equal(f.format('2026-01-01T00:30:00Z', 'time', 'Unknown/Region', 'en-GB'), '09:30');
  for (const zone of ['US/Eastern', 'GMT', 'Etc/GMT+3']) {
    assert.ok(f.supported(zone));
    assert.ok(f.catalog(zone).includes(zone));
    f.setZone(zone);
    assert.equal(f.zone, zone);
  }
  assert.ok(f.catalog().includes('UTC'));
});

test('refresh updates the same timestamp element and tooltip without rewriting its instant', () => {
  const {display:f} = api(), instant = '2026-01-01T00:30:00Z';
  const element = {dataset:{}, dateTime:instant, textContent:'', title:''};
  f.stamp(element, instant, 'time', {prefix:'At ', suffix:'.', title:true});
  const original = element.textContent;
  f.setZone('Asia/Tokyo');
  f.refresh({querySelectorAll:() => [element]});
  assert.notEqual(element.textContent, original);
  assert.match(element.textContent, /^At .*\.$/);
  assert.match(element.title, / · Asia\/Tokyo$/);
  assert.equal(element.dateTime, instant);
  assert.equal(element.dataset.ferryInstant, instant);
  assert.equal(f.format('invalid'), 'Unknown time');
});
