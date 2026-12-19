package dev.xantha.vss.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** The plugin adapts the dimension and region tests together, leaving placement and RNG untouched. */
@Pseudo
@Mixin(targets = "org.confluence.mod.common.worldgen.feature.PineTreeFeature", remap = false)
public abstract class ConfluencePinePredictionMixin { }
