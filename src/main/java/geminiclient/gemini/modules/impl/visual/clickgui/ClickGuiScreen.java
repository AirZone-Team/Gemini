package geminiclient.gemini.modules.impl.visual.clickgui;

import geminiclient.gemini.modules.ModuleEnum;
import geminiclient.gemini.utils.KeyUtils;
import geminiclient.gemini.utils.animation.SpringAnimation;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

/**
 * Classic ClickGui screen: draggable category panels + top search bar.
 */
public class ClickGuiScreen extends AbstractClickGuiScreen {

    private final List<CategoryPanel> categoryPanels = new ArrayList<>();
    private final SearchWidget searchWidget;

    private float scrollOffset = 0.0f;
    private float scrollTarget = 0.0f;
    private final SpringAnimation scrollSpring = SpringAnimation.smooth();
    private static final float SCROLL_SPEED = 15.0f;

    /** Ignore characters produced by the key press that opened the GUI. */
    private static final long OPEN_KEY_IGNORE_MS = 180;
    private final long ignoreKeyCharsUntil = System.currentTimeMillis() + OPEN_KEY_IGNORE_MS;

    public float getScrollOffset() {
        return this.scrollOffset;
    }

    public ClickGuiScreen() {
        super(Component.literal("Faith's ClickGUI"));
        int panelX = 10;
        int panelY = 44; // below search bar
        int panelWidth = 100;

        // Search bar at top
        searchWidget = new SearchWidget(10, 8, 140, 22);

        for (ModuleEnum category : ModuleEnum.values()) {
            CategoryPanel panel = new CategoryPanel(category, panelX, panelY, panelWidth, 150);
            categoryPanels.add(panel);
            panelX += panelWidth + 10;
        }
    }

    @Override
    protected void init() {
        super.init();
        // The classic search bar starts focused; Gui#setScreen stops SDL text
        // input on every screen change, so re-arm it once the screen is active.
        searchWidget.requestTextInput();
    }

    @Override
    public void extractRenderState(@NotNull GuiGraphicsExtractor guiGraphics, int mouseX, int mouseY, float partialTicks) {
        // ── Smooth scrolling (clamped to the content extent) ──
        float maxScroll = computeMaxScroll();
        scrollTarget = Math.max(-maxScroll, Math.min(0.0f, scrollTarget));
        scrollSpring.setTarget(scrollTarget);
        scrollSpring.update(partialTicks);
        scrollOffset = scrollSpring.getValue();

        // ── Search bar ──────────────────────────────────
        searchWidget.render(guiGraphics, mouseX, mouseY, partialTicks);

        // ── Apply filter to all panels ──────────────────
        String filter = searchWidget.getFilterText();
        for (CategoryPanel panel : categoryPanels) {
            panel.setFilter(filter);
        }

        // ── Panels ─────────────────────────────────────
        for (CategoryPanel panel : categoryPanels) {
            panel.setRenderPosition(panel.x, panel.y + (int) scrollOffset);
            panel.render(guiGraphics, mouseX, mouseY, partialTicks, scrollOffset);
        }
    }

    /** Total scrollable distance: how far the tallest panel extends below the screen. */
    private float computeMaxScroll() {
        int contentBottom = 0;
        for (CategoryPanel panel : categoryPanels) {
            contentBottom = Math.max(contentBottom, panel.getBottomY());
        }
        return Math.max(0.0f, contentBottom - (this.height - 12));
    }

    @Override
    public boolean mouseClicked(@NotNull MouseButtonEvent mouse, boolean idk) {
        int button = KeyUtils.toModButton(mouse.button());

        // Search widget gets first crack
        if (searchWidget.mouseClicked(mouse.x(), mouse.y(), button)) {
            return true;
        }

        for (CategoryPanel panel : categoryPanels) {
            if (panel.mouseClicked(mouse.x(), mouse.y(), button, scrollOffset)) {
                return true;
            }
        }
        return super.mouseClicked(mouse, idk);
    }

    @Override
    public boolean mouseReleased(@NotNull MouseButtonEvent mouse) {
        int button = KeyUtils.toModButton(mouse.button());
        for (CategoryPanel panel : categoryPanels) {
            if (panel.mouseReleased(mouse.x(), mouse.y(), button, scrollOffset)) {
                return true;
            }
        }
        return super.mouseReleased(mouse);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double hScroll, double vScroll) {
        scrollTarget -= (float) (vScroll * SCROLL_SPEED);
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent keyCode) {
        // 绑定模式优先：正在等待按键的模块行先消费（Esc 由其取消绑定）
        if (ModuleComponent.hasActiveBinding()) {
            if (ModuleComponent.dispatchKeyPress(keyCode.input())) {
                return true;
            }
        }

        // ESC closes the GUI (or clears search if filter active)
        if (keyCode.isEscape()) {
            if (searchWidget.hasFilter()) {
                searchWidget.clear();
                return true;
            }
            this.onClose();
            return true;
        }

        // Backspace while the search bar is focused
        if (searchWidget.keyPressed(keyCode)) {
            return true;
        }

        return super.keyPressed(keyCode);
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        // 用键盘快捷键打开 GUI 的那一下，字符不该落进搜索框
        if (System.currentTimeMillis() < ignoreKeyCharsUntil) {
            return true;
        }
        // Forward typed text to the search widget (layout/shift resolved by MC)
        if (searchWidget.charTyped(event)) {
            return true;
        }
        return super.charTyped(event);
    }
}
