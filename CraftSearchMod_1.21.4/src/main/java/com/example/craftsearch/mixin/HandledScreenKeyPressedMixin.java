package com.example.craftsearch.mixin;

import com.example.craftsearch.CraftSearchClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Captures key presses while a container GUI is open.
 * This is more reliable than polling in tick when other mods/screens swallow input.
 */
@Mixin(HandledScreen.class)
public abstract class HandledScreenKeyPressedMixin {

    @Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
    private void craftsearch$keyPressed(int keyCode, int scanCode, int modifiers, CallbackInfoReturnable<Boolean> cir) {
        if (CraftSearchClient.handleOpenRecipeKeyPressed(keyCode, scanCode)) {
            cir.setReturnValue(true);
        }
    }
}
