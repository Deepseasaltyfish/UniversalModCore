package cam72cam.mod.model.common.mesh;

import cam72cam.mod.model.obj.VertexBuffer;
import cam72cam.mod.math.Vec3d;
import cam72cam.mod.render.common.ModelRenderer;
import cam72cam.mod.render.obj.OBJRender;
import cam72cam.mod.render.opengl.VBO;
import cam72cam.mod.resource.Identifier;
import util.Matrix4;

import javax.vecmath.Matrix3f;
import javax.vecmath.SingularMatrixException;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bakes a set of transformed copies of a source {@link Model} (or selected groups) into a
 * single drawable model.<br>
 *
 * Faces are accumulated per group name, so the resulting {@link GeneratedModel} carries real
 * group data pointing into its own VBO; group bounds (min/max) are computed lazily on first
 * access via {@link ModelGroup#lazy}. The result shares the source model's texture sheets.
 */
public class ModelSetBuilder {
    private static final AtomicInteger nextId = new AtomicInteger(0);

    private final Model base;
    private final VAOLayout layout;
    private final int stride;
    private final int pos;
    private final int norm;

    private final TreeMap<String, List<Matrix4>> actions = new TreeMap<>(Comparator.naturalOrder());
    private final IdentityHashMap<Matrix4, Matrix3f> normalMats = new IdentityHashMap<>();
    private int faceCount;

    private final List<ChunkAction> chunkActions = new ArrayList<>();
    private ChunkAction currentChunk = null;

    private static final class ChunkAction {
        final List<Append> appends = new ArrayList<>();
        final Vec3d anchor;

        ChunkAction(Vec3d anchor) {
            this.anchor = anchor;
        }
    }

    private static final class Append {
        final String group;
        final Matrix4 matrix;

        Append(String group, Matrix4 matrix) {
            this.group = group;
            this.matrix = matrix;
        }
    }

    public static ModelSetBuilder of(Model model) {
        return new ModelSetBuilder(model);
    }

    private ModelSetBuilder(Model base) {
        this.base = base;
        this.layout = base.getLayout();
        this.stride = layout.getStride();
        this.pos = layout.getOffset(VAOLayout.Usage.POSITION);
        this.norm = layout.getOffset(VAOLayout.Usage.NORMAL);
    }

    /**
     * Appends every group of the model, transformed by <code>m</code>.
     * @param m The transform to apply, or <code>null</code> to append untransformed
     * @return This builder
     */
    public ModelSetBuilder append(Matrix4 m) {
        if (m != null) {
            m = m.copy();
        }
        for (Map.Entry<String, ModelGroup> name : base.getGroups().entrySet()) {
            actions.computeIfAbsent(name.getKey(), k -> new ArrayList<>()).add(m);
            if (currentChunk != null) {
                currentChunk.appends.add(new Append(name.getKey(), m));
            }
            faceCount += name.getValue().faceEnd - name.getValue().faceStart + 1;
        }
        return this;
    }

    /**
     * Appends the enumerated groups, transformed by <code>m</code>.
     * @param groups Group names to append
     * @param m      The transform to apply, or {@code null} to append untransformed
     * @return This builder
     */
    public ModelSetBuilder append(Collection<String> groups, Matrix4 m) {
        if (m != null) {
            m = m.copy();
        }
        for (String name : groups) {
            ModelGroup group = base.getGroups().get(name);
            if (group == null) {
                throw new IllegalArgumentException(name + " is not a valid group for model" + base.location());
            }
            actions.computeIfAbsent(name, k -> new ArrayList<>()).add(m);
            if (currentChunk != null) {
                currentChunk.appends.add(new Append(name, m));
            }
            faceCount += group.faceEnd - group.faceStart + 1;
        }
        return this;
    }

    // Starts a chunk whose light is sampled at anchor (model space). All subsequent appends
    // are recorded as one contiguous draw range until endChunk() is called.
    public ModelSetBuilder beginChunk(Vec3d anchor) {
        if (anchor == null) {
            throw new IllegalArgumentException("Chunk anchor is required");
        }
        if (currentChunk != null) {
            throw new IllegalStateException("Nested chunks are not supported");
        }
        currentChunk = new ChunkAction(anchor);
        return this;
    }

    public ModelSetBuilder endChunk() {
        if (currentChunk == null) {
            throw new IllegalStateException("No open chunk");
        }
        if (!currentChunk.appends.isEmpty()) {
            chunkActions.add(currentChunk);
        }
        currentChunk = null;
        return this;
    }

    public boolean hasOpenChunk() {
        return currentChunk != null;
    }

    public GeneratedModel build() {
        float[] srcData = base.getVboData();
        float[] dstData = new float[faceCount * 3 * stride];
        int faceStride = stride * 3;

        LinkedHashMap<String, ModelGroup> groups = new LinkedHashMap<>(actions.size());
        int dstCursor = 0;
        for (Map.Entry<String, List<Matrix4>> entry : actions.entrySet()) {
            String name = entry.getKey();
            ModelGroup group = base.getGroups().get(name);
            int length = (group.faceEnd - group.faceStart + 1) * 3 * stride;
            int faceStart = dstCursor / faceStride;
            for (Matrix4 m : entry.getValue()) {
                dstCursor = copyAndTransform(srcData, group.faceStart * 3 * stride, dstData, dstCursor, length, m);
            }
            int faceEnd = (dstCursor / faceStride) - 1;
            if (faceEnd - faceStart >= 0) {
                // The group is not empty
                groups.put(name, ModelGroup.lazy(name, faceStart, faceEnd, dstData, layout));
            }
        }

        Identifier loc = new Identifier(base.location().getDomain(), base.location().getPath() + "_build" + nextId.getAndIncrement());
        return new GeneratedModel(base, loc, () -> dstData, groups);
    }

    // Builds a model whose faces are ordered chunk by chunk. Each chunk is a contiguous
    // draw range with a model-space anchor that is used to sample lighting per piece.
    public GeneratedModel buildChunked() {
        if (currentChunk != null) {
            throw new IllegalStateException("Unclosed chunk");
        }
        if (chunkActions.isEmpty()) {
            return build();
        }

        float[] dstData = new float[faceCount * 3 * stride];
        List<Model.Chunk> chunks = buildChunkData(dstData);

        LinkedHashMap<String, ModelGroup> groups = new LinkedHashMap<>();
        groups.put("all", ModelGroup.lazy("all", 0, faceCount - 1, dstData, layout));

        Identifier loc = new Identifier(base.location().getDomain(), base.location().getPath() + "_build" + nextId.getAndIncrement());
        return new GeneratedModel(base, loc, () -> dstData, groups, chunks);
    }

    public VBO buildVBO() {
        Map<String, List<Matrix4>> actions = new TreeMap<>(this.actions);
        return new VBO(() -> {
            float[] srcData = base.getVboData();
            float[] dstData = new float[faceCount * 3 * stride];

            int dstCursor = 0;
            for (Map.Entry<String, List<Matrix4>> entry : actions.entrySet()) {
                String name = entry.getKey();
                ModelGroup group = base.getGroups().get(name);
                int length = (group.faceEnd - group.faceStart + 1) * 3 * stride;
                for (Matrix4 m : entry.getValue()) {
                    dstCursor = copyAndTransform(srcData, group.faceStart * 3 * stride, dstData, dstCursor, length, m);
                }
            }
            return new VertexBuffer(dstData, layout.has(VAOLayout.Usage.NORMAL));
        }, s -> ModelRenderer.DEFAULT_CONFIG.apply(s, base));
    }

    // VBO counterpart of buildChunked(): faces are ordered chunk by chunk and the resulting
    // buffer carries chunk ranges so callers can draw each piece with its own lightmap.
    public VBO buildVBOChunked() {
        if (currentChunk != null) {
            throw new IllegalStateException("Unclosed chunk");
        }
        if (chunkActions.isEmpty()) {
            return buildVBO();
        }

        // Transform once up front so the chunk ranges are available immediately; the data is
        // handed to the loader thread as-is and only rebuilt if the VBO is re-initialized after
        // being freed.
        float[][] dataHolder = { new float[faceCount * 3 * stride] };
        List<Model.Chunk> chunks = buildChunkData(dataHolder[0]);
        return new VBO(() -> {
            float[] dstData = dataHolder[0];
            if (dstData == null) {
                dstData = new float[faceCount * 3 * stride];
                buildChunkData(dstData);
            }
            dataHolder[0] = null;
            return new VertexBuffer(dstData, layout.has(VAOLayout.Usage.NORMAL));
        }, s -> ModelRenderer.DEFAULT_CONFIG.apply(s, base), chunks);
    }

    // Writes the chunk-ordered vertex data into dstData and returns the chunk ranges.
    private List<Model.Chunk> buildChunkData(float[] dstData) {
        float[] srcData = base.getVboData();
        int faceStride = stride * 3;
        int dstCursor = 0;
        List<Model.Chunk> chunks = new ArrayList<>(chunkActions.size());
        for (ChunkAction action : chunkActions) {
            int faceStart = dstCursor / faceStride;
            for (Append append : action.appends) {
                ModelGroup group = base.getGroups().get(append.group);
                int length = (group.faceEnd - group.faceStart + 1) * 3 * stride;
                dstCursor = copyAndTransform(srcData, group.faceStart * 3 * stride, dstData, dstCursor, length, append.matrix);
            }
            int faceEnd = (dstCursor / faceStride) - 1;
            if (faceEnd >= faceStart) {
                chunks.add(new Model.Chunk(action.anchor, faceStart, faceEnd));
            }
        }
        return chunks;
    }

    private int copyAndTransform(float[] source, int src, float[] target, int dst, int len, Matrix4 transform) {
        System.arraycopy(source, src, target, dst, len);
        if (transform != null) {
            Matrix3f normalMat = null;
            if (norm != -1) {
                normalMat = normalMats.get(transform);
                if (normalMat == null) {
                    normalMat = new Matrix3f(
                            (float) transform.m00, (float) transform.m01, (float) transform.m02,
                            (float) transform.m10, (float) transform.m11, (float) transform.m12,
                            (float) transform.m20, (float) transform.m21, (float) transform.m22);
                    try {
                        normalMat.invert();
                    } catch (SingularMatrixException ignore) {
                        //Nothing to do here
                    }
                    normalMat.transpose();
                    normalMats.put(transform, normalMat);
                }
            }

            Vector3f positionGetter = new Vector3f();
            Vector3f normalGetter = new Vector3f();
            for (int i = dst; i < dst + len; i += stride) {
                 positionGetter.set(target[i + this.pos], target[i + this.pos + 1], target[i + this.pos + 2]);
                transform.apply(positionGetter);
                target[i + this.pos] = positionGetter.x;
                target[i + this.pos + 1] = positionGetter.y;
                target[i + this.pos + 2] = positionGetter.z;

                if (normalMat != null) {
                    normalGetter.set(target[i + this.norm], target[i + this.norm + 1], target[i + this.norm + 2]);
                    normalMat.transform(normalGetter);
                    normalGetter.normalize();
                    target[i + this.norm] = normalGetter.x;
                    target[i + this.norm + 1] = normalGetter.y;
                    target[i + this.norm + 2] = normalGetter.z;
                }
            }
        }
        return dst + len;
    }
}
