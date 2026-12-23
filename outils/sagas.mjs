// Prépare la liste des sagas livrée avec l'app, à partir de celle de Séance pour Mac (npm run sagas).
// node outils/sagas.mjs chemin/vers/sagas.json
import { createHash } from 'node:crypto'
import { readFileSync, writeFileSync } from 'node:fs'

const from = process.argv[2] ?? '../seance/src/main/library/sagas.json'
const list = JSON.parse(readFileSync(from, 'utf8'))
if (list.length < 1000) throw new Error('Cette liste est incomplète.')
const clean = (text) => String(text ?? '').replace(/[\t\n\r]/g, ' ')
const lines = list.map(([id, name, backdrop, popularity, films, known = [], logo]) => [id, clean(name), clean(backdrop), popularity, films.join(','), clean(logo), ...known.map(clean)].join('\t'))
// L'app relit la liste dès que cette première ligne change : elle dépend donc du contenu.
const edition = createHash('sha256').update(lines.join('\n')).digest('hex').slice(0, 16)
writeFileSync(new URL('../core/src/main/resources/sagas.txt', import.meta.url), [edition, ...lines].join('\n') + '\n')
console.log(`${list.length} sagas prêtes, dont ${list.filter((saga) => saga[6]).length} avec un logo.`)
