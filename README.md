# Auto-boat — MLG bateau automatique (NeoForge 1.21.11)

Mod **client** pour Minecraft **NeoForge 1.21.11** (NeoForge 21.11.x) qui fait un MLG bateau tout seul, **sans afficher aucun texte** :

1. Tu appuies sur **1 (pavé numérique)** pendant une chute.
2. Le mod sélectionne le **8e slot de la hotbar**, où se trouve ton bateau (bateau simple, bateau-coffre ou radeau). S'il n'y est pas, il parcourt la hotbar en silence.
3. Il **pose le bateau au tick le plus tôt possible**, avant l'impact — même si tu regardes droit devant : la visée envoyée au serveur pointe vers le point d'atterrissage prévu, puis ta caméra est restaurée dans le même tick (aucun mouvement visible).
4. Il **monte dedans dans la foulée** : un paquet d'interaction à **ID d'entité prédit** part **dans le même tick** que la pose, si bien que le serveur crée le bateau **et** t'y installe sans aucun aller-retour supplémentaire. Dès que le bateau apparaît côté client, son vrai ID prend le relais et le paquet est renvoyé chaque tick jusqu'à `isPassenger`.

Une fois passager, `LivingEntity.rideTick()` remet `fallDistance` à zéro chaque tick et `AbstractBoat.checkFallDamage()` n'applique jamais de dégâts : **chute de 100, 200, 300 blocs sans perdre un point de vie**.

**Aucune autre intervention** : pas besoin de viser, pas besoin de cliquer, pas besoin de chercher le bateau, ça marche même en maintenant sneak. Un second appui sur la touche annule la séquence. La touche est réassignable dans *Options → Contrôles* (catégorie « Divers »).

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

## Comment ça marche

Le mod n'envoie **que les paquets qu'un vrai joueur enverrait**, dans l'ordre où il les enverrait :

| Étape | Mécanisme vanilla utilisé |
|---|---|
| Sélection du slot | `Inventory.setSelectedSlot` (slot 8 d'abord) + `ServerboundSetCarriedItemPacket` |
| Pose du bateau | `MultiPlayerGameMode.useItem` → `ServerboundUseItemPacket` ; la rotation du paquet (snappée par le serveur via `absSnapRotationTo`) vise le point d'atterrissage prévu |
| Anticipation | Chute accélérée (`v = (v + 0,08) × 0,98` par tick) : dérive horizontale + gravité prises en compte pour viser là où tu vas arriver, et non là où tu es |
| **Montage anticipé** | `ServerboundInteractPacket` envoyé **dans le même tick client** que la pose, avec un ID prédit → le serveur traite les deux paquets dans le même tick serveur : création du bateau **puis** `startRiding`, sans attendre le broadcast |
| Montage confirmé | Dès qu'une entité `AbstractBoat` vide apparaît près du point de pose (ou sous le joueur), le paquet d'interaction part avec son **vrai** ID, puis chaque tick jusqu'à `isPassenger` |
| Sneak ignoré | `usingSecondaryAction=false` : le serveur applique `setShiftKeyDown(false)` **avant** `AbstractBoat.interact` / `Entity.canRide` |

### Pourquoi il fallait supprimer un aller-retour

Un bateau ne peut naître qu'à `blockInteractionRange` (~4,5 blocs) des yeux **du serveur** : il apparaît donc quand tes pieds sont à **~2,88 blocs du sol**. Le temps qui reste avant l'impact est alors très court :

| Hauteur de chute | Vitesse à la pose | Temps restant avant l'impact |
|---|---|---|
| 10 blocs | 1,14 bloc/tick | 2,5 ticks (125 ms) |
| 17 blocs | 1,41 bloc/tick | 2,0 ticks (100 ms) |
| 50 blocs | 2,17 blocs/tick | 1,3 tick (65 ms) |
| 100 blocs | 2,75 blocs/tick | 1,05 tick (52 ms) |
| 300 blocs | 3,59 blocs/tick | 0,80 tick (40 ms) |

La voie « normale » coûte deux allers-retours : paquet de pose → le serveur crée le bateau → broadcast de l'entité (~ping/2) → le client découvre l'ID → paquet d'interaction (~ping/2) → le serveur monte le joueur. Soit **ping + 1 à 2 ticks**, un budget incompressible : dès ~17 blocs de chute, l'impact arrive avant le montage. **C'est une limite du protocole, pas du réglage** — viser mieux ou plus vite n'y change rien.

La seule façon de la lever est de **supprimer le deuxième aller-retour** : envoyer le paquet d'interaction immédiatement, avec l'ID que le bateau *va* avoir. Les deux paquets voyagent dans l'ordre (TCP) et sont exécutés dans l'ordre par le serveur, dans le même tick : le bateau est créé, puis tu es installé dedans **à ~2,88 blocs du sol**, quelle que soit la hauteur d'où tu tombes. Le bateau naît posé sur le sol avec une vitesse nulle, et `positionRider` t'y place : ta vitesse de chute est remise à zéro au passage.

Le serveur accepte ce paquet : `ServerGamePacketListenerImpl.handleInteract` ne vérifie que la portée — `isWithinEntityInteractionRange(aabb, 3.0)`, soit 7,5 blocs — et aucune ligne de vue n'est exigée.

### Prédiction de l'ID d'entité

`ServerboundInteractPacket` ne transporte qu'un `int`. Le mod utilise une entité jetable (`Marker` : sans physique, sans rendu, jamais ajoutée au monde) comme simple porteur d'ID, ce qui permet de viser une entité que le client ne connaît pas encore.

- **Solo / LAN ouvert** : client et serveur partagent la même JVM, donc le même compteur d'IDs (`Entity.ENTITY_COUNTER`, un `AtomicInteger` lu dans le constructeur de toute entité). Le prochain ID est connu **exactement** (`compteur + 1`, avec `+ 2` en secours). Accès par réflexion en best-effort : si elle est refusée, on retombe sur le cas réseau sans jamais casser le jeu.
- **Multijoueur** : le compteur du serveur est inaccessible. Le mod part du plus grand ID jamais vu côté client, et **apprend** le décalage réel dès que le vrai ID du bateau apparaît : la première chute mesure le retard du serveur, les suivantes prédisent juste. Le candidat naïf est envoyé en plus à chaque fois.

Un ID faux est sans conséquence : le paquet vise une entité inexistante (ignorée par le serveur) ou une entité hors des 7,5 blocs de portée (rejetée). Les IDs déjà connus du client sont écartés, car le bateau est forcément une nouvelle entité. En cas d'échec de prédiction, le montage classique prend le relais dès le broadcast — tu reviens au plafond d'origine (~17 blocs), jamais à une chute ratée de plus.

### Ne jamais se fier à la prédiction client de la pose

`MultiPlayerGameMode.useItem` rejoue `BoatItem.use` côté client (prédiction) **puis** envoie le paquet. Le résultat client n'est pas une confirmation : le serveur refait son propre raycast depuis **sa** position du joueur, qui a du retard — donc **plus haut** en pleine chute. Quand le client peut déjà viser le sol, le serveur ne le peut pas encore et répond `PASS`.

- **Visée depuis la position serveur estimée** : `œil − vitesse × lag`, avec `lag` déduit du ping mesuré (`PlayerInfo.getLatency()`, soit `ping/100 + 1` tick, borné à 1–8 ticks). Le bateau est posé au **premier tick où le serveur en est géométriquement capable**. Repli sur la position client si l'estimation est à côté.
- **Confirmation par l'entité, pas par le résultat client** : tant qu'aucun bateau n'est apparu, une tentative repart chaque tick. Un échec serveur ne coûte rien — `BoatItem.use` ne consomme l'objet que sur le chemin du spawn réussi (`PASS`/`FAIL` = zéro consommation), et un second bateau au même endroit échouerait sur `noCollision`.

Garde-fous : plafonds de paquets par chute, abandon silencieux dès que le sol est touché, remise à zéro à chaque connexion/déconnexion.

### Ce qu'il faut savoir

- Atterrir **sur** le bateau sans monter dedans ne protège pas : la collision d'entité met `onGround` et `checkFallDamage` applique les dégâts du bloc porteur. D'où l'insistance sur le montage.
- En multijoueur très actif, la prédiction d'ID peut manquer la première fois (le décalage s'apprend en vol). Sur un serveur calme, elle tombe juste dès la première chute.
- Un anti-cheat serveur qui bloque les paquets d'interaction visant des entités inconnues du client rejettera le montage anticipé ; le montage classique (après broadcast) continue alors de fonctionner dans sa limite de ~17 blocs.

## Structure

```
src/main/java/com/yannisschmidt/autoboat/
├── AutoBoat.java            # @Mod(dist = CLIENT) + @EventBusSubscriber : touche KP_1, tick, (dé)connexion
└── MlgBoatController.java   # machine à états : FALLING ⇄ MOUNT, visée serveur, montage anticipé, zéro message
src/main/templates/META-INF/
└── neoforge.mods.toml       # métadonnées (versions injectées depuis gradle.properties)
src/main/resources/assets/autoboat/lang/
├── fr_fr.json  └── en_us.json   # uniquement le nom de la touche dans le menu des contrôles
```

Versions épinglées dans `gradle.properties` : Minecraft `1.21.11`, NeoForge `21.11.48`, Parchment `2025.12.20`, ModDevGradle `2.0.149` (build.gradle), Gradle `9.2.1` (wrapper), Java 21.

## Licence

MIT
