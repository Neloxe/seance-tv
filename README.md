# Séance pour Android TV

Le code de l'app télé. La présentation, l'installation et les téléchargements sont dans [seance-versions](https://github.com/Neloxe/seance-versions).

Séance pour Android TV est écrite en Kotlin, avec Jetpack Compose et Media3.

- `core/` : bibliothèque, foyer, identification des titres, pages et univers. Du Kotlin pur, testé sans télé.
- `app/` : interface à la télécommande et lecteur.

### Construire

Il faut le JDK 17 ou plus récent et le SDK Android (Android Studio fournit les deux).

```bash
./gradlew :core:test :app:assembleRelease
```

L'app se trouve ensuite dans `app/build/outputs/apk/release/`. Construite chez vous, elle est signée avec votre propre clé : sans la clé de signature, elle ne peut pas remplacer la version officielle et ne cherche pas les mises à jour.

Le foyer a besoin d'un service en ligne, que le dépôt ne contient pas : sans `seance.foyer.url` et `seance.foyer.cle` dans `local.properties`, l'app se construit sans lui.

### Ajouter ou corriger un univers

Tout est dans [`univers.json`](core/src/main/resources/univers.json) : `franchises` liste les titres par leur identifiant TMDB, `stories` décrit la présentation (`timeline`, `chapters` ou `eras`). Les décors sont dans [`Skins.kt`](app/src/main/kotlin/tv/seance/ui/Skins.kt).

### Publier une version

```bash
./publier.sh "Ce qui change"
```

Le script teste, construit, vérifie la signature, puis demande confirmation. Il enregistre ensuite le numéro de version ici, sous l'étiquette `v…`, et dépose les fichiers dans la version `tv` de [seance-versions](https://github.com/Neloxe/seance-versions/releases/tag/tv), que les télés consultent. `--essai` s'arrête avant la publication.

La clé de signature n'est pas dans le dépôt. La perdre obligerait à réinstaller Séance à la main sur chaque télé.

## Licence

[GPL v3](LICENSE) : vous pouvez utiliser, modifier et partager Séance, à condition de partager aussi vos modifications sous la même licence. Les bibliothèques et polices utilisées sont listées dans [LICENCES-TIERCES.md](LICENCES-TIERCES.md).
