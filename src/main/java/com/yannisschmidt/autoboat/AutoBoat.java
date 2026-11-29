package com.yannisschmidt.autoboat;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import org.lwjgl.glfw.GLFW;

/**
 * Auto Boat — MLG bateau 100 % automatique pour NeoForge 1.21.11.
 *
 * <p>Appui sur {@code 1} (pavé numérique) pendant une chute :
 * <ol>
 *   <li>cherche un bateau dans la hotbar et sélectionne son slot ;</li>
 *   <li>dès que le sol entre dans la portée de placement, pose le bateau
 *       juste avant l'impact ;</li>
 *   <li>clique sur le bateau (paquet d'interaction) pour monter dedans
 *       avant de toucher le sol.</li>
 * </ol>
 *
 * <p>Le mod est purement client : {@code @Mod(dist = Dist.CLIENT)} empêche son
 * chargement sur un serveur dédié, et il n'enregistre aucun paquet réseau —
 * il ne fait qu'automatiser les mêmes paquets qu'un vrai clic de joueur.
 *
 * <p>{@code @EventBusSubscriber} inscrit automatiquement les méthodes statiques
 * annotées {@code @SubscribeEvent} : {@link RegisterKeyMappingsEvent} (événement
 * de bus « mod ») va sur le bus du mod, les autres ({@link ClientTickEvent},
 * {@link ClientPlayerNetworkEvent}) vont sur {@code NeoForge.EVENT_BUS}.
 */
@Mod(value = AutoBoat.MODID, dist = Dist.CLIENT)
@EventBusSubscriber(value = Dist.CLIENT, modid = AutoBoat.MODID)
public final class AutoBoat {

    /** Doit correspondre au {@code modId} de META-INF/neoforge.mods.toml. */
    public static final String MODID = "autoboat";

    /** Touche de déclenchement du MLG — réassignable dans Options > Contrôles. */
    public static final KeyMapping MLG_KEY = new KeyMapping(
            "key.autoboat.mlg",
            GLFW.GLFW_KEY_KP_1,
            KeyMapping.Category.MISC);

    private static final MlgBoatController CONTROLLER = new MlgBoatController();

    /** Rend la touche visible et réassignable dans le menu des contrôles. */
    @SubscribeEvent
    static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(MLG_KEY);
    }

    /** Boucle principale : un passage par tick client, après le tick vanilla. */
    @SubscribeEvent
    static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            return;
        }

        if (MLG_KEY.consumeClick()) {
            CONTROLLER.arm(mc);
        }

        CONTROLLER.tick(mc);
    }

    /** Connexion : rien ne doit rester armé d'un monde/serveur précédent. */
    @SubscribeEvent
    static void onLoggingIn(ClientPlayerNetworkEvent.LoggingIn event) {
        CONTROLLER.reset();
    }

    /** Déconnexion (ou création d'un monde intégré) : on remet tout à zéro. */
    @SubscribeEvent
    static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        CONTROLLER.reset();
    }
}
