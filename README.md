# Auto-boat — MLG bateau automatique (NeoForge 1.21.11)

Mod **client** pour Minecraft **NeoForge 1.21.11** (NeoForge 21.11.x) qui fait un MLG bateau tout seul :

1. Tu appuies sur **1 (pavé numérique)** pendant une chute.
2. Le mod cherche un **bateau dans ta hotbar** (bateau simple, bateau-coffre ou radeau) et **sélectionne son slot**.
3. Dès que le sol entre en portée (~4,5 blocs), il **pose le bateau** juste avant l'impact — même si tu regardes droit devant : la visée est forcée vers le point d'atterrissage le temps d'un seul paquet, puis restaurée dans le même tick (aucun mouvement de caméra visible).
4. Il **clique sur le bateau** (paquet d'interaction) et réessaie jusqu'à ce que le serveur confirme que tu es **dedans** — tu ne prends aucun dégât de chute.

**Aucune autre intervention** : pas besoin de viser, pas besoin de cliquer, ça marche même en maintenant sneak. Un second appui sur la touche annule la séquence. La touche est réassignable dans *Options → Contrôles* (catégorie « Divers »).

## Installation

1. Installe [NeoForge 21.11.x pour Minecraft 1.21.11](https://neoforged.net/) (profil NeoForge dans le launcher).
2. Copie `autoboat-1.0.0.jar` (dossier `build/libs` après compilation) dans `.minecraft/mods`.
3. Lance le jeu avec le profil NeoForge. Le mod est **client-only** (`@Mod(dist = Dist.CLIENT)`) : il n'est jamais chargé sur un serveur dédié et n'enregistre aucun paquet réseau, donc aucun serveur ne le refusera.

## Compilation

Prérequis : **JDK 21+** et une connexion Internet (le premier build télécharge Minecraft, les mappings officiels + Parchment et NeoForge — c'est long, 5 à 15 min).

```bash
./gradlew build        # Windows : gradlew.bat build
```

Le jar se trouve dans `build/libs/autoboat-1.0.0.jar`.

Pour tester directement dans un client de dev :

```bash
./gradlew runClient
```

## Comment ça marche (et pourquoi c'est fiable)

Le mod n'envoie **que les paquets qu'un vrai joueur enverrait** :

| Étape | Mécanisme vanilla utilisé |
|---|---|
| Sélection du slot | `Inventory.setSelectedSlot` + `ServerboundSetCarriedItemPacket` (envoyé par `MultiPlayerGameMode`) |
| Pose du bateau | `MultiPlayerGameMode.useItem` → `ServerboundUseItemPacket` (prédiction client + raycast serveur identiques au clic droit) ; la rotation embarquée dans le paquet vise le sol sous/-devant le joueur |
| Anticipation | Si tu dérides en tombant, le point d'atterrissage est calculé (chute accélérée à 0,08 bloc/tick²) et visé, tant qu'il reste à portée |
| Montage | `ServerboundInteractPacket` avec `usingSecondaryAction=false` — le serveur applique cet état avant `AbstractBoat.interact`, donc **le sneak ne bloque pas le montage** |
| Détection du bateau | Le mod attend l'entité `AbstractBoat` près du point de pose prévu (ou sous le joueur) avant de cliquer, et renvoie le paquet tous les 2 ticks jusqu'à confirmation (`isPassenger`) |

Sécurité anti-gaspillage : une tentative de pose qui échoue (`PASS`/`FAIL`) ne consomme rien et est rejouée au tick suivant ; seul un `SUCCESS` arrête les tentatives — impossible de poser deux bateaux pour un seul MLG.

### Limites physiques (honnêtes)

Le mod place le bateau **le plus tôt possible** (dès que le sol est à portée) et monte dedans dès l'apparition de l'entité. Deux allers-retours réseau sont inévitables (pose → apparition → interaction), comme pour un humain :

- **Chute normale / sprint off a cliff (≤ ~30 m/s)** : fonctionne à tous les coups avec un ping correct (< ~150 ms).
- **Vitesse terminale (~78 m/s) + ping élevé** : le sol arrive avant la réponse du serveur — aucun client (mod ou humain) ne peut faire mieux, la portée de placement est limitée à ~4,5 blocs par le serveur.

Messages d'état dans la barre d'action : `bateau sélectionné`, `bateau posé`, `MLG réussi !`, `trop tard`, etc.

## Structure

```
src/main/java/com/yannisschmidt/autoboat/
├── AutoBoat.java            # @Mod(dist = CLIENT) + @EventBusSubscriber : touche KP_1, tick, (dé)connexion
└── MlgBoatController.java   # machine à états : SEEK_GROUND → SEEK_BOAT → MOUNT
src/main/templates/META-INF/
└── neoforge.mods.toml       # métadonnées (versions injectées depuis gradle.properties)
src/main/resources/assets/autoboat/lang/
├── fr_fr.json  └── en_us.json
```

Versions épinglées dans `gradle.properties` : Minecraft `1.21.11`, NeoForge `21.11.48`, Parchment `2025.12.20`, ModDevGradle `2.0.149` (build.gradle), Gradle `9.2.1` (wrapper), Java 21.

## Licence

MIT
