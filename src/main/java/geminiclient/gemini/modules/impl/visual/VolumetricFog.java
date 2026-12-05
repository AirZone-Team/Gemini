package geminiclient.gemini.modules.impl.visual;

import geminiclient.gemini.customRenderer.glsl.modules.VolumetricFogRenderer;
import geminiclient.gemini.event.annotations.EventTarget;
import geminiclient.gemini.event.events.impl.Render3DEvent;
import geminiclient.gemini.modules.Module;
import geminiclient.gemini.modules.ModuleEnum;
import geminiclient.gemini.values.impl.BoolValue;
import geminiclient.gemini.values.impl.ColorValue;
import geminiclient.gemini.values.impl.FloatValue;
import geminiclient.gemini.values.impl.IntValue;
import geminiclient.gemini.values.impl.ListValue;

/**
 * World-space volumetric fog built from real 3D volume meshes.
 *
 * <p>There are no billboards and no full-screen fog pass. A large atmospheric
 * volume surrounds the player, and a handful of smaller fog volumes drift
 * through the level as actual boxes with their own centre and extents. Every
 * volume ray-marches a world-space density field and uses the scene depth
 * buffer to stop at terrain, so the fog has real parallax, occlusion and
 * volume instead of being painted onto the screen.</p>
 */
public final class VolumetricFog extends Module {

    /** Wall-clock origin for the wind animation, in nanoseconds. */
    private static final long TIME_ORIGIN_NANOS = System.nanoTime();

    // ── Look ───────────────────────────────────────────────────────

    private final ListValue preset = new ListValue("Preset", "Misty Morning",
            new String[]{"Misty Morning", "Dense Fog", "Swamp", "Ash Storm", "Custom"});
    private final ColorValue fogColor = new ColorValue("Fog Color", 0xFFC9D6E4);

    // ── Atmosphere volume ──────────────────────────────────────────

    private final FloatValue density = new FloatValue("Density", 0.9f, 0.1f, 3f);
    private final FloatValue visibility = new FloatValue("Visibility", 48f, 8f, 160f);
    private final FloatValue volumeRadius = new FloatValue("Volume Radius", 48f, 16f, 96f);
    private final FloatValue volumeHeight = new FloatValue("Volume Height", 48f, 8f, 96f);
    private final FloatValue edgeFade = new FloatValue("Edge Fade", 0.8f, 0.4f, 0.98f);
    private final FloatValue heightOffset = new FloatValue("Height Offset", 0f, -24f, 24f);
    private final FloatValue heightFalloff = new FloatValue("Height Falloff", 0.05f, 0f, 0.4f);

    // ── Motion / detail ────────────────────────────────────────────

    private final FloatValue noiseScale = new FloatValue("Noise Scale", 0.085f, 0.01f, 0.5f);
    private final FloatValue noiseStrength = new FloatValue("Noise Strength", 0.65f, 0f, 1f);
    private final FloatValue windSpeed = new FloatValue("Wind Speed", 0.55f, 0f, 4f);
    private final FloatValue nearHaze = new FloatValue("Near Haze", 0.25f, 0f, 1f);

    // ── Drifting 3D fog volumes ────────────────────────────────────

    private final BoolValue fogVolumes = new BoolValue("Fog Volumes", true);
    private final IntValue volumeCount = new IntValue("Volume Count", 6, 0, 16,
            () -> fogVolumes.enabled);
    private final FloatValue volumeSize = new FloatValue("Volume Size", 16f, 4f, 32f,
            () -> fogVolumes.enabled);
    private final FloatValue volumeOpacity = new FloatValue("Volume Opacity", 0.28f, 0f, 0.6f,
            () -> fogVolumes.enabled);

    // ── Quality ────────────────────────────────────────────────────

    private final IntValue steps = new IntValue("Steps", 16, 4, 48);

    private boolean applyingPreset;

    public VolumetricFog() {
        super("VolumetricFog", ModuleEnum.Visual);
        addValue(
                preset, fogColor,
                density, visibility, volumeRadius, volumeHeight, edgeFade,
                heightOffset, heightFalloff,
                noiseScale, noiseStrength, windSpeed, nearHaze,
                fogVolumes, volumeCount, volumeSize, volumeOpacity,
                steps
        );
        preset.setOnChange(this::applyPreset);
    }

    /**
     * Draw the atmosphere volume and the drifting 3D fog volumes in the world
     * pass. Fired after the level has rendered, so the depth buffer is complete
     * and every volume can stop at terrain.
     */
    @EventTarget
    public void onRender3D(Render3DEvent event) {
        if (!enabled || mc.level == null || mc.player == null) return;

        float time = (System.nanoTime() - TIME_ORIGIN_NANOS) / 1_000_000_000f;

        // The preset colour is a daylight look. Feeding it unchanged into the
        // night frame paints a pale slab over a black world, and the slab ends
        // on a hard line above the horizon — the "split" seen at midnight.
        // Level#getSkyDarken is 0 at noon and 11 at midnight (it is derived from
        // the dimension's sky light), which gives a cheap exposure for the fog.
        // Keep a moonlit floor so the fog does not disappear after sunset.
        float night = Math.clamp(mc.level.getSkyDarken() / 11f, 0f, 1f);
        float ambient = Math.clamp(1f - 0.72f * night, 0.28f, 1f);

        VolumetricFogRenderer.render(event.poseStack(),
                new VolumetricFogRenderer.Settings(
                        time,
                        volumeRadius.getValue(),
                        volumeHeight.getValue(),
                        density.getValue(),
                        visibility.getValue(),
                        heightOffset.getValue(),
                        heightFalloff.getValue(),
                        noiseScale.getValue(),
                        noiseStrength.getValue(),
                        windSpeed.getValue(),
                        nearHaze.getValue(),
                        steps.getValue(),
                        edgeFade.getValue(),
                        fogColor.getColor(),
                        fogVolumes.enabled ? volumeCount.getValue() : 0,
                        volumeSize.getValue(),
                        volumeOpacity.getValue(),
                        ambient
                ));
    }

    private void applyPreset() {
        if (applyingPreset || preset.is("Custom")) return;
        applyingPreset = true;
        try {
            if (preset.is("Dense Fog")) {
                fogColor.setColor(0xFFB8C4CF);
                density.setValue(1.7f);
                visibility.setValue(32f);
                volumeRadius.setValue(40f);
                volumeHeight.setValue(44f);
                edgeFade.setValue(0.75f);
                heightOffset.setValue(0f);
                heightFalloff.setValue(0.03f);
                noiseScale.setValue(0.12f);
                noiseStrength.setValue(0.55f);
                windSpeed.setValue(0.9f);
                nearHaze.setValue(0.55f);
                fogVolumes.setEnabled(true);
                volumeCount.setValue(8);
                volumeSize.setValue(18f);
                volumeOpacity.setValue(0.34f);
                steps.setValue(20);
            } else if (preset.is("Swamp")) {
                fogColor.setColor(0xFF8FA276);
                density.setValue(1.35f);
                visibility.setValue(36f);
                volumeRadius.setValue(40f);
                volumeHeight.setValue(34f);
                edgeFade.setValue(0.8f);
                heightOffset.setValue(0f);
                heightFalloff.setValue(0.11f);
                noiseScale.setValue(0.16f);
                noiseStrength.setValue(0.8f);
                windSpeed.setValue(0.35f);
                nearHaze.setValue(0.4f);
                fogVolumes.setEnabled(true);
                volumeCount.setValue(6);
                volumeSize.setValue(16f);
                volumeOpacity.setValue(0.30f);
                steps.setValue(18);
            } else if (preset.is("Ash Storm")) {
                fogColor.setColor(0xFF6F665F);
                density.setValue(2.1f);
                visibility.setValue(26f);
                volumeRadius.setValue(36f);
                volumeHeight.setValue(48f);
                edgeFade.setValue(0.7f);
                heightOffset.setValue(0f);
                heightFalloff.setValue(0.02f);
                noiseScale.setValue(0.2f);
                noiseStrength.setValue(0.9f);
                windSpeed.setValue(2.4f);
                nearHaze.setValue(0.6f);
                fogVolumes.setEnabled(true);
                volumeCount.setValue(10);
                volumeSize.setValue(20f);
                volumeOpacity.setValue(0.38f);
                steps.setValue(24);
            } else {
                // Misty Morning
                fogColor.setColor(0xFFC9D6E4);
                density.setValue(0.9f);
                visibility.setValue(48f);
                volumeRadius.setValue(48f);
                volumeHeight.setValue(48f);
                edgeFade.setValue(0.8f);
                heightOffset.setValue(0f);
                heightFalloff.setValue(0.05f);
                noiseScale.setValue(0.085f);
                noiseStrength.setValue(0.65f);
                windSpeed.setValue(0.55f);
                nearHaze.setValue(0.25f);
                fogVolumes.setEnabled(true);
                volumeCount.setValue(6);
                volumeSize.setValue(16f);
                volumeOpacity.setValue(0.28f);
                steps.setValue(16);
            }
        } finally {
            applyingPreset = false;
        }
    }
}
