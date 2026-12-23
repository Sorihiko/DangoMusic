package me.sorihiko.dango.neoforge.mixin;

import com.mojang.blaze3d.platform.Window;
import me.sorihiko.dango.modern.OffscreenGl;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDL_Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 26.4 把所有 SDL 窗口的尺寸事件交给主窗口。不要让离屏窗口把游戏分辨率改成 16×16。 */
@Mixin(Window.class)
public abstract class WindowMixin {
    @Inject(method = "handleEvent", at = @At("HEAD"), cancellable = true)
    private void dangomusic$ignoreOffscreenWindow(SDL_Event event, CallbackInfo ci) {
        if (event.type() < SDLEvents.SDL_EVENT_WINDOW_FIRST || event.type() > SDLEvents.SDL_EVENT_WINDOW_LAST) return;
        int offscreenId = OffscreenGl.INSTANCE.getWindowId();
        if (offscreenId != 0 && event.window().windowID() == offscreenId) ci.cancel();
    }
}
