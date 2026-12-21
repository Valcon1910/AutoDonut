## AutoDonut 1.1.3

**New: auction slot tracking**
- When you join Donut SMP, AutoDonut reads **/ah → Your Items** and counts your used and available slots, including the extra pages for Donut+ and Donut++.
- The count updates as you list, sell ("… bought your …") and collect ("You collected your item").
- When every slot is used, Auto Auction shows **Auction slots used** and waits for a sale. There is no fixed cooldown anymore.
- Expired listings are reported in chat by item name, so you know what to collect.

**New: Auction Quick Sell support**
- Detects Donut's **Auction Quick Sell** setting and skips the confirm screen while it's on. If the confirm screen comes back, it starts confirming again.
- The Auto Auction page recommends turning Quick Sell on for faster listings.

**Improvements**
- New **Safety → Gap between items** setting: list a batch instantly or with a pause you choose.
- Split stacks go straight into your hotbar and are confirmed with the server, so lag no longer undoes them.
- When listing several items, it moves from item to item and returns you to your original hotbar slot at the end. Items from the main inventory are listed from your active slot.
- The status badge now shows the AutoDonut logo on top of open menus instead of an empty box.
- Shorter, clearer status messages. "Waiting until you stand still" only shows when there is something to list.

**Fixes**
- The join check closes the auction menu it opens.
- Rejoining with full slots no longer tries to list.
- Quick Sell is no longer blocked by a pause after a failed listing.
