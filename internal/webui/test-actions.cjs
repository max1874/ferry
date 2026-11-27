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

module.exports = {openMessageActions, clickMessageAction};
