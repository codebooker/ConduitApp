const stations = [
  ['BrandMeister DMR','USA · 3100','N0ABC',12],
  ['D-STAR','REF001 C','K1XYZ',8],
  ['P25','TG 10200','W0DEMO',16],
  ['BrandMeister DMR','World · 91','K1XYZ',10],
  ['M17','M17-M17 C','N0ABC',14]
];
let index = 0;
const el = id => document.getElementById(id);
function tune(step) {
  index = (index + step + stations.length) % stations.length;
  const [mode, channel, caller, db] = stations[index];
  el('mode').textContent = mode;
  el('channel').textContent = channel;
  el('caller').textContent = 'Receiving · ' + caller;
  el('db').textContent = '−' + db + ' dBFS';
  el('meter').style.setProperty('--level', (100 - db * 2) + '%');
}
el('prev').onclick = () => tune(-1);
el('next').onclick = () => tune(1);
