// The demo runs entirely in memory. No microphone, storage, network or radio access.
const stations = [
 ['BrandMeister DMR','USA · 3100'],['D-STAR','REF001 C'],['P25','TG 10200'],
 ['BrandMeister DMR','World · 91'],['M17','M17-M17 C'],['System Fusion','YSF Room'],['NXDN','TG 31313']
];
const people = [
 ['N0ABC','Alex','FN31',45,410,29,42],['K1XYZ','Sam','FN42',49,540,30,40],
 ['G0XYZ','Jamie','IO91',51,5910,70,30],['W0DEMO','Chris','EM48',273,1320,18,46],
 ['F0ABC','Camille','JN18',54,6160,73,32]
];
const icons = {
 Home:'M3 11L12 3l9 8v10h-6v-7H9v7H3Z',
 Favorites:'M12 2l3 7 7 .5-5.5 5 1.5 7-6-4-6 4 1.5-7-5.5-5L9 9Z',
 Logbook:'M5 3h14q2 0 2 2v14q0 2-2 2H5q-2 0-2-2V5q0-2 2-2Zm3 0v18m4-13h5m-5 4h5',
 Settings:'M2 6h5m5 0h10M2 17h11m5 0h4M7 6a2.5 2.5 0 1 0 5 0 2.5 2.5 0 1 0-5 0M13 17a2.5 2.5 0 1 0 5 0 2.5 2.5 0 1 0-5 0'
};
const $=s=>document.querySelector(s), screenEl=$('#screen');
const button=(name,label,extra='')=>`<button data-action="${name}" ${extra}>${label}</button>`;
const row=(title,value)=>`<div class="line"><span>${title}</span><b>${value}</b></div>`;
const contacts=new Map([[2,1],[3,3],[4,4]]);
const delivery=new Map([...contacts.keys()].map(i=>[i,{qrz:true,wrl:true}]));
const logOptions={qrz:true,wrl:true};
const directions=['N','NE','E','SE','S','SW','W','NW'];
const ticks=Array.from({length:24},(_,i)=>
 `<path transform="rotate(${i*15} 100 100)" stroke="${i?'#a2b2be':'currentColor'}" d="M100 12V${i%6?20:30}"/>`).join('');
function compass(call,grid,bearing,distance){
 return `<div class="bearing"><svg viewBox="0 0 200 200" aria-hidden="true">
  <g fill="none" stroke-width="5"><circle cx="100" cy="100" r="88" stroke="#385265"/>${ticks}</g>
  <path transform="rotate(${bearing} 100 100)" fill="currentColor" d="M100 36L139 145 100 120 61 145Z"/></svg>
  <div><strong>${call} · ${grid}</strong>${bearing}° ${directions[Math.round(bearing/45)%8]} · ≈${distance.toLocaleString('en-US')} km</div></div>`;
}
function logRow(i,g){
 const [mode,channel]=stations[g], {qrz,wrl}=delivery.get(i);
 const time=['19:42','19:39','19:30','19:33','19:36'][i];
 return button('contact'+i,`<span><strong>${description(i)}</strong><b>${qrz?'QRZ sent':'Saved'} ›</b></span>
 <small>${mode.replace('BrandMeister ','')} · ${channel} · 70 cm</small>
 <span><small>Dec 14, 2026 · ${time} UTC</small><small>${wrl?'WRL synced':''}</small></span>`,'class="entry"');
}
const prefs={'Listen only':false,'Caller compass':true,'Voice announcements':false,'Automatic leveling':true,'Recording':false,'Transcription':false};
let page='Home', group=0, person=0, muted=false, linked=true, selected=2;
const description=i=>people[i][0]+' · '+people[i][1];
const title=t=>`<h3>${t}</h3>`;
// Scripted speech levels only. The preview never opens an audio device.
const levels=[-26,-17,-13,-15,-18,-25,-36,-24,-14,-12,-17,-19,-24,-38,-45,-35,-22,-15,-16,-20,-25,-16,-13,-18,-31];
const reducedMotion=matchMedia('(prefers-reduced-motion: reduce)');
function meter(db){
 const lit=Math.ceil((db+60)/3);
 $('#meter').style.setProperty('--lit',lit);
 $('#db').textContent='−'+Math.abs(db)+' dBFS';
}
let hold=null;
function release(){
 if(!hold)return;
 const {timer,ptt,label,caller,bearing}=hold;
 hold=null;
 clearInterval(timer);
 for(const el of [ptt,$('.receive'),$('.bearing')])if(el)el.style.minHeight='';
 ptt.setAttribute('aria-label','Hold to talk in the demo');
 ptt.textContent=label;
 ptt.setAttribute('aria-pressed','false');
 screenEl.classList.remove('talking');
 $('.receive').textContent=caller;
 if(bearing)$('.bearing').replaceChildren(...bearing);
 $('.meter b').textContent='RX';
 meter(-12-person*2);
}
function talkBlock(){
 if(!linked)return 'Offline';
 if(prefs['Listen only'])return 'Listen only';
 return muted?'Unmute to talk':'';
}
function press(ptt,input){
 if(hold||talkBlock()||!ptt.isConnected)return;
 const start=performance.now(), preview=input==='preview';
 // Reserve the resting heights so wrapping text cannot pull the button up
 // under a finger. offsetHeight stays in CSS pixels under desktop zoom.
 for(const el of [ptt,$('.receive'),$('.bearing')])if(el)el.style.minHeight=el.offsetHeight+'px';
 if(preview)ptt.setAttribute('aria-label','Stop talk preview');
 let ready=false;
 const update=()=>{
  const ms=performance.now()-start, seconds=Math.floor(ms/1000);
  if(seconds>=(preview?3:180)){release();return}
  if(!ready){
   ready=true;
   $('.receive').textContent='Transmitting (demo)';
   $('.meter b').textContent='TX';
  }
  meter(reducedMotion.matches?-15:levels[Math.floor(ms/120)%levels.length]);
  const time=Math.floor(seconds/60)+':'+String(seconds%60).padStart(2,'0');
  const label='TX '+time+(preview?' · Stop preview':' · Release to listen');
  if(ptt.textContent!==label)ptt.textContent=label;
 };
 hold={ptt,input,label:ptt.textContent,caller:$('.receive').textContent,
       bearing:$('.bearing')?Array.from($('.bearing').childNodes):null,timer:setInterval(update,120)};
 screenEl.classList.add('talking');
 $('.receive').textContent='Preparing (demo)';
 if(hold.bearing)$('.bearing').textContent='Microphone off';
 $('.meter b').textContent='MIC';
 $('#meter').style.setProperty('--lit',0);
 $('#db').textContent='— dBFS';
 ptt.textContent='Preparing…';
 ptt.setAttribute('aria-pressed','true');
}
function bindTalk(ptt){
 ptt.onpointerdown=e=>{
  if(hold||talkBlock()||!e.isPrimary||e.button!==0)return;
  ptt.setPointerCapture(e.pointerId);
  press(ptt,e.pointerId);
 };
 ptt.onpointerup=ptt.onpointercancel=ptt.onlostpointercapture=e=>{
  if(hold?.input===e.pointerId)release();
 };
 ptt.oncontextmenu=e=>e.preventDefault();
 ptt.onkeydown=e=>{
  if(e.key!==' '&&e.key!=='Enter')return;
  e.preventDefault();
  if(!e.repeat)press(ptt,e.key);
 };
 ptt.onkeyup=e=>{if(hold?.input===e.key)release()};
 // Assistive controls can send a click without a physical down/up pair.
 // Keyboard default clicks are suppressed by preventDefault on keydown.
 ptt.onclick=e=>{
  if(e.detail!==0||e.pointerType)return;
  if(hold?.input==='preview')release();
  else if(!hold)press(ptt,'preview');
 };
 ptt.onblur=release;
}
window.addEventListener('keydown',e=>{if(e.key==='Escape'&&hold)release()});
window.addEventListener('blur',release);
window.addEventListener('pagehide',release);
document.addEventListener('visibilitychange',()=>{if(document.hidden)release()});

const helpButton=$('[data-page=Guide]');
let helpOrigin=null;
const tips={
 Favorites:['Favorites','Choose a channel to return to the radio. The arrows on Home step through these same favorites.'],
 Logbook:['Logbook','Select a contact to find it on the globe. Open Log options to change where the next sample contact is saved.'],
 Globe:['Contact globe','Choose a pin to see the call sign and grid. Use Next station to reach contacts whose pins overlap.'],
 Options:['Log options','QRZ and WRL work independently. Turn both off to simulate saving only on this device. Earlier contacts keep their delivery history.'],
 Settings:['Settings','Turn off Listen only to try the talk button. Transcription needs recording, so switching on transcription also enables recording.'],
 Stats:['Receive snapshot','Missing packets show gaps in the incoming stream. A playback underrun means the player ran out of audio. The RX meter measures incoming voice before volume adjustments.']
};
function render(scrollTop=0){
 release();
 const [mode,channel]=stations[group], [call,name,grid,bearing,distance]=people[person];
 let view='';
 if(page==='Home'){
  view=`<div class="panel">
    <b>${mode}</b>
    <div class="switcher">${button('prev','‹','aria-label="Previous favorite"')}${button('Favorites',channel)}${button('next','›','aria-label="Next favorite"')}</div>
    <div class="receive" aria-live="polite">${linked?(muted?'Muted':'Receiving')+' · '+call+' · '+name:'Offline'}</div>
    ${linked&&prefs['Caller compass']?compass(call,grid,bearing,distance):''}
    ${linked?`<div class="meter"><b>RX</b><div id="meter" aria-hidden="true"></div><span id="db"></span></div>
    ${button('Stats','Packet loss &nbsp; 0.4% &nbsp; · &nbsp; Stats ›')}`:'<p>Connect to resume the demo.</p>'}
   </div>
   ${linked?button('log',contacts.has(person)?'Demo · '+call+' · '+(delivery.get(person).qrz?'QRZ sent':'Saved')+' ›':'Log '+call,'class="log" aria-live="polite"'):''}
   <div class="heard">Recently heard</div>
   ${[0,1,2].map((offset)=>{const n=(person+offset)%people.length;return row(description(n),'19:'+(42-3*offset))}).join('')}
   ${linked?talkBlock()?button('ptt',talkBlock(),'disabled'):button('ptt','Hold to talk · '+channel,'class="accent" aria-label="Hold to talk in the demo" aria-pressed="false"'):''}
   <div class="controls">${linked?button('skip','Skip')+button('mute',muted?'Unmute':'Mute'):''}${button('connect',linked?'Disconnect':'Connect')}</div>`;
 }else if(page==='Favorites'){
  view=title('Favorites')+stations.map(([m,c],i)=>button('group'+i,`<span>${c}<small>${m}</small></span>${i===group?'✓':'›'}`,'class="item"')).join('');
 }else if(page==='Logbook'){
  view=`<div class="bookhead">${title('Logbook')}${button('Globe','Globe','aria-label="Contact globe"')}${button('Options','Log options')}</div>
   <div class="heard">${contacts.size} saved contacts</div>`+
   [...contacts].reverse().map(([i,g])=>logRow(i,g)).join('')+
   '<p>Sample contacts only. No uploads are made.</p>';
 }else if(page==='Options'){
  view=title('Log options')+'<p>Choose what happens when you tap Log on the radio. These settings only affect new demo contacts.</p>'+
   Object.entries({qrz:'QRZ · Send on Log caller',wrl:'WRL · Automatic sync'}).map(([k,v])=>button(k,v+'<span>'+(logOptions[k]?'On':'Off')+'</span>','class="item" aria-pressed="'+logOptions[k]+'"')).join('')+
   button('Home','Return to radio','class="accent"')+button('Logbook','Logbook');
 }else if(page==='Globe'){
  view=title('Contact globe')+`<div class="map">${[...contacts.keys()].map(i=>button('pin'+i,'','style="left:'+people[i][5]+'%;top:'+people[i][6]+'%" aria-label="'+description(i)+'" aria-pressed="'+(selected===i)+'"')).join('')}</div>
  <div class="selected" aria-live="polite">${description(selected)} · ${people[selected][2]}</div>`+button('cycle','Next station →','class="accent"');
 }else if(page==='Settings'){
  view=title('Settings')+'<p>Listen only blocks the talk button. Reload to reset these sample settings.</p>'+Object.keys(prefs).map(k=>button(k,k+'<span>'+(prefs[k]?'On':'Off')+'</span>','class="item" aria-pressed="'+prefs[k]+'"')).join('')+button('Home','Return to radio','class="accent"');
 }else if(page==='Stats'){
  view=title('Receive snapshot')+row('RX peak before gain','−'+(12+person*2)+' dBFS')+row('Full-scale samples',0)+row('Received packets',498)+row('Missing packets',2)+row('Estimated loss','0.4%')+row('Local queue drops',0)+row('Playback underruns',0)+'<p>The RX meter shows decoded voice before leveling and speaker boost.</p>'+button('Home','Done','class="accent"');
 }else if(helpOrigin && tips[helpOrigin.page]){
  const [name,tip]=tips[helpOrigin.page];
  view=title(name)+'<p>'+tip+'</p><p>This demo uses sample stations. Changes last until you reload the page.</p>'+button('returnHelp','Back to '+name,'class="accent"');
 }else{
  view=title('Try Conduit')+'<p>Hold the talk button to see MIC change to TX. Release to listen. A screen reader activation plays a three-second visual preview. Use the arrows to tune across modes or Skip to switch callers.</p><p>Tap Log once to simulate sending a contact to QRZ and WRL. Open Logbook to check delivery or tap Globe to see the pin.</p><p>This is a silent simulation. It never accesses your microphone or sends a transmission.</p>'+(helpOrigin?button('returnHelp','Back to radio','class="accent"'):button('Home','Try the radio','class="accent"'));
 }
 helpButton.textContent=page==='Guide'?'Done':'Help';
 screenEl.innerHTML=view;
 if($('[data-action=ptt]')){
  meter(-12-person*2);
  if(!talkBlock())bindTalk($('[data-action=ptt]'));
 }
 screenEl.scrollTop=scrollTop;
 const section=helpOrigin?.page||page;
 const active=section==='Globe'||section==='Options'?'Logbook':section in icons?section:'Home';
 document.querySelectorAll('.tabs button').forEach(b=>b.setAttribute('aria-pressed',b.dataset.action===active));
}
$('.tabs').innerHTML=Object.entries(icons).map(([label,path])=>button(label,`<svg viewBox="0 0 24 24" aria-hidden="true"><path d="${path}"/></svg>${label}`)).join('');
$('#demo').onclick=e=>{
 const b=e.target.closest('button');if(!b)return;
 const action=b.dataset.action||b.dataset.page;
 const previousPage=page;
 const returning=page==='Guide'&&(action==='returnHelp'||action==='Guide');
 const origin=helpOrigin;
 if(action==='Guide'&&!returning)helpOrigin={page,offset:screenEl.scrollTop};
 else helpOrigin=null;
 const saving=action==='log'&&!contacts.has(person);
 if(action==='ptt')return;
 if(action==='next'||action==='prev'||action.startsWith('group')){
  group=action.startsWith('group')?Number(action.slice(5)):(group+(action==='next'?1:-1)+stations.length)%stations.length;
  person=group%people.length;page='Home';
 }else if(action==='connect')linked=!linked;
 else if(action==='mute')muted=!muted;
 else if(action==='skip')person=(person+1)%people.length;
 else if(action==='log'){
  if(contacts.has(person))page='Logbook';
  else{contacts.set(person,group);delivery.set(person,{...logOptions});selected=person}
 }else if(action.startsWith('contact')||action.startsWith('pin')){
  selected=Number(action.replace(/\D/g,''));page='Globe';
 }else if(action==='cycle'){
  const keys=[...contacts.keys()];selected=keys[(keys.indexOf(selected)+1)%keys.length];
 }else if(action in logOptions){
  logOptions[action]=!logOptions[action];
 }else if(action in prefs){
  prefs[action]=!prefs[action];
  if(action==='Transcription'&&prefs[action])prefs.Recording=true;
  if(!prefs.Recording)prefs.Transcription=false;
 }else page=returning?(origin?.page||'Home'):action;
 const keyboard=e.detail===0;
 render(returning&&origin?origin.offset:page===previousPage&&screenEl.contains(b)?screenEl.scrollTop:0);
 // On short screens the tab bar can be a full viewport below the
 // heading. Reveal the new page without jumping on in-place edits.
 if(page!==previousPage||b.closest('.tabs')){
  const top=screenEl.getBoundingClientRect().top;
  if(top<0||top>window.innerHeight-72)screenEl.scrollIntoView({block:'start'});
 }
 if(saving){
  const results=['Saved locally'];
  if(logOptions.qrz)results.push('QRZ sent');
  if(logOptions.wrl)results.push('WRL synced');
  $('#demo-status').textContent='Demo '+people[person][0]+'. '+results.join('. ');
  $('.log').classList.add('saved');
 }else if(page==='Home'){
  $('#demo-status').textContent=$('.receive').textContent+' '+talkBlock();
 }else{
  $('#demo-status').textContent=$('#screen h3')?.textContent||page;
 }
 if(keyboard){
  if(returning){helpButton.focus();return}
  const target=screenEl.querySelector('[data-action="'+action+'"]');
  if(!b.isConnected||b.closest('.tabs')||action==='Guide'){
   (target||screenEl).focus({preventScroll:true});
   if(target)target.scrollIntoView({block:'nearest'});
  }
 }
};
render();
helpButton.hidden=false;
$('#demo').addEventListener('keydown',e=>{
 if(page==='Guide'&&e.key==='Escape'){e.preventDefault();helpButton.click()}
});

document.querySelectorAll('[data-open]').forEach(link=>{
 link.onclick=()=>{helpOrigin=null;page=link.dataset.open;render();$('#demo-status').textContent=$('#screen h3').textContent};
});

// A static trace behind the preview. Redraw only when its size changes.
const wave = $('#wave');
new ResizeObserver(() => {
 const w=wave.clientWidth, h=wave.clientHeight, scale=Math.min(devicePixelRatio,2);
 if(!w || !h)return;
 wave.width=w*scale;
 wave.height=h*scale;
 const ctx=wave.getContext('2d');
 ctx.scale(scale,scale);
 for(let i=0;i<36;i++){
  const t=i/35;
  ctx.strokeStyle='rgba(87,213,202,.38)';
  ctx.beginPath();
  for(let x=0;x<=w;x+=2){
   const u=x/w;
   const amplitude=150*Math.sin(Math.PI*u)**.8;
   const y=amplitude*Math.sin(18*u+t*2.8)*Math.cos(9*u-t*3.1);
   ctx.lineTo(x,h/2+y);
  }
  ctx.stroke();
 }
}).observe(wave);
