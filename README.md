# Cowlitz Coin

Cowlitz Coin is a standalone Android-first sales and inventory tracker for collectibles sold through Whatnot and TikTok Live.

## Foundation 0.1

The first Android app foundation now includes:

- **Dashboard:** revenue, realized profit/loss, inventory count, pending count, and recent sales.
- **Inventory:** save items, categories, purchase cost, quantity, and notes locally.
- **Add Sale:** record item/lot description, buyer, platform, sold price, and cost; optionally match an inventory item.
- **Pending Review:** hold a sale outside the totals until it is confirmed or discarded.
- **Sales History:** review completed sales and per-sale profit/loss.
- **Local database:** records are stored on the device with Room.

Live-screen recognition is intentionally not included yet. The manual workflow and data model come first so sales and costs can be checked before automation is added.

## Build

A GitHub Actions workflow builds a debug APK on every push to main and when manually started. Open the repository's Actions tab, select Android debug build, then download the cowlitz-coin-debug artifact from a successful run.

## Development principles

- Android-first; keep normal use practical from a phone.
- Local data first.
- Uncertain captures stay pending until reviewed.
- Keep this project independent from all other apps and repositories.
