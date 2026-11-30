package com.yannisschmidt.autoboat;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Machine à états du MLG bateau — silencieux (aucun message affiché).
 *
 * <pre>
 *   IDLE ──(touche MLG)──▶ FALLING ──(bateau visible)──▶ MOUNT ──(passager)──▶ IDLE
 *                            ▲   │                          │
 *                            │   └─ pose + montage anticipé  └─(bateau perdu)──▶ FALLING
 *                            └────────(sol touché / délais)────────────────────▶ IDLE
 * </pre>
 *
 * <h2>Le mur physique, et comment on le contourne</h2>
 *
 * <p>Un bateau ne peut apparaître qu'à {@code blockInteractionRange} (~4,5 blocs)
 * des yeux du joueur : il naît donc quand les pieds sont à ~2,88 blocs du sol,
 * soit {@code 2,88 / vitesse} ticks avant l'impact (~1,7 tick après 17 blocs de
 * chute, ~0,7 tick à vitesse terminale). Or la voie « normale » coûte deux
 * allers-retours : paquet de pose → le serveur crée le bateau → broadcast de
 * l'entité → le client découvre son ID → paquet d'interaction → le serveur monte
 * le joueur. Soit 1 à 2 ticks de délai incompressible : au-delà de ~15-25 blocs,
 * l'impact arrive avant le montage. C'est une limite du protocole, pas du réglage.
 *
 * <p>La seule façon de la lever est de supprimer le deuxième aller-retour :
 * envoyer le paquet d'interaction <b>dans le même tick client</b> que le paquet
 * de pose, avec un <b>ID d'entité prédit</b>. Les deux paquets voyagent dans
 * l'ordre (TCP) et sont traités par le serveur dans le même tick : le bateau est
 * créé, puis le joueur est monté <b>immédiatement</b>, à ~2,88 blocs du sol —
 * quelle que soit la hauteur de chute. Une fois passager,
 * {@code LivingEntity#rideTick} remet {@code fallDistance} à zéro chaque tick et
 * {@code AbstractBoat#checkFallDamage} n'applique jamais de dégâts : chute de
 * 100+ blocs sans un point de vie perdu.
 *
 * <h2>Prédiction de l'ID</h2>
 *
 * <ul>
 *   <li><b>Partie intégrée (solo / LAN ouvert)</b> : client et serveur partagent
 *       la même JVM, donc le même {@code Entity.ENTITY_COUNTER} (les ID viennent
 *       de {@code ENTITY_COUNTER.incrementAndGet()} dans le constructeur
 *       d'{@code Entity}). Le lire donne le prochain ID quasi exact. Accès par
 *       réflexion en best-effort : si elle est refusée, on retombe sur le cas
 *       réseau sans jamais casser la compilation ni le jeu.</li>
 *   <li><b>Multijoueur</b> : le compteur du serveur est inaccessible ; on part du
 *       plus grand ID jamais vu côté client. Exact quand le monde est calme
 *       ( spawns non vus rares), sinon raté — sans conséquence : le paquet vise
 *       un ID inexistant (ignoré) ou une entité hors des 6 blocs de portée
 *       d'interaction (rejetée par {@code Player#isWithinEntityInteractionRange}).</li>
 * </ul>
 *
 * <p>Dans tous les cas la voie fiable reste active en parallèle : dès que
 * l'entité {@code AbstractBoat} apparaît côté client, le paquet d'interaction
 * part avec son vrai ID, puis chaque tick jusqu'à {@code isPassenger}. Un échec
 * de prédiction ramène donc au comportement précédent (~15-25 blocs), jamais à
 * une chute ratée de plus.
 *
 * <h2>Pose</h2>
 *
 * <p>Le résultat <b>client</b> de {@code MultiPlayerGameMode#useItem} n'est pas
 * une confirmation : le serveur rejoue {@code BoatItem#use} depuis sa propre
 * position, en retard de ~{@code ping/2} (+1 tick), donc plus haut en chute, et
 * peut répondre {@code PASS} alors que le client croyait réussir. La visée est
 * donc calculée depuis la <b>position serveur estimée</b>
 * ({@code œil − vitesse × lag}), le long de la trajectoire réelle (dérive +
 * gravité 0,08 bloc/tick²), et la pose est retentée chaque tick tant qu'aucun
 * bateau n'apparaît. Un échec serveur ne consomme rien ({@code BoatItem#use} ne
 * consomme que sur le chemin du spawn réussi) et un second bateau au même
 * endroit échouerait sur {@code noCollision} : impossible d'en gaspiller deux.
 *
 * <p>La rotation locale n'est modifiée que le temps de l'appel puis restaurée
 * dans le même tick : c'est la rotation du paquet (snappée par le serveur via
 * {@code absSnapRotationTo}) qui décide du point de pose. Aucun mouvement de
 * caméra visible.
 *
 * <h2>Montage</h2>
 *
 * <p>{@code usingSecondaryAction = false} : le serveur applique
 * {@code setShiftKeyDown(false)} <b>avant</b> {@code AbstractBoat#interact} et
 * {@code Entity#canRide}, donc le montage réussit même en maintenant sneak.
 */
public final class MlgBoatController {

    private enum Phase {
        /** Rien en cours. */
        IDLE,
        /** Armé : pose du bateau + montage anticipé, en guettant son apparition. */
        FALLING,
        /** Bateau visible : paquet d'interaction renvoyé chaque tick. */
        MOUNT
    }

    private static final Vec3 DOWN = new Vec3(0.0D, -1.0D, 0.0D);
    private static final int[] NO_IDS = new int[0];

    /** Gravité vanilla : 0,08 bloc/tick². */
    private static final double GRAVITY_PER_TICK_SQ = 0.08D;

    /**
     * Le bateau est attendu dans le 8e slot de la hotbar (index 7) : il est pris
     * directement, sans recherche. Un repli silencieux parcourt la hotbar si ce
     * slot ne contient pas de bateau.
     */
    private static final int BOAT_SLOT = 7;

    /** Retard serveur estimé par défaut si le ping est inconnu. */
    private static final double DEFAULT_LAG_TICKS = 2.0D;
    /** Borne haute du retard estimé, pour ne pas viser absurdement tôt. */
    private static final double MAX_LAG_TICKS = 8.0D;

    /** Plafond de paquets de pose par chute (garde-fou anti-spam). */
    private static final int MAX_PLACE_ATTEMPTS = 30;
    /** Plafond de paquets d'interaction par bateau réellement détecté. */
    private static final int MAX_MOUNT_ATTEMPTS = 20;
    /** Plafond de paquets d'interaction à ID prédit par chute. */
    private static final int MAX_PREDICTED_MOUNTS = 12;
    /** Borne haute du décalage d'ID appris en multijoueur (garde-fou). */
    private static final int MAX_ID_OFFSET = 32;
    /** Ticks au sol tolérés après la chute avant abandon (les dégâts sont déjà là). */
    private static final int GROUNDED_GRACE = 4;
    /** Ticks d'attente du décollage quand la touche est pressée au sol. */
    private static final int ARM_GROUND_GRACE = 12;
    /** Garde-fou global : aucune séquence ne dépasse 30 s. */
    private static final int GLOBAL_TIMEOUT = 600;

    /**
     * Compteur d'IDs d'entités de {@code Entity}, lu par réflexion en best-effort.
     * {@code null} si l'accès est refusé : la prédiction retombe alors sur le plus
     * grand ID vu côté client.
     */
    private static final Field ENTITY_COUNTER_FIELD = findEntityCounterField();

    private Phase phase = Phase.IDLE;
    private int ticksInPhase;
    private int globalTicks;

    /** Slot de hotbar contenant le bateau sélectionné. */
    private int boatSlot = BOAT_SLOT;
    /** Slot sélectionné avant l'armement, restauré en fin de séquence. */
    private int previousSlot = -1;

    private int placeAttempts;
    private int mountAttempts;
    private int predictedMounts;

    /** true dès que le joueur a quitté le sol (vrai MLG en chute). */
    private boolean wasAirborne;
    private int groundedTicks;
    private int armGroundTicks;

    /** Point de surface visé, pour reconnaître LE bateau qu'on vient de poser. */
    private Vec3 expectedBoatPos = Vec3.ZERO;
    private AbstractBoat targetBoat;

    /** Plus grand ID d'entité vu pendant la séquence (base de prédiction en réseau). */
    private int highestSeenEntityId = -1;
    /** Base de prédiction utilisée pour la pose en cours, pour l'apprentissage. */
    private int lastPredictionBase = -1;
    /**
     * Décalage d'ID appris en multijoueur ({@code vraiId − plus grand ID vu}).
     * Survit d'une chute à l'autre : la première chute mesure le retard du
     * compteur serveur, les suivantes en profitent. Remis à zéro à la connexion.
     */
    private int learnedIdOffset;
    /** Entité jetable servant uniquement de porteur d'ID aux paquets d'interaction. */
    private Entity idCarrier;

    /** Remet la machine à zéro (fin de séquence, déconnexion). */
    public void reset() {
        phase = Phase.IDLE;
        ticksInPhase = 0;
        globalTicks = 0;
        boatSlot = BOAT_SLOT;
        previousSlot = -1;
        placeAttempts = 0;
        mountAttempts = 0;
        predictedMounts = 0;
        wasAirborne = false;
        groundedTicks = 0;
        armGroundTicks = 0;
        expectedBoatPos = Vec3.ZERO;
        targetBoat = null;
        highestSeenEntityId = -1;
        lastPredictionBase = -1;
    }

    /**
     * Connexion ou déconnexion : le monde change, donc le décalage d'ID appris
     * (propre au serveur précédent) n'a plus de sens.
     */
    public void onConnectionChanged() {
        learnedIdOffset = 0;
        idCarrier = null;
        reset();
    }

    /**
     * Déclenché par l'appui sur la touche MLG : sélectionne le 8e slot de la
     * hotbar et arme la séquence. Un second appui annule. Totalement silencieux,
     * y compris quand aucun bateau n'est disponible.
     */
    public void arm(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null) {
            return;
        }
        if (phase != Phase.IDLE) {
            endSequence(player); // second appui : annulation
            return;
        }
        if (player.isSpectator() || player.isPassenger()) {
            return;
        }

        Inventory inventory = player.getInventory();
        int slot = resolveBoatSlot(inventory);
        if (slot < 0) {
            return; // aucun bateau : on ne fait rien
        }

        previousSlot = inventory.getSelectedSlot();
        boatSlot = slot;
        inventory.setSelectedSlot(slot);
        wasAirborne = !player.onGround();
        enterPhase(Phase.FALLING);
    }

    /** Appelé à chaque tick client (post). Fait avancer la séquence. */
    public void tick(Minecraft mc) {
        if (phase == Phase.IDLE) {
            return;
        }
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null || !player.isAlive()) {
            reset();
            return;
        }

        globalTicks++;
        ticksInPhase++;
        if (globalTicks > GLOBAL_TIMEOUT) {
            endSequence(player);
            return;
        }
        if (player.isPassenger()) {
            endSequence(player); // objectif atteint : on est dans un véhicule
            return;
        }

        groundedTicks = player.onGround() ? groundedTicks + 1 : 0;
        if (wasAirborne && groundedTicks > GROUNDED_GRACE) {
            endSequence(player); // sol touché : le MLG n'a plus d'intérêt
            return;
        }

        if (phase == Phase.FALLING) {
            if (!wasAirborne) {
                // Armé au sol : on attend le décollage quelques ticks.
                if (player.onGround()) {
                    if (++armGroundTicks > ARM_GROUND_GRACE) {
                        endSequence(player);
                    }
                    return;
                }
                wasAirborne = true;
            }
            falling(mc, player);
        } else {
            mount(mc, player);
        }
    }

    // ------------------------------------------------------------------
    // Étapes de la séquence
    // ------------------------------------------------------------------

    /** Pose le bateau au plus tôt, tente le montage anticipé, guette l'entité. */
    private void falling(Minecraft mc, LocalPlayer player) {
        Inventory inventory = player.getInventory();

        // Le bateau peut avoir été consommé, ou la hotbar déplacée en pleine chute.
        if (!isBoat(inventory.getItem(boatSlot))) {
            int slot = resolveBoatSlot(inventory);
            if (slot < 0) {
                endSequence(player); // plus aucun bateau : abandon silencieux
                return;
            }
            boatSlot = slot;
        }
        inventory.setSelectedSlot(boatSlot);

        // 1) Le bateau est déjà là (posé par le serveur, ou présent sur la zone
        //    d'atterrissage) : on monte avec son vrai ID, sans attendre.
        AbstractBoat boat = findBoat(mc, player);
        if (boat != null) {
            learnIdOffset(boat);
            targetBoat = boat;
            enterPhase(Phase.MOUNT);
            sendInteract(mc, boat.getId());
            mountAttempts = 1;
            return;
        }

        if (placeAttempts >= MAX_PLACE_ATTEMPTS || player.onGround()) {
            return;
        }

        // 2) Sinon : pose + montage anticipé dans le même tick.
        Aim aim = computeAim(mc, player);
        if (aim == null) {
            return; // sol encore hors de portée du serveur : on continue la chute
        }

        // Les ID candidats doivent être lus AVANT la pose : la création du bateau
        // consomme immédiatement le compteur côté serveur.
        updateHighestSeenEntityId(mc, player);
        int[] predictedIds = predictBoatIds(mc);

        placeAttempts++;
        expectedBoatPos = aim.surface();
        placeBoat(mc, player, aim);
        sendPredictedMounts(mc, predictedIds);
    }

    /** Renvoie le paquet d'interaction chaque tick jusqu'à ce que le serveur nous monte. */
    private void mount(Minecraft mc, LocalPlayer player) {
        AbstractBoat boat = targetBoat;
        if (boat == null || boat.isRemoved() || !boat.getPassengers().isEmpty()) {
            // Bateau disparu, cassé ou occupé : on repart en chercher un.
            targetBoat = null;
            mountAttempts = 0;
            enterPhase(Phase.FALLING);
            return;
        }
        if (mountAttempts >= MAX_MOUNT_ATTEMPTS) {
            endSequence(player);
            return;
        }
        sendInteract(mc, boat.getId());
        mountAttempts++;
    }

    // ------------------------------------------------------------------
    // Actions réseau
    // ------------------------------------------------------------------

    /**
     * Pose le bateau via le chemin vanilla du clic droit « air »
     * ({@code MultiPlayerGameMode#useItem} → {@code ServerboundUseItemPacket}).
     * Le résultat client est ignoré : seule l'apparition de l'entité confirme.
     */
    private void placeBoat(Minecraft mc, LocalPlayer player, Aim aim) {
        float savedXRot = player.getXRot();
        float savedYRot = player.getYRot();
        try {
            Vec3 direction = aim.direction();
            player.setXRot(xRotOf(direction));
            player.setYRot(yRotOf(direction));
            mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        } finally {
            player.setXRot(savedXRot);
            player.setYRot(savedYRot);
        }
    }

    /**
     * Envoie un paquet d'interaction (clic droit) pour l'ID donné, avec
     * {@code usingSecondaryAction = false} pour que {@code Entity#canRide} accepte
     * le montage même en maintenant sneak.
     *
     * <p>{@code ServerboundInteractPacket#createInteractionPacket} ne lit que
     * {@code entity.getId()} : une entité jetable dont on fixe l'ID suffit donc à
     * viser une entité que le client ne connaît pas encore — c'est ce qui permet
     * de monter dans le bateau <b>avant</b> de recevoir son broadcast.
     */
    private void sendInteract(Minecraft mc, int entityId) {
        ClientPacketListener connection = mc.getConnection();
        Entity carrier = idCarrier(mc);
        if (connection == null || carrier == null || entityId <= 0) {
            return;
        }
        carrier.setId(entityId);
        connection.send(ServerboundInteractPacket.createInteractionPacket(
                carrier, false, InteractionHand.MAIN_HAND));
    }

    /** Envoie les paquets de montage anticipé pour les ID prédits. */
    private void sendPredictedMounts(Minecraft mc, int[] predictedIds) {
        for (int id : predictedIds) {
            if (predictedMounts >= MAX_PREDICTED_MOUNTS) {
                return;
            }
            predictedMounts++;
            sendInteract(mc, id);
        }
    }

    // ------------------------------------------------------------------
    // Prédiction de l'ID du bateau
    // ------------------------------------------------------------------

    /**
     * ID candidats pour le bateau que le serveur est en train de créer.
     *
     * <p>En solo/LAN, le compteur d'IDs est partagé avec le serveur intégré
     * (même JVM) : {@code compteur + 1} est le prochain ID, avec {@code +2} en
     * secours si une autre entité est créée entre-temps. En réseau, on part du
     * plus grand ID vu, éventuellement corrigé du décalage appris à la chute
     * précédente ({@link #learnIdOffset}), plus le candidat naïf en secours.
     *
     * <p>Les ID déjà connus du client sont écartés : le bateau est forcément une
     * nouvelle entité, donc un ID inconnu localement.
     */
    private int[] predictBoatIds(Minecraft mc) {
        Integer counter = mc.getSingleplayerServer() != null ? readEntityCounter() : null;
        int[] candidates;
        if (counter != null) {
            candidates = new int[] { counter + 1, counter + 2 };
        } else {
            if (highestSeenEntityId <= 0) {
                return NO_IDS;
            }
            int base = highestSeenEntityId + 1;
            lastPredictionBase = base;
            candidates = learnedIdOffset != 0
                    ? new int[] { base + learnedIdOffset, base }
                    : new int[] { base };
        }

        int[] ids = new int[candidates.length];
        int found = 0;
        for (int id : candidates) {
            // Le bateau est forcément une nouvelle entité : un ID déjà connu du
            // client désignerait autre chose, on l'écarte.
            if (id > 0 && mc.level.getEntity(id) == null) {
                ids[found++] = id;
            }
        }
        return found == ids.length ? ids : Arrays.copyOf(ids, found);
    }

    /**
     * Mémorise le décalage entre le plus grand ID vu côté client et l'ID réel du
     * bateau posé, pour prédire plus juste dès la chute suivante (multijoueur
     * seulement : en solo le compteur partagé donne déjà l'ID exact).
     *
     * <p>Ce décalage mesure combien d'IDs le serveur consomme entre deux
     * broadcasts d'entités ; il est stable sur un serveur calme et varie sur un
     * serveur très actif, d'où le candidat « naïf » envoyé en plus.
     */
    private void learnIdOffset(AbstractBoat boat) {
        int base = lastPredictionBase;
        lastPredictionBase = -1;
        if (base <= 0 || boat.getId() <= base) {
            return;
        }
        // N'apprendre que sur LE bateau qu'on vient de poser, pas sur un bateau
        // qui traînait déjà dans la zone d'atterrissage.
        double dx = boat.getX() - expectedBoatPos.x();
        double dz = boat.getZ() - expectedBoatPos.z();
        if (dx * dx + dz * dz > 36.0D) {
            return;
        }
        learnedIdOffset = Math.min(boat.getId() - base, MAX_ID_OFFSET);
    }

    /** Plus grand ID d'entité connu du client (base de prédiction en réseau). */
    private void updateHighestSeenEntityId(Minecraft mc, LocalPlayer player) {
        if (player.getId() > highestSeenEntityId) {
            highestSeenEntityId = player.getId();
        }
        // itération en Object : insensible au type exact renvoyé
        for (Object object : mc.level.entitiesForRendering()) {
            if (object instanceof Entity entity) {
                int id = entity.getId();
                if (id > highestSeenEntityId) {
                    highestSeenEntityId = id;
                }
            }
        }
    }

    /** Lecture best-effort du compteur d'IDs d'entités ; {@code null} si inaccessible. */
    private static Integer readEntityCounter() {
        if (ENTITY_COUNTER_FIELD == null) {
            return null;
        }
        try {
            Object value = ENTITY_COUNTER_FIELD.get(null);
            return value instanceof AtomicInteger counter ? counter.get() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findEntityCounterField() {
        try {
            Field field = Entity.class.getDeclaredField("ENTITY_COUNTER");
            field.setAccessible(true);
            return field;
        } catch (Throwable ignored) {
            // Nom différent, accès refusé ou module fermé : la prédiction retombe
            // sur le plus grand ID vu, et le montage classique prend le relais.
            return null;
        }
    }

    /**
     * Entité jetable ({@code Marker} : sans physique, sans rendu, taille nulle)
     * servant de porteur d'ID. Jamais ajoutée au niveau ; recréée si le niveau
     * change. Sa construction consomme un ID du compteur, d'où l'instance unique.
     */
    private Entity idCarrier(Minecraft mc) {
        if (idCarrier == null || idCarrier.level() != mc.level) {
            idCarrier = new Marker(EntityType.MARKER, mc.level);
        }
        return idCarrier;
    }

    // ------------------------------------------------------------------
    // Visée
    // ------------------------------------------------------------------

    /** Une direction de visée (encodée dans le paquet) + le point de surface visé. */
    private record Aim(Vec3 direction, Vec3 surface) {
    }

    /**
     * Calcule la visée à envoyer au serveur, en partant de préférence de la
     * position <b>serveur estimée</b> (le serveur voit le joueur {@code lag} ticks
     * en arrière, donc plus haut en chute), avec repli sur la position client si
     * l'estimation du retard est à côté.
     */
    private Aim computeAim(Minecraft mc, LocalPlayer player) {
        double reach = player.blockInteractionRange();
        Vec3 eye = player.getEyePosition();
        Vec3 velocity = player.getDeltaMovement();
        Vec3 serverEye = eye.subtract(velocity.scale(lagTicks(mc, player)));

        Aim aim = aimFrom(mc, player, serverEye, velocity, reach);
        if (aim == null) {
            aim = aimFrom(mc, player, eye, velocity, reach);
        }
        return aim;
    }

    /**
     * Vise le point d'atterrissage prévu depuis {@code origin} : sonde verticale
     * pour trouver le sol, puis visée le long de la trajectoire (dérive + gravité)
     * si elle atteint aussi le sol à portée.
     */
    private Aim aimFrom(Minecraft mc, LocalPlayer player, Vec3 origin, Vec3 velocity, double reach) {
        Aim down = probe(mc, player, origin, DOWN, reach);
        if (down == null) {
            return null; // sol hors de portée depuis cet œil : rien à tenter
        }
        if (velocity.y() >= -0.02D) {
            return down; // pas encore en chute : la verticale est le meilleur choix
        }

        Vec3 landing = predictLanding(origin, velocity, down.surface().y());
        Vec3 toLanding = landing.subtract(origin);
        if (toLanding.lengthSqr() < 1.0E-6D) {
            return down;
        }
        Aim lead = probe(mc, player, origin, toLanding.normalize(), reach);
        return lead != null ? lead : down;
    }

    /**
     * Raycast avec les mêmes paramètres que {@code Item#getPlayerPOVHitResult}
     * (OUTLINE + Fluid.ANY) et la portée {@code blockInteractionRange}, mais
     * depuis une origine arbitraire : on reproduit ce que le serveur calculera
     * depuis sa propre position.
     */
    private Aim probe(Minecraft mc, LocalPlayer player, Vec3 origin, Vec3 direction, double reach) {
        Vec3 end = origin.add(direction.scale(reach));
        BlockHitResult hit = mc.level.clip(
                new ClipContext(origin, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY, player));
        if (hit.getType() == HitResult.Type.BLOCK) {
            return new Aim(direction, hit.getLocation());
        }
        return null;
    }

    /**
     * Point d'atterrissage prévu : chute uniformément accélérée
     * ({@code h = v·t + ½·g·t²}) pour le temps restant, dérive horizontale incluse.
     * La traînée (×0,98/tick) est ignorée : l'anticipation est très légèrement
     * large, ce qui reste dans la largeur du bateau (1,375 bloc).
     */
    private static Vec3 predictLanding(Vec3 from, Vec3 velocity, double groundY) {
        double height = from.y() - groundY;
        if (height <= 0.0D) {
            return new Vec3(from.x(), groundY, from.z());
        }
        double fallSpeed = Math.max(-velocity.y(), 1.0E-4D); // > 0 en tombant (blocs/tick)
        double t = (-fallSpeed + Math.sqrt(fallSpeed * fallSpeed + 2.0D * GRAVITY_PER_TICK_SQ * height))
                / GRAVITY_PER_TICK_SQ;
        t = Mth.clamp(t, 0.0D, 40.0D);
        return new Vec3(from.x() + velocity.x() * t, groundY, from.z() + velocity.z() * t);
    }

    /**
     * Retard estimé du serveur en ticks : latence aller simple
     * ({@code ping / 2} ms → {@code ping / 100} ticks) + jusqu'à un tick de
     * quantification. Sert à deviner où le serveur croit que le joueur se trouve.
     */
    private static double lagTicks(Minecraft mc, LocalPlayer player) {
        ClientPacketListener connection = mc.getConnection();
        if (connection != null) {
            PlayerInfo info = connection.getPlayerInfo(player.getUUID());
            if (info != null) {
                return Mth.clamp(info.getLatency() / 100.0D + 1.0D, 1.0D, MAX_LAG_TICKS);
            }
        }
        return DEFAULT_LAG_TICKS;
    }

    /** Inverse de {@code Entity#calculateViewVector} : yaw depuis la direction. */
    private static float yRotOf(Vec3 direction) {
        return (float) Math.toDegrees(Math.atan2(-direction.x(), direction.z()));
    }

    /** Inverse de {@code Entity#calculateViewVector} : pitch depuis la direction. */
    private static float xRotOf(Vec3 direction) {
        double horizontal = Math.sqrt(direction.x() * direction.x() + direction.z() * direction.z());
        return Mth.clamp((float) Math.toDegrees(Math.atan2(-direction.y(), horizontal)), -90.0F, 90.0F);
    }

    // ------------------------------------------------------------------
    // Détection du bateau
    // ------------------------------------------------------------------

    /**
     * Cherche le bateau à monter : proche du point de pose prévu (le serveur peut
     * le faire apparaître légèrement décalé) ou juste sous le joueur, vide de
     * passagers et à portée d'interaction (6 blocs des yeux côté serveur). Permet
     * aussi de profiter d'un bateau déjà présent sur la zone d'atterrissage.
     */
    private AbstractBoat findBoat(Minecraft mc, LocalPlayer player) {
        AbstractBoat best = null;
        double bestScore = Double.MAX_VALUE;
        for (Object object : mc.level.entitiesForRendering()) {
            if (!(object instanceof AbstractBoat boat) || boat.isRemoved()) {
                continue;
            }
            if (!boat.getPassengers().isEmpty()) {
                continue;
            }

            double dx = boat.getX() - expectedBoatPos.x();
            double dy = boat.getY() - expectedBoatPos.y();
            double dz = boat.getZ() - expectedBoatPos.z();
            boolean nearExpected = dx * dx + dz * dz <= 36.0D && dy >= -3.0D && dy <= 1.0D;

            double px = boat.getX() - player.getX();
            double py = boat.getY() - player.getY();
            double pz = boat.getZ() - player.getZ();
            boolean belowPlayer = px * px + pz * pz <= 9.0D && py <= 0.5D && py >= -8.0D;

            if (!nearExpected && !belowPlayer) {
                continue;
            }
            if (boat.distanceToSqr(player) > 49.0D) { // > 7 blocs : hors portée d'interaction
                continue;
            }

            double score = Math.min(dx * dx + dz * dz, px * px + pz * pz) + Math.abs(dy) + Math.abs(py);
            if (score < bestScore) {
                bestScore = score;
                best = boat;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------
    // Utilitaires
    // ------------------------------------------------------------------

    private void enterPhase(Phase next) {
        phase = next;
        ticksInPhase = 0;
    }

    /** Fin de séquence : restaure le slot de hotbar d'origine puis remet à zéro. */
    private void endSequence(LocalPlayer player) {
        if (player != null && previousSlot >= 0 && previousSlot < 9) {
            Inventory inventory = player.getInventory();
            if (inventory.getSelectedSlot() == boatSlot) {
                inventory.setSelectedSlot(previousSlot);
            }
        }
        reset();
    }

    /**
     * Slot du bateau : le 8e (index 7) d'abord, pris directement sans recherche ;
     * repli silencieux sur un parcours de la hotbar s'il ne contient pas de bateau.
     */
    private static int resolveBoatSlot(Inventory inventory) {
        if (isBoat(inventory.getItem(BOAT_SLOT))) {
            return BOAT_SLOT;
        }
        for (int slot = 0; slot < 9; slot++) {
            if (isBoat(inventory.getItem(slot))) {
                return slot;
            }
        }
        return -1;
    }

    private static boolean isBoat(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem() instanceof BoatItem;
    }
}
