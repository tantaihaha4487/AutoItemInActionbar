package net.thanachot.autoItemInActionbar.listener;

import net.thanachot.autoItemInActionbar.finder.FoundItem;
import net.thanachot.autoItemInActionbar.manager.CommonRefillHandler;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Regression tests for issue #2: the drop refill must only follow the final, uncancelled outcome
 * of {@link PlayerDropItemEvent}, so drop-confirmation plugins (HIGH) and other plugins (HIGHEST)
 * can cancel a drop without AutoItemInActionbar refilling the hand.
 *
 * Dispatch mirrors Bukkit's SimplePluginManager#fireEvent: listeners are built from the real
 * {@link EventHandler} metadata, ordered by {@link EventPriority} and invoked through
 * {@link RegisteredListener#callEvent}, which applies ignoreCancelled.
 */
class PlayerListenerDropPriorityTest {

    private final Plugin plugin = mock(Plugin.class);
    private final List<Runnable> scheduled = new ArrayList<>();
    private final RecordingRefillHandler refillHandler = new RecordingRefillHandler();
    private PlayerListener listener;

    private Player player;
    private PlayerInventory inventory;

    /** Records refill-success callbacks instead of the real action bar/sound feedback (needs a live server). */
    private static final class RecordingRefillHandler extends CommonRefillHandler {
        final List<Player> players = new ArrayList<>();
        final List<FoundItem> foundItems = new ArrayList<>();
        final List<ItemStack> triggerItems = new ArrayList<>();

        @Override
        protected void onRefillSuccess(Player player, FoundItem foundItem, ItemStack triggerItem) {
            players.add(player);
            foundItems.add(foundItem);
            triggerItems.add(triggerItem);
        }

        int callbacks() {
            return players.size();
        }
    }

    @BeforeEach
    void setUp() {
        listener = new PlayerListener(null) {
            @Override
            void scheduleDropRefill(Runnable task) {
                scheduled.add(task);
            }
        };
        listener.commonRefillHandler = refillHandler;

        inventory = mock(PlayerInventory.class);
        player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getInventory()).thenReturn(inventory);
        when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(player.isSneaking()).thenReturn(false);
        when(inventory.getHeldItemSlot()).thenReturn(0);
    }

    @Test
    void dropHandlerIsMonitorAndIgnoresCancelled() throws NoSuchMethodException {
        EventHandler handler = dropMethod().getAnnotation(EventHandler.class);
        assertNotNull(handler);
        assertEquals(EventPriority.MONITOR, handler.priority());
        assertTrue(handler.ignoreCancelled());
    }

    @Test
    void qdropFirstCancelThenConfirmedSecondDropSchedulesExactlyOneRefill() throws Exception {
        Listener qdrop = new Listener() {
        };
        int[] attempts = {0};
        RegisteredListener qdropHigh = new RegisteredListener(qdrop, (l, e) -> {
            // QDropConfirm-like: cancel first protected drop, allow the same-item confirmation.
            if (attempts[0]++ == 0) ((PlayerDropItemEvent) e).setCancelled(true);
        }, EventPriority.HIGH, plugin, false);

        PlayerDropItemEvent first = dropEvent(stack(Material.STONE, 1));
        dispatch(first, qdropHigh);
        assertTrue(first.isCancelled());
        assertTrue(scheduled.isEmpty(), "cancelled first drop must not schedule a refill");

        PlayerDropItemEvent second = dropEvent(stack(Material.STONE, 1));
        dispatch(second, qdropHigh);
        assertFalse(second.isCancelled());
        assertEquals(1, scheduled.size(), "confirmed drop must schedule exactly one deferred refill");
    }

    @Test
    void highestThirdPartyCancellationSchedulesNothing() throws Exception {
        RegisteredListener highest = new RegisteredListener(new Listener() {
        }, (l, e) -> ((PlayerDropItemEvent) e).setCancelled(true), EventPriority.HIGHEST, plugin, false);

        PlayerDropItemEvent event = dropEvent(stack(Material.STONE, 1));
        dispatch(event, highest);

        assertTrue(event.isCancelled());
        assertTrue(scheduled.isEmpty());
    }

    @Test
    void cancelledDropWithEmptyOrChangedHandDoesNotTouchInventoryOrFeedback() throws Exception {
        RegisteredListener canceller = new RegisteredListener(new Listener() {
        }, (l, e) -> ((PlayerDropItemEvent) e).setCancelled(true), EventPriority.HIGH, plugin, false);
        ItemStack source = stack(Material.STONE, 16);

        // Empty selected hand.
        ItemStack air = stack(Material.AIR, 0);
        when(inventory.getItemInMainHand()).thenReturn(air);
        when(inventory.getContents()).thenReturn(new ItemStack[]{air, null, source});
        dispatch(dropEvent(stack(Material.STONE, 1)), canceller);

        // Changed selected hand (different item now held).
        ItemStack dirt = stack(Material.DIRT, 5);
        when(inventory.getItemInMainHand()).thenReturn(dirt);
        when(inventory.getContents()).thenReturn(new ItemStack[]{dirt, null, source});
        dispatch(dropEvent(stack(Material.STONE, 1)), canceller);

        assertTrue(scheduled.isEmpty());
        scheduled.forEach(Runnable::run);
        verify(inventory, never()).setItem(anyInt(), any());
        verify(inventory, never()).setItemInOffHand(any());
        verify(player, never()).sendActionBar(any(net.kyori.adventure.text.Component.class));
        assertEquals(0, refillHandler.callbacks());
    }

    @Test
    void successfulDropRefillsEmptyHandFromMatchingStackOnce() throws Exception {
        ItemStack air = stack(Material.AIR, 0);
        AtomicInteger refillAmount = new AtomicInteger(0);
        AtomicInteger sourceAmount = new AtomicInteger(16);
        ItemStack refill = mutableStack(Material.STONE, refillAmount);
        ItemStack source = mutableStack(Material.STONE, sourceAmount);
        when(source.getMaxStackSize()).thenReturn(64);
        when(source.clone()).thenReturn(refill);
        when(inventory.getItemInMainHand()).thenReturn(air);
        when(inventory.getContents()).thenReturn(new ItemStack[]{air, null, source});

        ItemStack trigger = stack(Material.STONE, 1);
        PlayerDropItemEvent event = dropEvent(trigger);
        dispatch(event);
        assertFalse(event.isCancelled());
        assertEquals(1, scheduled.size());
        scheduled.forEach(Runnable::run);

        assertEquals(16, refillAmount.get(), "refill stack must carry the full matching amount");
        assertEquals(0, sourceAmount.get(), "source stack must be drained");
        verify(refill, times(1)).setAmount(16);
        verify(source, times(1)).setAmount(0);
        verify(inventory, times(1)).setItem(0, refill);
        verify(inventory, times(1)).setItem(eq(2), isNull());
        verify(inventory, times(2)).setItem(anyInt(), any());

        assertEquals(1, refillHandler.callbacks());
        assertSame(player, refillHandler.players.get(0));
        assertEquals(2, refillHandler.foundItems.get(0).getFoundSlot());
        assertSame(source, refillHandler.foundItems.get(0).getItemStack());
        assertSame(trigger, refillHandler.triggerItems.get(0));
    }

    @Test
    void successfulDropDoesNotRefillWhenHandStillOccupied() throws Exception {
        ItemStack stillHeld = stack(Material.STONE, 3);
        ItemStack source = stack(Material.STONE, 16);
        when(inventory.getItemInMainHand()).thenReturn(stillHeld);
        when(inventory.getContents()).thenReturn(new ItemStack[]{stillHeld, null, source});

        dispatch(dropEvent(stack(Material.STONE, 1)));
        assertEquals(1, scheduled.size());
        scheduled.forEach(Runnable::run);

        verify(inventory, never()).setItem(anyInt(), any());
        verify(player, never()).sendActionBar(any(net.kyori.adventure.text.Component.class));
        assertEquals(0, refillHandler.callbacks());
    }

    // --- fixtures ---

    private static ItemStack mutableStack(Material type, AtomicInteger amount) {
        ItemStack stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(type);
        when(stack.getAmount()).thenAnswer(inv -> amount.get());
        doAnswer(inv -> {
            amount.set(inv.getArgument(0));
            return null;
        }).when(stack).setAmount(anyInt());
        return stack;
    }

    private static Method dropMethod() throws NoSuchMethodException {
        return PlayerListener.class.getMethod("PlayerDrop", PlayerDropItemEvent.class);
    }

    private static ItemStack stack(Material type, int amount) {
        ItemStack stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(type);
        when(stack.getAmount()).thenReturn(amount);
        when(stack.clone()).thenReturn(stack);
        return stack;
    }

    private PlayerDropItemEvent dropEvent(ItemStack dropped) {
        Item item = mock(Item.class);
        when(item.getItemStack()).thenReturn(dropped);
        return new PlayerDropItemEvent(player, item);
    }

    /** Builds the plugin's RegisteredListener from its real @EventHandler metadata. */
    private RegisteredListener pluginDropListener() throws NoSuchMethodException {
        Method method = dropMethod();
        EventHandler handler = method.getAnnotation(EventHandler.class);
        EventExecutor executor = (l, e) -> {
            if (!(e instanceof PlayerDropItemEvent)) return;
            try {
                method.invoke(l, e);
            } catch (IllegalAccessException | InvocationTargetException ex) {
                throw new AssertionError(ex);
            }
        };
        return new RegisteredListener(listener, executor, handler.priority(), plugin, handler.ignoreCancelled());
    }

    /** Fires the event in priority order (LOWEST..MONITOR), like SimplePluginManager#fireEvent. */
    private void dispatch(Event event, RegisteredListener... others) throws Exception {
        List<RegisteredListener> listeners = new ArrayList<>(List.of(others));
        listeners.add(pluginDropListener());
        listeners.sort(Comparator.comparingInt(r -> r.getPriority().ordinal()));
        for (RegisteredListener registration : listeners) {
            registration.callEvent(event);
        }
    }
}
