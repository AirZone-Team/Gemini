package geminiclient.gemini.modules.impl.visual;

import geminiclient.gemini.customRenderer.glsl.modules.WetGroundRenderer;
import geminiclient.gemini.modules.Module;
import geminiclient.gemini.modules.ModuleEnum;
import geminiclient.gemini.values.impl.BoolValue;
import geminiclient.gemini.values.impl.ColorValue;
import geminiclient.gemini.values.impl.FloatValue;
import geminiclient.gemini.values.impl.IntValue;
import geminiclient.gemini.values.impl.ListValue;
import org.joml.Vector4f;

/**
 * Rain-soaked ground with screen-space reflections.
 *
 * <p>While it rains the ground gains a water film that reflects the scene —
 * blocks, entities and the client's own world effects — through a
 * screen-space reflection pass. The wetness persists for a while after the
 * rain stops and dries at a configurable speed. Rain drops and the footsteps
 * of the local player (plus nearby players and mobs) send rings across the
 * water, which distort the reflection as they pass.</p>
 */
public final class WetGround extends Module {

    // ── Look ───────────────────────────────────────────────────────

    private final ListValue preset = new ListValue("Preset", "Rainy Street",
            new String[]{"Rainy Street", "Downpour", "Puddle", "Mirror", "Custom"});
    private final BoolValue reflections = new BoolValue("Reflections", true);
    private final FloatValue reflectionStrength = new FloatValue(
            "Reflection Strength", 0.85f, 0f, 1.5f, () -> reflections.enabled);
    private final ColorValue tintColor = new ColorValue(
            "Reflection Tint", 0xFFBFD4E8, () -> reflections.enabled);
    private final FloatValue skyReflection = new FloatValue(
            "Sky Reflection", 0.55f, 0f, 1f, () -> reflections.enabled);

    // ── Wetness ────────────────────────────────────────────────────

    private final FloatValue wetness = new FloatValue("Wetness", 1.0f, 0.1f, 1.5f);
    private final FloatValue wetDarkening = new FloatValue("Wet Darkening", 0.3f, 0f, 0.8f);
    private final BoolValue wetAfterRain = new BoolValue("Wet After Rain", true);
    private final FloatValue dryingSpeed = new FloatValue(
            "Drying Speed", 0.12f, 0f, 1f, () -> wetAfterRain.enabled);

    // ── Puddles ────────────────────────────────────────────────────

    private final FloatValue puddleAmount = new FloatValue("Puddle Amount", 0.45f, 0f, 1f);
    private final FloatValue puddleScale = new FloatValue(
            "Puddle Scale", 0.09f, 0.02f, 0.4f, () -> puddleAmount.getValue() > 0.01f);

    // ── Ripples ────────────────────────────────────────────────────

    private final FloatValue rippleStrength = new FloatValue("Ripple Strength", 0.7f, 0f, 2f);
    private final BoolValue rainRipples = new BoolValue("Rain Ripples", true);
    private final FloatValue rippleScale = new FloatValue(
            "Ripple Scale", 1.0f, 0.4f, 2.5f, () -> rainRipples.enabled);
    private final BoolValue footstepRipples = new BoolValue("Footstep Ripples", true);
    private final FloatValue splashStrength = new FloatValue(
            "Splash Strength", 0.8f, 0f, 2f, () -> footstepRipples.enabled);

    // ── Quality ────────────────────────────────────────────────────

    private final ListValue resolution = new ListValue("Resolution", "Half",
            new String[]{"Full", "Half", "Quarter"});
    private final FloatValue maxDistance = new FloatValue("Max Distance", 40f, 8f, 96f);
    private final IntValue steps = new IntValue("Steps", 24, 8, 48);

    private boolean applyingPreset;

    public WetGround() {
        super("WetGround", ModuleEnum.Visual);
        addValue(
                preset,
                reflections, reflectionStrength, tintColor, skyReflection,
                wetness, wetDarkening, wetAfterRain, dryingSpeed,
                puddleAmount, puddleScale,
                rippleStrength, rainRipples, rippleScale,
                footstepRipples, splashStrength,
                resolution, maxDistance, steps
        );
        preset.setOnChange(this::applyPreset);
    }

    /**
     * Draw the wet-ground pass. Called from the frame post-processing hook,
     * after the level has rendered and before the GUI, so the scene colour
     * copy and the level depth buffer are both complete.
     *
     * @param fogColor the frame's fog colour, used as the sky fallback when a
     *                 reflected ray leaves the screen
     */
    public void processPost(Vector4f fogColor) {
        if (!enabled || mc.level == null || mc.player == null) return;

        float partialTick = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        WetGroundRenderer.render(new WetGroundRenderer.Settings(
                reflections.enabled,
                reflectionStrength.getValue(),
                tintColor.getColor(),
                wetness.getValue(),
                wetDarkening.getValue(),
                wetAfterRain.enabled,
                dryingSpeed.getValue(),
                puddleAmount.getValue(),
                puddleScale.getValue(),
                rippleStrength.getValue(),
                rainRipples.enabled,
                rippleScale.getValue(),
                footstepRipples.enabled,
                splashStrength.getValue(),
                skyReflection.getValue(),
                maxDistance.getValue(),
                steps.getValue(),
                resolutionScale()
        ), fogColor, partialTick);
    }

    /**
     * The reflection is low-frequency, so it runs below native resolution and
     * the composite upsamples it. Half is the default; quarter is there for
     * integrated GPUs and high-resolution displays.
     */
    private float resolutionScale() {
        if (resolution.is("Full")) return 1f;
        if (resolution.is("Quarter")) return 0.25f;
        return 0.5f;
    }

    @Override
    public void onDisabled() {
        WetGroundRenderer.destroy();
    }

    private void applyPreset() {
        if (applyingPreset || preset.is("Custom")) return;
        applyingPreset = true;
        try {
            if (preset.is("Downpour")) {
                reflections.setEnabled(true);
                reflectionStrength.setValue(1.15f);
                tintColor.setColor(0xFFAEC6DD);
                skyReflection.setValue(0.70f);
                wetness.setValue(1.15f);
                wetDarkening.setValue(0.40f);
                wetAfterRain.setEnabled(true);
                dryingSpeed.setValue(0.05f);
                puddleAmount.setValue(0.65f);
                puddleScale.setValue(0.12f);
                rippleStrength.setValue(1.0f);
                rainRipples.setEnabled(true);
                rippleScale.setValue(1.25f);
                footstepRipples.setEnabled(true);
                splashStrength.setValue(1.1f);
                maxDistance.setValue(56f);
                steps.setValue(32);
            } else if (preset.is("Puddle")) {
                reflections.setEnabled(true);
                reflectionStrength.setValue(0.65f);
                tintColor.setColor(0xFFC8D8E4);
                skyReflection.setValue(0.40f);
                wetness.setValue(0.55f);
                wetDarkening.setValue(0.20f);
                wetAfterRain.setEnabled(true);
                dryingSpeed.setValue(0.30f);
                puddleAmount.setValue(0.25f);
                puddleScale.setValue(0.06f);
                rippleStrength.setValue(0.45f);
                rainRipples.setEnabled(true);
                rippleScale.setValue(0.8f);
                footstepRipples.setEnabled(true);
                splashStrength.setValue(0.5f);
                maxDistance.setValue(24f);
                steps.setValue(16);
            } else if (preset.is("Mirror")) {
                reflections.setEnabled(true);
                reflectionStrength.setValue(1.4f);
                tintColor.setColor(0xFFD6E6F2);
                skyReflection.setValue(0.80f);
                wetness.setValue(1.2f);
                wetDarkening.setValue(0.45f);
                wetAfterRain.setEnabled(true);
                dryingSpeed.setValue(0.08f);
                puddleAmount.setValue(0.15f);
                puddleScale.setValue(0.05f);
                rippleStrength.setValue(0.35f);
                rainRipples.setEnabled(true);
                rippleScale.setValue(0.9f);
                footstepRipples.setEnabled(true);
                splashStrength.setValue(0.7f);
                maxDistance.setValue(64f);
                steps.setValue(36);
            } else {
                // Rainy Street
                reflections.setEnabled(true);
                reflectionStrength.setValue(0.85f);
                tintColor.setColor(0xFFBFD4E8);
                skyReflection.setValue(0.55f);
                wetness.setValue(1.0f);
                wetDarkening.setValue(0.30f);
                wetAfterRain.setEnabled(true);
                dryingSpeed.setValue(0.12f);
                puddleAmount.setValue(0.45f);
                puddleScale.setValue(0.09f);
                rippleStrength.setValue(0.7f);
                rainRipples.setEnabled(true);
                rippleScale.setValue(1.0f);
                footstepRipples.setEnabled(true);
                splashStrength.setValue(0.8f);
                maxDistance.setValue(40f);
                steps.setValue(24);
            }
        } finally {
            applyingPreset = false;
        }
    }
}
