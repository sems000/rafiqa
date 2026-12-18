// Copies the single-file web build into www/ so the site and the app can
// never drift apart. The web app itself lives at /downloads/Rafiqa.html.
const fs = require('fs');
const path = require('path');

const SRC = process.env.RAFIQA_HTML || '/downloads/Rafiqa.html';
const OUT = path.join(__dirname, '..', 'www', 'index.html');

if (!fs.existsSync(SRC)) {
  console.error('web build not found:', SRC);
  process.exit(1);
}
fs.mkdirSync(path.dirname(OUT), { recursive: true });
fs.copyFileSync(SRC, OUT);
const kb = Math.round(fs.statSync(OUT).size / 1024);
console.log('www/index.html <-', SRC, '(' + kb + ' KB)');
