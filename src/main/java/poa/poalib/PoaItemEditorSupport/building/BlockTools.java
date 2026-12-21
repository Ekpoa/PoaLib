package poa.poalib.PoaItemEditorSupport.building;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.BlockItemStateProperties;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.PotDecorations;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static poa.poalib.PoaItemEditorSupport.building.BlockProperties.*;

/** Authoritative world operations. Call exclusively on the integrated or Paper server thread. */
public final class BlockTools {
    // Lists of existing shape and on-place callbacks must not run during quiet edits.
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;
    private static final int NORMAL = Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS;

    private BlockTools() {}

    public static boolean canTinker(BlockState state, ItemStack stack, net.minecraft.world.phys.BlockHitResult hit) {
        var point = TinkerRules.Point.at(hit);
        return TinkerRules.potPattern(state, stack, point) || TinkerRules.resolve(state, stack, point) != state;
    }

    public static String execute(ServerPlayer player, BuildingAction action) {
        if (!player.hasInfiniteMaterials()) throw new IllegalStateException("Creative mode is required");
        var level = (ServerLevel) player.level();
        var pos = action.hit().getBlockPos();
        requirePosition(level, pos);
        var location = action.hit().getLocation();
        double distance = Math.min(64, player.blockInteractionRange() + 1.5);
        if (!Double.isFinite(location.x) || !Double.isFinite(location.y) || !Double.isFinite(location.z)
                || player.getEyePosition().distanceToSqr(location) > distance * distance)
            throw new IllegalArgumentException("Block is outside your editing reach");
        var current = level.getBlockState(pos);
        if (!id(current).equals(action.clickedBlock())) throw new IllegalStateException("Target changed; try again");
        ItemStack stack = player.getItemInHand(action.hand());
        if (action.kind() != BuildingAction.Kind.BREAK && !itemId(stack).equals(action.heldItem()))
            throw new IllegalStateException("Held item changed; try again");
        return switch (action.kind()) {
            case PLACE -> place(level, player, stack, action);
            case BREAK -> {
                if (!action.quiet()) throw new IllegalArgumentException("No Updates is required for quiet breaking");
                yield remove(level, pos, current);
            }
            case TINKER -> {
                if (player.isShiftKeyDown()) throw new IllegalStateException("Tinker is bypassed while sneaking");
                yield tinker(level, pos, current, stack, TinkerRules.Point.at(action.hit()));
            }
        };
    }

    private static void requirePosition(ServerLevel level, BlockPos pos) {
        if (level.isOutsideBuildHeight(pos) || !level.getWorldBorder().isWithinBounds(pos)
                || !level.hasChunkAt(pos))
            throw new IllegalArgumentException("Block is outside the loaded build area");
    }

    private static String remove(ServerLevel level, BlockPos pos, BlockState current) {
        if (current.isAir()) return "No block";
        var replacement = current.getFluidState().createLegacyBlock();
        if (replacement == current) replacement = Blocks.AIR.defaultBlockState();
        if (!level.setBlock(pos, replacement, QUIET)) throw new IllegalStateException("Block could not be removed");
        return "Removed";
    }

    private static BlockState getPlacementState(BlockItem item, BlockPlaceContext context, boolean force) {
        Block selected = item.getBlock();
        BlockState base = selected.getStateForPlacement(context);
        // Items such as signs and torches have a separate wall block, not a property
        // on the standing state. Use the registry family and the actual clicked face.
        String name = path(selected.defaultBlockState());
        String wall = switch (name) {
            case "torch" -> "wall_torch";
            case "soul_torch" -> "soul_wall_torch";
            case "redstone_torch" -> "redstone_wall_torch";
            default -> name.endsWith("_hanging_sign") ? name.replace("_hanging_sign", "_wall_hanging_sign")
                    : name.endsWith("_sign") ? name.replace("_sign", "_wall_sign")
                    : name.endsWith("_banner") ? name.replace("_banner", "_wall_banner")
                    : name.endsWith("_head") ? name.replace("_head", "_wall_head")
                    : name.endsWith("_skull") ? name.replace("_skull", "_wall_skull")
                    : name.endsWith("_coral_fan") ? name.replace("_coral_fan", "_coral_wall_fan") : "";
        };
        if (!wall.isEmpty() && block(wall) != null) {
            var direction = context.getClickedFace();
            if (direction.getAxis().isHorizontal()) {
                var candidate = block(wall).getStateForPlacement(context);
                if (candidate == null && force)
                    candidate = set(block(wall).defaultBlockState(), "facing", direction.getName());
                if (candidate != null && (force || candidate.canSurvive(context.getLevel(), context.getClickedPos())))
                    return candidate;
            }
        }
        if (base != null) return base;
        if (!force) throw new IllegalArgumentException("This block cannot be placed here");
        // Some attached blocks return null if the supporting block is missing. Their
        // native default state is oriented from the hit instead of checking a support.
        BlockState fallback = selected.defaultBlockState();
        Direction face = context.getClickedFace();
        fallback = set(fallback, "facing", face.getName());
        if (has(fallback, "horizontal_facing")) fallback = set(fallback, "horizontal_facing", context.getHorizontalDirection().getOpposite().getName());
        if (has(fallback, "facing") && !get(fallback, "facing").equals(face.getName()))
            fallback = set(fallback, "facing", context.getHorizontalDirection().getOpposite().getName());
        fallback = set(fallback, "axis", face.getAxis().getName());
        if (has(fallback, "face"))
            fallback = set(fallback, "face", face == Direction.UP ? "floor" : face == Direction.DOWN ? "ceiling" : "wall");
        if (has(fallback, "hanging")) fallback = set(fallback, "hanging", Boolean.toString(face == Direction.DOWN));
        if (has(fallback, "waterlogged") && context.getLevel().getFluidState(context.getClickedPos()).isSourceOfType(net.minecraft.world.level.material.Fluids.WATER))
            fallback = set(fallback, "waterlogged", "true");
        return fallback;
    }

    private static String place(ServerLevel level, ServerPlayer player, ItemStack stack, BuildingAction action) {
        if (!action.force() && !action.quiet()) throw new IllegalArgumentException("A placement capability is required");
        if (!(stack.getItem() instanceof BlockItem item) || stack.isEmpty())
            throw new IllegalArgumentException("Hold a block to place");
        if (!stack.isItemEnabled(level.enabledFeatures())) throw new IllegalArgumentException("This block item is disabled");
        BlockPlaceContext context = new BlockPlaceContext(player, action.hand(), stack, action.hit());
        requirePosition(level, context.getClickedPos());
        var adapted = item.updatePlacementContext(context);
        if (adapted != null) context = adapted;
        else if (!action.force()) throw new IllegalArgumentException("This block cannot be placed here");
        BlockPos target = context.getClickedPos();
        requirePosition(level, target);
        // Force Place is not Replace Mode: the destination must still be vacant or replaceable.
        if (!context.canPlace()) throw new IllegalArgumentException("Destination is occupied");
        BlockState next = getPlacementState(item, context, action.force());
        if (!next.getBlock().isEnabled(level.enabledFeatures())) throw new IllegalArgumentException("Block is disabled");
        var properties = stack.getOrDefault(DataComponents.BLOCK_STATE, BlockItemStateProperties.EMPTY);
        if (!action.force() && (!next.canSurvive(level, target)
                || !level.isUnobstructed(next, target, CollisionContext.placementContext(player))))
            throw new IllegalArgumentException("This block cannot be placed here (enable Force Place to override)");
        next = properties.apply(next);
        var edits = new LinkedHashMap<BlockPos, BlockState>();
        edits.put(target, next);

        // Explicit half/part overrides on force-placed items are intentional single-half blocks.
        boolean singleHalf = action.force() && (properties.properties().containsKey("half") || properties.properties().containsKey("part"));
        if (!singleHalf) {
            if (get(next, "half").equals("lower") && has(next, "half")) {
                edits.put(target.above(), set(next, "half", "upper"));
            } else if (get(next, "part").equals("foot") && has(next, "facing")) {
                edits.put(target.relative(facing(next)), set(next, "part", "head"));
            }
        }
        for (var entry : edits.entrySet()) {
            BlockPos p = entry.getKey();
            requirePosition(level, p);
            if (!p.equals(target) && !level.getBlockState(p).canBeReplaced())
                throw new IllegalArgumentException("There is no space for the other half");
            if (!action.force() && !level.isUnobstructed(entry.getValue(), p, CollisionContext.placementContext(player)))
                throw new IllegalArgumentException("Placement intersects an entity");
        }
        if (edits.size() == 1 && level.getBlockState(target) == next) return "Block already has this state";
        var previous = capture(level, edits);
        try {
            // Put both halves in place before ordinary neighbouring shape notifications.
            int flags = action.quiet() || edits.size() > 1 ? QUIET : NORMAL;
            for (var entry : edits.entrySet()) {
                if (!level.setBlock(entry.getKey(), entry.getValue(), flags)
                        && level.getBlockState(entry.getKey()) != entry.getValue())
                    throw new IllegalStateException("Block could not be placed");
            }
            BlockEntity entity = level.getBlockEntity(target);
            if (entity != null) {
                BlockItem.updateCustomBlockEntityTag(level, player, target, stack);
                entity.applyComponentsFromItemStack(stack);
                markEntity(level, target, action.quiet());
            }
            if (!action.quiet() && edits.size() > 1) {
                for (var entry : edits.entrySet()) {
                    level.updateNeighborsAt(entry.getKey(), entry.getValue().getBlock());
                    entry.getValue().updateNeighbourShapes(level, entry.getKey(), Block.UPDATE_CLIENTS);
                }
            }
        } catch (RuntimeException failure) {
            restore(level, previous, failure);
            throw failure;
        }
        return "Placed";
    }

    private record PreviousBlock(BlockState state, BlockEntityType<?> type, CompoundTag data) {}

    private static Map<BlockPos, PreviousBlock> capture(ServerLevel level, Map<BlockPos, BlockState> edits) {
        var previous = new LinkedHashMap<BlockPos, PreviousBlock>();
        for (var pos : edits.keySet()) {
            var entity = level.getBlockEntity(pos);
            previous.put(pos, new PreviousBlock(level.getBlockState(pos), entity == null ? null : entity.getType(),
                    entity == null ? null : entity.saveWithoutMetadata(level.registryAccess())));
        }
        return previous;
    }

    private static void restore(ServerLevel level, Map<BlockPos, PreviousBlock> previous, RuntimeException failure) {
        for (var entry : previous.entrySet()) {
            try {
                var pos = entry.getKey();
                var old = entry.getValue();
                level.setBlock(pos, old.state(), QUIET);
                var entity = level.getBlockEntity(pos);
                if (old.data() != null && entity != null && entity.getType() == old.type()) {
                    entity.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), old.data()));
                    markEntity(level, pos, true);
                }
            } catch (RuntimeException rollbackError) {
                failure.addSuppressed(rollbackError);
            }
        }
    }

    private static Direction facing(BlockState state) {
        return Direction.valueOf(get(state, "facing").toUpperCase(java.util.Locale.ROOT));
    }

    private static String tinker(ServerLevel level, BlockPos pos, BlockState before, ItemStack held, TinkerRules.Point point) {
        if (TinkerRules.potPattern(before, held, point)) return pot(level, pos, held, point);
        var after = TinkerRules.resolve(before, held, point);
        if (after == before) throw new IllegalArgumentException("No Tinker interaction for this block and hit");
        if (!after.getBlock().isEnabled(level.enabledFeatures())) throw new IllegalArgumentException("Block type is disabled");
        Map<BlockPos, BlockState> edits = new LinkedHashMap<>();
        edits.put(pos, after);
        String beforeHalf = get(before, "half"), afterHalf = get(after, "half");
        if (beforeHalf.equals("upper") || beforeHalf.equals("lower")) {
            BlockPos otherPos = beforeHalf.equals("upper") ? pos.below() : pos.above();
            requirePosition(level, otherPos);
            BlockState other = level.getBlockState(otherPos);
            if (other.getBlock() == before.getBlock() && !get(other, "half").equals(beforeHalf)) {
                if (before.getBlock() == after.getBlock() && has(after, "open"))
                    edits.put(otherPos, set(other, "open", get(after, "open")));
                else if (!afterHalf.equals("upper") && !afterHalf.equals("lower"))
                    edits.put(otherPos, other.getFluidState().createLegacyBlock());
            }
        } else if (afterHalf.equals("lower") && !has(before, "half")) {
            requirePosition(level, pos.above());
            if (!level.getBlockState(pos.above()).canBeReplaced()) throw new IllegalArgumentException("The upper block is occupied");
            edits.put(pos.above(), set(after, "half", "upper"));
        }
        var previousBlocks = capture(level, edits);
        try {
            for (var entry : edits.entrySet()) {
                var target = entry.getKey();
                var previous = level.getBlockState(target);
                var oldEntity = level.getBlockEntity(target);
                // A related block variant can share a block entity type (brushable blocks).
                var saved = oldEntity != null && previous.getBlock() != entry.getValue().getBlock()
                        ? oldEntity.saveWithoutMetadata(level.registryAccess()) : null;
                if (!level.setBlock(target, entry.getValue(), QUIET)
                        && level.getBlockState(target) != entry.getValue())
                    throw new IllegalStateException("Block state could not be changed");
                var newEntity = level.getBlockEntity(target);
                if (saved != null && newEntity != null && newEntity.getType() == oldEntity.getType()) {
                    newEntity.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), saved));
                    markEntity(level, target, true);
                }
            }
        } catch (RuntimeException failure) {
            restore(level, previousBlocks, failure);
            throw failure;
        }
        return "Tinkered";
    }

    private static String pot(ServerLevel level, BlockPos pos, ItemStack held, TinkerRules.Point point) {
        if (!(level.getBlockEntity(pos) instanceof DecoratedPotBlockEntity pot))
            throw new IllegalStateException("Decorated pot no longer exists");
        var old = pot.getDecorations();
        Direction front = pot.getDirection();
        var value = Optional.of(held.getItem());
        Direction side = point.face();
        // The four sherd slots are local to the pot's facing, not world coordinates.
        var changed = new PotDecorations(side == front.getOpposite() ? value : old.back(),
                side == front.getCounterClockWise() ? value : old.left(),
                side == front.getClockWise() ? value : old.right(),
                side == front ? value : old.front());
        var registries = level.registryAccess();
        var saved = pot.saveWithoutMetadata(registries);
        saved.put("sherds", PotDecorations.CODEC.encodeStart(registries.createSerializationContext(NbtOps.INSTANCE), changed).getOrThrow());
        pot.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, registries, saved));
        markEntity(level, pos, true);
        return "Pot pattern changed";
    }

    private static void markEntity(ServerLevel level, BlockPos pos, boolean quiet) {
        var entity = level.getBlockEntity(pos);
        if (entity == null) return;
        if (quiet) level.getChunkAt(pos).markUnsaved();
        else entity.setChanged();
        var state = level.getBlockState(pos);
        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
    }
}
