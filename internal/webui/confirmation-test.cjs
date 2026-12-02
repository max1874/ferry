// Start before the initiating action, then await the returned decision receipt.
async function decideConfirmation(page, accept = true) {
  const dialog = page.locator('#app-confirm-dialog');
  await dialog.waitFor({state: 'visible'});
  const message = await dialog.locator('#app-confirm-message').innerText();
  await dialog.locator(accept ? '#app-confirm-accept' : '#app-confirm-cancel').click();
  return message;
}

module.exports = {decideConfirmation};
