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
const prefs={'Caller compass':true,'Voice announcements':false,'Automatic leveling':true,'Recording':false,'Transcription':false};
let page='Home', group=0, person=0, muted=false, linked=true, selected=2;
const description=i=>people[i][0]+' · '+people[i][1];
const title=t=>`<h3>${t}</h3>`;
function render(){
 const [mode,channel]=stations[group], [call,name,grid,bearing,distance]=people[person];
 let view='';
 if(page==='Home'){
  view=`<div class="panel">
    <b>${mode}</b>
    <div class="switcher">${button('prev','‹','aria-label="Previous favorite"')}${button('Favorites',channel)}${button('next','›','aria-label="Next favorite"')}</div>
    <div class="receive" aria-live="polite">${linked?(muted?'Muted':'Receiving')+' · '+name+' · '+call:'Offline'}</div>
    ${linked&&prefs['Caller compass']?`<div class="bearing"><span style="transform:rotate(${bearing}deg)">↑</span> ${grid} · ${distance.toLocaleString('en-US')} km · ${bearing}°</div>`:''}
    ${linked?`<div class="meter"><b>RX</b><div id="meter" style="--level:${78-person*5}%"></div>−${12+person*2} dBFS</div>
    ${button('Stats','Packet loss &nbsp; 0.4% &nbsp; · &nbsp; Stats ›')}`:'<p>Connect to resume the demo.</p>'}
   </div>
   ${linked?button('log',contacts.has(person)?'View '+call+' in logbook':'Log '+call,'class="accent"'):''}
   <div class="heard">Recently heard</div>
   ${[0,1,2].map((offset)=>{const n=(person+offset)%people.length;return row(description(n),'19:'+(42-3*offset))}).join('')}
   <div class="controls">${linked?button('skip','Skip')+button('mute',muted?'Unmute':'Mute'):''}${button('connect',linked?'Disconnect':'Connect')}</div>`;
 }else if(page==='Favorites'){
  view=title('Favorites')+stations.map(([m,c],i)=>button('group'+i,`<span>${c}<small>${m}</small></span>${i===group?'✓':'›'}`,'class="item"')).join('');
 }else if(page==='Logbook'){
  view=title('Logbook')+button('Globe','Contact globe ↗','class="accent"')+`<div class="heard">${contacts.size} saved contacts</div>`+
  [...contacts].reverse().map(([i,g])=>button('contact'+i,`<span>${description(i)}<small>${stations[g][1]} · ${people[i][2]}</small></span>›`,'class="item"')).join('');
 }else if(page==='Globe'){
  view=title('Contact globe')+`<div class="map">${[...contacts.keys()].map(i=>button('pin'+i,'','style="left:'+people[i][5]+'%;top:'+people[i][6]+'%" aria-label="'+description(i)+'" aria-pressed="'+(selected===i)+'"')).join('')}</div>
  <div class="selected" aria-live="polite">${description(selected)} · ${people[selected][2]}</div>`+button('cycle','Next station →','class="accent"');
 }else if(page==='Settings'){
  view=title('Settings')+'<p>Try these sample settings. Changes last until you reload the page.</p>'+Object.keys(prefs).map(k=>button(k,k+'<span>'+(prefs[k]?'On':'Off')+'</span>','class="item" aria-pressed="'+prefs[k]+'"')).join('')+button('Home','Return to radio');
 }else if(page==='Stats'){
  view=title('Receive snapshot')+row('RX peak before gain','−'+(12+person*2)+' dBFS')+row('Full-scale samples',0)+row('Received packets',498)+row('Missing packets',2)+row('Estimated loss','0.4%')+row('Local queue drops',0)+row('Playback underruns',0)+'<p>The RX meter shows decoded voice before leveling and speaker boost.</p>'+button('Home','Done','class="accent"');
 }else{
  view=title('Try Conduit')+'<p>Tap the arrows to tune across modes. Open Stats to check packet loss or Skip to switch sample callers.</p><p>Log a caller, then open Logbook → Contact globe to find their pin.</p><p>This is a silent simulation. It never accesses your microphone or sends a transmission.</p>'+button('Home','Try the radio','class="accent"');
 }
 screenEl.innerHTML=view;
 screenEl.scrollTop=0;
 const active=page==='Globe'?'Logbook':page in icons?page:'Home';
 document.querySelectorAll('.tabs button').forEach(b=>b.setAttribute('aria-pressed',b.dataset.action===active));
}
$('.tabs').innerHTML=Object.entries(icons).map(([label,path])=>button(label,`<svg viewBox="0 0 24 24" aria-hidden="true"><path d="${path}"/></svg>${label}`)).join('');
$('#demo').onclick=e=>{
 const b=e.target.closest('button');if(!b)return;
 const action=b.dataset.action||b.dataset.page;
 if(action==='next'||action==='prev'||action.startsWith('group')){
  group=action.startsWith('group')?Number(action.slice(5)):(group+(action==='next'?1:-1)+stations.length)%stations.length;
  person=group%people.length;page='Home';
 }else if(action==='connect')linked=!linked;
 else if(action==='mute')muted=!muted;
 else if(action==='skip')person=(person+1)%people.length;
 else if(action==='log'){
  if(contacts.has(person))page='Logbook';
  else{contacts.set(person,group);selected=person}
 }else if(action.startsWith('contact')||action.startsWith('pin')){
  selected=Number(action.replace(/\D/g,''));page='Globe';
 }else if(action==='cycle'){
  const keys=[...contacts.keys()];selected=keys[(keys.indexOf(selected)+1)%keys.length];
 }else if(action in prefs){
  prefs[action]=!prefs[action];
  if(action==='Transcription'&&prefs[action])prefs.Recording=true;
  if(!prefs.Recording)prefs.Transcription=false;
 }else page=action;
 const keyboard=e.detail===0;render();
 if(keyboard&&!b.isConnected)(screenEl.querySelector('[data-action="'+action+'"]')||screenEl).focus({preventScroll:true});
};
render();

document.querySelectorAll('[data-open]').forEach(link=>{
 link.onclick=()=>{page=link.dataset.open;render()};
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
