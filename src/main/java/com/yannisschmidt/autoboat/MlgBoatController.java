package com.yannisschmidt.autoboat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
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
 * Machine à états du MLG bateau. Tout se passe côté client, en n'envoyant
 * que les paquets qu'un vrai joueur enverrait :
 *
 * <pre>
 *   IDLE ──(touche MLG)──▶ SEEK_GROUND ──(useItem, bateau posé)──▶ SEEK_BOAT
 *                              ▲    │                                   │
 *                              │    └──(sol hors portée : on attend)    │ (l'entité bateau apparaît)
 *                              │                                        ▼
 *                              └────────(échec / annulation)─────────  MOUNT ──(isPassenger)──▶ SUCCÈS
 * </pre>
 *
 * <p>Points clés de fiabilité :
 * <ul>
 *   <li>Le bateau est posé via {@link net.minecraft.client.multiplayer.MultiPlayerGameMode#useItem}
 *       (le même chemin qu'un clic droit « dans le vide ») : prédiction client + paquet
 *       {@code ServerboundUseItemPacket} identiques au vanilla.</li>
 *   <li>Pendant cet appel uniquement, la caméra est forcée vers le point d'atterrissage
 *       (pitch 90° ou visée anticipée), puis restaurée dans le même tick : le serveur
 *       utilise la rotation contenue dans le paquet, donc le bateau est posé sous les
 *       pieds même si le joueur regarde droit devant. Aucun autre mouvement de caméra.</li>
 *   <li>La pose est déclenchée dès que le sol entre dans la portée de placement
 *       ({@code blockInteractionRange}, ~4,5 blocs) pour laisser un maximum de temps
 *       à l'aller-retour réseau avant l'impact.</li>
 *   <li>Le montage envoie {@code ServerboundInteractPacket} avec
 *       {@code usingSecondaryAction=false} : le serveur l'applique avant
 *       {@code AbstractBoat#interact}, donc le montage fonctionne même
 *       si le joueur maintient la touche sneak.</li>
 *   <li>Les tentatives de pose ne consomment l'objet que si le résultat confirme
 *       la pose (SUCCESS) ; PASS/FAIL réessaient au tick suivant sans rien gaspiller.</li>
 * </ul>
 */
public final class MlgBoatController {

    private enum Phase {
        /** Rien en cours. */
        IDLE,
        /** Armé : on attend que le sol entre dans la portée de placement. */
        SEEK_GROUND,
        /** Bateau posé : on attend que l'entité apparaisse côté client. */
        SEEK_BOAT,
        /** Bateau trouvé : on renvoie le paquet d'interaction jusqu'à être passager. */
        MOUNT
    }

    /** Gravité vanilla : 0,08 bloc/tick². Toutes les vitesses du jeu sont en blocs/tick. */
    private static final double GRAVITY_PER_TICK_SQ = 0.08D;

    /** Nombre maximal de tentatives de pose (échecs PASS/FAIL compris) avant abandon. */
    private static final int MAX_PLACE_ATTEMPTS = 40;
    /** Ticks d'attente de l'apparition de l'entité bateau après une pose confirmée. */
    private static final int BOAT_SPAWN_WAIT = 60;
    /** Ticks de grâce après avoir touché le sol, le temps que le serveur confirme le montage. */
    private static final int GROUNDED_GRACE = 6;
    /** Ticks maximum passés à essayer de monter dans le bateau trouvé. */
    private static final int MAX_MOUNT_TICKS = 40;
    /** Garde-fou global : toute la séquence ne peut pas durer plus d'une minute. */
    private static final int GLOBAL_TIMEOUT = 1200;

    private Phase phase = Phase.IDLE;
    private int ticksInPhase;
    private int globalTicks;

    /** Slot de hotbar contenant le bateau sélectionné au moment de l'armement. */
    private int boatSlot = -1;
    private int placeAttempts;
    /** true quand le résultat client de useItem confirme la pose (SUCCESS). */
    private boolean placeConfirmed;
    /** true si le joueur était en l'air au moment de l'armement (vrai MLG en chute). */
    private boolean wasAirborne;
    private int groundedTicks;

    /** Position (surface) où le bateau doit apparaître, pour ne pas confondre
     *  notre bateau avec un autre bateau du décor. */
    private Vec3 expectedBoatPos = Vec3.ZERO;
    private AbstractBoat targetBoat;
    private int mountAttempts;

    /** Remet la machine à zéro (connexion, déconnexion, fin de séquence, annulation). */
    public void reset() {
        phase = Phase.IDLE;
        ticksInPhase = 0;
        globalTicks = 0;
        boatSlot = -1;
        placeAttempts = 0;
        placeConfirmed = false;
        wasAirborne = false;
        groundedTicks = 0;
        expectedBoatPos = Vec3.ZERO;
        targetBoat = null;
        mountAttempts = 0;
    }

    /**
     * Déclenché par l'appui sur la touche MLG. Cherche un bateau dans la hotbar,
     * sélectionne son slot et arme la séquence. Un second appui annule.
     */
    public void arm(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null) {
            return;
        }

        if (phase != Phase.IDLE) {
            reset();
            tell(player, "autoboat.message.aborted");
            return;
        }

        if (player.isSpectator()) {
            tell(player, "autoboat.message.spectator");
            return;
        }
        if (player.isPassenger()) {
            return;
        }

        Inventory inventory = player.getInventory();
        int slot = findBoatSlot(inventory);
        if (slot < 0) {
            tell(player, "autoboat.message.no_boat");
            return;
        }

        boatSlot = slot;
        inventory.setSelectedSlot(slot);
        wasAirborne = !player.onGround();
        enterPhase(Phase.SEEK_GROUND);
        tell(player, "autoboat.message.armed", slot + 1);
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
            fail(player, "autoboat.message.failed");
            return;
        }

        if (!player.onGround()) {
            groundedTicks = 0;
        } else if (wasAirborne) {
            groundedTicks++;
        }

        if (player.isPassenger()) {
            // On est dans un véhicule : si on était en plein MLG, c'est gagné.
            if (phase == Phase.SEEK_BOAT || phase == Phase.MOUNT) {
                tell(player, "autoboat.message.success");
            }
            reset();
            return;
        }

        if (wasAirborne && groundedTicks > GROUNDED_GRACE) {
            fail(player, "autoboat.message.too_late");
            return;
        }

        switch (phase) {
            case SEEK_GROUND -> seekGround(mc, player);
            case SEEK_BOAT -> seekBoat(mc, player);
            case MOUNT -> mount(mc, player);
            default -> reset();
        }
    }

    // ------------------------------------------------------------------
    // Étapes de la séquence
    // ------------------------------------------------------------------

    /** Tant que le sol est hors de portée on attend ; dès qu'il y est, on pose. */
    private void seekGround(Minecraft mc, LocalPlayer player) {
        Inventory inventory = player.getInventory();

        // Le joueur peut avoir fait défiler sa hotbar en pleine chute :
        // on garde un bateau sélectionné coûte que coûte.
        if (!isBoat(inventory.getItem(boatSlot))) {
            int slot = findBoatSlot(inventory);
            if (slot < 0) {
                fail(player, "autoboat.message.no_boat");
                return;
            }
            boatSlot = slot;
        }
        inventory.setSelectedSlot(boatSlot);

        Aim aim = computeAim(mc, player);
        if (aim == null) {
            return; // sol encore trop loin : on continue la chute
        }

        if (placeAttempts >= MAX_PLACE_ATTEMPTS) {
            fail(player, "autoboat.message.failed");
            return;
        }
        placeAttempts++;

        InteractionResult result = placeBoat(mc, player, aim);
        if (result != null && result.consumesAction()) {
            placeConfirmed = true;
            expectedBoatPos = aim.surface();
            enterPhase(Phase.SEEK_BOAT);
            tell(player, "autoboat.message.placed");
        }
        // PASS ou FAIL : rien n'est consommé (ni côté client ni côté serveur),
        // on réessaie simplement au tick suivant.
    }

    /** Attend que l'entité bateau posée par le serveur apparaisse côté client. */
    private void seekBoat(Minecraft mc, LocalPlayer player) {
        AbstractBoat boat = findExpectedBoat(mc, player);
        if (boat != null) {
            targetBoat = boat;
            mountAttempts = 1;
            enterPhase(Phase.MOUNT);
            // Premier paquet d'interaction immédiatement, sans attendre le prochain tick.
            sendMountPacket(mc, boat);
            return;
        }
        if (ticksInPhase > BOAT_SPAWN_WAIT) {
            fail(player, "autoboat.message.failed");
        }
    }

    /** Renvoie le paquet d'interaction jusqu'à ce que le serveur nous monte à bord. */
    private void mount(Minecraft mc, LocalPlayer player) {
        AbstractBoat boat = targetBoat;
        if (boat == null || boat.isRemoved() || !boat.getPassengers().isEmpty()) {
            // Bateau disparu/cassé ou occupé : on repart en chercher un.
            targetBoat = null;
            if (ticksInPhase > BOAT_SPAWN_WAIT) {
                fail(player, "autoboat.message.failed");
                return;
            }
            enterPhase(Phase.SEEK_BOAT);
            return;
        }

        if (ticksInPhase > MAX_MOUNT_TICKS || mountAttempts > 15) {
            fail(player, "autoboat.message.failed");
            return;
        }

        // Renvoi tous les 2 ticks tant que le serveur n'a pas confirmé
        // (le montage effectif arrive via le paquet SetPassengers du serveur).
        if (ticksInPhase % 2 == 0) {
            sendMountPacket(mc, boat);
            mountAttempts++;
        }
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    /**
     * Pose le bateau via le chemin vanilla du clic droit « air »
     * ({@code MultiPlayerGameMode#useItem} → {@code BoatItem#use}).
     *
     * <p>La rotation du joueur est forcée vers le point d'atterrissage le temps
     * de l'appel (le paquet {@code ServerboundUseItemPacket} embarque la rotation
     * et le serveur refait son propre raycast avec), puis restaurée dans la
     * foulée — même tick, donc aucun mouvement de caméra visible.
     */
    private InteractionResult placeBoat(Minecraft mc, LocalPlayer player, Aim aim) {
        float savedXRot = player.getXRot();
        float savedYRot = player.getYRot();
        try {
            player.setXRot(aim.xRot());
            player.setYRot(aim.yRot());
            return mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        } finally {
            player.setXRot(savedXRot);
            player.setYRot(savedYRot);
        }
    }

    /**
     * Envoie exactement le paquet d'un clic droit sur l'entité, avec
     * {@code usingSecondaryAction = false} : côté serveur,
     * {@code ServerGamePacketListenerImpl#handleInteract} applique cet état
     * AVANT {@code AbstractBoat#interact}, donc le joueur monte dans le bateau
     * même s'il maintient sneak.
     */
    private void sendMountPacket(Minecraft mc, AbstractBoat boat) {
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

    /** Une orientation de caméra + le point de surface visé. */
    private record Aim(float xRot, float yRot, Vec3 surface) {
    }

    /**
     * Calcule la visée à envoyer au serveur :
     * <ol>
     *   <li>sonde verticale vers le bas (le rayon exact qu'utilise {@code BoatItem},
     *       avec la portée {@code blockInteractionRange} du joueur) ;</li>
     *   <li>si le joueur dérive horizontalement en tombant, anticipe le point
     *       d'atterrissage (chute uniformément accélérée) et vise ce point,
     *       tant qu'il reste dans la portée de placement.</li>
     * </ol>
     * Retourne {@code null} tant qu'aucune surface n'est à portée.
     */
    private Aim computeAim(Minecraft mc, LocalPlayer player) {
        double reach = player.blockInteractionRange();
        Vec3 eye = player.getEyePosition();

        Aim straightDown = probe(mc, player, eye, 90.0F, player.getYRot(), reach);
        if (straightDown == null) {
            return null;
        }

        Vec3 motion = player.getDeltaMovement();
        double fallSpeed = -motion.y(); // > 0 quand on tombe (blocs/tick)
        boolean drifting = Math.abs(motion.x()) > 0.02D || Math.abs(motion.z()) > 0.02D;
        if (fallSpeed > 0.02D && drifting) {
            double height = eye.y() - straightDown.surface().y();
            if (height > 0.3D) {
                // Temps de chute restant en TICKS (unités cohérentes : blocs et blocs/tick) :
                // h = v·t + ½·g·t²  →  t = (−v + √(v² + 2gh)) / g   (g = 0,08 bloc/tick²)
                // La traînée (×0,98/tick) est ignorée : t est légèrement surestimé,
                // donc l'anticipation un peu large — corrigée par la limite de portée.
                double t = (-fallSpeed
                        + Math.sqrt(fallSpeed * fallSpeed + 2.0D * GRAVITY_PER_TICK_SQ * height))
                        / GRAVITY_PER_TICK_SQ;
                t = Mth.clamp(t, 0.0D, 20.0D);

                Vec3 landing = new Vec3(
                        eye.x() + motion.x() * t,
                        straightDown.surface().y(),
                        eye.z() + motion.z() * t);
                Vec3 delta = landing.subtract(eye);
                if (delta.lengthSqr() > 1.0E-6D) {
                    // Inverse de Entity#calculateViewVector :
                    // yRot = atan2(−dx, dz), xRot = atan2(−dy, √(dx² + dz²))
                    float yRot = (float) Math.toDegrees(Math.atan2(-delta.x(), delta.z()));
                    float xRot = (float) Math.toDegrees(
                            Math.atan2(-delta.y(), Math.sqrt(delta.x() * delta.x() + delta.z() * delta.z())));
                    xRot = Mth.clamp(xRot, -90.0F, 90.0F);

                    Aim lead = probe(mc, player, eye, xRot, yRot, reach);
                    if (lead != null) {
                        return lead;
                    }
                }
            }
        }
        return straightDown;
    }

    /**
     * Raycast dans une direction donnée, avec exactement les mêmes paramètres
     * que {@code Item#getPlayerPOVHitResult} (OUTLINE + Fluid.ANY) pour que la
     * validation serveur corresponde à notre prédiction.
     */
    private Aim probe(Minecraft mc, LocalPlayer player, Vec3 eye, float xRot, float yRot, double reach) {
        Vec3 direction = player.calculateViewVector(xRot, yRot);
        Vec3 end = eye.add(direction.scale(reach));
        BlockHitResult hit = mc.level.clip(
                new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY, player));
        if (hit.getType() == HitResult.Type.BLOCK) {
            return new Aim(xRot, yRot, hit.getLocation());
        }
        return null;
    }

    /**
     * Cherche LE bateau qu'on vient de poser : proche du point de pose attendu
     * OU juste sous le joueur (le serveur peut le faire apparaître légèrement
     * décalé à cause de la latence), vide de passagers, et pas trop loin.
     * Évite de monter dans un bateau qui traînait ailleurs dans le décor.
     */
    private AbstractBoat findExpectedBoat(Minecraft mc, LocalPlayer player) {
        AbstractBoat best = null;
        double bestScore = Double.MAX_VALUE;
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof AbstractBoat boat) || boat.isRemoved()) {
                continue;
            }
            if (!boat.getPassengers().isEmpty()) {
                continue;
            }
            // Proximité du point de pose attendu (côté client).
            double dx = boat.getX() - expectedBoatPos.x();
            double dy = boat.getY() - expectedBoatPos.y();
            double dz = boat.getZ() - expectedBoatPos.z();
            boolean nearExpected = dx * dx + dz * dz <= 36.0D && dy >= -3.0D && dy <= 1.0D;
            // Ou directement sous le joueur (filet de sécurité anti-latence).
            double px = boat.getX() - player.getX();
            double py = boat.getY() - player.getY();
            double pz = boat.getZ() - player.getZ();
            boolean belowPlayer = px * px + pz * pz <= 9.0D && py <= 0.5D && py >= -8.0D;
            if (!nearExpected && !belowPlayer) {
                continue;
            }
            if (boat.distanceToSqr(player) > 256.0D) { // > 16 blocs du joueur : hors sujet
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

    private void fail(LocalPlayer player, String translationKey) {
        tell(player, translationKey);
        reset();
    }

    private static void tell(LocalPlayer player, String translationKey, Object... args) {
        if (player == null) {
            return;
        }
        // true = barre d'action au-dessus de la hotbar (pas de spam dans le chat)
        player.displayClientMessage(Component.translatable(translationKey, args), true);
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
