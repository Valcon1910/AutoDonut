package com.autodonut.test;

import com.mojang.brigadier.arguments.LongArgumentType;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.Commands;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.core.registries.BuiltInRegistries;

/**
 * A stand-in for Donut SMP's auction house: /ah sell &lt;price&gt; opens a "Confirm Listing" chest
 * menu, and clicking Confirm sells whatever the player holds at that moment (the strictest case:
 * a client that let the held slot slip would sell the wrong item).
 */
public final class MockDonutServer implements ModInitializer {
	public static volatile String lastSoldItem;
	public static volatile long lastSoldPrice;
	public static volatile int sellCommands;
	/** Ask with a No / Yes dialog (like Donut's "Are you sure?") instead of a chest menu. */
	public static volatile boolean useDialog;
	/** Leave the confirm chest open after selling (the client has to close it). */
	public static volatile boolean keepMenuOpen;
	public static volatile String lastBoughtItem;
	public static volatile long lastBoughtPrice;
	public static volatile int listingClicks;

	/** Every sale as "item xcount $price", in order. */
	public static final java.util.List<String> SOLD = new java.util.concurrent.CopyOnWriteArrayList<>();
	/** Expired listing waiting in Your Items. */
	public static volatile boolean expiredWaiting;

	private static ItemStack named(net.minecraft.world.item.Item item, String name) {
		ItemStack s = new ItemStack(item);
		s.set(DataComponents.CUSTOM_NAME, Component.literal(name));
		return s;
	}

	private interface Click {
		void on(ServerPlayer player, int slot, SimpleContainer box);
	}

	private static void menu(ServerPlayer player, String title, SimpleContainer box, Click click) {
		player.openMenu(new SimpleMenuProvider((id, inv, p) -> new ChestMenu(MenuType.GENERIC_9x6, id, inv, box, 6) {
			@Override
			public void clicked(int slot, int button, ContainerInput input, Player who) {
				if (slot >= 0 && slot < 54) click.on((ServerPlayer) who, slot, box);
			}

			@Override
			public ItemStack quickMoveStack(Player who, int index) {
				return ItemStack.EMPTY;
			}
		}, Component.literal(title)));
	}

	/** The /ah home menu with its "Your Items" chest: 1 expired emerald, 1 running listing, 3 slots in all. */
	private static void openHome(ServerPlayer player) {
		SimpleContainer home = new SimpleContainer(54);
		home.setItem(49, named(Items.CHEST, "Your Items"));
		menu(player, "Auction Home", home, (p, slot, box) -> {
			if (slot != 49) return;
			SimpleContainer yours = new SimpleContainer(54);
			for (int i = 0; i < 45; i++) yours.setItem(i, named(i < 3 ? Items.STAINED_GLASS_PANE.gray() : Items.STAINED_GLASS_PANE.red(), " "));
			yours.setItem(0, listing(Items.COAL, 50));
			if (expiredWaiting) yours.setItem(1, named(Items.EMERALD, "Your item was not sold"));
			menu(p, "Your Items", yours, (p2, s2, box2) -> {
				if (s2 != 1 || !expiredWaiting) return;
				expiredWaiting = false;
				box2.setItem(1, named(Items.STAINED_GLASS_PANE.gray(), " "));
				p2.getInventory().add(new ItemStack(Items.EMERALD));
				p2.sendSystemMessage(Component.literal("You collected your item"));
			});
		});
	}

	private static ItemStack iron(String seller, int count, long price) {
		ItemStack s = listing(Items.IRON_INGOT, price);
		s.setCount(count);
		s.set(DataComponents.LORE, new net.minecraft.world.item.component.ItemLore(java.util.List.of(
				Component.literal("Price: $" + String.format("%,d", price)), Component.literal("Seller: " + seller))));
		return s;
	}

	/** Iron at 100, 110 and 120 each, a bait at 5, the player's own at 10, and the lowest (90) on page two. */
	private static void openMarket(ServerPlayer player) {
		SimpleContainer box = new SimpleContainer(54);
		box.setItem(0, iron("Bait", 1, 5));
		box.setItem(1, iron(player.getGameProfile().name(), 64, 640));
		box.setItem(2, iron("Anna", 64, 6400));
		box.setItem(3, iron("Ben", 32, 3520));
		box.setItem(4, iron("Cleo", 64, 7680));
		box.setItem(5, listing(Items.GOLD_INGOT, 1));
		box.setItem(53, named(Items.ARROW, "Next page"));
		menu(player, "Auction (Page 1)", box, (p, slot, b) -> {
			if (slot != 53) {
				listingClicks++;
				return;
			}
			b.clearContent();
			b.setItem(0, iron("Dora", 64, 5760));
		});
	}

	@Override
	public void onInitialize() {
		CommandRegistrationCallback.EVENT.register((dispatcher, ctx, env) -> dispatcher.register(Commands.literal("ah").executes(c -> {
					openHome(c.getSource().getPlayerOrException());
					return 1;
				})
				.then(Commands.literal("sell").then(Commands.argument("price", LongArgumentType.longArg(1)).executes(c -> {
					sellCommands++;
					ServerPlayer player = c.getSource().getPlayerOrException();
					long price = LongArgumentType.getLong(c, "price");
					if (useDialog) openDialog(player, price);
					else openConfirm(player, price);
					return 1;
				})))
				.then(Commands.literal("confirmbuy").then(Commands.argument("slot", com.mojang.brigadier.arguments.IntegerArgumentType.integer(0)).executes(c -> {
					buy(c.getSource().getPlayerOrException(), com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(c, "slot"));
					return 1;
				})))
				.then(Commands.argument("query", com.mojang.brigadier.arguments.StringArgumentType.greedyString()).executes(c -> {
					if (com.mojang.brigadier.arguments.StringArgumentType.getString(c, "query").startsWith("Iron")) openMarket(c.getSource().getPlayerOrException());
					else openAuctionHouse(c.getSource().getPlayerOrException());
					return 1;
				}))
				.then(Commands.literal("confirmsell").then(Commands.argument("price", LongArgumentType.longArg(1)).executes(c -> {
					sell(c.getSource().getPlayerOrException(), LongArgumentType.getLong(c, "price"));
					return 1;
				})))));
	}

	private static void openDialog(ServerPlayer player, long price) {
		var common = new net.minecraft.server.dialog.CommonDialogData(Component.literal("Are you sure you want to sell this?"),
				java.util.Optional.empty(), true, false, net.minecraft.server.dialog.DialogAction.CLOSE, java.util.List.of(), java.util.List.of());
		var yes = new net.minecraft.server.dialog.ActionButton(new net.minecraft.server.dialog.CommonButtonData(Component.literal("Yes"), 150),
				java.util.Optional.of(new net.minecraft.server.dialog.action.StaticAction(
						new net.minecraft.network.chat.ClickEvent.RunCommand("ah confirmsell " + price))));
		var no = new net.minecraft.server.dialog.ActionButton(new net.minecraft.server.dialog.CommonButtonData(Component.literal("No"), 150),
				java.util.Optional.empty());
		player.openDialog(net.minecraft.core.Holder.direct(new net.minecraft.server.dialog.ConfirmationDialog(common, yes, no)));
	}

	// ---- Auto Buy side: /ah <name> lists two diamonds (one over budget) and an emerald ----

	private static final SimpleContainer LISTINGS = new SimpleContainer(54);
	private static final long[] PRICES = new long[54];

	private static ItemStack listing(net.minecraft.world.item.Item item, long price) {
		ItemStack stack = new ItemStack(item);
		stack.set(DataComponents.LORE, new net.minecraft.world.item.component.ItemLore(java.util.List.of(
				Component.literal("Seller: SomePlayer"), Component.literal("Price: $" + String.format("%,d", price)))));
		return stack;
	}

	private static void openAuctionHouse(ServerPlayer player) {
		LISTINGS.clearContent();
		LISTINGS.setItem(10, listing(Items.DIAMOND, 5000));
		PRICES[10] = 5000;
		LISTINGS.setItem(12, listing(Items.DIAMOND, 900));
		PRICES[12] = 900;
		LISTINGS.setItem(14, listing(Items.EMERALD, 10));
		PRICES[14] = 10;
		player.openMenu(new SimpleMenuProvider((id, inv, p) -> new ChestMenu(MenuType.GENERIC_9x6, id, inv, LISTINGS, 6) {
			@Override
			public void clicked(int slot, int button, ContainerInput input, Player who) {
				if (slot < 0 || slot >= 54 || LISTINGS.getItem(slot).isEmpty()) return;
				listingClicks++;
				ServerPlayer sp = (ServerPlayer) who;
				if (useDialog) {
					var common = new net.minecraft.server.dialog.CommonDialogData(Component.literal("Are you sure you want to buy this?"),
							java.util.Optional.empty(), true, false, net.minecraft.server.dialog.DialogAction.CLOSE, java.util.List.of(), java.util.List.of());
					var yes = new net.minecraft.server.dialog.ActionButton(new net.minecraft.server.dialog.CommonButtonData(Component.literal("Yes"), 150),
							java.util.Optional.of(new net.minecraft.server.dialog.action.StaticAction(
									new net.minecraft.network.chat.ClickEvent.RunCommand("ah confirmbuy " + slot))));
					var no = new net.minecraft.server.dialog.ActionButton(new net.minecraft.server.dialog.CommonButtonData(Component.literal("No"), 150),
							java.util.Optional.empty());
					sp.openDialog(net.minecraft.core.Holder.direct(new net.minecraft.server.dialog.ConfirmationDialog(common, yes, no)));
				} else {
					int listingSlot = slot;
					SimpleContainer box = new SimpleContainer(27);
					ItemStack confirm = new ItemStack(Items.EMERALD_BLOCK);
					confirm.set(DataComponents.CUSTOM_NAME, Component.literal("Confirm Purchase"));
					box.setItem(13, LISTINGS.getItem(slot).copy());
					box.setItem(11, confirm);
					sp.openMenu(new SimpleMenuProvider((id2, inv2, p2) -> new ChestMenu(MenuType.GENERIC_9x3, id2, inv2, box, 3) {
						@Override
						public void clicked(int s2, int b2, ContainerInput in2, Player w2) {
							if (s2 == 11) {
								buy((ServerPlayer) w2, listingSlot);
								((ServerPlayer) w2).closeContainer();
							}
						}

						@Override
						public ItemStack quickMoveStack(Player w2, int i2) {
							return ItemStack.EMPTY;
						}
					}, Component.literal("Confirm Purchase")));
				}
			}

			@Override
			public ItemStack quickMoveStack(Player who, int index) {
				return ItemStack.EMPTY;
			}
		}, Component.literal("Auction House")));
	}

	private static void buy(ServerPlayer player, int slot) {
		ItemStack stack = LISTINGS.getItem(slot);
		if (stack.isEmpty()) {
			player.sendSystemMessage(Component.literal("This item was already sold!"));
			return;
		}
		lastBoughtItem = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
		lastBoughtPrice = PRICES[slot];
		ItemStack bought = new ItemStack(stack.getItem(), stack.getCount());
		LISTINGS.setItem(slot, ItemStack.EMPTY);
		boolean added = player.getInventory().add(bought);
		System.out.println("[MockDonut] gave diamond added=" + added + " server count=" + player.getInventory().countItem(Items.DIAMOND) + " containerMenu=" + player.containerMenu.getClass().getSimpleName());
		player.sendSystemMessage(Component.literal("You bought " + stack.getHoverName().getString() + " for $" + lastBoughtPrice + "!"));
	}

	private static void sell(Player who, long price) {
		ItemStack held = who.getMainHandItem();
		lastSoldItem = held.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
		lastSoldPrice = price;
		SOLD.add(held.getItem() + " x" + held.getCount() + " $" + price);
		String name = held.getHoverName().getString();
		held.setCount(0);
		who.sendSystemMessage(Component.literal("You listed " + name + " for $" + price + "!"));
	}

	private static void openConfirm(ServerPlayer player, long price) {
		SimpleContainer box = new SimpleContainer(27);
		ItemStack confirm = new ItemStack(Items.EMERALD_BLOCK);
		confirm.set(DataComponents.CUSTOM_NAME, Component.literal("Confirm"));
		ItemStack cancel = new ItemStack(Items.BARRIER);
		cancel.set(DataComponents.CUSTOM_NAME, Component.literal("Cancel"));
		box.setItem(11, confirm);
		box.setItem(15, cancel);
		player.openMenu(new SimpleMenuProvider((id, inv, p) -> new ChestMenu(MenuType.GENERIC_9x3, id, inv, box, 3) {
			@Override
			public void clicked(int slot, int button, ContainerInput input, Player who) {
				if (slot == 11) {
					sell(who, price);
					if (!keepMenuOpen) ((ServerPlayer) who).closeContainer();
				} else if (slot == 15) {
					((ServerPlayer) who).closeContainer();
				}
				// Every other click is ignored, like a real menu GUI.
			}

			@Override
			public ItemStack quickMoveStack(Player who, int index) {
				return ItemStack.EMPTY;
			}
		}, Component.literal("Confirm Listing")));
	}
}
