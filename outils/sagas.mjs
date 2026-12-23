// Prépare la liste des sagas livrée avec l'app, à partir de celle de Séance pour Mac (npm run sagas).
// node outils/sagas.mjs chemin/vers/sagas.json
import { readFileSync, statSync, writeFileSync } from 'node:fs'

const from = process.argv[2] ?? '../seance/src/main/library/sagas.json'
const list = JSON.parse(readFileSync(from, 'utf8'))
if (list.length < 1000) throw new Error('Cette liste est incomplète.')
const clean = (text) => String(text ?? '').replace(/[\t\n\r]/g, ' ')
const lines = list.map(([id, name, backdrop, popularity, films, known = []]) => [id, clean(name), clean(backdrop), popularity, films.join(','), ...known.map(clean)].join('\t'))
writeFileSync(new URL('../core/src/main/resources/sagas.txt', import.meta.url), [statSync(from).mtime.toISOString().slice(0, 10) + ` ${list.length}`, ...lines].join('\n') + '\n')
console.log(`${list.length} sagas prêtes.`)
