// Shared range used by the Server and native clients; file bodies are streamed.
(() => {
  const maxBytes = 60129542144;
  const defaultBytes = 536870912;
  globalThis.FerryFileLimit = Object.freeze({maxBytes, defaultBytes});
})();
