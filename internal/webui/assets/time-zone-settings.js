// These controls share the existing browser preferences; no server request is needed.
function createTimeZoneSettings({root, preferences}) {
  const $ = id => root.querySelector('#' + id);
  const device = $('device-time-zone'), deviceField = $('device-time-zone-field');
  for (const zone of FerryTimeDisplay.catalog()) {
    const option = new Option(zone, zone);
    option.disabled = !FerryTimeDisplay.supported(zone);
    device.add(option);
  }
  function sync() {
    const custom = preferences['custom-time-zone'];
    deviceField.hidden = !custom;
    device.disabled = !custom;
    const unsupported = custom && !FerryTimeDisplay.supported(preferences['device-time-zone']);
    const message = unsupported ?
      'This time zone is not supported by this browser. Times use the device time zone: ' + FerryTimeDisplay.device() + '. Your choice is kept.' :
      custom ? 'Only this browser uses ' + FerryTimeDisplay.zone + '.' :
        'Following the device time zone: ' + FerryTimeDisplay.device() + '.';
    const status = $('time-zone-effective');
    if (status.textContent !== message) status.textContent = message;
  }
  return {sync};
}
