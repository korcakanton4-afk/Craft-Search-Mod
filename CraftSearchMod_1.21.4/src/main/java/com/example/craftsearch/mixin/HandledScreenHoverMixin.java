package com.example.craftsearch.mixin;

import com.example.craftsearch.CraftSearchClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.slot.Slot;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(HandledScreen.class)
public abstract class HandledScreenHoverMixin {

    @Shadow @Nullable protected Slot focusedSlot;

    @Inject(method = "render", at = @At("TAIL"))
    private void craftsearch$render(DrawContext context, int mouseX, int mouseY, float delta, CallbackInfo ci) {
        updateLastHovered();
    }

    private void updateLastHovered() {
        Slot s = this.focusedSlot;
        if (s == null) {
            CraftSearchClient.clearLastHovered();
            return;
        }
        ItemStack st = s.getStack();
        if (st == null || st.isEmpty()) {
            CraftSearchClient.clearLastHovered();
            return;
        }
        CraftSearchClient.updateLastHovered(st);
    }
}
