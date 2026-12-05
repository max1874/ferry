# Changing server

> English | [简体中文](change-server.zh-Hans.md)

**Decided (Max, 2026-11-30)**: Android and iOS open Change server over the current session, reusing the existing Connect screen and its visual layout. It has Cancel and no Settings shortcut. The existing server, credential, timeline, unsent draft and files stay intact while another connection is being entered or attempted.

Cancel, a failed connection or an obsolete response returns to the current session without submitting its draft. Only a confirmed connection to the replacement server retires the old chat and clears its unsent work. Connect asks for confirmation when that replacement would discard text saved in any timeline of the previous connection, a current draft or queued files; a confirmation from an earlier attempt cannot authorize a later one. A successful join is not repeated just because the following Session read needs to be retried.

Acceptance: open and cancel with both text and files staged; fail a connection and cancel; cancel a delayed connection and let it respond afterwards. None may replace the old session. A successful connection must replace it once, use the new credential and read the new server's settings before enabling Send.
