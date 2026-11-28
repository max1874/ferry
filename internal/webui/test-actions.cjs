// Drive the keyboard entry point, including for messages revealed by a jump.
async function openMessageActions(article) {
  await article.press('Shift+F10');
  const actions = article.getByRole('group', {name: 'Message actions'});
  await actions.waitFor();
  return actions;
}

async function clickMessageAction(article, name) {
  const actions = await openMessageActions(article);
  await actions.getByRole('button', {name, exact: true}).click();
}

// Select messages and Clear history are items of the chat bar's More options menu.
async function clickChatAction(page, id) {
  const more = page.locator('#chat-more');
  if (await more.getAttribute('aria-expanded') !== 'true') await more.click();
  await page.locator(`#chat-more-menu ${id}`).click();
}

module.exports = {openMessageActions, clickMessageAction, clickChatAction};
