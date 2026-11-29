package cam72cam.mod.render.opengl;

import cam72cam.mod.event.ClientEvents;
import cam72cam.mod.model.common.mesh.Model;
import cam72cam.mod.model.obj.VertexBuffer;
import cam72cam.mod.render.ShaderHelper;
import cam72cam.mod.util.With;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.InventoryMenu;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL32;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class VBO {
    private static final List<VBO> vbos = new ArrayList<>();
    public static void registerClientEvents() {
        // free unused textures
        ClientEvents.TICK.subscribe(() -> {
            synchronized (vbos) {
                for (VBO vbo : vbos) {
                    if (vbo.vbo != -1 && System.currentTimeMillis() - vbo.lastUsed > 30 * 1000) {
                        vbo.free();
                    }
                }
            }
        });
        ClientEvents.REGISTER_SHADER.subscribe(event -> {
            try {
                event.registerShader(new ShaderInstance(event.getResourceProvider(),
                                                        ResourceLocation.withDefaultNamespace("umc_core"),
                                                        DefaultVertexFormat.NEW_ENTITY),
                                     instance -> RenderContext.UMC_CORE = instance);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private final Supplier<VertexBuffer> buffer;
    private final Consumer<RenderState> settings;

    private int vao;
    private int vbo;
    private int length;
    private long lastUsed;
    private VertexBuffer vbInfo;
    private int uv2Index = -1;
    private List<Model.Chunk> chunks = Collections.emptyList();
    // Per-vertex light (block, sky as unsigned bytes) so a chunked model can be drawn in one call
    // instead of one call per distinct light value.
    private int lightVbo = -1;
    private ShortBuffer lightBuffer;
    private int[] chunkLightValues;
    private int[] uploadedChunkLightValues;
    private boolean chunkLightsDirty;

    private static final ExecutorService pool = new ThreadPoolExecutor(0, Runtime.getRuntime().availableProcessors(),
            5L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            runnable -> {
                Thread thread = new Thread(runnable);
                thread.setName("UMC-VertexBufferLoader");
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            });
    private Future<FloatBuffer> loader = null;

    public VBO(Supplier<VertexBuffer> buffer, Consumer<RenderState> settings) {
        this(buffer, settings, Collections.emptyList());
    }

    public VBO(Supplier<VertexBuffer> buffer, Consumer<RenderState> settings, List<Model.Chunk> chunks) {
        this.buffer = buffer;
        this.vao = -1;
        this.vbo = -1;
        this.settings = settings;
        this.chunks = chunks;

        synchronized (vbos) {
            vbos.add(this);
        }
    }

    private void init() {
        if (loader != null) {
            if (loader.isDone()) {
                try {
                    int oldVao = GL32.glGetInteger(GL32.GL_VERTEX_ARRAY_BUFFER_BINDING);// TODO this should be GL32
                    int oldVbo = GL32.glGetInteger(GL32.GL_ARRAY_BUFFER_BINDING);

                    vao = GL32.glGenVertexArrays();
                    GL32.glBindVertexArray(vao);
                    vbo = GL32.glGenBuffers();
                    GL32.glBindBuffer(GL32.GL_ARRAY_BUFFER, vbo);
                    GL32.glBufferData(GL32.GL_ARRAY_BUFFER, loader.get(), GL32.GL_STATIC_DRAW);

                    if (!chunks.isEmpty()) {
                        lightVbo = GL32.glGenBuffers();
                        GL32.glBindBuffer(GL32.GL_ARRAY_BUFFER, lightVbo);
                        lightBuffer = BufferUtils.createShortBuffer(length * 2);
                        for (int i = 0; i < lightBuffer.capacity(); i++) {
                            lightBuffer.put(i, (short) RenderContext.FULL_BRIGHT);
                        }
                        GL32.glBufferData(GL32.GL_ARRAY_BUFFER, lightBuffer, GL32.GL_DYNAMIC_DRAW);
                        lightBuffer.clear();
                        chunkLightValues = new int[chunks.size()];
                        uploadedChunkLightValues = new int[chunks.size()];
                        Arrays.fill(chunkLightValues, -1);
                        Arrays.fill(uploadedChunkLightValues, -2);
                    }

                    GL32.glBindVertexArray(oldVao);
                    GL32.glBindBuffer(GL32.GL_ARRAY_BUFFER, oldVbo);
                } catch (InterruptedException | ExecutionException e) {
                    throw new RuntimeException("Cannot create VBO: ", e);
                }
                loader = null;
            }
        } else {
            // Start thread
            loader = pool.submit(() -> {
                VertexBuffer vb = buffer.get();
                this.length = vb.data.length / (vb.stride);
                this.vbInfo = new VertexBuffer(0, vb.hasNormals);
                FloatBuffer buffer = BufferUtils.createFloatBuffer(vb.data.length);
                buffer.put(vb.data);
                buffer.position(0);
                return buffer;
            });
        }
    }

    public Binding bind(RenderState state) {
        return bind(state, false, false);
    }

    public Binding bind(RenderState state, boolean waitForLoad) {
        return bind(state, waitForLoad, false);
    }

    public Binding bind(RenderState state, boolean waitForLoad, boolean vertexLights) {
        return new Binding(state, waitForLoad, vertexLights);
    }

    public List<Model.Chunk> getChunks() {
        return chunks;
    }

    public class Binding implements With {
        private final With restore;
        private final RenderState state;
        private final boolean vertexLights;

        public boolean isLoaded() {
            return vbo != -1;
        }


        protected Binding(RenderState state, boolean wait) {
            this(state, wait, false);
        }

        protected Binding(RenderState state, boolean wait, boolean vertexLights) {
            this.vertexLights = vertexLights;
            lastUsed = System.currentTimeMillis();

            if (!isLoaded()) {
                init();
            }
            RenderContext.checkError();
            lastUsed = System.currentTimeMillis();

            if (!wait) {
                if (!isLoaded()) {
                    restore = () -> {
                    };
                    this.state = null;
                    return;
                }
            } else {
                while (!isLoaded()) {
                    init();
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException e) {
                        throw new RuntimeException(e);
                    }
                }
            }

            settings.accept(state);
            this.state = state;

            ShaderInstance oldShader = RenderSystem.getShader();
            //int oldVao = GL32.glGetInteger(GL32.GL_VERTEX_ARRAY_BUFFER_BINDING);
            //int oldVbo = GL32.glGetInteger(GL32.GL_ARRAY_BUFFER_BINDING);


            /*
            GL32.glEnableClientState(GL32.GL_VERTEX_ARRAY);
            GL32.glEnableClientState(GL32.GL_TEXTURE_COORD_ARRAY);
            GL32.glEnableClientState(GL32.GL_COLOR_ARRAY);
            if (vbInfo.hasNormals) {
                GL32.glEnableClientState(GL32.GL_NORMAL_ARRAY);
            } else {
                GL32.glDisableClientState(GL32.GL_NORMAL_ARRAY);
            }*/

            RenderType renderType;
            ShaderInstance shader;
            shader = switch (state.getStage()) {
                //DirectDraw will set their shader respectively
                case GUI -> GameRenderer.getPositionTexColorShader();
                case ITEM_IN_WORLD, ITEM_SPRITE_TEX -> GameRenderer.getRendertypeEntityCutoutShader();
                default -> ShaderHelper.isShaderPackEnabled()
                           ? GameRenderer.getRendertypeEntityCutoutShader()
                           : RenderContext.UMC_CORE;
            };
            renderType = switch (state.getStage()) {
                case GUI -> null;
                default -> RenderType.entityCutout(InventoryMenu.BLOCK_ATLAS);
            };

            if (renderType != null) {
                renderType.setupRenderState();
            }

            RenderSystem.setShader(() -> shader);

            GL32.glBindVertexArray(vao);
            GL32.glBindBuffer(GL32.GL_ARRAY_BUFFER, vbo);

            int stride = vbInfo.stride * Float.BYTES;

            //Could we have a better way?
            if (state.stage == RenderContext.Stage.GUI) {
                state.lightmap(0.9f, 0.9f)
                     .color(1, 1, 1, 1);
            }

            List<VertexFormatElement> elements = shader.getVertexFormat().getElements();
            uv2Index = -1;
            for (int i = 0; i < elements.size(); i++) {
                VertexFormatElement element = elements.get(i);
                switch (element.usage()) {
                    case POSITION -> {
                        //element.setupBufferState(i, (long) vbInfo.vertexOffset * Float.BYTES, stride);
                        GL32.glEnableVertexAttribArray(i);
                        GL32.glVertexAttribPointer(i, 3, GL32.GL_FLOAT, false, stride, (long) vbInfo.vertexOffset * Float.BYTES);
                    }
                    case NORMAL -> {
                        if (!vbInfo.hasNormals) continue;
                        GL32.glEnableVertexAttribArray(i);
                        GL32.glVertexAttribPointer(i, 3, GL32.GL_FLOAT, true, stride, (long) vbInfo.normalOffset * Float.BYTES);
                    }
                    case COLOR -> {
                        GL32.glEnableVertexAttribArray(i);
                        GL32.glVertexAttribPointer(i, 4, GL32.GL_FLOAT, true, stride, (long) vbInfo.colorOffset * Float.BYTES);
                    }
                    case UV -> {
                        for (Map.Entry<String, VertexFormatElement> entry : shader.getVertexFormat().getElementMapping().entrySet()) {
                            if (entry.getValue() == element) {
                                switch (entry.getKey()) {
                                    case "UV0" -> {
                                        GL32.glEnableVertexAttribArray(i);
                                        GL32.glVertexAttribPointer(i, 2, GL32.GL_FLOAT, false, stride, (long) vbInfo.textureOffset * Float.BYTES);
                                    }
                                    case "UV1" -> {
                                        GL32.glDisableVertexAttribArray(i);
                                        GL32.glVertexAttribI2i(i, 0, 10);
                                    }
                                    case "UV2" -> {
                                        uv2Index = i;
                                        if (lightVbo != -1 && vertexLights) {
                                            GL32.glBindBuffer(GL32.GL_ARRAY_BUFFER, lightVbo);
                                            GL32.glEnableVertexAttribArray(i);
                                            GL32.glVertexAttribIPointer(i, 2, GL32.GL_SHORT, 4, 0L);
                                            GL32.glBindBuffer(GL32.GL_ARRAY_BUFFER, vbo);
                                        } else {
                                            GL32.glDisableVertexAttribArray(i);
                                            //240 means full bright
                                            int x = RenderContext.FULL_BRIGHT;
                                            int y = RenderContext.FULL_BRIGHT;
                                            if (state.lightmap != null) {
                                                x = (int) (state.lightmap[0] * RenderContext.FULL_BRIGHT);
                                                y = (int) (state.lightmap[1] * RenderContext.FULL_BRIGHT);
                                            }
                                            GL32.glVertexAttribI2i(i, x, y);
                                        }
                                    }
                                }
                            }
                        }
                    }
                    case GENERIC -> {
                        for (Map.Entry<String, VertexFormatElement> entry : shader.getVertexFormat().getElementMapping().entrySet()) {
                            // Iris fields for proper normal rendering
                            if (entry.getValue() == element && "at_tangent".equals(entry.getKey())) {
                                GL32.glDisableVertexAttribArray(i);
                                GL32.glVertexAttrib4f(i, 1.0F, 0.0F, 0.0F, 1.0F);
                            }
                        }
                    }
                }
            }
            RenderContext.checkError();

            this.restore = RenderContext.apply(state).and(() -> {
                RenderContext.checkError();

                if (renderType != null) {
                    renderType.clearRenderState();
                }

                shader.getVertexFormat().clearBufferState();

                RenderContext.checkError();

                //GL32.glBindBuffer(GL32.GL_ARRAY_BUFFER, oldVbo);
                //GL32.glBindBuffer(GL32.GL_ELEMENT_ARRAY_BUFFER, 0);
                //GL32.glBindVertexArray(oldVao);
                RenderSystem.setShader(() -> oldShader);
                BufferUploader.reset();
            });
        }

        @Override
        public void restore() {
            restore.close();
        }

        protected With push(Consumer<RenderState> mod) {
            if (!isLoaded()) {
                return () -> {};
            }
            RenderState state = this.state.clone();
            mod.accept(state);
            return RenderContext.apply(state);
        }

        /**
         * Draw the entire VB
         */
        public void draw() {
            if (!isLoaded()) {
                return;
            }
            flushChunkLights();
            GL32.glDrawArrays(GL32.GL_TRIANGLES, 0, length);
            RenderContext.checkError();
        }

        public void drawFaces(int firstFace, int faceCount) {
            if (!isLoaded() || faceCount <= 0) {
                return;
            }
            flushChunkLights();
            GL32.glDrawArrays(GL32.GL_TRIANGLES, firstFace * 3, faceCount * 3);
            RenderContext.checkError();
        }

        public void setLightmap(int block, int sky) {
            if (uv2Index == -1) {
                return;
            }
            GL32.glVertexAttribI2i(uv2Index, Math.max(0, Math.min(RenderContext.FULL_BRIGHT, block)),
                                   Math.max(0, Math.min(RenderContext.FULL_BRIGHT, sky)));
        }

        // Writes one chunk's packed light into the per-vertex light buffer. The actual upload is
        // deferred until draw() so all chunks in a model share a single glBufferSubData.
        public void setChunkLight(int index, int packed) {
            if (lightVbo == -1 || index < 0 || index >= chunks.size()) {
                return;
            }
            if (chunkLightValues[index] == packed) {
                return;
            }
            chunkLightValues[index] = packed;
            Model.Chunk chunk = chunks.get(index);
            // (240, 240) is the emissive marker in umc_core.vsh and skips the lightmap entirely,
            // so real samples stay one step below it.
            int max = RenderContext.FULL_BRIGHT - 1;
            int block = Math.max(0, Math.min(max, packed & 0xFFFF));
            int sky = Math.max(0, Math.min(max, (packed >>> 16) & 0xFFFF));
            int start = Math.max(0, chunk.faceStart * 3);
            int end = Math.min(lightBuffer.capacity() / 2, (chunk.faceEnd + 1) * 3);
            for (int v = start; v < end; v++) {
                lightBuffer.put(v * 2, (short) block);
                lightBuffer.put(v * 2 + 1, (short) sky);
            }
            chunkLightsDirty = true;
        }

        // Used for previews and other non-world passes where chunks should be fully lit.
        public void resetChunkLights() {
            if (lightVbo == -1) {
                return;
            }
            int fullBright = (RenderContext.FULL_BRIGHT << 16) | RenderContext.FULL_BRIGHT;
            for (int i = 0; i < chunks.size(); i++) {
                setChunkLight(i, fullBright);
            }
        }

        private void flushChunkLights() {
            if (!chunkLightsDirty || lightVbo == -1) {
                return;
            }
            chunkLightsDirty = false;
            if (Arrays.equals(chunkLightValues, uploadedChunkLightValues)) {
                return;
            }
            System.arraycopy(chunkLightValues, 0, uploadedChunkLightValues, 0, chunkLightValues.length);
            lightBuffer.clear();
            GL32.glBindBuffer(GL32.GL_ARRAY_BUFFER, lightVbo);
            GL32.glBufferSubData(GL32.GL_ARRAY_BUFFER, 0L, lightBuffer);
            GL32.glBindBuffer(GL32.GL_ARRAY_BUFFER, vbo);
        }
    }

    /**
     * Clear this VB from standard and GPU memory
     */
    public void free() {
        synchronized (vbos) {
            if (vbo != -1) {
                GL32.glDeleteBuffers(vbo);
                GL32.glDeleteVertexArrays(vao);
                vbo = -1;
            }
            if (lightVbo != -1) {
                GL32.glDeleteBuffers(lightVbo);
                lightVbo = -1;
            }
            lightBuffer = null;
        }
    }
}
