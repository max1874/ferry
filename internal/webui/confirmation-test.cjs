// Start before the initiating action, then await the returned decision receipt.
async function decideConfirmation(page, accept = true) {
  const dialog = await page.waitForEvent('dialog');
  const message = dialog.message();
  if (accept) await dialog.accept();
  else await dialog.dismiss();
  return message;
}

module.exports = {decideConfirmation};
