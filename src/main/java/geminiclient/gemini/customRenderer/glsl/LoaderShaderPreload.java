package geminiclient.gemini.customRenderer.glsl;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.jtracy.TracyClient;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 启动加载画面 SDF 着色器的提前编译。
 *
 * <p>原版 {@code GameRenderer#preloadUiShader} 只把 {@code vanillaPackResources} 当作
 * 着色器源装进兜底 {@link PipelineCache}——那是首帧之前唯一的管线来源，而它看不见
 * {@code assets/gemini/shaders/**}（模组资源要等资源包仓库参与重载才可见）。结果就是
 * {@code gemini:core/sdf_loader_star} / {@code sdf_loader_ring} 在首轮重载 apply 之前
 * 永远编译不出来，{@link SdfUIRenderer#drawLoaderStar} / {@link SdfUIRenderer#drawLoaderRing}
 * 在整段加载动画里都不可用，{@link geminiclient.gemini.base.GeminiLoadingOverlay}
 * 只能退回 CPU 三角网格（硬边、无抗锯齿）。</p>
 *
 * <p>本类在 {@code preloadUiShader} 的 HEAD 接管这次预载：着色器源对原版命名空间仍然
 * 走传入的原版 {@link ResourceManager}（与 {@code GameRenderer} 的行为完全一致，含
 * {@code shaders/include/**} 的缓存），对 {@code gemini} 命名空间则直接从类路径
 * （开发环境的 {@code build/resources/main}、正式环境的模组 jar）读取构建期由 Slang
 * 生成的 {@code .vsh}/{@code .fsh}。这样兜底缓存从第一帧起就能编译任何 gemini 管线；
 * 随后把加载画面用到的两条 SDF 管线立即编译并常驻缓存，{@link #isReady()} 才置真。</p>
 *
 * <p>为什么读类路径而不是资源包：兜底缓存的 {@link ShaderSource} 是懒读取的，会一直
 * 存活到 {@code ShaderManager.apply} 换掉 current 缓存，甚至更久（{@code RenderSystem}
 * 只在关服时关闭 fallback）。若为预载临时打开模组资源包、事后再关，后续任何一次懒编译
 * 都会踩到已关闭的包。类路径读取无生命周期负担，且开发/正式环境路径一致。</p>
 *
 * <p>任何一步失败都只记日志并让 {@link #isReady()} 保持 false——加载画面会退回 CPU
 * 网格，绝不因为预载失败崩帧。一旦兜底缓存已经装好就不能再返回 false，否则原版
 * {@code setFallbackPipelineCache} 会因重复设置抛异常，所以失败时的返回值以
 * 「fallback 是否已安装」为准。</p>
 */
public final class LoaderShaderPreload {

    private static final Logger LOGGER = LoggerFactory.getLogger(LoaderShaderPreload.class);

    /** 本模组的资源命名空间；只有这个命名空间走类路径兜底。 */
    private static final String MOD_NAMESPACE = "gemini";

    private static volatile boolean installed;
    private static volatile boolean ready;

    private LoaderShaderPreload() {
    }

    /**
     * 加载画面的 SDF 管线是否已编译进兜底缓存，可以安全提交。
     * 为 false 时调用方必须使用 CPU 网格兜底。
     */
    public static boolean isReady() {
        return ready;
    }

    /**
     * 替代原版 {@code GameRenderer#preloadUiShader}：安装支持 gemini 着色器的兜底
     * 管线缓存，预编译原版 GUI 管线与加载画面 SDF 管线。
     *
     * <p>仅可在渲染线程、首轮资源重载开始之前调用一次（{@code Minecraft} 构造器的
     * {@code loadCriticalShaders} 阶段）。</p>
     *
     * @return true 表示兜底缓存已由本类安装，调用方应取消原版预载；false 表示尚未
     *         安装（或安装前就失败），应放行原版逻辑
     */
    public static boolean install(ResourceManager vanillaResources) {
        if (installed) {
            return true;
        }
        try {
            GpuDevice device = RenderSystem.getDevice();
            Map<Identifier, ShaderSource.CachedIncludeSource> includes =
                    ShaderManager.listAllIncludes(vanillaResources);
            RenderSystem.setFallbackPipelineCache(new PipelineCache(device,
                    new EarlyShaderSource(vanillaResources, includes)));
            installed = true;

            // 与 GameRenderer#preloadUiShader 保持一致：首帧 GUI 必需的三条管线。
            RenderSystem.getCompiledPipeline(RenderPipelines.GUI);
            RenderSystem.getCompiledPipeline(RenderPipelines.GUI_TEXTURED);
            if (TracyClient.isAvailable()) {
                RenderSystem.getCompiledPipeline(RenderPipelines.TRACY_BLIT);
            }

            // 加载画面真正要用的 SDF 管线：编译成功后加载动画全程走 fwidth 反走样。
            boolean star = RenderSystem.getCompiledPipelineNullable(
                    SdfUIRenderer.SDF_STAR_PIPELINE) != null;
            boolean ring = RenderSystem.getCompiledPipelineNullable(
                    SdfUIRenderer.SDF_LOADER_RING_PIPELINE) != null;
            if (star && ring) {
                ready = true;
                LOGGER.info("[Loader] Early SDF pipelines compiled; loader star + ring use fwidth AA");
            } else {
                LOGGER.warn("[Loader] Early SDF preload incomplete (star={}, ring={}); "
                        + "loader stays on CPU meshes", star, ring);
            }
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[Loader] Early SDF preload failed; loader stays on CPU meshes", t);
            // fallback 已安装时不能再让原版重设一次，否则直接抛 IllegalStateException。
            return installed;
        }
    }

    /**
     * 兜底着色器源：原版命名空间委托给原版资源管理器，gemini 命名空间从类路径读取。
     * 原版 include 表由 {@link ShaderManager#listAllIncludes} 预先建好；gemini 的
     * 核心着色器不依赖 include（Slang 构建期已展开）。
     */
    private static final class EarlyShaderSource implements ShaderSource {

        private final ResourceManager vanilla;
        private final Map<Identifier, CachedIncludeSource> includes;

        private EarlyShaderSource(ResourceManager vanilla,
                                  Map<Identifier, CachedIncludeSource> includes) {
            this.vanilla = vanilla;
            this.includes = includes;
        }

        @Override
        public @Nullable String getShader(Identifier id, ShaderType type) {
            if (MOD_NAMESPACE.equals(id.getNamespace())) {
                String source = readBundledShader(id, type);
                if (source != null) {
                    return source;
                }
            }
            Identifier location = type.idConverter().idToFile(id);
            try {
                return this.vanilla.getResourceOrThrow(location).readAllAsString();
            } catch (Exception e) {
                LOGGER.error("Couldn't preload shader {}", location, e);
                return null;
            }
        }

        @Override
        public @Nullable CachedIncludeSource getInclude(Identifier id) {
            return this.includes.get(id);
        }

        @Override
        public void close() {
            this.includes.values().forEach(CachedIncludeSource::close);
        }
    }

    /**
     * 从类路径读取构建期生成的 GLSL。{@code type.idConverter().idToFile(id)} 给出
     * {@code gemini:shaders/core/foo.fsh}，资源路径即 {@code assets/gemini/shaders/...}。
     */
    private static @Nullable String readBundledShader(Identifier id, ShaderType type) {
        Identifier file = type.idConverter().idToFile(id);
        String path = "/assets/" + file.getNamespace() + "/" + file.getPath();
        try (InputStream in = LoaderShaderPreload.class.getResourceAsStream(path)) {
            if (in == null) {
                LOGGER.error("Bundled shader {} is missing from the classpath", path);
                return null;
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("Couldn't read bundled shader {}", path, e);
            return null;
        }
    }
}
