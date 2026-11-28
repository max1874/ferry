# What’s new in Ferry: a visual guide

[简体中文](whats-new.zh-Hans.md) · [README](../README.md) · [Setup and backup](fork-guide.md)

These are ten things the fork adds to the original Ferry workflow. Select an image to see it at full size. The screenshots show the English Web app with fictional messages and files. The Docker and API illustrations are reference guides, not installation screenshots.

## 1. Send files

The limit is **512 MiB per file**, up from 64 MiB. Pick or drop multiple items, remove any you do not want, then press **Send**. In the example below the first file reached the other browser before a simulated interruption. Retrying sent only the files still in the queue.

[![Interrupted send with the remaining files still queued](images/fork/retry-queue.png)](images/fork/retry-queue.png)

[Queue before sending](images/fork/queue.png). On Android you can cancel preparation or stop the queue after the current upload. The iOS source also includes multi-select from Photos and cancellation of an individual download; no iOS device capture is shown here.

## 2. Write and edit messages

Two devices can correct the same text. If someone saved first, you can compare their version with your unsaved draft before choosing what to keep. The original sender, time and position do not change.

[![An unsaved correction alongside a newer posted version](images/fork/edit-conflict.png)](images/fork/edit-conflict.png)

[Edit a posted message](images/fork/edit.png) · [Set the long-paste and physical-keyboard behavior](images/fork/paste-options.png). Pasting a long message as a `.txt` queues it; it does not send it.

## 3. Organize messages and files

Right-click or long-press the group to act on its files together. The outline shows the target. Opening an individual file’s menu acts only on that original. When selecting for deletion, a dash in the group checkbox means only some members are selected.

[![The outlined file group and its actions](images/fork/group-actions.png)](images/fork/group-actions.png)

[Photo grid and attached document](images/fork/batch.png) · [Single-message actions](images/fork/context-menu.png) · [Bulk selection](images/fork/recall.png)

## 4. Search history and save favorites

Here, **Images** with a blank search field finds the two photos from a three-file send. The document is excluded. Each result has its own **Go to message** control. Search covers the selected timeline, not just the rows already on screen.

[![Image-only search with two results and an empty query](images/fork/search-by-type.png)](images/fork/search-by-type.png)

[Search by filename](images/fork/search.png) · [See stars from another browser](images/fork/favorites.png). Removing a star keeps the message.

## 5. Browse photos

Open an eligible image in the chat, Search or Favorites. Use the arrows or choose a thumbnail; the current image stays centered in the strip. **Save** downloads the original file, not the thumbnail. Images over **8 MiB** are download-only.

[![Image gallery with navigation, thumbnail strip and Save](images/fork/image-gallery.png)](images/fork/image-gallery.png)

## 6. Preview links and watch videos

Open a video’s **title** to visit YouTube, or its **thumbnail** to play it here if embedding is permitted. The published description, when available, takes up to two lines. The example uses controlled preview metadata and artwork, not a live publisher account.

[![A video preview and a website preview in one message](images/fork/card.png)](images/fork/card.png)

[Preview settings](images/fork/timeline-content.png): turn off YouTube previews separately, or choose **Address only** for all links.

## 7. Export conversations and download files

Download one original, just `conversation.txt`, or the entire timeline as one ZIP. **Save group** in a file group’s menu downloads only its represented files (up to 200) and omits the transcript. Neither ZIP is stored temporarily on the server.

[![Full ZIP and separate downloads in the Web export view](images/fork/export-browser.png)](images/fork/export-browser.png)

[Incremental folder export](images/fork/export.png) · [Two CLI runs against the same folder](images/fork/cli-incremental-export.png). The CLI example shows which files were verified and reused; the CLI reads **Default** only.

## 8. Personalize the chat

Give this browser a nickname and picture without renaming its messages on other devices. When changing a photo, the dimmed area is excluded from the crop. Only **Save** replaces the old picture.

[![Local profile photo editor with crop, zoom and rotation controls](images/fork/profile-crop.png)](images/fork/profile-crop.png)

[Local profile](images/fork/settings.png) · [Dark theme, size and spacing preview](images/fork/appearance-preview.png) · [Sidebar and bottom composer](screenshot-web.png) · [Notice shown on Local](images/fork/server-notice.png)

## 9. Protect access

The **local app lock** controls opening Ferry in this browser. The **shared access password** controls new devices joining the server. Neither encrypts the files. A blank password field does not turn protection off.

[![The separate Local app lock and Shared access password controls](images/fork/passwords.png)](images/fork/passwords.png)

## 10. Install the fork and connect other tools

Docker Compose builds the server and Web app from your checkout. The diagram shows the documented configuration, not a live deployment. Back up the existing data volume before an upgrade.

[![From the fork checkout to a local Docker image and persistent volume](images/fork/checkout-compose.png)](images/fork/checkout-compose.png)

[API field guide](images/fork/api-field-guide.png) · [OpenAPI specification](../api/openapi.yaml). For an individual download, `sent` means the server wrote the response; it does **not** certify that the browser saved it.

**Also in the Web sidebar:** [switch timelines](images/fork/timeline-picker.png) or [review a clear-history confirmation](images/fork/clear-history.png). Clearing or removing a timeline requires the exact English phrase `Delete all`.
