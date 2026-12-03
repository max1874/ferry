package limits

// Files above the default require an explicit server setting. Keep the hard
// ceiling within exact integer ranges used by every Ferry client.
const MaxFileBytes int64 = 56 << 30
const DefaultMaxFileBytes int64 = 512 << 20
