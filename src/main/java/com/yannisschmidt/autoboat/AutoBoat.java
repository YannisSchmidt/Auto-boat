package com.yannisschmidt.autoboat;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

/**
 * Auto Boat — MLG bateau 100 % automatique pour Forge 1.21.11.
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
 * <p>Le mod est purement client ({@code clientSideOnly=true} dans mods.toml) :
 * il ne fait qu'automatiser les mêmes paquets qu'un vrai clic de joueur.
 */
@Mod(AutoBoat.MODID)
public final class AutoBoat {

    public static final String MODID = "autoboat";

    public AutoBoat() {
        // Garde-fou supplémentaire : le mod n'a aucun sens côté serveur dédié.
        if (FMLEnvironment.dist == Dist.CLIENT) {
            AutoBoatClient.register();
        }
    }
}
