# Large files and transfer limits

> English | [简体中文](large-files.zh-Hans.md)

**Decided (Max, 2026-11-30)**: Ferry streams file bodies between HTTP connections and disk instead of holding a complete upload or download in application memory. The default per-file limit is **512 MiB**, configurable from **1 byte to 56 GiB** in Settings on Web, Android and iOS. The UI labels binary units B, KB, MB and GB (1 KB = 1024 B).

## Boundaries

The slider and numeric field describe the same value. Moving either does not change the server until Save. A save includes the value last read; if another device changed it, Ferry reads the new value and asks the user to review it, without overwriting that change automatically. A failed or lost write response offers a new read, not a repeat write.

The limit applies to each new upload. The server captures it before reading a file, so changing Settings does not interrupt an upload already admitted. Lowering the limit does not delete existing files or make them undownloadable. Native clients stage selected files on disk and keep the ordered Send queue: nothing uploads before Send, and a failed file and the remaining queue stay available for a deliberate retry. Temporary files are released when their draft or transfer is discarded. Transfers remain foreground-only on native apps.

[Maximum image size](image-size.md) is a separate presentation policy: default **16 MiB**, configurable **1–64 MiB**, applied per newly published image without changing bytes/name/MIME or aborting a mixed batch. Explicit image presentation permits previews up to a technical **64 MiB** bound; explicit file presentation stays a download card. Legacy rows without the field retain their **8 MiB** policy. Preview reads check actual received bytes, including responses without Content-Length, and native decoding remains downsampled, pixel-bounded and serialized. Android clipboard images and iOS provider images now use private disk snapshots instead of the former clipboard-size rejection. The ordinary file limit still governs admission; profile-photo limits stay independent.

Streaming removes the full-file memory requirement; it does not reserve disk space or guarantee that a 56 GiB transfer fits a particular device. A disk or connection failure must be visible and must not publish a partial message. Transfer deadlines scale with the admitted file size while remaining finite.

The iOS Photos picker requests the current representation offered by the system. The provider can still choose a representation; this does not promise byte identity with the original Photos-library asset. Once an attachment is stored by Ferry, downloading preserves those stored bytes.

## Released-client compatibility

The original `/api/v1/messages` feed stays closed: unchanged message fields, with files over 64 MiB excluded **before pagination**. New clients opt in with `after_edit=0`; this feed can contain larger files. Edit capability fields are absent until text editing is introduced. Old native clients can keep using the server but cannot discover larger files until upgraded. New native clients use the legacy 64 MiB limit when an older server does not advertise its limit.

## Acceptance

- Transfer a file over 64 MiB between modern clients; compare its downloaded bytes. A legacy feed still pages through later readable rows.
- Set a small limit, reject a larger file before staging/upload, and accept a file at the boundary.
- Edit the limit concurrently from two clients: the stale save gets a conflict and reads the current value without replaying it.
- Abort or truncate multipart input, add an unexpected part, or exhaust disk: no partial message or orphaned published file remains.
- Receive an oversized or chunked preview: stop the bounded read and keep the download card usable.
- Leave a native transfer or discard a draft and verify temporary files are released; a successful download matches the attachment stored by the server.
