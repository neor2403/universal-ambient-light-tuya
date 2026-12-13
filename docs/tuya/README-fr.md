# Sortie Tuya pour Universal Ambient Light

Sortie Tuya complète (protocole local, sans cloud) pour
[universal-ambient-light](https://github.com/vasmarfas/universal-ambient-light), compilée et
testée contre un vrai boîtier Eurodomest HDMI sync box (Tuya 3.5).

## Contenu

| Fichier | Rôle |
|---------|------|
| `TuyaClient.kt` | Client Tuya : à placer dans `app/src/main/java/com/vasmarfas/UniversalAmbientLight/common/network/`. |
| `strings-fr.xml` | Traduction française complète : à placer dans `app/src/main/res/values-fr/strings.xml`. |
| `tuya-output.patch` | Le diff complet (client + intégration + traduction) à appliquer sur un clone du dépôt. |
| `TuyaRealBoxTest.kt` | Test JVM optionnel contre un vrai appareil (copie hors du projet, voir plus bas). |
| `guide-tuya.gif` | Guide animé : du compte Tuya à la clé dans l'app (7 diapositives). |
| `make_guide_gif.py` | Script Pillow qui génère le GIF (textes modifiables en tête de fichier). |

Application du patch :

```sh
git clone https://github.com/vasmarfas/universal-ambient-light.git
cd universal-ambient-light
git apply tuya-output.patch
```

Puis builder avec le SDK Android (`local.properties` ou `ANDROID_HOME`).

## Fonctionnement

`TuyaClient` hérite de `ZoneLampClient`, comme `WizClient` ou `GoveeClient` : chaque lampe
reçoit la couleur de sa zone d'écran, à son rythme, sans flux de trames.

- TCP **6668**, protocole local Tuya identique à `tinytuya` :
  - **3.3** : trames `0x000055AA`, charge utile AES-128-ECB avec la `localKey`, CRC32 ;
  - **3.4** : clé de session négociée à la connexion, fin de trame en HMAC-SHA256 ;
  - **3.5** : trames `0x00006699`, AES-GCM (AAD = en-tête).
- DP : **20** on/off, **21** mode `colour`, **24** couleur HSV hex (`hhhhssssvvvv`,
  H 0-360, S/V 0-1000).
- La lampe s'écrit `ip|deviceId|localKey|version|segments` : version et drapeau
  optionnels (3.3 s'il n'y a rien, mode couleur globale sans `segments`), clé en
  16 caractères ou 32 chiffres hexadécimaux. Exemple :
  `192.168.0.42|bf0123456789abcdef|0123456789abcdef|3.5|segments`

### Mode segments

Avec le drapeau `segments`, le client peint les 20 segments de la bande via DP 61 à
partir de l'image de l'écran (au lieu d'une couleur globale) : zones gauche, haut et
droite de l'écran, ~2 trames/s. Le bas de l'écran n'est pas représenté, il n'y a pas de
bande en bas de la TV.

La répartition a été mesurée sur la vraie bande segment par segment :

| Zone écran | Segments |
|-----------|----------|
| gauche | 0-5 |
| haut | 6-13 |
| droite | 14-17 |

Les segments 18-19 ne sont pas utilisés (au-delà de la bande).

La répartition se règle dans l'app : Réglages → Connexion → **Segments de la bande**
(gauche / haut / droite). La bande s'allume pendant la saisie - gauche en rouge, haut en
vert, droite en bleu - pour vérifier chaque côté à l'œil. Elle est stockée dans
`pref_key_tuya_segments` et peut aussi être forcée par lampe : `...|3.5|segments:6,8,4`.

L'aperçu met l'ambilight en pause pendant que le dialogue est ouvert (le champ sélectionné
n'allume que son côté) et le laisse repartir à la fermeture.

Attention : la bande physique compte plus de LED que les 20 segments adressables - un
segment couvre plusieurs LED, le contrôle se fait par zone. La bande du sync box est
prévue pour des TV jusqu'à 65 pouces.

## Intégration dans l'application

- `OutputType.kt` : entrée `TUYA`, rangée dans les lampes, clé de préférence `pref_key_tuya_lamps`.
- `HyperionThread.kt` : `OutputType.TUYA -> TuyaClient(mConfig.lamps, lampSettings())`.
- `OutputTypeUi.kt`, `strings.xml`, `pref_values.xml` : libellé, résumé, aide et clé.
- `ConnectionSection.kt` : section des lampes avec zones et comportement.
- `ZoneLampsDialog.kt` : saisie manuelle de lampes (l'identifiant est la ligne
  `ip|deviceId|localKey|version`), en plus de la liste habituelle des zones.

## DP 61 : segments de LED

L'app Tuya peint la bande en segments via DP 61 (décodé le 13/12/2026 sur le sync box) :

- valeur en base64 de : `[00] [commande] [00] [14] [00]` puis N × `[H 2o] [S 2o] [V 2o]`
  en big-endian (H 0-360, S et V 0-1000) ; `14` hexadécimal = 20 segments.
- commande `02` : peinture uniforme (1 couleur) ; `03` : combinaison multi-couleurs
  (4 à 6 couleurs vues depuis l'app) ; `01` : extinction d'une partie (les 2 derniers
  octets ressemblent à un masque de segments allumés : `82 07` -> `82 06` après extinction).
- Les couleurs sont appliquées dans l'ordre envoyé le long de la bande.
- Le boîtier applique une écriture locale et l'app Tuya affiche la bande segmentée, mais
  DP 61 n'est pas toujours renvoyé par le statut local : la vérification se fait à l'œil.
- Test : 4 couleurs (bleu, rouge, vert, jaune) -> 4 blocs confirmés visuellement.

## Ajout d'une lampe depuis l'app

Réglages → Connexion → Lampes et zones → « Ajouter une lampe Tuya » :

1. saisir l'**Access ID**, l'**Access secret** et la région du projet Tuya IoT
   (iot.tuya.com → Cloud → votre projet) → « Récupérer mes appareils » : l'app appelle
   l'API Tuya (même signature que tinytuya) et liste les appareils avec leurs clés locales ;
2. choisir l'appareil, puis renseigner l'**adresse IP** (bouton « Chercher sur le réseau »
   par découverte UDP, ou saisie à la main - l'IP publique renvoyée par le cloud est
   ignorée) et la **version** du protocole ;
3. « Ajouter » génère la ligne `ip|deviceId|localKey|version|segments`.

Les identifiants du projet sont enregistrés dans les préférences de l'app (comme les
jetons Home Assistant) et ne quittent pas l'appareil sauf pour appeler l'API Tuya.

## Pièges du protocole (trouvés en testant sur le vrai boîtier)
- Le numéro de séquence doit commencer à **1** : avec 0, l'appareil refuse la négociation
  (erreur 914 « Check device key or version ») et ferme la connexion.
- L'en-tête `0x6699` fait **18 octets**, pas 20 : `>IHIII` = préfixe (4), inconnu (2),
  séquence (4), commande (4), longueur (4). L'AAD du GCM est `en-tête[4:]`, soit 14 octets.
- Dans les trames 6699, le code retour (4 octets) fait partie du clair chiffré : il faut le
  retirer après déchiffrement.
- `localKey` de 16 caractères ASCII : certaines clés contiennent `~ $ : * &`, à garder telles
  quelles (pas d'interprétation shell si on passe par un fichier).

## Vérifications faites

- `:app:compileFullDebugKotlin` : OK.
- `:app:testFullDebugUnitTest` : OK (toute la suite existante).
- `:app:assembleFullDebug` : APK debug complet, build natif CMake inclus : OK.
- Contre le boîtier réel Eurodomest HDMI sync box (192.168.0.223, 3.5) : handshake,
  dérivation de clé, trame de contrôle et écriture DP 24 confirmés (couleur relue sur le
  boîtier puis état restauré).
- Récupération Cloud testée sur la TV (TIMVISION) : liste des appareils du projet avec
  leurs identifiants. La découverte UDP de l'IP n'a pas encore été vérifiée sur le réseau
  (aucune réponse depuis le PC, probablement le pare-feu Windows) : en cas d'échec, saisir
  l'IP à la main.

Le test matériel `TuyaRealBoxTest.kt` n'est pas dans le patch (dépendance de test
supplémentaire et appareil réel requis). Pour l'utiliser :

1. Copier le fichier dans `app/src/test/java/com/vasmarfas/UniversalAmbientLight/common/network/`.
2. Ajouter `testImplementation("org.json:json:20240303")` dans `app/build.gradle.kts`.
3. `set TUYA_TEST_LAMP=ip|deviceId|localKey|version` puis lancer
   `gradlew :app:testFullDebugUnitTest --tests "*TuyaRealBoxTest*"`.

## Ce qui reste

- Découverte réseau Tuya (UDP 6666/6667/7000) pour la recherche automatique et le « Blink ».
- Vérifier les DP du modèle réel avec `tuya_dp_inspect.py` : certains bandeaux utilisent
  **22** pour la luminosité, d'autres valeurs pour le mode (`color` au lieu de `colour`).
- Garder un intervalle de mise à jour ≥ 0,5 s : les appareils Tuya n'acceptent que quelques
  commandes par seconde.

## Licence

Le dépôt upstream est sous **PolyForm Noncommercial 1.0.0**. Cette contribution est
non commerciale et suit la même licence si elle est envoyée en PR.
