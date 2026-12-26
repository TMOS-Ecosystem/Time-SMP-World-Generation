package studio.timeandtime.worldgen.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.FindTopSurfaceFunction;
import studio.timeandtime.worldgen.guard.DataPin;
import studio.timeandtime.worldgen.pregen.PeakScanner;
import studio.timeandtime.worldgen.pregen.PregenAdvisor;
import studio.timeandtime.worldgen.pregen.RegionIndex;
import studio.timeandtime.worldgen.pregen.RegionPeakScan;
import studio.timeandtime.worldgen.pregen.WorldStorage;
import studio.timeandtime.worldgen.guard.WorldPin;
import studio.timeandtime.worldgen.spec.TwgSpec;

/**
 * {@code /twg status|verify|pin|golden|peakcheck|pregen info} (permission
 * level 4 / owners) — the operator surface of the "world never gets cut"
 * system (decision D3, plan M4).
 *
 * <ul>
 *   <li>{@code status} — contract vs the live world, pin inventory, pregen state;</li>
 *   <li>{@code verify} — re-runs the data sha256 pin against the running jar;</li>
 *   <li>{@code pin} — writes the golden column and the peak pin into
 *       {@code spec/world.json} (dev workflow: run, then commit);</li>
 *   <li>{@code golden} — samples the fixed coordinates and compares them to
 *       the pinned heights (catches a schema/noise semantic change that
 *       leaves hashes intact);</li>
 *   <li>{@code peakcheck} — decodes saved heightmaps from disk and compares
 *       them to the pinned peak;</li>
 *   <li>{@code pregen info} — disk state plus the exact Chunky command set.</li>
 * </ul>
 */
public final class TwgCommand {
    /**
     * Fixed golden coordinates, all within the default 2000-block pregen
     * square so {@code /twg golden} reads chunks that are already on disk.
     * The set spans origin, cardinal reaches, diagonals and two asymmetric
     * points — a generator that shifts only far from spawn or only on one
     * axis still moves at least one sample.
     */
    static final int[][] GOLDEN_COORDS = {
        {0, 0}, {512, 0}, {-512, 0}, {0, 512}, {0, -512},
        {1024, 1024}, {-1024, 1024}, {1024, -1024}, {-1024, -1024},
        {1536, 0}, {0, 1536}, {-1536, 0}, {0, -1536},
        {1600, 1600}, {-1600, -1600}, {1379, -847},
    };

    private TwgCommand() {
    }

    /**
     * The singleplayer world's own player: {@code /twg} then works in
     * singleplayer with cheats off, where the host has no ops entry of its
     * own. A dedicated server never answers true here — its {@code
     * isSingleplayerOwner} is false for everyone — so a real server still
     * needs an owner op.
     */
    private static boolean isSingleplayerOwner(CommandSourceStack src) {
        ServerPlayer player = src.getPlayer();
        if (player == null) {
            return false;
        }
        MinecraftServer server = src.getServer();
        return server.isSingleplayer()
            && server.isSingleplayerOwner(new NameAndId(player.getUUID(), player.getScoreboardName()));
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
            Commands.literal("twg")
                .requires(src -> Commands.hasPermission(Commands.LEVEL_OWNERS).test(src)
                    || isSingleplayerOwner(src))
                .then(Commands.literal("status").executes(TwgCommand::status))
                .then(Commands.literal("verify").executes(TwgCommand::verify))
                .then(Commands.literal("pin").executes(TwgCommand::pin))
                .then(Commands.literal("golden").executes(TwgCommand::golden))
                .then(Commands.literal("peakcheck").executes(TwgCommand::peakcheck))
                .then(Commands.literal("probe")
                    .then(Commands.argument("x", com.mojang.brigadier.arguments.IntegerArgumentType.integer())
                        .then(Commands.argument("z", com.mojang.brigadier.arguments.IntegerArgumentType.integer())
                            .executes(TwgCommand::probe))))
                .then(Commands.literal("pregen")
                    .then(Commands.literal("info")
                        .executes(ctx -> pregenInfo(ctx, PregenAdvisor.DEFAULT_RADIUS_BLOCKS))
                        .then(Commands.argument("radius",
                                com.mojang.brigadier.arguments.IntegerArgumentType.integer(16))
                            .executes(ctx -> pregenInfo(ctx,
                                com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(
                                    ctx, "radius"))))))
        );
    }

    // ---------------------------------------------------------------- status

    private static int status(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        ServerLevel overworld = server.overworld();
        TwgSpec spec = TwgSpec.get();
        TwgSpec.Contract contract = spec.contract;
        List<String> lines = new ArrayList<>();

        lines.add("Time WorldGen status (spec schema " + spec.schema + ", " + spec.kernel + ")");
        lines.add("contract: min_y=" + contract.minY + " height=" + contract.height
            + " logical_height=" + contract.logicalHeight
            + " sea_level=" + contract.seaLevel + " top_y=" + contract.topY);
        boolean contractMatch = overworld.getMinY() == contract.minY
            && overworld.getHeight() == contract.height
            && overworld.getLogicalHeight() == contract.logicalHeight;
        lines.add("live: min_y=" + overworld.getMinY() + " height=" + overworld.getHeight()
            + " logical_height=" + overworld.getLogicalHeight()
            + " seed=" + overworld.getSeed()
            + (contractMatch ? "  [contract OK]" : "  [CONTRACT MISMATCH]"));

        try {
            DataPin.Result pin = DataPin.verify(DataPin.shippedDataFiles(), spec.manifest);
            lines.add("data pin: " + (pin.ok() ? "OK, " : "FAILED, ") + pin.describe());
        } catch (RuntimeException ex) {
            lines.add("data pin: FAILED (" + ex.getMessage() + ")");
        }

        if (spec.goldenPinned()) {
            TwgSpec.Golden golden = spec.golden;
            boolean seedMatch = golden.seed == overworld.getSeed();
            lines.add("golden: " + golden.points.size() + " point(s), seed=" + golden.seed
                + ", epsilon=" + golden.epsilon
                + (seedMatch ? "" : "  [SEED MISMATCH — run /twg golden on the pinned world]"));
        } else {
            lines.add("golden: not pinned (run /twg pin)");
        }
        if (spec.peakPinned()) {
            lines.add("peak: heightmap=" + spec.peak.heightmap
                + " at chunk (" + spec.peak.chunkX + ", " + spec.peak.chunkZ + "),"
                + " from " + spec.peak.chunks + " chunk(s)");
        } else {
            lines.add("peak: not pinned (run /twg pin after pregen)");
        }
        lines.add("heightmap bits: " + PeakScanner.bitsPerEntry(PeakScanner.HEIGHT)
            + " per entry (world height " + PeakScanner.HEIGHT + ", min_y "
            + PeakScanner.MIN_Y + ")");

        Path worldDir = server.getWorldPath(LevelResource.ROOT);
        Path overworldDir = WorldStorage.overworldDir(worldDir);
        RegionIndex.Summary onDisk = RegionIndex.scan(overworldDir);
        lines.add("pregen: " + onDisk.regionFiles() + " region file(s), "
            + onDisk.chunks() + " chunk(s), ~" + PregenAdvisor.humanBytes(onDisk.bytes())
            + " (radius seen ~" + onDisk.radiusBlocks() + " blocks)"
            + " | disk free " + PregenAdvisor.humanBytes(freeBytes(worldDir)));

        source.sendSuccess(() -> Component.literal(String.join("\n", lines)), false);
        return 1;
    }

    // ---------------------------------------------------------------- verify

    private static int verify(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        TwgSpec spec = TwgSpec.get();
        boolean dataOk = false;
        if (!spec.manifestPinned()) {
            source.sendFailure(Component.literal(
                "data pin: spec has no manifest — run tools/gen_datapin.py"));
        } else {
            try {
                DataPin.Result result = DataPin.verify(DataPin.shippedDataFiles(), spec.manifest);
                dataOk = result.ok();
                source.sendSuccess(() -> Component.literal(result.describe()), false);
            } catch (RuntimeException ex) {
                source.sendFailure(Component.literal("data pin: FAILED (" + ex.getMessage() + ")"));
            }
        }
        boolean pinOk = reportWorldPin(source, spec);
        return dataOk && pinOk ? 1 : 0;
    }

    /**
     * Prints the world pin against the mod's current digests. A terrain
     * mismatch returns false (the next boot will be blocked); a pending
     * content auto-update stays green because the boot accepts it.
     */
    private static boolean reportWorldPin(CommandSourceStack source, TwgSpec spec) {
        MinecraftServer server = source.getServer();
        WorldPin.Pin pin;
        try {
            pin = WorldPin.read(WorldPin.pinFile(server));
        } catch (IllegalStateException e) {
            source.sendFailure(Component.literal("world pin: " + e.getMessage()));
            return false;
        }
        if (pin == null) {
            source.sendSuccess(() -> Component.literal(
                "world pin: not created yet (created on the next server start)"), false);
            return true;
        }
        java.util.Map<String, String> shipped = DataPin.shippedDataFiles();
        String terrain = WorldPin.digestOf(shipped, false);
        String content = WorldPin.digestOf(shipped, true);
        String pinInfo = "world pin: " + pin.label
            + " terrain=" + abbrev(pin.terrainDigest)
            + " content=" + abbrev(pin.contentDigest)
            + " seed=" + pin.seed + " created=" + pin.createdAt;
        source.sendSuccess(() -> Component.literal(pinInfo), false);
        boolean ok;
        if (!terrain.equals(pin.terrainDigest)) {
            source.sendFailure(Component.literal(
                "world pin vs mod: TERRAIN MISMATCH (next boot will be blocked —"
                    + " roll back the twg.jar or deliver a new world)"));
            ok = false;
        } else if (!content.equals(pin.contentDigest)) {
            source.sendSuccess(() -> Component.literal(
                "world pin vs mod: content update pending — accepted automatically"
                    + " on next boot (terrain unchanged)"), false);
            ok = true;
        } else {
            source.sendSuccess(() -> Component.literal(
                "world pin vs mod: MATCH (terrain+content unified)"), false);
            ok = true;
        }
        if (!pin.history.isEmpty()) {
            WorldPin.HistoryEntry last = pin.history.get(pin.history.size() - 1);
            String history = "world pin history: " + pin.history.size()
                + " entr" + (pin.history.size() == 1 ? "y" : "ies") + ", last: "
                + last.at + " " + last.reason;
            source.sendSuccess(() -> Component.literal(history), false);
        }
        return ok;
    }

    private static String abbrev(String sha256) {
        return sha256.length() <= 12 ? sha256 : sha256.substring(0, 12);
    }

    // ------------------------------------------------------------------- pin

    private static int pin(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        ServerLevel overworld = server.overworld();
        TwgSpec spec = TwgSpec.get();

        // golden column: fixed coordinates, live heights, current seed
        int epsilon = spec.golden != null ? spec.golden.epsilon : 0;
        List<TwgSpec.Point> points = new ArrayList<>();
        for (int[] coord : GOLDEN_COORDS) {
            // getHeight returns min_y for chunks that do not exist yet —
            // force generation first or the pin records garbage (-128).
            overworld.getChunk(coord[0] >> 4, coord[1] >> 4);
            int y = overworld.getHeight(Heightmap.Types.WORLD_SURFACE, coord[0], coord[1]);
            points.add(new TwgSpec.Point(coord[0], coord[1], y));
        }
        TwgSpec.Golden golden =
            new TwgSpec.Golden(overworld.getSeed(), epsilon, points);

        // peak pin: highest WORLD_SURFACE value in the chunks saved on disk
        Path worldDir = server.getWorldPath(LevelResource.ROOT);
        Path overworldDir = WorldStorage.overworldDir(worldDir);
        RegionPeakScan.Result scan = RegionPeakScan.scan(overworldDir, Integer.MIN_VALUE);
        if (scan.isEmpty()) {
            source.sendFailure(Component.literal(
                "pin FAILED: no saved chunks with heightmaps under " + overworldDir
                    + " — pregen first (/twg pregen info)"));
            return 0;
        }
        TwgSpec.Peak peak = new TwgSpec.Peak(
            scan.peakWorldSurface(), scan.peakChunkX(), scan.peakChunkZ(), scan.chunks());

        TwgSpec updated = spec.withGolden(golden).withPeak(peak);

        Path gameDir = FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize();
        Path repoSpec = TwgSpec.repoSpecPath(gameDir);
        Path target = Files.isRegularFile(repoSpec) ? repoSpec
            : gameDir.resolve("twg-spec-world.json");
        try {
            TwgSpec.write(target, updated);
        } catch (Exception e) {
            source.sendFailure(Component.literal("pin FAILED: cannot write " + target
                + " (" + e.getMessage() + ")"));
            return 0;
        }

        List<String> lines = new ArrayList<>();
        lines.add("pinned " + points.size() + " golden point(s) for seed "
            + golden.seed + " (epsilon " + epsilon + ")");
        lines.add("pinned peak heightmap " + peak.heightmap + " at chunk ("
            + peak.chunkX + ", " + peak.chunkZ + ") from " + peak.chunks + " chunk(s)");
        lines.add("wrote " + target + " — commit spec/world.json to lock it");
        source.sendSuccess(() -> Component.literal(String.join("\n", lines)), false);
        return 1;
    }

    // ---------------------------------------------------------------- golden

    private static int golden(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        ServerLevel overworld = source.getServer().overworld();
        TwgSpec spec = TwgSpec.get();
        if (!spec.goldenPinned()) {
            source.sendFailure(Component.literal(
                "golden: not pinned yet — run /twg pin on the control-seed world"));
            return 0;
        }
        TwgSpec.Golden golden = spec.golden;
        if (golden.seed != overworld.getSeed()) {
            source.sendFailure(Component.literal(
                "golden: world seed " + overworld.getSeed() + " != pinned seed "
                    + golden.seed + " — golden columns are pinned to one control seed"));
            return 0;
        }

        List<String> mismatches = new ArrayList<>();
        for (TwgSpec.Point point : golden.points) {
            overworld.getChunk(point.x >> 4, point.z >> 4);
            int live = overworld.getHeight(Heightmap.Types.WORLD_SURFACE, point.x, point.z);
            int delta = Math.abs(live - point.y);
            if (delta > golden.epsilon) {
                mismatches.add("(" + point.x + ", " + point.z + "): pinned y=" + point.y
                    + ", live y=" + live + ", delta=" + delta);
            }
        }

        List<String> lines = new ArrayList<>();
        lines.add("golden: " + golden.points.size() + " point(s), seed " + golden.seed
            + ", epsilon " + golden.epsilon);
        if (mismatches.isEmpty()) {
            lines.add("result: PASS — all heights within epsilon"
                + " (world shape unchanged since pin)");
            source.sendSuccess(() -> Component.literal(String.join("\n", lines)), false);
            return 1;
        }
        lines.add("result: FAIL — " + mismatches.size() + "/" + golden.points.size()
            + " point(s) moved:");
        lines.addAll(mismatches);
        source.sendFailure(Component.literal(String.join("\n", lines)));
        return 0;
    }

    // ------------------------------------------------------------- peakcheck

    private static int peakcheck(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        TwgSpec spec = TwgSpec.get();
        if (!spec.peakPinned()) {
            source.sendFailure(Component.literal(
                "peakcheck: no peak pinned — run /twg pin after pregen"));
            return 0;
        }

        Path worldDir = server.getWorldPath(LevelResource.ROOT);
        Path overworldDir = WorldStorage.overworldDir(worldDir);
        RegionPeakScan.Result result =
            RegionPeakScan.scan(overworldDir, spec.peak.heightmap);

        List<String> lines = new ArrayList<>();
        lines.add("Time WorldGen peakcheck (heightmaps decoded from saved chunks)");
        lines.add("heightmap bits: " + PeakScanner.bitsPerEntry(PeakScanner.HEIGHT)
            + " per entry (world height " + PeakScanner.HEIGHT + ")");
        lines.add("scanned: " + result.regionFiles() + " region file(s), "
            + result.chunks() + " chunk(s)");
        if (result.isEmpty()) {
            lines.add("FAIL: no saved chunks with heightmaps under " + overworldDir);
            source.sendFailure(Component.literal(String.join("\n", lines)));
            return 0;
        }
        lines.add("peak WORLD_SURFACE: " + result.peakWorldSurface()
            + " at chunk (" + result.peakChunkX() + ", " + result.peakChunkZ() + ")");
        lines.add("chunks at the pinned peak: " + result.chunksAtPeak());
        lines.add("pinned peak: " + spec.peak.heightmap);

        boolean ok = true;
        if (result.peakWorldSurface() > spec.peak.heightmap) {
            lines.add("FAIL: saved terrain exceeds the pinned peak ("
                + result.peakWorldSurface() + " > " + spec.peak.heightmap + ")");
            ok = false;
        }
        if (result.peakWorldSurface() == Integer.MIN_VALUE) {
            lines.add("FAIL: no chunk carried a WORLD_SURFACE heightmap");
            ok = false;
        }
        if (result.peakWorldSurface() < spec.peak.heightmap) {
            lines.add("WARN: saved terrain has not reached the pinned peak yet"
                + " — generate closer to chunk (" + spec.peak.chunkX + ", "
                + spec.peak.chunkZ + ")");
        }
        lines.add(ok ? "result: OK" : "result: FAILED");
        if (ok) {
            source.sendSuccess(() -> Component.literal(String.join("\n", lines)), false);
            return 1;
        }
        source.sendFailure(Component.literal(String.join("\n", lines)));
        return 0;
    }

    // ------------------------------------------------------------ pregen info

    private static int pregenInfo(CommandContext<CommandSourceStack> ctx, int radiusBlocks) {
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        Path worldDir = server.getWorldPath(LevelResource.ROOT);
        Path overworldDir = WorldStorage.overworldDir(worldDir);
        RegionIndex.Summary onDisk = RegionIndex.scan(overworldDir);

        long total = PregenAdvisor.squareChunks(radiusBlocks);
        long remaining = PregenAdvisor.remainingChunks(total, onDisk.chunks());

        List<String> lines = new ArrayList<>();
        lines.add("pregen info (radius " + radiusBlocks + " blocks, square)");
        lines.add("on disk: " + onDisk.regionFiles() + " region file(s), "
            + onDisk.chunks() + " chunk(s), ~" + PregenAdvisor.humanBytes(onDisk.bytes())
            + " (radius seen ~" + onDisk.radiusBlocks() + " blocks)");
        lines.add("target: " + total + " chunk(s), remaining ~" + remaining
            + " (" + PregenAdvisor.humanBytes(PregenAdvisor.estimateBytesLow(remaining))
            + " – " + PregenAdvisor.humanBytes(PregenAdvisor.estimateBytesHigh(remaining)) + ")");
        lines.add("disk free: " + PregenAdvisor.humanBytes(freeBytes(worldDir)));
        lines.add("run Chunky:");
        lines.addAll(PregenAdvisor.chunkyCommands("minecraft:overworld", 0, 0, radiusBlocks, true));
        lines.add("watch: " + String.join(" ", PregenAdvisor.chunkyControlCommands()));
        lines.add(PregenAdvisor.msptAdvice(45.0));
        source.sendSuccess(() -> Component.literal(String.join("\n", lines)), false);
        return 1;
    }

    // ----------------------------------------------------------------- probe

    private static final Set<String> SOIL_IDS = Set.of(
        "minecraft:dirt", "minecraft:grass_block", "minecraft:coarse_dirt",
        "minecraft:podzol", "minecraft:mycelium", "minecraft:mud",
        "minecraft:sand", "minecraft:red_sand", "minecraft:gravel",
        "minecraft:rooted_dirt", "minecraft:moss_block", "minecraft:snow_block",
        "minecraft:calcite", "minecraft:terracotta", "minecraft:white_terracotta",
        "minecraft:orange_terracotta", "minecraft:red_sandstone",
        "minecraft:sandstone", "minecraft:packed_ice", "minecraft:ice",
        "minecraft:snow", "minecraft:powder_snow");
    private static final Set<String> STONE_IDS = Set.of(
        "minecraft:stone", "minecraft:deepslate", "minecraft:andesite",
        "minecraft:diorite", "minecraft:granite", "minecraft:tuff",
        "minecraft:calcite");

    /**
     * Diagnosis probe (plan P0): dumps everything the surface-rule decision
     * depends on at one column — biome, geology heights, the top blocks, the
     * engine's own {@code preliminary_surface} value, a density profile around
     * the crossing, and whether {@code above_preliminary_surface} holds.
     */
    private static int probe(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        int x = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "x");
        int z = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "z");
        ServerLevel overworld = server.overworld();
        List<String> lines = new ArrayList<>();
        lines.add("probe " + x + ", " + z + " (seed " + overworld.getSeed() + ")");

        ChunkGenerator generator = overworld.getChunkSource().getGenerator();
        if (!(generator instanceof NoiseBasedChunkGenerator noiseGenerator)) {
            source.sendFailure(Component.literal("probe: not a noise generator"));
            return 0;
        }
        NoiseGeneratorSettings settings = noiseGenerator.generatorSettings().value();

        // force the column's chunk: getHeight/getBiome answer with defaults
        // (min_y / wrong biome) for chunks that do not exist yet
        overworld.getChunk(x >> 4, z >> 4);

        // geology heights + top blocks (from OCEAN_FLOOR_WG = solid top)
        int worldSurface = overworld.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
        int ground = overworld.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);

        // biome at the surface (biomes can vary with Y via the depth climate)
        String biome = overworld.getBiome(
                new BlockPos(x, Math.max(ground - 1, overworld.getMinY()), z))
            .unwrapKey().map(key -> key.identifier().toString()).orElse("?");
        StringBuilder blocks = new StringBuilder();
        int soil = 0;
        boolean stoneSeen = false;
        for (int y = ground - 1; y > ground - 17 && y >= overworld.getMinY(); y--) {
            BlockState state = overworld.getBlockState(new BlockPos(x, y, z));
            String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
            blocks.append(id).append(' ');
            if (!stoneSeen) {
                if (SOIL_IDS.contains(id)) {
                    soil++;
                } else if (STONE_IDS.contains(id)) {
                    stoneSeen = true;
                }
            }
        }

        // engine-evaluated density functions (same RandomState as worldgen)
        RandomState randomState = RandomState.create(
            server.registryAccess().lookupOrThrow(Registries.NOISE),
            overworld.getSeed(), settings);
        DensitySamplerSet samplers =
            randomState.samplersWithContext(SamplerContext.EMPTY_UNCACHED);

        DensityFunction preliminary = server.registryAccess()
            .lookupOrThrow(Registries.DENSITY_FUNCTION)
            .getOptional(Identifier.withDefaultNamespace(
                "overworld/preliminary_surface_level")).orElse(null);
        float prelimValue = Float.NaN;
        if (preliminary != null) {
            prelimValue = samplers.sampleValue(preliminary, x, 0, z);
            lines.add("preliminary_surface (engine): " + prelimValue);
            if (preliminary instanceof FindTopSurfaceFunction top) {
                StringBuilder profile = new StringBuilder();
                int center = Math.round(prelimValue);
                for (int dy = 16; dy >= -16; dy -= 8) {
                    int y = center + dy;
                    float d = samplers.sampleValue(top.density(), x, y, z);
                    profile.append("D(").append(y).append(")=")
                        .append(String.format(java.util.Locale.ROOT, "%.5f", d))
                        .append(' ');
                }
                lines.add("density profile: " + profile);
                lines.add("find_top_surface: cell=" + top.cellHeight()
                    + " lower=" + top.lowerBound()
                    + " upper_sampled=" + samplers.sampleValue(top.upperBound(), x, 0, z));
            }
        } else {
            lines.add("preliminary_surface: NOT FOUND in registry");
        }
        float chunkSurface = samplers.sampleValue(
            settings.noiseRouter().chunkSurfaceLevel(), x, 0, z);
        float depth64 = samplers.sampleValue(
            settings.noiseRouter().depth(), x, 64, z);
        float finalAtGround = samplers.sampleValue(
            settings.noiseRouter().finalDensity(), x, ground - 1, z);
        lines.add(String.format(java.util.Locale.ROOT,
            "chunk_surface_level=%.3f depth@64=%.5f final_density@%d=%.5f",
            chunkSurface, depth64, ground - 1, finalAtGround));
        lines.add("above_preliminary_surface(ground-1=" + (ground - 1)
            + " > prelim): " + ((ground - 1) > prelimValue));
        lines.add("world_surface=" + worldSurface + " ground=" + ground
            + " sea_level=" + settings.seaLevel());
        lines.add("biome=" + biome);
        lines.add("blocks top->down: " + blocks + "| soil depth=" + soil);

        source.sendSuccess(() -> Component.literal(String.join("\n", lines)), false);
        return 1;
    }

    private static long freeBytes(Path dir) {
        try {
            return Files.getFileStore(dir).getUnallocatedSpace();
        } catch (Exception e) {
            return 0L;
        }
    }
}
