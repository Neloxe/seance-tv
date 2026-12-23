#!/bin/bash
# Publie une nouvelle version de Séance TV ; la télé la proposera d'elle-même.
#   ./publier.sh "Ce qui change"            teste, construit, demande confirmation, publie
#   ./publier.sh --essai "Ce qui change"    s'arrête avant de publier ; les fichiers restent dans build/publication
set -euo pipefail
cd "$(dirname "$0")"
essai=; [ "${1:-}" = --essai ] && { essai=1; shift; }
notes=${1:?"Dites en une phrase ce qui change : ./publier.sh \"…\""}
SIGNATURE=6b27e968e4915d855fad9beb61bcc1fcea9ca5aef933fc43fd1db29858132335
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
stop() { echo "✗ $1" >&2; exit 1; }

ancienne=$(sed -n 's/^seance.version=//p' gradle.properties)
dossier=$(sed -n 's/^seance.updates=//p' gradle.properties)
grep -qE '^seance\.foyer\.url=https://.+' local.properties && grep -qE '^seance\.foyer\.cle=sb_publishable_.+' local.properties || stop "le service du foyer manque dans local.properties : l'app serait publiée sans foyer"
version=${ancienne%.*}.$((${ancienne#*.} + 1))
code=$((${version%.*} * 1000 + ${version#*.}))
# Une seule « version » GitHub, toujours sous la même étiquette : la dernière du dépôt reste celle du Mac.
depot=$(sed -nE 's|^https://github.com/([^/]+/[^/]+)/releases/download/[^/]+$|\1|p' <<< "$dossier")
etiquette=${dossier##*/}
if [ -z "$essai" ]; then
  [ -n "$depot" ] || stop "seance.updates n'est pas renseigné dans gradle.properties"
  gh auth status > /dev/null 2>&1 || stop "GitHub n'est pas connecté : gh auth login"
  git fetch -q && [ -z "$(git status --porcelain)" ] && [ "$(git rev-parse HEAD)" = "$(git rev-parse '@{u}')" ] || stop "enregistrez et envoyez d'abord vos changements sur GitHub"
fi

echo "Séance TV $ancienne → $version : tests et construction…"
# Le numéro n'est retenu qu'une fois la publication confirmée.
./gradlew :core:test :app:assembleRelease -Pseance.version="$version" ${SEANCE_ESSAI:-} --console=plain -q
apk=app/build/outputs/apk/release/app-release.apk
outils=$(ls -d ~/Library/Android/sdk/build-tools/* | tail -1)
# Signée autrement, la télé refuserait la mise à jour.
certificat=$("$outils/apksigner" verify --print-certs "$apk")
grep -q "SHA-256 digest: $SIGNATURE" <<< "$certificat" || stop "ce fichier n'est pas signé avec la clé de Séance"
fiche=$("$outils/aapt2" dump badging "$apk")
grep -q "versionCode='$code'" <<< "$fiche" || stop "le numéro de version ne correspond pas"
if [ -z "$essai" ]; then
  # Une adresse d'essai restée dans le fichier couperait l'app de TMDB ou des mises à jour.
  textes=$(unzip -p "$apk" 'classes*.dex' | strings)
  grep -qF "https://api.themoviedb.org/3" <<< "$textes" && grep -qF "$dossier" <<< "$textes" && grep -qF "$(sed -n 's/^seance.foyer.url=//p' local.properties)" <<< "$textes" && ! grep -qE "10\.0\.2\.2:[0-9]+/3|sb_secret_|service_role" <<< "$textes" || stop "ce fichier contient une adresse d'essai"
fi

sortie=build/publication; mkdir -p "$sortie"; rm -f "$sortie"/seance-tv*.apk "$sortie"/tv.json
fichier=seance-tv-$version.apk
cp "$apk" "$sortie/$fichier"
# Même fichier sous un nom fixe : le lien de téléchargement de la page publique ne change jamais.
cp "$apk" "$sortie/seance-tv.apk"
python3 - "$code" "$version" "$fichier" "$(shasum -a 256 "$apk" | cut -d' ' -f1)" "$notes" > "$sortie/tv.json" <<'PY'
import json, sys
code, name, file, sha, notes = sys.argv[1:]
print(json.dumps(dict(code=int(code), name=name, file=file, sha256=sha, notes=notes), ensure_ascii=False))
PY
cat "$sortie/tv.json"
[ -n "$essai" ] && { echo "✓ Essai prêt, rien n'est publié"; exit; }

read -r -p "Publier Séance TV $version pour tous sur github.com/$depot ? (oui/non) " reponse
[ "$reponse" = oui ] || stop "rien n'est publié"
# Le numéro part avant la version : le code public marqué v$version doit se construire en $version.
sed -i '' "s/^seance.version=.*/seance.version=$version/" gradle.properties
git commit -qm "Version $version" gradle.properties && git push -q
git tag "v$version" && git push -q origin "v$version"
gh release view "$etiquette" --repo "$depot" > /dev/null 2>&1 || gh release create "$etiquette" --repo "$depot" --title "Séance pour Android TV" --notes "" --latest=false
# L'annonce part en dernier : les télés n'apprennent la version qu'une fois son fichier en place.
gh release upload "$etiquette" "$sortie/$fichier" "$sortie/seance-tv.apk" --clobber --repo "$depot"
gh release upload "$etiquette" "$sortie/tv.json" --clobber --repo "$depot"
gh release edit "$etiquette" --repo "$depot" --title "Séance TV $version" --notes "$notes" --latest=false
# La version précédente reste, pour une télé en plein téléchargement ; les plus vieilles s'en vont.
gh release view "$etiquette" --repo "$depot" --json assets -q '.assets[].name' | grep -E '^seance-tv-[0-9.]+\.apk$' | sort -V | sed '$d' | sed '$d' |
  while read -r vieux; do gh release delete-asset "$etiquette" "$vieux" --yes --repo "$depot"; done
echo "✓ Séance TV $version est publiée"
