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

// Favorites and Search are chat bar shortcuts. From another view, return to Timeline first.
async function openChatView(page, view, how = 'click') {
  const shortcut = page.locator(`#chat-${view}`);
  if (!await shortcut.isVisible()) {
    await page.locator('#timeline-button')[how === 'tap' ? 'tap' : 'click']();
    await shortcut.waitFor();
  }
  if (how === 'press') await shortcut.press('Enter');
  else if (how === 'evaluate') await shortcut.evaluate(b => b.click());
  else await shortcut[how]();
}

// Open a main view by name: sidebar destinations directly, Favorites and Search through the chat bar.
async function openView(page, view) {
  if (view === 'search' || view === 'favorites') return openChatView(page, view);
  await page.locator(`#${view === 'devices' ? 'device' : view}-button`).click();
}

module.exports = {openMessageActions, clickMessageAction, clickChatAction, openChatView, openView};
