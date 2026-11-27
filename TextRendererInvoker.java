package pl.creators.autokuznia.mixin;

import net.minecraft.client.font.FontStorage;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.util.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(TextRenderer.class)
public interface TextRendererInvoker {
    @Invoker("getFontStorage")
    FontStorage autokuznia$getFontStorage(Identifier id);
}
