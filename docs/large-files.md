# Large files and transfer limits

> English | [简体中文](large-files.zh-Hans.md)

**Decided (Xalalau, 2026-12-02)**: Ferry streams file bodies between HTTP connections and disk instead of holding a complete upload or download in application memory. The default per-file limit is **512 MiB**, configurable from **1 byte to 56 GiB** in Settings on Web, Android and iOS. The UI labels binary units B, KB, MB and GB (1 KB = 1024 B).

## Boundaries

The slider and numeric field describe the same value. Moving either does not change the server until Save. A save includes the value last read; if another device changed it, Ferry reads the new value and asks the user to review it, without overwriting that change automatically. A failed or lost write response offers a new read, not a repeat write.

The limit applies to each new upload. The server captures it before reading a file, so changing Settings does not interrupt an upload already admitted. Lowering the limit does not delete existing files or make them undownloadable. Native clients stage selected files on disk and keep the ordered Send queue: nothing uploads before Send, and a failed file and the remaining queue stay available for a deliberate retry. Temporary files are released when their draft or transfer is discarded. Transfers remain foreground-only on native apps.

Inline image previews have a separate **8 MiB** byte ceiling. Larger images are file cards with their original download available. Preview reads check the bytes actually received, including responses without Content-Length. Native image decoding also uses a bounded display size. Android keyboard image paste retains its separate **16 MiB** ceiling; use Files or Photos for a larger image. This distinction is stated in Settings and in paste failures.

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
