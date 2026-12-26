package com.badgerson.larion;

import com.badgerson.larion.density_function_types.*;
import net.fabricmc.api.ModInitializer;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

/**
 * Registers Larion's custom worldgen types.
 *
 * <p>The mod id of this jar is {@code twg}; {@link Constants#MOD_ID} stays {@code larion}
 * because it is the <em>data</em> namespace the shipped JSON files reference
 * ({@code larion:overworld/...}, {@code larion:div}, {@code larion:somewhat_steep}).
 */
public class LarionMod implements ModInitializer {

  @Override
  public void onInitialize() {
    Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE,
        Identifier.fromNamespaceAndPath(Constants.MOD_ID, "div"), Division.CODEC.codec());
    Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE,
        Identifier.fromNamespaceAndPath(Constants.MOD_ID, "sqrt"), Sqrt.CODEC.codec());
    Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE,
        Identifier.fromNamespaceAndPath(Constants.MOD_ID, "signum"), Signum.CODEC.codec());
    Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE,
        Identifier.fromNamespaceAndPath(Constants.MOD_ID, "sine"), Sine.CODEC.codec());
    Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE,
        Identifier.fromNamespaceAndPath(Constants.MOD_ID, "x"), XCoord.CODEC.codec());
    Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE,
        Identifier.fromNamespaceAndPath(Constants.MOD_ID, "z"), ZCoord.CODEC.codec());
    Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE,
        Identifier.fromNamespaceAndPath(Constants.MOD_ID, "flat_domain_warp"), FlatDomainWarp.CODEC.codec());
    Registry.register(BuiltInRegistries.MATERIAL_CONDITION,
        Identifier.fromNamespaceAndPath(Constants.MOD_ID, "somewhat_steep"),
        SomewhatSteepMaterialCondition.CODEC);

    Constants.LOG.info("Larion World Generation: Registered custom entries");
    CommonClass.init();
  }
}
