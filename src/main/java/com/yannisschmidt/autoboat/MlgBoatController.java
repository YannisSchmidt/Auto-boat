package com.yannisschmidt.autoboat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Machine à états du MLG bateau. Uniquement côté client, en n'envoyant que les
 * paquets qu'un vrai joueur enverrait :
 *
 * <pre>
 *   IDLE ──(touche MLG)──▶ FALLING ──(un bateau apparaît)──▶ MOUNT ──(isPassenger)──▶ IDLE
 *                            ▲   │                            │
 *                            │   └─ pose répétée du bateau    └─(bateau disparu)──▶ FALLING
 *                            └──────────(sol touché / délai dépassé)──────────────▶ IDLE
 * </pre>
 *
 * <h2>Pourquoi la pose est répétée plutôt que « confirmée »</h2>
 *
 * <p>Piège central : {@code MultiPlayerGameMode#useItem} rejoue
 * {@code BoatItem#use} <b>côté client</b> (prédiction) puis envoie le paquet.
 * Le résultat client n'est <b>pas</b> une confirmation : le serveur refait son
 * propre raycast depuis <b>sa</b> position du joueur, qui a {@code lag} ticks de
 * retard — donc plus haut en pleine chute. Quand le client peut déjà viser le sol,
 * le serveur ne le peut pas encore et répond {@code PASS}. Se fier au résultat
 * client fait rater le MLG dès que la chute est un peu longue.
 *
 * <p>D'où deux règles :
 * <ul>
 *   <li>on vise depuis la <b>position serveur estimée</b>
 *       ({@code œil − vitesse × lag}), ce qui pose le bateau au tout premier
 *       tick où le serveur est géométriquement capable de le faire ;</li>
 *   <li>la seule confirmation acceptée est l'<b>apparition de l'entité</b>
 *       {@code AbstractBoat} côté client ; tant qu'elle n'est pas là on renvoie
 *       une tentative. Un {@code PASS}/{@code FAIL} serveur ne consomme rien
 *       ({@code BoatItem#use} ne consomme l'objet que sur le chemin du spawn
 *       réussi), et un second bateau au même endroit échouerait de toute façon
 *       sur {@code noCollision} — donc aucun risque de gaspiller deux bateaux.</li>
 * </ul>
 *
 * <h2>Visée</h2>
 *
 * <p>Le serveur snappe la rotation contenue dans
 * {@code ServerboundUseItemPacket} ({@code absSnapRotationTo}) avant son raycast.
 * On lui envoie donc la direction du point d'atterrissage prévu : depuis la
 * position serveur estimée {@code S}, viser le point d'impact {@code L} calculé
 * par la chute (dérive horizontale + gravité 0,08 bloc/tick²). En chute purement
 * verticale, cette direction est simplement « vers le bas ». La rotation du
 * joueur local n'est modifiée que le temps de l'appel, puis restaurée dans le
 * même tick : aucun mouvement de caméra visible.
 *
 * <h2>Montage</h2>
 *
 * <p>{@code ServerboundInteractPacket} avec {@code usingSecondaryAction = false} :
 * le serveur applique cet état via {@code setShiftKeyDown} <b>avant</b>
 * {@code AbstractBoat#interact} et {@code Entity#canRide}, donc le montage
 * réussit même si le joueur maintient sneak. Une fois passager,
 * {@code LivingEntity#rideTick} appelle {@code resetFallDistance()} à chaque
 * tick : aucun dégât de chute. (Atterrir <i>sur</i> le bateau sans monter dedans
 * ne protège pas : la collision d'entité met {@code onGround} et
 * {@code checkFallDamage} applique les dégâts du bloc porteur.)
 */
public final class MlgBoatController {

    private enum Phase {
        /** Rien en cours. */
        IDLE,
        /** Armé : on tente de poser le bateau et on guette son apparition. */
        FALLING,
        /** Bateau trouvé : on renvoie le paquet d'interaction jusqu'à être passager. */
        MOUNT
    }

    private static final Vec3 DOWN = new Vec3(0.0D, -1.0D, 0.0D);

    /** Gravité vanilla : 0,08 bloc/tick². */
    private static final double GRAVITY_PER_TICK_SQ = 0.08D;

    /** Retard serveur estimé par défaut si le ping est inconnu (serveur intégré). */
    private static final double DEFAULT_LAG_TICKS = 2.0D;
    /** Borne haute du retard estimé, pour ne pas viser absurdement tôt. */
    private static final double MAX_LAG_TICKS = 8.0D;

    /** Plafond de paquets de pose par chute (garde-fou anti-spam). */
    private static final int MAX_PLACE_ATTEMPTS = 30;
    /** Plafond de paquets d'interaction par bateau ciblé. */
    private static final int MAX_MOUNT_ATTEMPTS = 20;
    /** Ticks au sol tolérés après la chute avant abandon (le dégât est déjà tombé). */
    private static final int GROUNDED_GRACE = 4;
    /** Ticks d'attente du décollage quand la touche est pressée au sol. */
    private static final int ARM_GROUND_GRACE = 12;
    /** Garde-fou global : aucune séquence ne dépasse 30 s. */
    private static final int GLOBAL_TIMEOUT = 600;

    private Phase phase = Phase.IDLE;
    private int ticksInPhase;
    private int globalTicks;

    /** Slot de hotbar contenant le bateau sélectionné. */
    private int boatSlot = -1;
    private int placeAttempts;
    private int mountAttempts;

    /** true dès que le joueur a quitté le sol (vrai MLG en chute). */
    private boolean wasAirborne;
    private int groundedTicks;
    private int armGroundTicks;

    /** Point de surface visé, pour reconnaître LE bateau qu'on vient de poser. */
    private Vec3 expectedBoatPos = Vec3.ZERO;
    private AbstractBoat targetBoat;

    /** Remet la machine à zéro (connexion, déconnexion, fin de séquence, annulation). */
    public void reset() {
        phase = Phase.IDLE;
        ticksInPhase = 0;
        globalTicks = 0;
        boatSlot = -1;
        placeAttempts = 0;
        mountAttempts = 0;
        wasAirborne = false;
        groundedTicks = 0;
        armGroundTicks = 0;
        expectedBoatPos = Vec3.ZERO;
        targetBoat = null;
    }

    /**
     * Déclenché par l'appui sur la touche MLG : cherche un bateau dans la hotbar,
     * sélectionne son slot et arme la séquence. Un second appui annule.
     *
     * <p>Totalement silencieux : aucun message n'est affiché, y compris quand
     * aucun bateau n'est disponible.
     */
    public void arm(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null) {
            return;
        }
        if (phase != Phase.IDLE) {
            reset(); // second appui : annulation
            return;
        }
        if (player.isSpectator() || player.isPassenger()) {
            return;
        }

        Inventory inventory = player.getInventory();
        int slot = findBoatSlot(inventory);
        if (slot < 0) {
            return; // aucun bateau dans la hotbar : on ne fait rien
        }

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
            reset();
            return;
        }
        if (player.isPassenger()) {
            // Objectif atteint (ou véhicule quelconque) : plus rien à faire.
            reset();
            return;
        }

        groundedTicks = player.onGround() ? groundedTicks + 1 : 0;
        if (wasAirborne && groundedTicks > GROUNDED_GRACE) {
            reset(); // touché le sol : le MLG n'a plus d'intérêt
            return;
        }

        if (phase == Phase.FALLING) {
            if (!wasAirborne) {
                // Armé au sol : on attend le décollage quelques ticks.
                if (player.onGround()) {
                    if (++armGroundTicks > ARM_GROUND_GRACE) {
                        reset();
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

    /** Tente de poser le bateau au plus tôt et bascule en MOUNT dès qu'il apparaît. */
    private void falling(Minecraft mc, LocalPlayer player) {
        Inventory inventory = player.getInventory();

        // Le joueur peut avoir fait défiler sa hotbar en pleine chute, ou le
        // bateau peut avoir été consommé : on garde un bateau sélectionné.
        if (!isBoat(inventory.getItem(boatSlot))) {
            int slot = findBoatSlot(inventory);
            if (slot < 0) {
                reset(); // plus aucun bateau : abandon silencieux
                return;
            }
            boatSlot = slot;
        }
        inventory.setSelectedSlot(boatSlot);

        // 1) Un bateau est-il déjà là ? (posé par le serveur, ou déjà sur place)
        AbstractBoat boat = findBoat(mc, player);
        if (boat != null) {
            targetBoat = boat;
            enterPhase(Phase.MOUNT);
            sendMount(mc, boat); // paquet immédiat, sans attendre le tick suivant
            mountAttempts = 1;
            return;
        }

        // 2) Sinon on (re)tente la pose. Le résultat client est ignoré : seule
        //    l'apparition de l'entité confirme, et un échec serveur est gratuit.
        if (placeAttempts < MAX_PLACE_ATTEMPTS && !player.onGround()) {
            Aim aim = computeAim(mc, player);
            if (aim != null) {
                placeAttempts++;
                expectedBoatPos = aim.surface();
                placeBoat(mc, player, aim);
            }
        }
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
            reset();
            return;
        }
        sendMount(mc, boat);
        mountAttempts++;
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    /**
     * Pose le bateau via le chemin vanilla du clic droit « air »
     * ({@code MultiPlayerGameMode#useItem} → {@code ServerboundUseItemPacket}).
     *
     * <p>La rotation locale n'est modifiée que le temps de l'appel puis restaurée
     * (même tick) : c'est la rotation du paquet que le serveur utilise.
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
     * Envoie exactement le paquet d'un clic droit sur l'entité, avec
     * {@code usingSecondaryAction = false} pour que {@code Entity#canRide}
     * accepte le montage même en maintenant sneak.
     */
    private void sendMount(Minecraft mc, AbstractBoat boat) {
        ClientPacketListener connection = mc.getConnection();
        if (connection == null) {
            return;
        }
        connection.send(ServerboundInteractPacket.createInteractionPacket(
                boat, false, InteractionHand.MAIN_HAND));
    }

    // ------------------------------------------------------------------
    // Visée
    // ------------------------------------------------------------------

    /** Une direction de visée (à encoder dans le paquet) + le point de surface visé. */
    private record Aim(Vec3 direction, Vec3 surface) {
    }

    /**
     * Calcule la visée à envoyer au serveur, en partant de préférence de la
     * position <b>serveur estimée</b> (le serveur voit le joueur {@code lag} ticks
     * en arrière, donc plus haut en chute), puis en repli de la position client
     * si notre estimation du retard est à côté.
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
     * Vise le point d'atterrissage prévu depuis {@code origin} : d'abord une
     * sonde verticale pour trouver le sol, puis une visée le long de la
     * trajectoire (dérive + gravité) si elle atteint aussi le sol à portée.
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
     * Raycast avec exactement les mêmes paramètres que
     * {@code Item#getPlayerPOVHitResult} (OUTLINE + Fluid.ANY) et la portée
     * {@code blockInteractionRange}, mais depuis une origine arbitraire : on
     * reproduit ainsi ce que le serveur calculera depuis sa propre position.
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
     * ({@code h = v·t + ½·g·t²}) pour le temps restant, dérive horizontale
     * incluse. La traînée (×0,98/tick) est ignorée : l'anticipation est très
     * légèrement large, ce qui reste dans la largeur du bateau (1,375 bloc).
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
     * Retard estimé du serveur, en ticks : latence aller simple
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
     * Cherche le bateau à monter : proche du point de pose prévu (le serveur
     * peut le faire apparaître légèrement décalé) ou juste sous le joueur,
     * vide de passagers et à portée d'interaction. Permet aussi de profiter
     * d'un bateau déjà présent sur la zone d'atterrissage.
     */
    private AbstractBoat findBoat(Minecraft mc, LocalPlayer player) {
        AbstractBoat best = null;
        double bestScore = Double.MAX_VALUE;
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof AbstractBoat boat) || boat.isRemoved()) {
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

    /** Cherche un bateau (simple, coffre ou radeau : tous des {@link BoatItem}) dans la hotbar. */
    private static int findBoatSlot(Inventory inventory) {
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
