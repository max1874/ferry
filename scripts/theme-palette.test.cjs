const {test}=require('node:test');
const {updateThemePalette}=require('./check-theme-palette.cjs');

test('shared palette, startup colors and both design-reference tables match production definitions',()=>{
  updateThemePalette();
});
