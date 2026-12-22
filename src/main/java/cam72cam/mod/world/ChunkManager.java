package cam72cam.mod.world;

import cam72cam.mod.ModCore;
import cam72cam.mod.event.CommonEvents;
import cam72cam.mod.math.Vec3i;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;

/**
 * Internal, do not use directly
 */
public class ChunkManager {
    private static final TicketType<ChunkPos> UMCTICKET = TicketType.create("universalmodcore", Comparator.comparingLong(ChunkPos::toLong), 20);
    private static final int KEEP_RADIUS = 3;
    // Keep renewing short-lived tickets between intermittent requests.
    private static final int KEEP_TICKS = 600;

    // A level can receive LOAD before its chunk source is ready for blocking reads.
    private static final Map<World, List<ChunkPos>> PENDING_LOADS = new WeakHashMap<>();
    // Packed chunk position to last request tick, per world.
    private static final Map<World, Map<Long, Long>> REMEMBERED = new WeakHashMap<>();

    private static Map<Long, Long> remembered(World world) {
        synchronized (REMEMBERED) {
            return REMEMBERED.computeIfAbsent(world, k -> new HashMap<>());
        }
    }

    private static void loadNow(ServerLevel server, ChunkPos chunkpos) {
        // A ticket alone does not guarantee that the chunk is available this tick.
        if (server.getChunkSource().getChunkNow(chunkpos.x, chunkpos.z) == null) {
            server.getChunk(chunkpos.x, chunkpos.z);
        }
    }

    static void onWorldTickEarly(World world) {
        if (world.isClient) {
            return;
        }
        ServerLevel server = (ServerLevel) world.internal;
        long now = world.getTicks();

        List<ChunkPos> pending;
        synchronized (PENDING_LOADS) {
            pending = PENDING_LOADS.remove(world);
        }
        if (pending != null && !pending.isEmpty()) {
            for (ChunkPos chunkpos : pending) {
                try {
                    loadNow(server, chunkpos);
                } catch (RuntimeException e) {
                    ModCore.catching(e);
                }
            }
        }

        Map<Long, Long> keeping = remembered(world);
        for (Iterator<Map.Entry<Long, Long>> it = keeping.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Long> entry = it.next();
            ChunkPos chunkpos = new ChunkPos(entry.getKey());
            if (now - entry.getValue() > KEEP_TICKS) {
                server.getChunkSource().removeRegionTicket(UMCTICKET, chunkpos, KEEP_RADIUS, chunkpos);
                it.remove();
            } else {
                server.getChunkSource().addRegionTicket(UMCTICKET, chunkpos, KEEP_RADIUS, chunkpos);
            }
        }
    }

    static void flagEntityPos(World world, Vec3i inPos) {
        if (world.isClient) {
            return;
        }

        ChunkPos chunkpos = new ChunkPos(inPos.internal());
        ServerLevel server = (ServerLevel) world.internal;
        Map<Long, Long> keeping = remembered(world);

        // Reuse a nearby anchor so moving entities do not retain their entire route.
        long key = chunkpos.toLong();
        boolean covered = false;
        for (int dx = -KEEP_RADIUS; !covered && dx <= KEEP_RADIUS; dx++) {
            for (int dz = -KEEP_RADIUS; dz <= KEEP_RADIUS; dz++) {
                long near = ChunkPos.asLong(chunkpos.x + dx, chunkpos.z + dz);
                if (keeping.containsKey(near)) {
                    key = near;
                    covered = true;
                    break;
                }
            }
        }
        keeping.put(key, world.getTicks());

        server.getChunkSource().addRegionTicket(UMCTICKET, chunkpos, KEEP_RADIUS, chunkpos);
        loadNow(server, chunkpos);
    }

    private static Path chunkData(ServerLevel world) {
        File dir = new File(world.getServer().storageSource.getDimensionPath(world.dimension()).toString(), "umc");
        dir.mkdirs();
        return new File(dir, "chunks.raw").toPath();
    }

    public static void setup() {
        // Forces UMCTICKET registration
        CommonEvents.World.SAVE.subscribe(world -> {
            Set<Long> currentlyForced = new TreeSet<>();
            Map<Long, Long> keeping = null;
            synchronized (REMEMBERED) {
                keeping = REMEMBERED.get(World.get(world));
            }
            if (keeping != null) {
                currentlyForced.addAll(keeping.keySet());
            }
            world.getChunkSource().distanceManager.tickets.forEach((pos, tickets) -> {
                for (Ticket<?> ticket : tickets) {
                    if (ticket.getType() == UMCTICKET) {
                        currentlyForced.add(pos);
                    }
                }
            });
            List<String> lines = new ArrayList<>();
            for (long pos : currentlyForced) {
                lines.add(Long.toString(pos));
            }
            try {
                Files.write(chunkData(world), lines, StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                ModCore.catching(e);
            }
        });
        CommonEvents.World.LOAD.subscribe(world -> {
            if (!world.isClientSide) {
                try {
                    ServerLevel server = (ServerLevel) world;
                    Path dataFile = chunkData(server);
                    if (dataFile.toFile().exists()) {
                        List<ChunkPos> pending = new ArrayList<>();
                        Map<Long, Long> keeping = remembered(World.get(world));
                        keeping.clear();
                        long now = server.getGameTime();
                        for (String line : Files.readAllLines(dataFile)) {
                            try {
                                ChunkPos chunkpos = new ChunkPos(Long.parseLong(line.trim()));
                                keeping.put(chunkpos.toLong(), now);
                                server.getChunkSource().addRegionTicket(UMCTICKET, chunkpos, KEEP_RADIUS, chunkpos, true);
                                pending.add(chunkpos);
                            } catch (RuntimeException e) {
                                ModCore.catching(e);
                            }
                        }
                        synchronized (PENDING_LOADS) {
                            PENDING_LOADS.put(World.get(world), pending);
                        }
                    }
                } catch (IOException e) {
                    ModCore.catching(e);
                }
            }
        });
    }
}
