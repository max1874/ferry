// Synthetic equivalent of the reported date-separated 14-item message.
// Do not add blank lines after dates in the default fixture: preserving those
// paragraph boundaries and visible soft breaks is part of the contract.
function dateSequence(separateLists = false) {
  const groups = [[1,3], [4,6], [7,8], [9,11], [12,14]];
  return ['Reading plan', ...groups.map(([start, end], i) => {
    const items = [];
    for (let n = start; n <= end; n++) items.push(n + '. **Item ' + n + '**' + (n === 1 ? ' — *first installment*' : ' — notes'));
    return '**2026-12-0' + (i + 1) + '**\n' + (separateLists ? '\n' : '') + items.join('\n');
  }), 'End of plan.'].join('\n\n');
}
module.exports = {dateSequence};
