// The app's own copy of the player for a Lampa without it (assets/mx, MxUi.PLAYER): player-ui and its languages from a
// built Movixio server tree. Run after a change there: node movixio/ui.mjs [path to the server's repository]
import { copyFileSync, mkdirSync, readdirSync, statSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const tools = join(process.argv[2] || join(here, '../../Lampac'), 'tools');
const out = join(here, '../app/src/player/assets/mx');
const lang = join(tools, 'movixio-ui/dist/movixio-ui/lang');
mkdirSync(out, { recursive: true });
for (const f of [join(tools, 'player-ui/dist/player-ui.js'), ...readdirSync(lang).map((n) => join(lang, n))]) {
  const to = join(out, f.split(/[\\/]/).pop());
  copyFileSync(f, to);
  console.log(to, statSync(to).size);
}
