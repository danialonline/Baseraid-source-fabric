package dev.baseraid;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;

/** Read-only 6-row chest that mirrors the target's inventory; clicking an item transfers it. */
public final class InterrogationMenu extends ChestMenu {
    final BaseRaidMod.Session session;

    public InterrogationMenu(int id, Inventory playerInv, Container container, BaseRaidMod.Session session) {
        super(MenuType.GENERIC_9x6, id, playerInv, container, 6);
        this.session = session;
    }

    @Override
    public void clicked(int slotId, int button, ClickType type, Player player) {
        // Never call super: nothing may be moved by vanilla logic.
        if (slotId >= 0 && slotId <= 40 && type == ClickType.PICKUP && player instanceof ServerPlayer sp) {
            BaseRaidMod.transfer(session, sp, slotId);
        }
        this.sendAllDataToRemote();
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        return ItemStack.EMPTY;
    }

    @Override
    public void removed(Player player) {
        super.removed(player);
        BaseRaidMod.end(session, false);
    }
}
