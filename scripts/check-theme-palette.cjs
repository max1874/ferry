#!/usr/bin/env node
// Generated documentation reads production definitions, never a second color list.
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const root = path.resolve(__dirname, '..');
const read = file => fs.readFileSync(path.join(root, file), 'utf8');
const sources = {
  web:'internal/webui/assets/theme.css',
  android:'android/app/src/main/java/com/max1874/ferry/FerryTheme.kt',
  ios:'ios/Ferry/Ferry/FerryTheme.swift',
  accent:'ios/Ferry/Ferry/Assets.xcassets/AccentColor.colorset/Contents.json',
};
function block(source, marker) {
  const start=source.indexOf(marker);
  assert(start>=0, 'Missing palette block: '+marker);
  const open=source.indexOf('{',start), close=source.indexOf('}',open);
  assert(open>=0&&close>open, 'Unclosed palette block: '+marker);
  return source.slice(open+1,close);
}
function cssDeclarations(body) {
  const result={};
  for(const match of body.matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) {
    assert(!(match[1] in result), 'Duplicate palette declaration '+match[1]);
    result[match[1]]=match[2].trim();
  }
  return result;
}
const hex = value => {
  assert(/^#[\da-f]{6}$/i.test(value), 'Expected opaque sRGB color: '+value);
  return value.toUpperCase();
};
function loadPalette() {
  const css=read(sources.web), light=cssDeclarations(block(css,':root {'));
  const explicitDark=cssDeclarations(block(css,':root[data-theme="dark"]'));
  const fallback=cssDeclarations(block(css,':root:not([data-theme])'));
  assert.deepEqual(fallback,explicitDark,'CSS system fallback must equal explicit Dark');
  const web={light,dark:{...light,...explicitDark}};
  const kotlin=read(sources.android), android={};
  for(const mode of ['light','dark']) {
    const body=kotlin.match(new RegExp('private val '+mode+'Colors = FerryColors\\(([\\s\\S]*?)\\n\\)'));
    assert(body,'Missing Android '+mode+' palette');android[mode]={};
    for(const m of body[1].matchAll(/(\w+)\s*=\s*Color\(0xFF([\dA-Fa-f]{6})\)/g)) android[mode][m[1]]='#'+m[2].toUpperCase();
  }
  const swift=read(sources.ios), ios={};
  for(const m of swift.matchAll(/static let (\w+)\s*=\s*(?:adaptive|color)\(0x([\dA-Fa-f]{6}),\s*0x([\dA-Fa-f]{6})([^)]*)\)/g)) {
    const high=m[4].match(/increasedLight:\s*0x([\dA-Fa-f]{6}),\s*increasedDark:\s*0x([\dA-Fa-f]{6})/);
    ios[m[1]]={light:'#'+m[2].toUpperCase(),dark:'#'+m[3].toUpperCase(),high:high?{light:'#'+high[1].toUpperCase(),dark:'#'+high[2].toUpperCase()}:null};
  }
  const accent={};
  for(const item of JSON.parse(read(sources.accent)).colors) {
    const mode=item.appearances?.some(a=>a.appearance==='luminosity'&&a.value==='dark')?'dark':'light';
    const c=item.color.components;
    assert.equal(Number(c.alpha),1,'Accent must be opaque');
    accent[mode]='#'+['red','green','blue'].map(k=>(/^0x/i.test(c[k])?parseInt(c[k].slice(2),16):Math.round(Number(c[k])*255)).toString(16).padStart(2,'0')).join('').toUpperCase();
  }
  const boot=read('internal/webui/assets/theme-boot.js');
  const bootColors=boot.match(/theme === 'dark' \? '(#[\da-f]{6})' : '(#[\da-f]{6})'/i);
  assert(bootColors,'Startup theme-color pair must remain explicit and reviewable');
  assert.equal(hex(bootColors[1]),hex(web.dark['--base']),'Dark startup chrome matches canvas');
  assert.equal(hex(bootColors[2]),hex(web.light['--base']),'Light startup chrome matches canvas');
  const meta=read('internal/webui/assets/index.html').match(/<meta name="theme-color" content="(#[\da-f]{6})">/i);
  assert(meta);assert.equal(hex(meta[1]),hex(web.light['--base']),'Initial browser chrome matches light canvas');
  const scheme=kotlin.match(/private fun FerryColors\.materialScheme\(inverse: FerryColors\) = ColorScheme\(([\s\S]*?)\n\)/);
  assert(scheme,'Missing Material3 role mapping');
  const material=[...scheme[1].matchAll(/^\s*(\w+)\s*=\s*([^,\n]+),/gm)].map(m=>[m[1],m[2].trim()]);
  assert.equal(material.length,48,'Review/document every Material3 role if the API changes');
  const derived={};
  for(const name of ['queue','queueOutline']) {
    const m=kotlin.match(new RegExp('val '+name+': Color get\\(\\) = ([^\\n]+)'));
    assert(m,'Missing Android '+name+' formula');derived[name]=m[1];
  }
  return {web,android,ios,accent,material,derived};
}
// Role correspondence contains names and meanings only. Colors come from the files above.
const common=[
  ['Main canvas','主背景','Page content behind cards','卡片后方的页面内容','--base','canvas','canvasUIColor'],
  ['Navigation','导航','Sidebar, app chrome','侧栏与应用框架','--navigation','navigation','navigation'],
  ['Panel','面板','Cards and incoming messages','卡片与收到的消息','--raised','panel','panel'],
  ['Inset panel','内嵌面板','Nested content and code/quote blocks','嵌套内容、代码与引用块','--soft','inset','inset'],
  ['Input','输入框','App-owned text fields','应用自有文字输入区','--field','input','input'],
  ['Overlay','浮层','Web menus; Android elevated surfaces','Web 菜单与 Android 浮层','--menu','elevated',null],
  ['Hover','悬停','Pointer hover and highest Android surface','指针悬停与 Android 最高层表面','--hover','hover',null],
  ['Selected','选中','Selection with a separate state indicator','配合独立状态指示的选择','--selected','selected','selected'],
  ['Outgoing message','发出的消息','Current-device message bubble','当前设备的消息气泡','--outgoing','outgoing','outgoing'],
  ['Divider','分隔线','Decorative separation','装饰性分隔','--border','divider','divider'],
  ['Control outline','控件轮廓','Essential boundaries, field outline','必要边界与输入框轮廓','--control-border','outline','outline'],
  ['Primary text','主要文字','App-owned foreground','应用自有前景文字','--text','text','primaryText'],
  ['Secondary text','次要文字','Metadata, hints and placeholders','元数据、提示与占位文字','--muted','secondaryText','secondaryUIColor'],
  ['Blue accent / focus','蓝色强调／焦点','Web focus/links and Android primary','Web 焦点/链接与 Android 主色','--focus','accent',null],
  ['Error','错误','Error text and icons','错误文字与图标','--error','error','errorText'],
  ['Warning','警告','Warning and offline text','警告与离线文字','--warning','warning','warningText'],
];
const extras=[
  ['--contrast','Primary filled action','主要填充操作'],
  ['--on-contrast','Label on the primary action','主要操作上的标签'],
  ['--danger-fill','Destructive filled action','破坏性填充操作'],
  ['--on-danger','Label on the destructive action','破坏性操作上的标签'],
  ['--success','Positive status','正向状态'],
  ['--tag-ground','Opaque backing of a tag chip','标签的不透明底色'],
  ['--tag-tint','Semantic tag color mixed into its backing','混入底色的标签语义颜色比例'],
  ['--storage-track','Storage indicator track','存储指示器轨道'],
  ['--composer-shadow','Composer elevation shadow','输入区的层次阴影'],
  ['--faint','Alias for secondary text','次要文字的别名'],
  ['--focus-border','Alias for control outline','控件轮廓的别名'],
  ['--link','Alias for focus/accent','焦点／强调色的别名'],
];
const code=value=>String.fromCharCode(96)+value+String.fromCharCode(96);
function table(headers,rows) {
  return ['| '+headers.join(' | ')+' |','| '+headers.map(()=>'---').join(' | ')+' |',...rows.map(r=>'| '+r.join(' | ')+' |')].join('\n');
}
function generated(palette,language) {
  const zh=language==='zh', {web,android,ios,accent,material,derived}=palette;
  const documentedWeb=new Set([...common.map(r=>r[4]),...extras.map(r=>r[0])]);
  assert.deepEqual(Object.keys(web.light).sort(),[...documentedWeb].sort(),'Every Web palette token needs a documented role');
  const documentedAndroid=new Set([...common.map(r=>r[5]),'onAccent']);
  assert.deepEqual(Object.keys(android.light).sort(),[...documentedAndroid].sort(),'Every Android palette color needs a documented role');
  assert.deepEqual(Object.keys(android.dark).sort(),[...documentedAndroid].sort(),'Both Android palettes define the same roles');
  const documentedIOS=new Set([...common.map(r=>r[6]).filter(Boolean),'onAccent']);
  assert.deepEqual(Object.keys(ios).sort(),[...documentedIOS].sort(),'Every explicit iOS palette color needs a documented role');
  const rows=common.map(r=>{
    const [en,cn,useEN,useCN,css,kotlin,swift]=r;
    for(const mode of ['light','dark']) {
      assert.equal(android[mode][kotlin],hex(web[mode][css]),mode+' shared role '+css);
      if(swift)assert.equal(ios[swift][mode],hex(web[mode][css]),mode+' iOS shared role '+swift);
    }
    return [zh?cn:en,zh?useCN:useEN,code(hex(web.light[css])),code(hex(web.dark[css])),code(css),code(kotlin),swift?code(swift):(zh?'原生／见下文':'Native / see below')];
  });
  const extraRows=extras.map(([token,en,cn])=>[code(token),zh?cn:en,code(web.light[token]),code(web.dark[token])]);
  const native=[
    [zh?'Android 蓝色操作的标签':'Android label on blue action','onAccent',android.light.onAccent,android.dark.onAccent],
    [zh?'iOS 青色强调色':'iOS cyan accent','AccentColor asset',accent.light,accent.dark],
    [zh?'iOS 填充青色操作的标签':'iOS label on filled cyan action','onAccent',ios.onAccent.light,ios.onAccent.dark],
    [zh?'iOS 增强对比度：次要文字':'iOS Increase Contrast: secondary text','secondaryUIColor',ios.secondaryUIColor.high?.light,ios.secondaryUIColor.high?.dark],
    [zh?'iOS 增强对比度：控件轮廓':'iOS Increase Contrast: control outline','outline',ios.outline.high?.light,ios.outline.high?.dark],
  ];
  for(const row of native)assert(row[2]&&row[3],'Missing explicit native palette variant');
  return [
    zh?'此区域由生产代码生成；请使用下方命令更新，不要手工复制颜色。':'This region is generated from production definitions. Update it with the command below; do not copy color values by hand.',
    table(zh?['角色','用途','浅色','深色','Web','Android','iOS']:['Role','Use','Light','Dark','Web','Android','iOS'],rows),
    zh?'### Web 专用角色与别名':'### Web-specific roles and aliases',
    table(zh?['Token','用途','浅色','深色']:['Token','Use','Light','Dark'],extraRows),
    zh?'### 原生强调色与辅助功能变体':'### Native accent and accessibility variants',
    table(zh?['角色','定义','浅色','深色']:['Role','Definition','Light','Dark'],native.map(r=>[r[0],code(r[1]),code(r[2]),code(r[3])])),
    zh?'### Android 派生颜色':'### Android derived colors',
    table(zh?['角色','生产表达式']:['Role','Production expression'],Object.entries(derived).map(([k,v])=>[code(k),code(v)])),
    zh?'### Android Material3 角色对应':'### Android Material3 role mapping',
    table(zh?['Material3 角色','生产表达式']:['Material3 role','Production expression'],material.map(([k,v])=>[code(k),code(v)])),
  ].join('\n\n');
}
const start='<!-- theme-palette:start -->',end='<!-- theme-palette:end -->';
function updateThemePalette({write=false}={}) {
  const palette=loadPalette();
  for(const [file,lang] of [['docs/design-system.md','en'],['docs/design-system.zh-Hans.md','zh']]) {
    const current=read(file),a=current.indexOf(start),b=current.indexOf(end);
    assert(a>=0&&b>a&&current.indexOf(start,a+start.length)===-1&&current.indexOf(end,b+end.length)===-1,'Exactly one generated palette region in '+file);
    const expected=current.slice(0,a+start.length)+'\n\n'+generated(palette,lang)+'\n\n'+current.slice(b);
    if(write)fs.writeFileSync(path.join(root,file),expected);
    else assert.equal(current,expected,file+' palette is stale; run node scripts/check-theme-palette.cjs --write, then review both languages');
  }
  return {commonRoles:common.length,webExtraRoles:extras.length,materialRoles:palette.material.length,languages:2};
}
if(require.main===module) {
  const args=process.argv.slice(2);
  assert(args.length===0||(args.length===1&&args[0]==='--write'),'Usage: node scripts/check-theme-palette.cjs [--write]');
  console.log(JSON.stringify({status:'passed',...updateThemePalette({write:args[0]==='--write'})}));
}
module.exports={updateThemePalette};
