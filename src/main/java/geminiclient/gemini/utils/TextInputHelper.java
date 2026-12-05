package geminiclient.gemini.utils;

import net.minecraft.client.Minecraft;

/**
 * SDL3 text-input helpers for hand-rolled widgets.
 *
 * <p>Since 26.3 the client only receives {@code charTyped}/IME events while
 * text input has been started for the window. Vanilla {@code EditBox} does this
 * from {@code setFocused}; custom fields (ClickGui search bars, Alt Manager
 * dialogs) have to request it themselves, otherwise they never see characters
 * even though key presses and backspace still arrive.</p>
 */
public final class TextInputHelper {

    private TextInputHelper() {
    }

    /** Marks {@code owner} as the active text-input consumer and starts SDL text input. */
    public static void start(Object owner) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.textInputManager().startTextInput(owner);
        }
    }

    /** Stops SDL text input if {@code owner} is still the active consumer. */
    public static void stop(Object owner) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.textInputManager().stopTextInput(owner);
        }
    }

    /**
     * Positions the IME candidate window at the given GUI-scaled rectangle.
     * Safe to call every frame; the manager only forwards changed areas.
     */
    public static void setArea(int x0, int y0, int x1, int y1) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.textInputManager().setTextInputArea(x0, y0, x1, y1);
        }
    }
}
