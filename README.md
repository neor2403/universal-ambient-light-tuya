<img width="1280" height="720" alt="Universal Ambient Light" src="docs/banner.png" />

# Universal Ambient Light - fork avec sortie Tuya locale

Ambilight pour Android (TV, box, téléphone) avec une **sortie Tuya locale**, sans cloud, et
un **mode segments** calibré pour le boîtier de synchronisation HDMI d'Action.

Basé sur [vasmarfas/universal-ambient-light](https://github.com/vasmarfas/universal-ambient-light)
(README d'origine : [README_EN.md](README_EN.md), [README_RU.md](README_RU.md)).

## Matériel visé

- **Boîtier de synchronisation HDMI LSC Smart Connect** (Action, base Tuya -
  [fiche produit](https://www.action.com/fr-fr/p/3225765/boitier-de-synchronisation-hdmi/)),
  bande de 28 pixels, 20 segments, pas de bande en bas de la TV.
- N'importe quelle autre lampe Tuya reste utilisable en couleur globale.

## Ce que ce fork ajoute

- **Sortie Tuya locale** (`TuyaClient`) : protocole des versions 3.3, 3.4 et 3.5
  (TCP 6668, chiffrement AES), sans passer par le cloud.
- **Mode segments** : la bande est peinte segment par segment via DP 61
  (`00 03 00 14 00` + un HSV par segment), à partir des zones gauche / haut / droite de
  l'écran. Répartition par défaut : gauche 6, haut 8, droite 4.
- **Calibration en direct** : Réglages → Connexion → Segments de la bande. La bande
  s'allume pendant la saisie (gauche rouge, haut vert, droite bleu) et l'ambilight est mis
  en pause le temps du réglage.
- **Récupération dans l'app** : Access ID / secret du projet Tuya IoT → liste des appareils
  avec leurs clés locales, découverte UDP pour l'IP, puis génération de la ligne
  `ip|deviceId|localKey|version|segments`.
- **Traduction française complète** de l'interface (+ « Français » dans le sélecteur).

## Installation

Prérequis : Android SDK (compileSdk 37), JDK 17, `local.properties` avec `sdk.dir`.

```sh
./gradlew :app:assembleFullDebug
adb install -r app/build/outputs/apk/full/debug/app-full-debug.apk
```

## Configuration

1. Tuya IoT Platform (iot.tuya.com) : créer un projet Cloud, lier le compte Smart Life
   (QR), récupérer Access ID / Access Secret.
2. Dans l'app : Réglages → Connexion → choisir **Sync box HDMI (Action)**.
3. « Segments de la bande » : régler gauche / haut / droite à l'aide de l'aperçu.
4. « Lampes et zones » → « Ajouter le sync box HDMI » → identifiants Cloud →
   sélectionner l'appareil → IP (découverte ou manuelle) et version → Ajouter.
5. Réserver l'IP du boîtier sur le routeur, puis allumer l'éclairage.

## Documentation

- [docs/tuya/README-fr.md](docs/tuya/README-fr.md) : protocole, format des DP, limites.
- [docs/tuya/guide-tuya.gif](docs/tuya/guide-tuya.gif) : guide animé.
- [docs/tuya/mask_capture.py](docs/tuya/mask_capture.py) : masquage des infos perso des captures.

## Limites

- La bande physique compte plus de LED que les 20 segments adressables : le rendu est par
  zone, pas pixel par pixel.
- Le contenu protégé par DRM ne peut pas être capturé par MediaProjection (limite Android).
- Le boîtier n'accepte que quelques commandes par seconde.

## Licence

[PolyForm Noncommercial 1.0.0](LICENSE.txt), comme le projet d'origine. Usage personnel et
non commercial autorisé ; les modifications amont restent créditées à leurs auteurs.
