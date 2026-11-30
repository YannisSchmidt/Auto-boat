# Auto-boat — MLG bateau automatique (NeoForge 1.21.11)

Mod **client** pour Minecraft **NeoForge 1.21.11** (NeoForge 21.11.x) qui fait un MLG bateau tout seul, **sans afficher aucun texte** :

1. Tu appuies sur **1 (pavé numérique)** pendant une chute.
2. Le mod cherche un **bateau dans ta hotbar** (bateau simple, bateau-coffre ou radeau) et **sélectionne son slot**.
3. Il **pose le bateau au tick le plus tôt possible**, avant l'impact — même si tu regardes droit devant : la visée envoyée au serveur pointe vers le point d'atterrissage prévu, puis ta caméra est restaurée dans le même tick (aucun mouvement visible).
4. Il **clique sur le bateau** (paquet d'interaction) et réessaie jusqu'à ce que le serveur confirme que tu es **dedans** — une fois passager, `LivingEntity.rideTick()` remet `fallDistance` à zéro chaque tick : **aucun dégât de chute**.

**Aucune autre intervention** : pas besoin de viser, pas besoin de cliquer, ça marche même en maintenant sneak. Un second appui sur la touche annule la séquence. La touche est réassignable dans *Options → Contrôles* (catégorie « Divers »).

Aucun message n'est jamais affiché (ni chat, ni barre d'action) : le mod est totalement silencieux, y compris quand il n'y a pas de bateau dans la hotbar.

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
| Pose du bateau | `MultiPlayerGameMode.useItem` → `ServerboundUseItemPacket` ; la rotation du paquet (snappée par le serveur via `absSnapRotationTo`) vise le point d'atterrissage prévu |
| Anticipation | Chute accélérée à 0,08 bloc/tick² : dérive horizontale + gravité prises en compte pour viser là où tu vas arriver, et non là où tu es |
| Montage | `ServerboundInteractPacket` avec `usingSecondaryAction=false` — le serveur applique cet état avant `AbstractBoat.interact` / `Entity.canRide`, donc **le sneak ne bloque pas le montage** |
| Détection du bateau | Dès qu'une entité `AbstractBoat` vide apparaît près du point de pose (ou sous le joueur), le paquet d'interaction part **dans le même tick**, puis chaque tick jusqu'à `isPassenger` |

### Le point clé : ne jamais se fier à la prédiction client

`MultiPlayerGameMode.useItem` rejoue `BoatItem.use` côté client (prédiction) **puis** envoie le paquet. Le résultat client n'est pas une confirmation : le serveur refait son propre raycast depuis **sa** position du joueur, qui a du retard — donc **plus haut** en pleine chute. Quand le client peut déjà viser le sol, le serveur ne le peut pas encore et répond `PASS` : c'est exactement ce qui faisait rater le MLG au-delà d'une dizaine de blocs.

Le mod corrige ça de deux façons :

- **Visée depuis la position serveur estimée** : `œil − vitesse × lag`, avec `lag` déduit du ping mesuré (`PlayerInfo.getLatency()`, soit `ping/100 + 1` tick, borné à 1–8 ticks). Le bateau est ainsi posé au **premier tick où le serveur en est géométriquement capable**, et non un ou plusieurs ticks plus tard. Repli sur la position client si l'estimation est à côté.
- **Confirmation par l'entité, pas par le résultat client** : tant qu'aucun bateau n'est apparu, le mod renvoie une tentative chaque tick. Un échec serveur ne coûte rien — `BoatItem.use` ne consomme l'objet que sur le chemin du spawn réussi (`PASS`/`FAIL` = zéro consommation), et un second bateau au même endroit échouerait sur `noCollision` : **impossible de gaspiller deux bateaux**.

Garde-fous : plafonds de paquets par chute, abandon silencieux dès que le sol est touché, remise à zéro à chaque connexion/déconnexion.

### Limites physiques (honnêtes)

Une fois le bateau posé côté serveur, il faut encore : le broadcast de l'entité jusqu'au client (~ping/2), puis notre paquet d'interaction jusqu'au serveur (~ping/2), avant que le serveur ne nous monte à bord. Ce budget (~ping + 1 à 2 ticks) est incompressible — aucun client, mod ou humain, ne peut faire mieux, la portée de placement étant limitée à `blockInteractionRange` (~4,5 blocs) **par le serveur**. Concrètement :

- **Jusqu'à ~2,9 blocs au-dessus du sol au moment de la pose** (limite imposée par la portée), le temps restant avant l'impact est de `2,88 / vitesse` ticks : ~2,3 ticks à 10 blocs de chute, ~1,6 à 20 blocs, ~1,1 à 40 blocs.
- **Ping faible (solo/LAN/serveur proche)** : le MLG passe sur des chutes bien plus hautes qu'avant, la pose intervenant désormais dès que le serveur le peut.
- **Vitesse terminale (~78 m/s) + ping élevé** : l'impact arrive avant que le montage ne soit confirmé — limite physique, pas un bug du mod.

À noter : atterrir **sur** le bateau sans monter dedans ne protège pas — la collision d'entité met `onGround` et `checkFallDamage` applique les dégâts du bloc porteur. D'où l'insistance sur le montage.

## Structure

```
src/main/java/com/yannisschmidt/autoboat/
├── AutoBoat.java            # @Mod(dist = CLIENT) + @EventBusSubscriber : touche KP_1, tick, (dé)connexion
└── MlgBoatController.java   # machine à états : FALLING ⇄ MOUNT, visée serveur, zéro message
src/main/templates/META-INF/
└── neoforge.mods.toml       # métadonnées (versions injectées depuis gradle.properties)
src/main/resources/assets/autoboat/lang/
├── fr_fr.json  └── en_us.json   # uniquement le nom de la touche dans le menu des contrôles
```

Versions épinglées dans `gradle.properties` : Minecraft `1.21.11`, NeoForge `21.11.48`, Parchment `2025.12.20`, ModDevGradle `2.0.149` (build.gradle), Gradle `9.2.1` (wrapper), Java 21.

## Licence

MIT
