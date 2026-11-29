package com.yannisschmidt.autoboat;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.event.TickEvent;
import org.lwjgl.glfw.GLFW;

/**
 * Enregistrement de la touche (1 du pavé numérique par défaut) et des
 * écouteurs d'événements Forge qui pilotent le {@link MlgBoatController}.
 *
 * <p>Appelé une seule fois depuis le constructeur du mod, uniquement côté client.
 */
public final class AutoBoatClient {

    /** Touche de déclenchement du MLG — réassignable dans Options > Contrôles. */
    public static final KeyMapping MLG_KEY = new KeyMapping(
            "key.autoboat.mlg",
            GLFW.GLFW_KEY_KP_1,
            KeyMapping.Category.MISC);

    private static final MlgBoatController CONTROLLER = new MlgBoatController();

    private AutoBoatClient() {
    }

    public static void register() {
        // Rend la touche visible/assignable dans le menu des contrôles.
        RegisterKeyMappingsEvent.BUS.addListener(event -> event.register(MLG_KEY));

        // Boucle principale : un passage par tick client.
        TickEvent.ClientTickEvent.Post.BUS.addListener(event -> clientTick());

        // Remise à zéro à chaque (dé)connexion pour ne jamais garder
        // une séquence armée d'un monde/serveur à l'autre.
        ClientPlayerNetworkEvent.LoggingIn.BUS.addListener(event -> CONTROLLER.reset());
        ClientPlayerNetworkEvent.LoggingOut.BUS.addListener(event -> CONTROLLER.reset());
    }

    private static void clientTick() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            return;
        }

        if (MLG_KEY.consumeClick()) {
            CONTROLLER.arm(mc);
        }

        CONTROLLER.tick(mc);
    }
}
